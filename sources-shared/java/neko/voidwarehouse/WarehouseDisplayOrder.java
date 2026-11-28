package neko.voidwarehouse;

import java.math.BigInteger;
import java.util.Arrays;

/**
 * 仓库页的<b>展示序</b>：一格一个下标，只描述「先画谁」，不描述「这一格是谁」。
 *
 * <h2>两个缓存，两种键</h2>
 * <ul>
 *   <li>{@link #unified()}：仓库页的主序列，<b>只有真实库存格</b>，按创造模式物品栏顺序。
 *       值 = {@link WarehouseStore#entries()} 的下标（目前是恒等序列 {@code 0..n-1}）。
 *       它的存在意义不是「排」而是「给界面一个<b>不可变、可做引用比较</b>的快照」——
 *       仓库一变就整体重建，{@link VoidWarehousePageContainer} 拿引用一比就知道该不该
 *       重算自己的过滤视图，不需要自己的失效时钟。</li>
 *   <li>{@link #byAmount()}：同一批下标按<b>库存数量降序</b>的另一种排列，数量相同则保持
 *       创造栏顺序（用展示序号当第二关键字），所以不会互相抖动。</li>
 * </ul>
 *
 * <h2>边界（最重要的一条）</h2>
 * <p>本类只算、不判。**什么时候作废是 Data 的知识**：库存变了、配方本变了、可兑表指纹变了，
 * 三者要作废的东西并不完全一样（见 {@code VoidWarehouseData#markChanged} /
 * {@code #dropUnifiedOrder} / {@code #onRecipeBookChanged} / {@code #exchangeOffers}）。
 * 所以这里只给三扇门 —— {@link #invalidate()} / {@link #invalidateUnified()} /
 * {@link #invalidateAmount()} —— 调用点逐字留在 Data，本类永远不知道「为什么」被叫。</p>
 *
 * <p>⚠️ {@code displayAmountOrder} 这个序<b>只该用来摆好一格</b>，绝不能当成「这一格现在
 * 是谁」的实时答案：它的键（数量）会随玩家每一次取出而变化，点一下就可能整页换人。
 * 界面侧的 {@link VoidWarehousePageContainer} 因此把顺序<b>钉住</b>，只在玩家停手之后才跟它。</p>
 */
public final class WarehouseDisplayOrder {

    private final VoidWarehouseData data;

    /** 统一展示序（恒等映射的下标数组，仓库一变整体重建）。见 {@link #unified()}。 */
    private int[] unified;

    /** 数量降序视图的下标数组（长度必须与 {@link #unified} 一致，否则视为失效）。 */
    private int[] byAmount;

    public WarehouseDisplayOrder(VoidWarehouseData data) {
        this.data = data;
    }

    /** 主序列作废：条目清单变了（新增 / 取空一格）。 */
    void invalidateUnified() {
        this.unified = null;
    }

    /** 数量序作废：任何一次数量变化都要叫它。 */
    void invalidateAmount() {
        this.byAmount = null;
    }

    /** 两个一起作废（配方本变了、可兑表指纹变了 —— 那时条目集合与数量都可能变）。 */
    void invalidate() {
        this.unified = null;
        this.byAmount = null;
    }

    /**
     * 仓库页的展示序：<b>只有真实库存格</b>，按创造模式物品栏顺序排好。
     *
     * <p>值 = {@link WarehouseStore#entries()} 的下标（也就是恒等序列 {@code 0..n-1}）。
     * 用一个 {@code int[]} 而不是对象数组，是因为界面每渲染一帧就要问 45 次
     * 「这一格是谁」，走基本类型数组没有装箱开销。</p>
     *
     * <p>🔴 <b>「可兑 / 可合成」条目已经从这里搬走了</b>（2026-11-17）。它以前和真实格
     * 归并成一条序列混排，两个后果都不好受：① 合成入口被仓库存量绑住 ——
     * 仓库里只要有 1 个，那件东西的合成条目就整体消失；② 混排让页码变多、
     * 也让玩家分不清「这是我存的，还是我能做的」。现在它们统一由底栏的
     * 「合成台」按钮进 {@link VoidWarehouseData#exchangeOffers()} 那一页看，本方法只负责库存。
     *
     * <p><b>为什么还留着一个恒等映射</b>：{@code entries} 本身已经是创造栏顺序，
     * 这个数组存在的意义只是「给界面一个<b>不可变、可做引用比较</b>的序列快照」——
     * 仓库一变它就整体重建，{@link VoidWarehousePageContainer} 拿引用一比就知道
     * 该不该重算自己的过滤视图，不需要自己的失效时钟。
     * 哪天真的要做「按某种方式归并（比如把可兑条目插回去）」的视图，改的就只有这里。</p>
     */
    int[] unified() {
        this.data.ensureSorted();
        if (this.unified != null) {
            return this.unified;
        }
        int real = this.data.entries().size();
        int[] order = new int[real];
        for (int i = 0; i < real; i++) {
            order[i] = i;
        }
        this.unified = order;
        return order;
    }

