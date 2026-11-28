package neko.voidwarehouse;

import java.math.BigInteger;
import java.util.List;

import net.minecraft.world.item.ItemStack;

/**
 * 一个「虚拟条目」：仓库里<b>一件都没有</b>这种物品，但能靠换算/合成拿出来。
 *
 * <p>两种来源共用这一个类型（{@link #craft} 区分）：</p>
 * <ul>
 *   <li><b>9 合 1 兑换</b>：原版那 47 条 9:1 / 4:1 的换算，有完整的价值体系防刷；</li>
 *   <li><b>配方扣料</b>：照玩家亲手合成过的那条配方扣原料，只做一层、不做换算。</li>
 * </ul>
 * <p>打平成一个类型，是因为界面层对两者的处理<b>逐字相同</b>（同一套分页、同一个
 * {@code -(下标+1)} 编码、同一条点击路径）。分成两个列表会让「第几格是谁」出现第二个真相，
 * 而那正是历史上最容易出错的地方。</p>
 *
 * @param itemId     物品 id（9 合 1 是 {@code "iron_ingot"} 这种只留 path 的口径；
 *                   配方扣料是 {@code "minecraft:iron_ingot"} 这种全命名空间的口径）。
 *                   <b>这两个口径确实会在 {@link VoidWarehouseData#exchangeOffers()} 里相遇</b>：那里要让
 *                   「同时命中 9 合 1 与配方」的物品只出一格，比较之前先归一成全名。
 *                   所以<b>别把这个字段直接当去重键</b>用，除非你自己先归一化
 * @param template   这一件物品的样板（数量恒 1，无数据组件）
 * @param obtainable 现在最多能拿出多少个
 * @param bulk       普通模式右键「取一组」实际能取到的量。<b>不等于
 *                   {@code min(堆叠上限, obtainable)}</b> —— 仓库里只有铜块时那个算式给 64，
 *                   而真值是 63（7 块 = 63；要 64 就得拆 8 块、在仓库里留下 8 个零头）。
 *                   tooltip 必须写这个数，否则又变成「数字对不上」
 * @param boxed      潜影盒模式左键「交出 1 盒」实际能装进去的量，同理必须问规划器
 * @param totalCost  把这 {@code obtainable} 个<b>一次性全拿出来</b>的账目：
 *                   负数 = 要从仓库扣走的，正数 = 退回仓库的
 * @param craft      这是「配方扣料」的条目吗（{@code false} = 9 合 1 兑换）。<b>只影响文案</b>，
 *                   取货路径两者完全共用
 *
 * <p><b>为什么是总量而不是单价</b>：拆零场景下每一步的边际成本都不一样，
 * 「单价 × 个数」会算出仓库里根本不存在的账。手上只有 1 个铁块时兑 9 个铁锭，
 * 真账是「铁块 −1」（第一步拆出 9 个铁锭，后面几个直接用退回的那些）；
 * 而单价是「铁块 −1、铁锭 +8」，乘 9 会得到「铁块 −9」这种明显荒谬的消耗 ——
 * 拿它去显示，玩家一眼就看出数字对不上。所以这里直接存规划器给出的那一份真账。</p>
 */
public final class ExchangeOffer {
    private final String itemId;
    private final ItemStack template;
    private final BigInteger obtainable;
    private final List<VoidWarehouseExchange.Delta> totalCost;
    private final boolean craft;

    /**
     * {@link #bulk} / {@link #boxed} 的<b>算源</b>：第一次被问到时才算，算完缓存。
     *
     * <p>🔴 这两个数<b>必须问规划器</b>（见字段注释里的 63 vs 64），而一次规划就是一次
     * {@code planMax}。它们以前在<b>建表时</b>就算掉：一张 84 条的表 = 168 次多余规划，
     * 实测占「重算一次可兑表」的 <b>70%（6.8 ms → 2.6 ms）</b> —— 而绝大多数重算
     * 根本不画合成页（仓库页一格可兑条目都没有，补货提示与取货路径也不读它们）。</p>
     *
     * <p>改成惰性之后：仓库页零成本、合成页只算<b>真正画出来的那 45 格</b>、
     * 点击时算那一格。数值与建表时算的完全一样（同一次快照、同一个规划器）。</p>
     */
    private final java.util.function.Supplier<BigInteger> bulkSource;
    private final java.util.function.Supplier<BigInteger> boxedSource;