    /**
     * 仓库页一共要画几格 = 真实库存格数（分页按这个数算）。
     *
     * <p>「可兑 / 可合成」条目<b>不算在这里</b>：它们在合成页，页数按
     * {@link VoidWarehouseData#exchangeOfferCount()} 另算一份。两个界面各存一个页码，理由见
     * {@link VoidWarehouseViews.View#craftPage()}。</p>
     */
    int count() {
        return this.unified().length;
    }

    /**
     * 当前统一展示序数组的<b>引用</b>（给 {@link VoidWarehousePageContainer} 的搜索过滤当失效基准）。
     *
     * <p>仓库任何变动都会让 {@code unified} 整体重建（新数组），
     * 所以调用方只需做一次引用比较就能察觉「底层变了，我那层过滤视图该重算了」——
     * 不需要自己的失效时钟，也绝不泄漏可变状态（调用方只比对引用、不写入）。</p>
     */
    int[] ref() {
        return this.unified();
    }

    /** 第 {@code displayIndex} 个展示格背后是什么（越界返回空） */
    DisplaySlot slotAt(int displayIndex) {
        int[] order = this.unified();
        if (displayIndex < 0 || displayIndex >= order.length) {
            return DisplaySlot.empty();
        }
        int code = order[displayIndex];
        if (code < 0 || code >= this.data.entries().size()) {
            return DisplaySlot.empty();
        }
        return DisplaySlot.ofEntry(this.data.entries().get(code), code);
    }

    /**
     * 「按数量从大到小」的<b>展示</b>顺序：视图下标 → 展示序号。
     *
     * <p>排序键是库存数量。数量相同的格<b>保持创造栏顺序</b>（用展示序号当第二关键字），
     * 所以不会互相抖动。</p>
     *
     * <p>🔴 <b>这个序只该用来「摆好一格」</b>，绝不能当成「这一格现在是谁」的实时答案：
     * 它的键（数量）会随着玩家每一次取出而变化，点一下就可能整页换人。界面侧的
     * {@link VoidWarehousePageContainer} 因此把顺序<b>钉住</b>，只在玩家停手 2 秒后才跟它。</p>
     *
     * <p><b>只影响显示</b>：{@link WarehouseStore#entries()} 本身一个字都不动。</p>
     */
    int[] byAmount() {
        int[] base = this.unified();
        if (this.byAmount != null && this.byAmount.length == base.length) {
            return this.byAmount;
        }
        int size = base.length;
        Integer[] boxed = new Integer[size];
        for (int i = 0; i < size; i++) {
            boxed[i] = i;
        }
        Arrays.sort(boxed, (a, b) -> {
            int byAmount = this.amountAt(b).compareTo(this.amountAt(a));
            // 数量相同 → 用展示序号当第二关键字，也就是「保持创造栏顺序」
            return byAmount != 0 ? byAmount : Integer.compare(a, b);
        });
        int[] order = new int[size];
        for (int i = 0; i < size; i++) {
            order[i] = boxed[i];
        }
        this.byAmount = order;
        return order;
    }

    /** 某个展示格现在有多少个（{@link #slotAt} 只给真实格，所以这里也就只剩这一种情况） */
    private BigInteger amountAt(int displayIndex) {
        DisplaySlot slot = this.slotAt(displayIndex);
        return slot.entry() == null ? BigInteger.ZERO : slot.entry().amount();
    }

}