    /**
     * 「做一次缺什么」的<b>惰性算源</b>：只有真正画 tooltip 时才问一次。
     *
     * <p>为什么惰性：满本配方本里绝大多数产物当前都做不出，若在建表时逐个诊断，
     * 一次整批重建要多跑几百次模拟（那是 20 ms 级预算里最不该花的钱）。
     * 而一屏最多画 45 格，真正被看到的通常只有几格。</p>
     *
     * <p>只有 {@code obtainable == 0} 的配方条目才有非空结果；9 合 1 条目恒 {@code null}。</p>
     */
    private final java.util.function.Supplier<VoidWarehouseRecipes.Shortfall> shortfallSource;

    private BigInteger bulk;
    private BigInteger boxed;
    private VoidWarehouseRecipes.Shortfall shortfall;
    private boolean shortfallAsked;

    public ExchangeOffer(String itemId, ItemStack template, BigInteger obtainable,
                         java.util.function.Supplier<BigInteger> bulkSource,
                         java.util.function.Supplier<BigInteger> boxedSource,
                         List<VoidWarehouseExchange.Delta> totalCost, boolean craft) {
        this(itemId, template, obtainable, bulkSource, boxedSource, totalCost, craft, null);
    }

    /** 完整版：多带一个「缺料诊断」算源（只有 0 可合成的配方条目会给） */
    public ExchangeOffer(String itemId, ItemStack template, BigInteger obtainable,
                         java.util.function.Supplier<BigInteger> bulkSource,
                         java.util.function.Supplier<BigInteger> boxedSource,
                         List<VoidWarehouseExchange.Delta> totalCost, boolean craft,
                         java.util.function.Supplier<VoidWarehouseRecipes.Shortfall> shortfallSource) {
        this.itemId = itemId;
        this.template = template;
        this.obtainable = obtainable;
        this.bulkSource = bulkSource;
        this.boxedSource = boxedSource;
        this.totalCost = List.copyOf(totalCost);
        this.craft = craft;
        this.shortfallSource = shortfallSource;
    }

    /** 兼容入口：已经把两个数算好的调用方（配方扣料那条路、以及各套自检）直接传值 */
    public ExchangeOffer(String itemId, ItemStack template, BigInteger obtainable, BigInteger bulk,
                         BigInteger boxed, List<VoidWarehouseExchange.Delta> totalCost,
                         boolean craft) {
        this(itemId, template, obtainable, () -> bulk, () -> boxed, totalCost, craft);
    }

    public String itemId() {
        return this.itemId;
    }

    public ItemStack template() {
        return this.template;
    }

    public BigInteger obtainable() {
        return this.obtainable;
    }

    /** 普通模式右键「取一组」实际能取到的量（惰性算一次，之后命中缓存） */
    public BigInteger bulk() {
        if (this.bulk == null) {
            this.bulk = this.bulkSource.get();
        }
        return this.bulk;
    }

    /** 潜影盒模式左键「交出 1 盒」实际能装进去的量（惰性算一次） */
    public BigInteger boxed() {
        if (this.boxed == null) {
            this.boxed = this.boxedSource.get();
        }
        return this.boxed;
    }

    public List<VoidWarehouseExchange.Delta> totalCost() {
        return this.totalCost;
    }

    public boolean craft() {
        return this.craft;
    }

    /**
     * 做一次这条配方「缺什么」；没有诊断信息（9 合 1 条目、或还能做得出来的配方）返回 {@code null}。
     *
     * <p>第一次问才真正算，算完缓存 —— 与 {@link #bulk()} / {@link #boxed()} 同一套惰性口径。</p>
     */
    public VoidWarehouseRecipes.Shortfall shortfall() {
        if (!this.shortfallAsked) {
            this.shortfallAsked = true;
            this.shortfall = this.shortfallSource == null ? null : this.shortfallSource.get();
        }
        return this.shortfall;
    }
}
