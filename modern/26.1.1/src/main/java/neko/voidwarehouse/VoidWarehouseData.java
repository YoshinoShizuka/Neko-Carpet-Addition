package neko.voidwarehouse;

import com.mojang.serialization.MapCodec;
import neko.voidwarehouse.WarehouseCodec.Decoded;
import neko.voidwarehouse.WarehouseCodec.RawEntry;
import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 虚空仓库的持久化数据（全存档唯一一份）。
 *
 * <h2>存储模型：一种物品 = 一格，数量无上限</h2>
 * <p>仓库不是「一堆堆叠格」，而是一份 <b>物品类型 → 数量</b> 的清单：每种物品
 * （同 Item、同数据组件）在仓库里 <b>只占一格</b>，该格的数量没有上限（内部用
 * {@link BigInteger}，真正的任意精度，既不会溢出也不会饱和），因此不需要「一格装 64 个、
 * 装满再开一格」的散列方式，也不会出现同类物品被拆成好几格的情况。</p>
 *
 * <p>每一格同时保存一份「原样堆叠」{@link Entry#template()}（数量恒为 1），
 * 物品的 NBT / 耐久 / 附魔 / 自定义名全部原封不动留在里面；数量只存在于
 * {@link Entry#amount()}，取物品时用 {@code template.copyWithCount(n)} 现做一份全新的堆叠给玩家。
 * 这样即使一格里有十万个，也不会出现「超过 maxStackSize 的非法堆叠」。</p>
 *
 * <h2>界面展示</h2>
 * <p>{@link Entry#display()} 是给界面看的展示堆叠：格子里<b>永远只画一个</b>
 * （{@code count = 1}，原版就不会在右下角渲染数字）。真实数量动辄大于一组、
 * 甚至远超一组的量级，画在格子里既不合理也会糊到隔壁格，所以格子只当图标用，
 * 真实数量与操作提示全部写在物品描述的 lore 上
 * （「数量：N / 左键：取出 1 个 / 右键：取出 64 个」）。展示堆叠是从 template
 * 复制出来的<b>另一个实例</b>，给它加 lore 永远不会污染仓库里的真品。</p>
 *
 * <h2>排列顺序：只取决于物品本身，与存取历史无关</h2>
 * <p>{@link WarehouseStore#entries()} <b>永远</b>按 {@link VoidWarehouseSort} 的顺序键（<b>创造模式物品栏顺序</b>）排好。
 * 「谁先存进来谁在前」这套插入顺序已经被彻底废弃 —— 它会让同一件东西
 * <b>取空之后再存回来就掉到队尾</b>（铁砧本来在最前面，取空再存一次就跑到最后）。</p>
 * <p>排序是<b>惰性</b>的：写操作只把新格子追加到末尾并让顺序失效，读操作前
 * {@link #ensureSorted()} 才会真正重排一次。<b>稳定排序</b>保证顺序键相同的条目保持原有相对次序。</p>
 *
 * <h2>两种视图顺序</h2>
 * <ul>
 *   <li><b>默认</b>：就是 {@link WarehouseStore#entries()} 本身的顺序（创造栏顺序）；</li>
 *   <li><b>数量排序</b>（界面里第 6 行槽位 51 的开关）：{@link #amountOrder()} 给出一份
 *       「数量从大到小」的视图映射（数量相同仍按创造栏顺序，不会同数量的物品互相抖动）。
 *       它<b>只改显示</b>，仓库本体的顺序一个字都不动。</li>
 * </ul>
 *
 * <h2>性能：O(1) 的物品索引（漏斗压力下的关键）</h2>
 * <p>一次入库要回答「仓库里有没有这种物品」，而仓库最多能装下整个物品注册表
 * （26.3 是一千多种），每次线性扫描一遍的话：<b>一个漏斗每 tick 最多 5 次查找</b>，
 * 上千个漏斗同时灌料就是每 tick 几百万次比较，TPS 会被直接压垮。</p>
 * <p>所以这里额外维护一份 {@code index}（{@code 物品 → 装它的那些格}，增量维护，
 * 只在新增 / 删除格子的那一次动它），把查找从 {@code O(格数)} 降到
 * <b>哈希一次 + 桶内通常只有 1 个元素的比较</b>。桶里之所以可能不止一个，
 * 是因为老存档里可能留下「同一种物品但带数据组件」的条目（现在的筛选规则已经不让它们进来了），
 * 那种情况只在桶内再扫一下，不会退化成全表扫描。</p>
 *
 * <h2>序列化与老存档兼容</h2>
 * <p>26.3 的 SavedData 体系：{@code SavedData#save/load(CompoundTag)} 已删除，改由
 * {@link SavedDataType} 携带 {@link Codec}，{@code SavedData} 只保留 {@code setDirty()/isDirty()}，
 * 写法照抄原版 {@code WeatherData}。</p>
 *
 * <p>新格式：{@code {"items":[{"item":{...},"count":1024}]}}，其中 {@code count} 小数值写 JSON 数字、
 * 超过 {@code long} 的写字符串（不丢精度）。<br>
 * 旧版本（一格最多 64 个）的格式是 {@code {"items":[{"slot":0,"stack":{...}}]}}，
 * 解码时两种都认：旧格式拿 {@code stack} 里的数量当数量、{@code slot} 直接忽略
 * （旧文件是按槽位升序写的，所以列表顺序就等于旧槽位顺序），
 * 载入时自动把同类物品折叠成一格 —— <b>老存档不会丢东西，也不会再散成好几格</b>，
 * 而且载入后的排列会被重排成创造栏顺序，与旧文件里的乱序无关。</p>
 *
 * <h2>入库筛选</h2>
 * <p>仓库<b>不设筛选</b>：任何非空物品（含带 NBT / 数据组件的受损工具、附魔物品、改名物品、
 * 药水、写了字的书……）一律按「同物品 + 同数据组件」各占一格入库。要不要放行某个物品，
 * 由<b>玩家自己在漏斗里过滤</b>（分类物白名单，见 {@link VoidWarehouseHopper}）。</p>
 *
 * <h2>潜影盒：入库时拆开（空盒除外），取出时现造</h2>
 * <p>潜影盒是原版里唯一能让玩家自己决定「一格装多少」的容器，所以它被当作仓库的
 * <b>打包单位</b>，而不是普通物品（{@link VoidWarehouseShulker}）：</p>
 * <ul>
 *   <li><b>入库</b>：非空盒子被<b>拆开</b> —— 盒里的每种物品各按真实数量入库，盒子本身变成
 *       {@code 2 个潜影壳 + 1 个箱子}（原版配方），染色盒再额外吐出 {@code 1 个对应颜色的染料}。
 *       <b>空盒子不拆</b>，直接整盒入库，
 *       占一格记 1 个「潜影盒」；</li>
 *   <li><b>校验</b>：盒内物品不再做数据组件校验（带 NBT 的物品现在也允许入库）。</li>
 * </ul>
 * <p>拆是一个「全成或全不成」的操作：校验全部通过之后才真正写入，中间不存在写一半的情况。</p>
 *
 * <p>存储位置由 {@link VoidWarehouse} 固定取主世界的 {@code SavedDataStorage}，
 * 因此是「全存档唯一、跨维度共享」。</p>
 */
public final class VoidWarehouseData extends SavedData {
    /** 界面每行 9 格（与原版大箱子一致，不可改） */
    public static final int COLUMNS = 9;

    /** 留给仓库内容的行数：6 行里最下面那一行被导航按钮占用 */
    public static final int CONTENT_ROWS = 5;

    /** 每页可存放的格数（每种物品一格，所以也是「每页多少种物品」） */
    public static final int PAGE_SIZE = COLUMNS * CONTENT_ROWS;

    /** 导航行（第 6 行）在容器里的起始下标 */
    public static final int NAV_START = PAGE_SIZE;

    /** 容器总格数：必须保持 54，才能让原版客户端套用大箱子界面（GUI 尺寸不变） */
    public static final int TOTAL_SLOTS = COLUMNS * (CONTENT_ROWS + 1);

    /**
     * <b>一次左键取几个</b> —— 仓库页的库存格与合成页的可兑 / 可合成条目<b>共用这一个数字</b>。
     *
     * <h2>为什么是一个常量而不是两处各写一遍</h2>
     * <p>曾经合成页左键给一组（{@code offer.bulk()}），仓库页给 1 个：同一个「点一下」
     * 换个页签拿到的数量就变了（2026-11-20 明确要求两边一致）。现在行为与 tooltip 文案
     * 都引用这一个常量 —— 谁改它，两处一起变，界面写的和实际给的<b>不可能</b>对不上。</p>
     *
     * <p>批量取货仍然有两条路：右键与 Shift（都是一组）；盒模式下右键是「按数量取货」。
     * 「一次最多能拿多少」属于那两条路的语义，不该挂在左键上。</p>
     */
    public static final int LEFT_CLICK_AMOUNT = 1;

    private static final Logger LOGGER = LoggerFactory.getLogger("carpet_neko_addition/void_warehouse");

    // ------------------------------------------------------------------ 序列化（委托）

    /**
     * 存档格式全在 {@link WarehouseCodec}：字段名、{@code RawEntry}、坏条目原文、顶层 CODEC。
     * 这里只留 {@code TYPE} —— 它的 id 写法本身就是版本适配点（1.21.11 是纯字符串、26.x 是 Identifier）。
     */
    public static final SavedDataType<VoidWarehouseData> TYPE = new SavedDataType<>(
            Identifier.fromNamespaceAndPath("carpet_neko_addition", "void_warehouse"),
            VoidWarehouseData::new,
            WarehouseCodec.CODEC,
            DataFixTypes.LEVEL);

    // ------------------------------------------------------------------ 状态


    /**
     * 从存档里读不出来的那些条目的<b>原始 NBT</b>。
     *
     * <p>它们不参与仓库的任何逻辑，只是一直跟着走：读出来 → 原样写回去。
     * 这样「某个模组被临时卸载、它的物品现在没人认识」不会导致那些条目被永久抹掉 ——
     * 模组装回来之后它们还能用。见 {@link WarehouseCodec#ITEMS_CODEC}。</p>
     */
    private final List<net.minecraft.nbt.Tag> brokenEntries = new ArrayList<>();

    /**
     * 从存档载入时，{@code items} 列表里<b>一共读到了多少条</b>（不管读没读懂）。
     *
     * <p>用于 {@link #loadedCount()}：上层拿它和「可读条目数」对比，就能判断
     * 「这份数据到底是本来就是空的，还是文件在那儿、内容却整片读丢了」。</p>
     */
    private int loadedEntryCount;

    /** 载入时读不出来的条数（诊断用） */
    private int loadedBrokenCount;

    /**
     * 「这一份是不是空壳」—— <b>在构造函数里一次性定下来，之后永不改变</b>。
     *
     * <p>必须这么做：判据里有一半是「此刻 {@link WarehouseStore#entries()} 是不是空的」，而
     * <b>仓库随时会被玩家取空</b>。若等到用的时候才判定，玩家把仓库搬空的那一刻
     * 就会被误判成「读到空壳」，每次访问都抛异常、仓库彻底不可用
     * （实测踩过：载入 2 条 → 清空 → 闸门误报）。「载入成不成」是<b>当时的事实</b>，
     * 只能在当时记账。</p>
     */
    private boolean loadedSuspicious;




    /** 数量降序视图的缓存（视图下标 → 展示序号）；任何改动都会把它置空 */
    private int[] amountOrder;

    /** 库存本体（清单 + 索引 + 统计缓存 + 顺序）。见 {@link WarehouseStore}。 */
    private final WarehouseStore store = new WarehouseStore(this);

    /** 兑换规划器 + 可兑表缓存（见 {@link ExchangePlanner}）。 */
    private final ExchangePlanner planner = new ExchangePlanner(this);

    /** 取货 / 执行账的实现（见 {@link WithdrawService}）。与 planner 一样，只持有引用。 */
    private final WithdrawService withdrawer = new WithdrawService(this);

    /**
     * 当前的服务端 tick，由 {@link VoidWarehouseExtension#onTick} 每 tick 写一次。
     *
     * <p><b>是 static 的，故意的</b>：一来不必为了记一个 tick 戳就去 {@code VoidWarehouse.data(server)}
     * （那个方法在读不到存档时会抛异常拒绝服务，绝不能因此打断整个服务端 tick）；
     * 二来存档数据实例被替换（重载世界）时，缓存和 tick 戳不会各说各话。</p>
     *
     * <p><b>用服务端自己的 tick，而不是自己加一</b>：万一哪天 onTick 不再被调用，
     * 自己加一的计数器会停在原地 —— 那 {@code offers} 就<b>永远</b>不再重算（比慢更糟）。
     * 用真 tick 则最坏退化成「每 tick 重算一次」，行为仍然正确。</p>
     */
    private static long serverTick;

    /**
     * 统一展示序缓存（{@link #unifiedOrder()}）：真实库存格与可兑条目按创造栏顺序归并后的序列。
     *
     * <p>编码：值 {@code >= 0} = {@link WarehouseStore#entries()} 下标；值 {@code < 0} = 可兑条目 {@code -(下标 + 1)}。</p>
     */
    private int[] unifiedOrder;

    /**
     * 配方本：一条配方 = 一行文本（{@link VoidWarehouseRecipes#encode}）。
     *
     * <p>用 {@link java.util.LinkedHashSet} 而不是 {@code List}：<b>文本本身就是这一条配方的标识</b>
     * （见 {@link VoidWarehouseRecipes.Recipe#recipeId()}），所以「去重」和「存储」是同一件事，
     * 不需要额外维护一份键。保序是为了「同一件物品有多条配方时，先试先学到的那条」——
     * 顺序稳定，算出来的账才稳定。</p>
     *
     * <p>这是全服共用的一份（见 {@link VoidWarehouseSettings#voidWarehouseCraft} 的注释）。</p>
     */
    private final java.util.LinkedHashSet<String> recipeTexts = new java.util.LinkedHashSet<>();

    /** {@link #recipeTexts} 解码后的对象形式（派生缓存，任何增删都整体重建） */
    private List<VoidWarehouseRecipes.Recipe> recipes = List.of();

    /** 产物 id → 该产物的所有已学配方（派生缓存，与 {@link #recipes} 同步重建） */
    Map<String, List<VoidWarehouseRecipes.Recipe>> recipesByOutput = Map.of();

    /**
     * 与 {@code craftTree} 配套的模拟草稿纸（数组长度必须与树一致，配方本换版时一起重建）。
     *
     * <p>它让 866 条候选配方的「能做几个」共用同一批数组，省掉每条六组「与树同长」的
     * 分配与清零 —— 实测占这条路总耗时的 11%。详见 {@link VoidWarehouseRecipes.Scratch}。</p>
     */
    /**
     * 配方本被改过几次。数字一变，{@code offers} 与 {@link #unifiedOrder} 就整体作废。
     *
     * <p>为什么不复用 {@link #markChanged()}：那条路会连带 {@code setDirty()} 与统计缓存，
     * 语义是「库存变了」；配方本变了但库存没变，用同一个开关会让「学一条配方」看起来
     * 像一次库存改动。分开记更省事，也更好解释。</p>
     */
    int recipeGeneration;

    /**
     * {@link #recipeOutputs()} 的缓存。
     *
     * <p>与 {@link #recipeOrdered()} 一样按 {@link #recipeGeneration} 作废 ——
     * 两个都是「配方本的纯函数」，配方本一变就必须重算，但不必每问一次都重算。</p>
     */
    private List<String> recipeOutputsCache = List.of();
    private int recipeOutputsGeneration = -1;

    /** {@link #recipeOrdered()} 的缓存：浏览分页要的那个「产物 → recipeId」全序 */
    private List<VoidWarehouseRecipes.Recipe> recipeOrderCache = List.of();
    private int recipeOrderGeneration = -1;

    /**
     * 「配方本满了」的告警打过了吗。
     *
     * <p>满本是一个<b>持续状态</b>，不是一次事件：玩家之后每合成一次都会再撞到一次上限。
     * 每撞一次打一条日志会把 latest.log 刷爆，所以只报第一次。
     * 这一条告警本身也是补的旧漏 —— 以前撞上限是彻底静默的，玩家只会觉得
     * 「怎么合成过它还是不能从仓库取」。</p>
     */
    private boolean capWarned;

    public VoidWarehouseData() {
    }

    /**
     * 从解码结果建仓库（<b>当前格式</b>：配方一条一个元素）。
     *
     * <p>好条目进仓库（同物品合并）；坏条目原文留在 {@link #brokenEntries} 里，
     * 下次写盘时原样写回。<b>注意这里绝不能因为「一条都读不出来」就抛异常</b> ——
     * 抛异常会让上层把整个仓库当成读取失败，那才是真正会丢数据的路径。
     * 「读到空」这种情况由 {@link VoidWarehouse#data} 那一层的指纹校验负责拦截。</p>
     */
    VoidWarehouseData(List<Decoded> loaded, List<String> recipeLines) {
        for (Decoded decoded : loaded) {
            if (decoded instanceof Decoded.Ok ok) {
                ok.entry().toEntry().ifPresent(this::absorb);
            } else if (decoded instanceof Decoded.Broken broken) {
                this.brokenEntries.add(broken.raw());
            }
        }
        this.loadedEntryCount = this.store.entries().size();
        this.loadedBrokenCount = this.brokenEntries.size();
        // 「读到空壳」这件事只在<b>此刻</b>有意义 —— entries 之后会随着玩家存取变化，
        // 那一半判据必须就地冻结。全是坏条目（一条都读不懂）不算空壳：
        // 那是 ITEMS_CODEC 有意保留下来的原文，会在下次写盘时原样写回。
        this.loadedSuspicious = !loaded.isEmpty() && this.store.entries().isEmpty() && this.brokenEntries.isEmpty();
        // 配方逐条解码：坏行静默跳过（只可能来自手工改档），绝不牵连仓库本身。
        // 回填时用的是<b>解码后的规范文本</b>而不是原始行 —— 于是坏行当场丢掉，
        // 不会再出现「数得出 5 条、实际只有 4 条能用」这种幽灵计数。
        if (recipeLines != null && !recipeLines.isEmpty()) {
            this.recipes = List.copyOf(VoidWarehouseRecipes.decodeAll(recipeLines));
            for (VoidWarehouseRecipes.Recipe recipe : this.recipes) {
                this.recipeTexts.add(recipe.recipeId());
            }
            this.recipesByOutput = VoidWarehouseRecipes.byOutput(this.recipes);
            this.planner.rebuildTree(this.recipesByOutput);
        }
        // 这里不排序：载入进来的顺序可能是旧文件的乱序，但第一次读之前
        // ensureSorted() 一定会把它整成创造栏顺序（见 WarehouseStore 里 sortedGeneration 的初值 -1）。
    }

    /**
     * 从解码结果建仓库（<b>旧格式</b>：全部配方拼成一个 {@code '\n'} 分隔的字符串）。
     *
     * <p>只用于读老存档。写盘永远走新格式（见 {@link WarehouseCodec#RECIPES_KEY}）。</p>
     */
    VoidWarehouseData(List<Decoded> loaded, String legacyRecipeBlob) {
        this(loaded, splitLegacyBlob(legacyRecipeBlob));
    }

    /** 把旧格式的单字符串拆成一行一条（空行丢掉）。 */
    private static List<String> splitLegacyBlob(String legacyRecipeBlob) {
        if (legacyRecipeBlob == null || legacyRecipeBlob.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        for (String line : legacyRecipeBlob.split(String.valueOf(WarehouseCodec.RECIPE_SEPARATOR))) {
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        return lines;
    }

    /** 把 {@link #recipeTexts} 重新解成对象与分组（学一条、读档各调一次；条数很少，代价可忽略） */
    private void rebuildRecipes() {
        this.recipes = List.copyOf(VoidWarehouseRecipes.decodeAll(this.recipeTexts));
        this.recipesByOutput = VoidWarehouseRecipes.byOutput(this.recipes);
        // 树跟着分组表一起重建：两者必须始终描述同一份配方本，分开重建迟早会错一拍。
        this.planner.rebuildTree(this.recipesByOutput);
    }

    /**
     * 配方本在存档里怎么写的（{@link WarehouseCodec#CODEC} 的 getter）：<b>一条一个元素</b>。
     *
     * <p>空配方本返回 {@link Optional#empty()} 而不是空列表 —— 这样新档里压根不会有这个键，
     * 存档更干净，也省得区分「从没学过」和「学了又清空」。</p>
     */
    Optional<List<String>> recipeTextsLines() {
        if (this.recipeTexts.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(List.copyOf(this.recipeTexts));
    }

    // ------------------------------------------------------------------ 配方本

    /**
     * 「配方扣料」规则开着吗。
     *
     * <p>与 {@link #exchangeEnabled()} 同一形状：主开关 {@link VoidWarehouseSettings#voidWarehouse}
     * 与专用开关都要开。主开关关了界面都打不开，这里一并视为关闭。</p>
     */
    public static boolean craftEnabled() {
        return VoidWarehouseSettings.voidWarehouse && VoidWarehouseSettings.voidWarehouseCraft;
    }

    /**
     * {@link #learnWithResult} 的四种结局。
     *
     * <h2>为什么非得是枚举</h2>
     * <p>{@link #learn} 只回一个 {@code boolean}，可 {@code false} 藏着<b>三种完全不同的原因</b>：
     * 规则没开、这条已经记过、本子满了。玩家该看到的东西也完全不同 ——
     * 规则没开该<b>彻底静默</b>（他压根没打算用这个功能），重复不该打扰（合成本来就是重复动作），
     * 只有「满了」必须说一声：不说的话玩家以为记住了，等到要用的时候才发现界面里压根没这一格，
     * 而那时候他已经想不起来是哪一次合成没记上。</p>
     *
     * <p>三件事挤在一个 {@code false} 里，调用方就只能猜。所以多开一条能说清的路，
     * 旧的 {@link #learn} 保留原语义（{@code == LEARNED}），既有调用点一行不用改。</p>
     */
    public enum LearnResult {
        /** 新记下一条 */
        LEARNED,
        /** 这条已经在配方本里（重复合成是常态，不该每合一次都写盘） */
        DUPLICATE,
        /** 配方本已满，这条没记 */
        FULL,
        /** 规则没开，什么都没做 */
        DISABLED
    }

    /**
     * 记下一条配方（玩家刚刚在合成台上真的做出来的那一条）。
     *
     * <p>规则没开时<b>直接返回 {@code false} 且什么都不做</b> —— 关着的规则不该悄悄
     * 往存档里长东西。同一个道理，配方本满了也不再记（见
     * {@link VoidWarehouseRecipeBook#MAX_RECIPES}）。</p>
     *
     * <p>返回 {@code true} 表示这是一条<b>新</b>配方；已经记过的返回 {@code false}
     * （重复合成同一件东西是常态，不该每合一次都写一次盘）。</p>
     *
     * <p><b>需要知道「为什么没记住」时用 {@link #learnWithResult}</b> ——
     * 这个布尔版分不出「重复」和「满了」。</p>
     */
    public boolean learn(VoidWarehouseRecipes.Recipe recipe) {
        return this.learnWithResult(recipe) == LearnResult.LEARNED;
    }

    /**
     * 同 {@link #learn}，但把结局说清楚（见 {@link LearnResult}）。
     *
     * <p>落盘、重建、缓存失效这套动作与旧版逐字节相同，唯一区别是返回值更细 ——
     * 所以这是一次<b>纯增量</b>改动，不改任何既有行为。</p>
     */
    public LearnResult learnWithResult(VoidWarehouseRecipes.Recipe recipe) {
        if (!craftEnabled() || recipe == null) {
            return LearnResult.DISABLED;
        }
        if (this.recipeTexts.contains(recipe.recipeId())) {
            return LearnResult.DUPLICATE;
        }
        if (this.recipeTexts.size() >= VoidWarehouseRecipeBook.MAX_RECIPES) {
            if (!this.capWarned) {
                this.capWarned = true;
                LOGGER.warn("虚空仓库配方本已满（上限 {} 条），新配方不再记录。"
                                + "现有 {} 条仍可正常用；要记更多请调大 VoidWarehouseRecipeBook.MAX_RECIPES",
                        VoidWarehouseRecipeBook.MAX_RECIPES, this.recipeTexts.size());
            }
            return LearnResult.FULL;
        }
        this.recipeTexts.add(recipe.recipeId());
        this.rebuildRecipes();
        this.recipeGeneration++;
        // 新配方可能多出一格「可合成」虚拟条目 → 展示序与条目缓存都要重算
        this.planner.invalidateOffers();
        this.unifiedOrder = null;
        this.amountOrder = null;
        this.setDirty();
        return LearnResult.LEARNED;
    }

    /** 配方本满了吗（聊天提示与界面都用它，别各写一份 {@code size() >= MAX}） */
    public boolean recipeBookFull() {
        return this.recipeTexts.size() >= VoidWarehouseRecipeBook.MAX_RECIPES;
    }

    /** 配方本现在用掉多少条（提示里要报「已用 N / 上限」） */
    public int recipeBookUsed() {
        return this.recipeTexts.size();
    }

    /**
     * 这条配方是不是<b>已经在</b>配方本里（只查，不改任何东西）。
     *
     * <p>「合成后要不要问一句」必须靠它判断，而<b>不能</b>先调 {@link #learnWithResult}
     * 再读返回值 —— 那时候已经学进去了，问也晚了。三种情况靠它分流：
     * 已记过（走「早就记过」那条提示）、已满（走「满了」）、其余才提问。</p>
     */
    public boolean knows(VoidWarehouseRecipes.Recipe recipe) {
        return recipe != null && this.recipeTexts.contains(recipe.recipeId());
    }

    /**
     * 同一个产物已经记下的配方，<b>按 {@code recipeId} 排序</b>。
     *
     * <p>排序不是为了好看：提示里只列前几条，顺序不稳的话同一件事两次提示会列出不同的配方，
     * 玩家会以为配方本自己变了。{@code recipeId} 由配方内容算出（见
     * {@link VoidWarehouseRecipes.Recipe}），天然稳定。</p>
     *
     * <p>⚠️ 调用方要在 {@link #learnWithResult} <b>之前</b>取：learn 之后新配方已经进本子，
     * 再取就会把它自己列进「已有配方」，提示里出现「木棍还能这样合：…木棍」这种自指。</p>
     */
    public List<VoidWarehouseRecipes.Recipe> recipesFor(String outputId) {
        if (outputId == null) {
            return List.of();
        }
        List<VoidWarehouseRecipes.Recipe> list = this.recipesByOutput.get(outputId);
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        List<VoidWarehouseRecipes.Recipe> sorted = new ArrayList<>(list);
        sorted.sort(java.util.Comparator.comparing(VoidWarehouseRecipes.Recipe::recipeId));
        return sorted;
    }

    /**
     * {@link #learnCapturingOthers} 的结果：结局 + <b>学之前</b>同产物已经有哪些配方。
     *
     * @param result       这次学的结果
     * @param othersBefore 调 {@link #learnWithResult} <b>之前</b>取的 {@link #recipesFor}，
     *                     所以里面<b>一定不含刚学进去的这一条</b>
     */
    public record LearnOutcome(LearnResult result, List<VoidWarehouseRecipes.Recipe> othersBefore) {
        public LearnOutcome {
            othersBefore = List.copyOf(othersBefore);
        }
    }

    /**
     * 学一条，同时把「学之前同产物还有哪些配方」一起交出来。
     *
     * <h2>为什么把这两步并成一个方法</h2>
     * <p>聊天提示要列出「木棍还能这样合：2 橡木木板 → 4 木棍」，而这份列表<b>必须在
     * {@link #learnWithResult} 之前取</b>：learn 之后新配方已经进了本子，再取就会把它自己
     * 算进「已有」，提示里出现「木棍还能这样合：…木棍」这种自己配自己的句子。</p>
     *
     * <p>这个先后顺序是整件事里最容易写反的一处，<b>而且写反了不会报错</b>，只是提示多一条。
     * 留在调用方（{@code CraftResultMixin}）里两行代码的话，自检够不着 —— 那要真玩家。
     * 固化成一个方法之后，「反了没有」就变成一条能断言的返回值。</p>
     */
    public LearnOutcome learnCapturingOthers(VoidWarehouseRecipes.Recipe recipe) {
        if (recipe == null) {
            return new LearnOutcome(LearnResult.DISABLED, List.of());
        }
        // ⚠️ 这两行的顺序就是全部要点：先取「已有」，再学。
        List<VoidWarehouseRecipes.Recipe> othersBefore = this.recipesFor(recipe.output());
        LearnResult result = this.learnWithResult(recipe);
        return new LearnOutcome(result, othersBefore);
    }

    /** 配方本里现在有几条<b>能用的</b>（自检与界面提示用；读不出来的那种不算，见构造函数） */
    public int learnedRecipeCount() {
        return this.recipes.size();
    }

    /** 这个产物有没有已学会的配方（界面判断「这一格该不该显示成可合成」用） */
    public boolean hasRecipeFor(String itemId) {
        return itemId != null && this.recipesByOutput.containsKey(itemId);
    }

    // ------------------------------------------------------------------ 配方本浏览 / 删除

    /**
     * 配方本被改过几次：学一条 +1、删一条 +1。
     *
     * <p>客户端拿它当缓存键 —— 数字一变，正在看的那一页就该重取。
     * 服务端内部也用同一个数给下面两个派生缓存作废。</p>
     */
    public int recipeGeneration() {
        return this.recipeGeneration;
    }

    /**
     * 可浏览的配方快照：<b>解码成功</b>的那些，顺序 = 学习序。
     *
     * <p>返回的是内部那份不可变列表，别改它。它与 {@link #recipeBookUsed()} 的区别：
     * 这个数不含「解码失败的残行」，那个含 —— 界面上「共 N 条」用这个，
     * 「已用 N / 2048」用那个。</p>
     */
    public List<VoidWarehouseRecipes.Recipe> recipeSnapshot() {
        return this.recipes;
    }

    /**
     * 按「产物 id → recipeId」定死的全序（浏览分页用）。
     *
     * <p>两个键都是<b>内容派生</b>的，不随插入顺序漂移，所以「第 2 页」在两次查询之间
     * 指的是同一批条目 —— 这正是分页能成立的前提。按 {@link #recipeGeneration} 缓存，
     * 配方本一变就重排（2048 条排序在微秒级，但没必要每问一页都排一次）。</p>
     */
    public List<VoidWarehouseRecipes.Recipe> recipeOrdered() {
        if (this.recipeOrderGeneration == this.recipeGeneration) {
            return this.recipeOrderCache;
        }
        List<VoidWarehouseRecipes.Recipe> sorted = new ArrayList<>(this.recipes);
        sorted.sort(Comparator.comparing(VoidWarehouseRecipes.Recipe::output)
                .thenComparing(VoidWarehouseRecipes.Recipe::recipeId));
        this.recipeOrderCache = List.copyOf(sorted);
        this.recipeOrderGeneration = this.recipeGeneration;
        return this.recipeOrderCache;
    }

    /** 本子里出现过的产物 id，去重后按字典序（索引包用；同样按代缓存） */
    public List<String> recipeOutputs() {
        if (this.recipeOutputsGeneration == this.recipeGeneration) {
            return this.recipeOutputsCache;
        }
        java.util.TreeSet<String> outputs = new java.util.TreeSet<>();
        for (VoidWarehouseRecipes.Recipe recipe : this.recipes) {
            outputs.add(recipe.output());
        }
        this.recipeOutputsCache = List.copyOf(outputs);
        this.recipeOutputsGeneration = this.recipeGeneration;
        return this.recipeOutputsCache;
    }

    /** 这条 id 现在还在本子里吗（删除前逐条校验用；只查不改） */
    public boolean knowsRecipeId(String recipeId) {
        return recipeId != null && this.recipeTexts.contains(recipeId);
    }

    /**
     * 删掉一批配方，<b>一次</b>完成移除 + 重建 + 落盘。
     *
     * <p>收尾动作逐条对齐 {@link #learnWithResult}（那是「增」的版本）：重建四件套、
     * {@code recipeGeneration++}、三处展示缓存置空、标脏。少任何一步都会掉进
     * 「删了还能合成」或「重启后删掉的又回来」。</p>
     *
     * <p>⚠️ 其中 {@code offers = null} 这一句<b>实际上是冗余的</b>：
     * {@code ExchangePlanner#revalidate()} 的指纹里已经含 {@code recipeGeneration << 2}，
     * 配方本一变，下一次取表就会把 {@code offers} 整体作废。变异自检实测过 ——
     * 只删掉这一句，删完立刻不可得那 12 条仍全绿。留着它是为了让「增」与「删」两条收尾
     * 能<b>逐行对照着读</b>；但别因此以为少写别的一句也无妨，真正兜底的是那个指纹。</p>
     *
     * <p>为什么不让调用方循环「一条一删」：每删一条都重建一次整本，
     * 2048 条就会变成 2048 次解码 + 树编译。批量一次只付一次代价。</p>
     *
     * @return 实际被删掉的 id（本来就不存在的不会出现在里面）
     */
    public List<String> forgetRecipes(java.util.Collection<String> recipeIds) {
        if (recipeIds == null || recipeIds.isEmpty()) {
            return List.of();
        }
        List<String> removed = new ArrayList<>(recipeIds.size());
        for (String id : recipeIds) {
            if (id != null && this.recipeTexts.remove(id)) {
                removed.add(id);
            }
        }
        if (removed.isEmpty()) {
            return List.of();
        }
        this.rebuildRecipes();
        this.recipeGeneration++;
        // 删过之后就腾出空间了：下次再撞上限要重新提醒，
        // 不能因为「这辈子报过一次」就永久沉默。
        this.capWarned = false;
        this.planner.invalidateOffers();
        this.unifiedOrder = null;
        this.amountOrder = null;
        this.setDirty();
        return List.copyOf(removed);
    }

    /**
     * 带命名空间的物品 id → 仓库里有多少个<b>纯净</b>物品（口径同 {@link #amountOf(Item)}）。
     *
     * <p>配方本的 id 是完整命名空间的（见 {@link VoidWarehouseRecipeBook#idOf(Item)}），
     * 与 9 合 1 那套只留 path 的 id 不是一回事，所以这里单独走
     * {@link VoidWarehouseRecipeBook#itemOf(String)} 解析。</p>
     */
    public BigInteger amountOfId(String itemId) {
        return this.amountOf(VoidWarehouseRecipeBook.itemOf(itemId));
    }

    /** 实现见 {@link WarehouseStore#absorb}。 */
    private void absorb(Entry entry) {
        this.store.absorb(entry);
    }


    /** 实现见 {@link WarehouseStore#find}。 */
    Entry find(ItemStack stack) {
        return this.store.find(stack);
    }




    // ------------------------------------------------------------------ 排列顺序

    /** 实现见 {@link WarehouseStore#ensureSorted}。 */
    private void ensureSorted() {
        this.store.ensureSorted();
    }


    /** 实现见 {@link WarehouseStore#invalidateOrder}。 */
    private void invalidateOrder() {
        this.store.invalidateOrder();
    }


    // ------------------------------------------------------------------ 读

    /** 实现见 {@link WarehouseStore#entryCount}。 */
    public int entryCount() {
        return this.store.entryCount();
    }


    /** 实现见 {@link WarehouseStore#totalAmount}。 */
    public BigInteger totalAmount() {
        return this.store.totalAmount();
    }



    /**
     * 仓库页总页数，空仓库也算 1 页。
     *
     * <p>按 {@link #displayCount()}（= 真实库存格数）算。合成页的页数<b>另算一份</b>：
     * 它按 {@link #exchangeOfferCount()} 分页，且页码独立持久化 ——
     * 两个界面的页数根本不是一个量级，共用一份必然越界（见 {@link VoidWarehousePageContainer}）。</p>
     */
    public int pageCount() {
        return Math.max(1, (this.displayCount() + PAGE_SIZE - 1) / PAGE_SIZE);
    }

    /** 实现见 {@link WarehouseStore#isEmpty}。 */
    public boolean isEmpty() {
        return this.store.isEmpty();
    }


    /** 实现见 {@link WarehouseStore#entryAt}。 */
    public Entry entryAt(int index) {
        return this.store.entryAt(index);
    }


    /** 实现见 {@link WarehouseStore#displayAt}。 */
    public ItemStack displayAt(int index) {
        return this.store.displayAt(index);
    }


    // ------------------------------------------------------------------ 写

    /** 实现见 {@link WarehouseStore#insert}。 */
    public boolean insert(ItemStack incoming) {
        return this.store.insert(incoming);
    }




    /** 实现见 {@link WarehouseStore#restore}。 */
    void restore(ItemStack stack) {
        this.store.restore(stack);
    }


    // ------------------------------------------------------------------ 扣减 / 增加的两个原语

    /** 实现见 {@link WarehouseStore#consume}。 */
    void consume(Entry entry, BigInteger amount) {
        this.store.consume(entry, amount);
    }


    /** 实现见 {@link WarehouseStore#produce}。 */
    void produce(Item item, BigInteger amount) {
        this.store.produce(item, amount);
    }


    // ------------------------------------------------------------------ 按物品查询 / 扣减

    /** 实现见 {@link WarehouseStore#amountOf}。 */
    public BigInteger amountOf(Item item) {
        return this.store.amountOf(item);
    }


    /** 实现见 {@link WarehouseStore#amountOfAllVariants}。 */
    public BigInteger amountOfAllVariants(Item item) {
        return this.store.amountOfAllVariants(item);
    }


    /** 实现见 {@link WarehouseStore#amountExact}。 */
    public BigInteger amountExact(ItemStack sample) {
        return this.store.amountExact(sample);
    }


    /** 实现见 {@link WarehouseStore#takeItem}。 */
    public boolean takeItem(Item item, int count) {
        return this.store.takeItem(item, count);
    }


    // ------------------------------------------------------------------ 空潜影盒库存

    /**
     * 仓库里现在有多少个<b>空潜影盒</b>（各种颜色都算）。
     *
     * <p>空潜影盒是「整盒入库」的（见 {@code unpackShulkerBox}），所以它们各自占一格
     * （不同颜色各一格）。这里把所有空盒的格子数量累加，用于「装盒时优先用空盒」：
     * 有空盒就用空盒装，省下潜影壳和箱子。</p>
     */
    public BigInteger emptyBoxCount() {
        BigInteger total = BigInteger.ZERO;
        for (Entry entry : this.store.entries()) {
            if (VoidWarehouseShulker.isEmptyBox(entry.template())) {
                total = total.add(entry.amount());
            }
        }
        return total;
    }

    /**
     * 消耗至多 {@code wanted} 个空潜影盒，返回实际扣掉的个数。
     *
     * <p>从各种颜色的空盒格子里依次扣，扣到 0 的格子会被移除。库存不足时扣到没有为止，
     * 返回实际消耗数（调用方据此决定剩下的盒子需要多少个潜影壳 + 箱子）。</p>
     */
    public int takeEmptyBoxes(int wanted) {
        if (wanted <= 0) {
            return 0;
        }
        int taken = 0;
        // 反向遍历，边扣边移除是安全的
        for (int i = this.store.entries().size() - 1; i >= 0 && taken < wanted; i--) {
            Entry entry = this.store.entries().get(i);
            if (!VoidWarehouseShulker.isEmptyBox(entry.template())) {
                continue;
            }
            int available = entry.amount().min(BigInteger.valueOf(wanted - taken)).intValue();
            if (available <= 0) {
                continue;
            }
            this.consume(entry, BigInteger.valueOf(available));
            taken += available;
        }
        if (taken > 0) {
            this.markChanged();
        }
        return taken;
    }

    /**
     * 「装 {@code totalBoxes} 个盒子」需要哪些材料。
     *
     * <p>= 尽量用<b>仓库里已有的空盒</b>，用完了的那部分才退化成原版配方
     * （每盒 {@code SHELL_COST} 个潜影壳 + {@code CHEST_COST} 个箱子）。</p>
     *
     * <p>两条使用口（界面点击取一盒 / 聊天按数量取货）必须共用这一份算法：
     * 早期只有「聊天按数量取货」做了空盒优先，界面里点格子却硬要壳 + 箱，
     * 于是玩家会遇到「同一个操作，在聊天里能取、点格子却说材料不够」的分裂行为。</p>
     *
     * @param totalBoxes 这一次一共要几个盒子（含「散货顺手装出来的那个」）
     */
    public BoxMaterials planBoxMaterials(long totalBoxes) {
        BigInteger want = BigInteger.valueOf(Math.max(0L, totalBoxes));
        BigInteger empty = this.emptyBoxCount().min(want);
        BigInteger craft = want.subtract(empty);
        return new BoxMaterials(
                empty.intValueExact(),
                craft.multiply(BigInteger.valueOf(VoidWarehouseShulker.SHELL_COST)).intValueExact(),
                craft.multiply(BigInteger.valueOf(VoidWarehouseShulker.CHEST_COST)).intValueExact());
    }

    /**
     * 材料账上还剩多少：<b>把「马上就要离库的那批货」先刨掉</b>。
     *
     * <p>只对潜影壳 / 箱子有意义 —— 它们既是货、又是装盒的材料。取货口是
     * 「先验材料 → 取货 → 再扣材料」，所以同一格里的东西不能既当货、又被当成材料余额：
     * 否则「整盒容量一次取走」会让材料恰好归零，外盒等于白送（见
     * {@link VoidWarehouseShulker#isBoxPart} 里的那笔账）。</p>
     *
     * <p>目标物与 {@code item} 不同时原样返回，所以对普通物品这条路径与不带预留完全一致。</p>
     */
    private BigInteger materialStock(Item item, ItemStack leaving, BigInteger leavingCount) {
        BigInteger have = this.amountOf(item);
        if (leaving == null || leaving.isEmpty() || !leaving.is(item)
                || leavingCount == null || leavingCount.signum() <= 0) {
            return have;
        }
        return have.subtract(leavingCount).max(BigInteger.ZERO);
    }

    /**
     * 这些材料够不够 —— <b>把「盒子里要装的那批货」预留掉之后再算</b>。
     *
     * <p>与 {@link #hasBoxMaterials(BoxMaterials)} 的差别只在：目标物本身就是潜影壳 / 箱子时，
     * 材料不能拿「即将离库的那批」来付。其余情况两者完全等价
     * （{@code leaving} 与材料无关时一个数都不减）。</p>
     */
    public boolean hasBoxMaterials(BoxMaterials plan, ItemStack leaving, BigInteger leavingCount) {
        if (plan == null) {
            return false;
        }
        if (plan.shells() > 0 && this.materialStock(Items.SHULKER_SHELL, leaving, leavingCount)
                .compareTo(BigInteger.valueOf(plan.shells())) < 0) {
            return false;
        }
        return plan.chests() <= 0
                || this.materialStock(Items.CHEST, leaving, leavingCount)
                        .compareTo(BigInteger.valueOf(plan.chests())) >= 0;
    }

    /**
     * 现有材料最多能凑出几个盒子，上限 {@code limit}，<b>并且把「盒子里要装的那批货」预留掉</b>。
     *
     * <p>为什么不能直接用 {@link #maxBoxesUpTo(long)}：目标物本身就是潜影壳 / 箱子时，
     * 装进盒子的那批货与材料从同一格里出。{@code min(壳/2, 箱/1)} 会把「马上要装走的壳」
     * 也算成可用材料，于是算出来的盒数在扣账那一步付不出材料钱（外盒白送）。</p>
     *
     * <p>这里用二分：{@code canMakeBoxes(n)} 的可行性随 {@code n} 单调不增
     * （货越多、要现做的盒子也越多，两头都在吃同一批库存），所以上界取
     * {@link #maxBoxesUpTo(long)} 之后二分不会漏解。</p>
     */
    public long maxBoxesUpTo(long limit, ItemStack sample) {
        if (limit <= 0) {
            return 0L;
        }
        long lo = 0L;
        long hi = this.maxBoxesUpTo(limit);
        while (lo < hi) {
            long mid = (lo + hi + 1) >>> 1;
            if (this.canMakeBoxes(mid, sample)) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return lo;
    }

    /** {@link #maxBoxesUpTo(long, ItemStack)} 的判据：{@code boxes} 盒连同货一起，材料够不够 */
    private boolean canMakeBoxes(long boxes, ItemStack sample) {
        if (boxes <= 0) {
            return true;
        }
        if (sample == null || sample.isEmpty()) {
            return false;
        }
        long capacity = VoidWarehouseShulker.capacity(sample);
        if (capacity <= 0 || boxes > Long.MAX_VALUE / capacity) {
            return false;
        }
        BigInteger goods = BigInteger.valueOf(boxes * capacity);
        long empty = this.emptyBoxCount().min(BigInteger.valueOf(boxes)).longValue();
        long craft = boxes - empty;
        return this.materialStock(Items.SHULKER_SHELL, sample, goods)
                        .compareTo(BigInteger.valueOf(craft * VoidWarehouseShulker.SHELL_COST)) >= 0
                && this.materialStock(Items.CHEST, sample, goods)
                        .compareTo(BigInteger.valueOf(craft * VoidWarehouseShulker.CHEST_COST)) >= 0;
    }

    /**
     * 现有材料最多能凑出几个盒子（<b>空盒 + 用壳/箱现做的</b>），上限 {@code limit}。
     *
     * <p>给「Ctrl+Alt+左键 填满背包」用：那条路要先把「能装几盒」算出来再决定取多少，
     * 而不是像「按数量取货」那样先定数量再验材料 —— 后者在材料不够时会整单取消，
     * 但「填满」没有「玩家要了多少」这个前提，取消是不合适的（见
     * {@code VoidWarehouseWithdraw#fill}）。</p>
     *
     * <p>算法与 {@link #planBoxMaterials} 必须一致：先吃空盒，不够的每盒 2 壳 + 1 箱。
     * 所以这里的可现做数 = {@code min(壳 / 2, 箱 / 1)}，与那边逐项乘回去等价。</p>
     *
     * <p>⚠️ 这个重载<b>不做预留</b>，只当上界用。真要拿去决定「给几盒」请用
     * {@link #maxBoxesUpTo(long, ItemStack)}。</p>
     */
    public long maxBoxesUpTo(long limit) {
        if (limit <= 0) {
            return 0L;
        }
        BigInteger empty = this.emptyBoxCount();
        BigInteger craftable = this.amountOf(Items.SHULKER_SHELL)
                .divide(BigInteger.valueOf(VoidWarehouseShulker.SHELL_COST))
                .min(this.amountOf(Items.CHEST)
                        .divide(BigInteger.valueOf(VoidWarehouseShulker.CHEST_COST)));
        return empty.add(craftable).min(BigInteger.valueOf(limit)).longValue();
    }

    /**
     * 这些材料的库存够不够。
     *
     * <p>只在 {@code plan} 里「需要现合成」的那些盒子对应的壳 / 箱上做校验 ——
     * 空盒能吃下的部分不需要再看壳 + 箱。</p>
     */
    public boolean hasBoxMaterials(BoxMaterials plan) {
        if (plan.shells() > 0 && this.amountOf(Items.SHULKER_SHELL)
                .compareTo(BigInteger.valueOf(plan.shells())) < 0) {
            return false;
        }
        return plan.chests() <= 0
                || this.amountOf(Items.CHEST).compareTo(BigInteger.valueOf(plan.chests())) >= 0;
    }

    /**
     * 按 {@link #planBoxMaterials} 的结果扣账。
     *
     * <h2>为什么「少扣了」可以补壳箱，而不能当成没发生</h2>
     * <p>原先这里少扣几个空盒就默默少扣了，调用方也不看返回值，注释还写着「那部分材料
     * 本来就不该花出去」。这个说法只在「空盒被别人抢走」时成立，一旦差额来自
     * <b>同一笔操作的取货</b>（目标格本身就是空盒格时 {@code take()} 会先把这一格取空），
     * 就变成「外盒白送一个」—— 送回仓库拆出 2 壳 + 1 箱，来回几轮就能无限刷盒子
     * （2026-11 事故，根因已由 {@link VoidWarehouseShulker#isBoxable} 堵掉）。</p>
     *
     * <p>所以这里不再「少扣就算」，而是<b>把差额换算成原版配方补扣</b>
     * （每缺 1 个空盒补 2 潜影壳 + 1 箱子）：账永远是平的，差额只可能表现为
     * 「玩家多花了壳箱」而不是「凭空多出一个盒子」。真补不上时留一条 WARN ——
     * 那是异常路径，必须能在日志里看见。</p>
     *
     * @return 实际扣掉的空盒数量（正常等于 {@code plan.emptyBoxes()}）
     */
    public int consumeBoxMaterials(BoxMaterials plan) {
        int taken = plan.emptyBoxes() > 0 ? this.takeEmptyBoxes(plan.emptyBoxes()) : 0;
        int shortfall = plan.emptyBoxes() - taken;
        int shells = plan.shells();
        int chests = plan.chests();
        if (shortfall > 0) {
            // 空盒没扣够 → 按原版配方把差额换算成壳 + 箱，绝不让外盒变成免费的
            shells += shortfall * VoidWarehouseShulker.SHELL_COST;
            chests += shortfall * VoidWarehouseShulker.CHEST_COST;
            LOGGER.warn("装盒材料少了 {} 个空盒可扣，按原版配方改用 {} 潜影壳 + {} 箱子补扣（"
                            + "若这条日志反复出现，说明取货路径与空盒材料共用了同一格）",
                    shortfall, shortfall * VoidWarehouseShulker.SHELL_COST,
                    shortfall * VoidWarehouseShulker.CHEST_COST);
        }
        if (shells > 0 && !this.takeItem(Items.SHULKER_SHELL, shells)) {
            LOGGER.warn("潜影壳不足，{} 个未能扣掉（仓库账目会少扣这点材料）", shells);
        }
        if (chests > 0 && !this.takeItem(Items.CHEST, chests)) {
            LOGGER.warn("箱子不足，{} 个未能扣掉（仓库账目会少扣这点材料）", chests);
        }
        return taken;
    }

    /** 一次「装盒」操作的材料账：几个用空盒、剩下要多少潜影壳 / 箱子 */
    public record BoxMaterials(int emptyBoxes, int shells, int chests) {
    }

    // ------------------------------------------------------------------ 9 合 1 兑换

    /**
     * 「9 合 1 兑换」这条规则现在生效吗。
     *
     * <p>两个条件都要满足：主开关 {@link VoidWarehouseSettings#voidWarehouse}（关了它连界面都开不了）
     * 与兑换开关 {@link VoidWarehouseSettings#voidWarehouseExchange}。
     * <b>所有兑换路径都必须先过这一关</b>，包括「可兑」虚拟条目 —— 规则关掉时
     * 那些格子必须立刻消失，否则玩家会看到一个点不动的幽灵格。</p>
     */
    public static boolean exchangeEnabled() {
        return VoidWarehouseSettings.voidWarehouse && VoidWarehouseSettings.voidWarehouseExchange;
    }

    // ------------------------------------------------------------------ 兑换规划（委托）

    /**
     * 合成页要的全部条目（9 合 1 可兑 + 已学配方可合成）。实现见 {@link ExchangePlanner#offers()}。
     *
     * <p>留在 Data 的只剩两件事：先让规划器核对「开关 / 配方本」指纹，变了就顺手把仓库页
     * 的展示序缓存也作废（那两个缓存描述的是<b>仓库页</b>，不是可兑表），然后取表。</p>
     */
    public List<ExchangeOffer> exchangeOffers() {
        if (this.planner.revalidate()) {
            this.unifiedOrder = null;
            this.amountOrder = null;
        }
        return this.planner.offers();
    }

    /** 给兑换引擎看的库存快照。实现见 {@link ExchangePlanner}。 */
    public Map<String, BigInteger> exchangeStock() {
        return this.planner.exchangeStock();
    }

    /** 规划一次「取出 {@code want} 个」。实现见 {@link ExchangePlanner}。 */
    public VoidWarehouseExchange.Plan planExchange(ItemStack sample, BigInteger want) {
        return this.planner.planExchange(sample, want);
    }

    /** 规划「最多能取出多少个（不超过 {@code limit}）」。实现见 {@link ExchangePlanner}。 */
    public VoidWarehouseExchange.Plan planExchangeMax(ItemStack sample, BigInteger limit) {
        return this.planner.planExchangeMax(sample, limit);
    }

    /** 规划「按配方最多能做多少个（不超过 {@code limit}）」。实现见 {@link ExchangePlanner}。 */
    public VoidWarehouseExchange.Plan planCraftedMax(ItemStack sample, BigInteger limit) {
        return this.planner.planCraftedMax(sample, limit);
    }

    /**
     * 计划里的物品 id → {@link Item}。<b>两套 id 口径的分岔只在这一处收口。</b>
     *
     * <p>9 合 1 那套 id 只有 path（{@code "iron_ingot"}），配方本那套带命名空间
     * （{@code "minecraft:iron_ingot"}）。差别不在风格上，而在解析函数上：
     * {@code VoidWarehouseExchangeBootstrap.itemOf} 会把整个字符串当成 path 拼到
     * {@code minecraft:} 后面，喂给它一个带冒号的 id 会拼出
     * {@code minecraft:minecraft:iron_ingot} 这种非法标识并抛异常。</p>
     *
     * <p>判据就是「有没有冒号」—— 9 合 1 的表里<b>从来没有</b>冒号，配方本写出去的时候
     * <b>永远带</b>冒号，所以这个判据不是猜，是两边格式的硬事实。</p>
     */
    static Item resolveItem(String itemId) {
        if (itemId == null || itemId.isEmpty()) {
            return null;
        }
        return itemId.indexOf(':') < 0
                ? VoidWarehouseExchangeBootstrap.itemOf(itemId)
                : VoidWarehouseRecipeBook.itemOf(itemId);
    }

    // ------------------------------------------------------------------ 取货（委托）

    /**
     * 执行一份兑换计划。实现见 {@link WithdrawService#applyExchange}。
     *
     * <p>三个入口都留在这里当门面 —— 搬走的只有实现，签名与语义一个字没动。</p>
     */
    public void applyExchange(VoidWarehouseExchange.Plan plan) {
        this.withdrawer.applyExchange(plan);
    }

    /**
     * 取出最多 {@code want} 个 {@code sample}：<b>有货就直接扣成品，成品一件都没有时才走兑换</b>。
     * 实现见 {@link WithdrawService#withdraw}。
     *
     * @return 结果对象；取不到任何东西时 {@link Withdrawal#isEmpty()} 为 {@code true}
     */
    public Withdrawal withdraw(ItemStack sample, BigInteger want) {
        return this.withdrawer.withdraw(sample, want);
    }

    /**
     * <b>只走合成</b>地取出最多 {@code want} 个（合成页专用）。
     * 实现见 {@link WithdrawService#withdrawCrafted}。
     */
    public Withdrawal withdrawCrafted(ItemStack sample, BigInteger want) {
        return this.withdrawer.withdrawCrafted(sample, want);
    }

    /**
     * 这件东西「身上挂着的实物」—— 潜影盒里的东西、弩里装填的弹丸、收纳袋里装的。
     *
     * <p>它们全都要占仓库库存：交出一只装满的盒子，等于同时交出盒里那 1728 件。
     * 只认「容器类组件」这一族（潜影盒 {@code CONTAINER}、弩 {@code CHARGED_PROJECTILES}、
     * 收纳袋 {@code BUNDLE_CONTENTS}），因为只有它们装着<b>别的东西</b>；
     * 改名、附魔、lore 没有材料账可对，不在此列（见 {@link #withdraw} 第 ② 段）。</p>
     *
     * <p>同一件物品在盒里占多格时会先<b>合并成一份</b>：后面要按「每份需要多少」逐项验，
     * 分成两份各 64 个去验，仓库有 64 个时两条都能过，实际却要 128 个 ——
     * 那会扣出一个半截状态。合并之后「需要多少」才是一个数。</p>
     *
     * <p>返回的每一份都是<b>拷贝</b>，调用方拿去扣账不会改到标本本身。</p>
     */
    static List<ItemStack> payloadOf(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return List.of();
        }
        List<ItemStack> merged = new ArrayList<>();
        ItemContainerContents container = stack.get(DataComponents.CONTAINER);
        if (container != null) {
            container.nonEmptyItemCopyStream().forEach(part -> mergePayload(part, merged));
        }
        ChargedProjectiles charged = stack.get(DataComponents.CHARGED_PROJECTILES);
        if (charged != null) {
            charged.itemCopies().forEach(part -> mergePayload(part, merged));
        }
        BundleContents bundle = stack.get(DataComponents.BUNDLE_CONTENTS);
        if (bundle != null) {
            bundle.itemCopyStream().forEach(part -> mergePayload(part, merged));
        }
        return merged;
    }

    /** 并进 {@code out}：同物品 + 同数据组件合并计数（同一个物品在盒里占多格时只留一份） */
    private static void mergePayload(ItemStack part, List<ItemStack> out) {
        if (part == null || part.isEmpty()) {
            return;
        }
        for (ItemStack known : out) {
            if (ItemStack.isSameItemSameComponents(known, part)) {
                known.grow(part.getCount());
                return;
            }
        }
        out.add(part.copy());
    }

    /**
     * 由 {@link VoidWarehouseExtension#onTick} 每 tick 调用一次，记下当前的服务端 tick。
     *
     * <p>只服务于 {@link #exchangeOffers()} 的「按 tick 合并」：同一 tick 内不重复重算。
     * 必须是 static（原因见 {@link #serverTick}），所以调它<b>不需要</b>先拿到数据实例。</p>
     */
    public static void noteServerTick(int serverTick) {
        VoidWarehouseData.serverTick = serverTick;
    }

    /**
     * 当前服务端 tick（只读）。
     *
     * <p>界面用它实现「位置钉住」的空闲重排（见 {@code VoidWarehousePageContainer}）：
     * 玩家停手 {@code IDLE_TICKS} 之后才把顺序归位，动手期间一格都不挪。</p>
     */
    public static long nowTick() {
        return serverTick;
    }

    // ------------------------------------------------------------------ 统一展示序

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
     * 「合成台」按钮进 {@link #exchangeOffers()} 那一页看，本方法只负责库存。
     *
     * <p><b>为什么还留着一个恒等映射</b>：{@code entries} 本身已经是创造栏顺序，
     * 这个数组存在的意义只是「给界面一个<b>不可变、可做引用比较</b>的序列快照」——
     * 仓库一变它就整体重建，{@link VoidWarehousePageContainer} 拿引用一比就知道
     * 该不该重算自己的过滤视图，不需要自己的失效时钟。
     * 哪天真的要做「按某种方式归并（比如把可兑条目插回去）」的视图，改的就只有这里。</p>
     */
    private int[] unifiedOrder() {
        this.ensureSorted();
        if (this.unifiedOrder != null) {
            return this.unifiedOrder;
        }
        int real = this.store.entries().size();
        int[] order = new int[real];
        for (int i = 0; i < real; i++) {
            order[i] = i;
        }
        this.unifiedOrder = order;
        return order;
    }

    /**
     * 仓库页一共要画几格 = 真实库存格数（分页按这个数算）。
     *
     * <p>「可兑 / 可合成」条目<b>不算在这里</b>：它们在合成页，页数按
     * {@link #exchangeOfferCount()} 另算一份。两个界面各存一个页码，理由见
     * {@link VoidWarehouseViews.View#craftPage()}。</p>
     */
    public int displayCount() {
        return this.unifiedOrder().length;
    }

    /**
     * 当前统一展示序数组的<b>引用</b>（给 {@link VoidWarehousePageContainer} 的搜索过滤当失效基准）。
     *
     * <p>仓库任何变动都会让 {@code unifiedOrder} 整体重建（新数组），
     * 所以调用方只需做一次引用比较就能察觉「底层变了，我那层过滤视图该重算了」——
     * 不需要自己的失效时钟，也绝不泄漏可变状态（调用方只比对引用、不写入）。</p>
     */
    int[] unifiedOrderRef() {
        return this.unifiedOrder();
    }

    /** 第 {@code displayIndex} 个展示格背后是什么（越界返回空） */
    public DisplaySlot displaySlotAt(int displayIndex) {
        int[] order = this.unifiedOrder();
        if (displayIndex < 0 || displayIndex >= order.length) {
            return DisplaySlot.empty();
        }
        int code = order[displayIndex];
        if (code < 0 || code >= this.store.entries().size()) {
            return DisplaySlot.empty();
        }
        return DisplaySlot.ofEntry(this.store.entries().get(code), code);
    }

    /** 展示序里一共有几个可兑条目（界面提示用） */
    public int exchangeOfferCount() {
        return this.exchangeOffers().size();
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
    int[] displayAmountOrder() {
        int[] base = this.unifiedOrder();
        if (this.amountOrder != null && this.amountOrder.length == base.length) {
            return this.amountOrder;
        }
        int size = base.length;
        Integer[] boxed = new Integer[size];
        for (int i = 0; i < size; i++) {
            boxed[i] = i;
        }
        Arrays.sort(boxed, (a, b) -> {
            int byAmount = this.amountAtDisplay(b).compareTo(this.amountAtDisplay(a));
            // 数量相同 → 用展示序号当第二关键字，也就是「保持创造栏顺序」
            return byAmount != 0 ? byAmount : Integer.compare(a, b);
        });
        int[] order = new int[size];
        for (int i = 0; i < size; i++) {
            order[i] = boxed[i];
        }
        this.amountOrder = order;
        return order;
    }

    /** 某个展示格现在有多少个（{@link #displaySlotAt} 只给真实格，所以这里也就只剩这一种情况） */
    private BigInteger amountAtDisplay(int displayIndex) {
        DisplaySlot slot = this.displaySlotAt(displayIndex);
        return slot.entry() == null ? BigInteger.ZERO : slot.entry().amount();
    }

    /**
     * 「可兑」虚拟条目的展示堆叠。
     *
     * <p>数据只有<b>一行</b>，口径与聊天里的补货提示完全一致（灰底文字 + 亮绿数字），
     * 所以直接复用 {@link VoidWarehouseText#body}/{@link VoidWarehouseText#key}：</p>
     * <ul>
     *   <li>向上合成：{@code 可合成 2 个，用 绿宝石 18 个}；</li>
     *   <li>拆上级找零：{@code 可拆出 9 个，拆 铁块 1 个}，有找零时接 {@code ，找回 铁锭 8 个}。</li>
     * </ul>
     *
     * <p><b>为什么合成一行</b>：原先拆成「能兑多少」「消耗什么」两行，玩家反馈
     * <b>双排冗余</b> —— 两行说的是同一件事（这一格现在能拿走什么、要付什么），
     * 分成两行反而要来回对数字。合成一行后，「能拿几个」和「要付什么」挨着读，
     * 像补货提示那样一句读完。</p>
     *
     * <p><b>数量写的是总量，不是单价</b>：账目直接取 {@link ExchangeOffer#totalCost()}，
     * 那是规划器为「正好兑出 {@link ExchangeOffer#obtainable()} 个」算出来的真账。
     * 早先写的是单价（「消耗：铁粒 ×9」），玩家一眼看成「点一下就要 9 个」，
     * 而仓库里有 18 个铁粒时真账是 18 —— 数字对不上，所以改成总量。
     * 而且<b>单价根本算不出真账</b>：手上只有 1 个铁块时兑 9 个铁锭，
     * 单价是「铁块 −1、铁锭 +8」，乘 9 会得到「铁块 −9」这种仓库里不存在的消耗。</p>
     *
     * <p><b>「可合成」还是「可拆出」不是拍脑袋定的</b>：看被扣走的那几样
     * 在兑换表里的<b>价值</b> —— 比目标便宜 = 向上合成，比目标值钱 = 拆上级找零。
     * 光看「有没有找零」会判错：手里只有 1 个铁块时兑 9 个铁锭，
     * 真账是「铁块 −1」而<b>一个找回都没有</b>（9 个正好用完），那明明是拆零。</p>
     *
     * <p>物品名一律走 {@code getHoverName()} 保持成组件，<b>不 {@code getString()}</b> ——
     * 否则专用服务器上会解析成英文名（说明见 {@link VoidWarehouseText#tinted(Component, ChatFormatting)}）。</p>
     *
     * <p><b>操作行里的数量同样不许自己算</b>：无论是「右键：兑换 64 个」还是「交出 1 盒（N 个）」，
     * 数字都必须来自规划器的真值（{@link ExchangeOffer#bulk()} / {@link ExchangeOffer#boxed()}），
     * 而不是 {@code min(堆叠上限, 可兑数量)} 之类的算式 —— 后者在「仓库里只有上级」时会高估：
     * 9 个铜块时它给 64，而实际只能给 63（拆 7 块 = 63；要 64 就得拆 8 块、把 8 个零头留在仓库里）。
     * 界面写出一个做不到的数，跟可兑数量本身写死一样，都属于「凭空常数」。</p>
     *
     * @param boxMode 潜影盒模式（操作行换成「交出盒子」那一套，与普通格的口径保持一致）
     */

    // ------------------------------------------------------------------ 展示堆叠（委托）

    /**
     * 「可兑 / 可合成」这一格长什么样。实现见 {@link WarehouseDisplay}。
     *
     * <p>门面只做转发：本类的 {@code unifiedOrder} 那套要同时看库存与可兑表（界面态），
     * 而渲染是纯函数 —— 两者职责不同，代码也不该写在一起。</p>
     */
    public static ItemStack buildExchangeDisplay(ExchangeOffer offer, boolean boxMode, boolean en) {
        return WarehouseDisplay.buildExchangeDisplay(offer, boxMode, en);
    }

    /** 合成页条目的展示堆叠（{@code inStock} 由调用方算好传进来）。实现见 {@link WarehouseDisplay}。 */
    public static ItemStack buildCatalogDisplay(ExchangeOffer offer, boolean boxMode, long inStock, boolean en) {
        return WarehouseDisplay.buildCatalogDisplay(offer, boxMode, inStock, en);
    }

    /** 实现见 {@link WarehouseStore#isStorable}。 */
    public static boolean isStorable(ItemStack stack) {
        return WarehouseStore.isStorable(stack);
    }


    /** 实现见 {@link WarehouseStore#isInsertable}。 */
    public static boolean isInsertable(ItemStack stack) {
        return WarehouseStore.isInsertable(stack);
    }


    /** 实现见 {@link WarehouseStore#take}。 */
    public int take(int index, int wanted) {
        return this.store.take(index, wanted);
    }


    /** 实现见 {@link WarehouseStore#takeEntry}。 */
    public int takeEntry(Entry entry, int wanted) {
        return this.store.takeEntry(entry, wanted);
    }


    /** 实现见 {@link WarehouseStore#takeExact}。 */
    public int takeExact(ItemStack sample, int wanted) {
        return this.store.takeExact(sample, wanted);
    }


    /** 实现见 {@link WarehouseStore#takeStack}。 */
    public ItemStack takeStack(ItemStack sample, int wanted) {
        return this.store.takeStack(sample, wanted);
    }


    /** 实现见 {@link WarehouseStore#clearContent}。 */
    public void clearContent() {
        this.store.clearContent();
    }


    // ------------------------------------------------------------------ 载入指纹

    /**
     * 这份数据<b>是不是从一份「本该有内容、却一条都没读出来」的存档加载出来的</b>。
     *
     * <p>用途只有一个：{@link VoidWarehouse#data} 在把实例交出去之前用它做最后一道
     * 闸门 —— 一旦为 true，说明数据层出了严重问题（文件里有记录，却没能变成任何一格），
     * 此时<b>绝不能</b>让这个空壳继续工作并写盘，必须直接拒绝服务。</p>
     *
     * <p>判据很严：必须「文件里确实有条目」且「一条都没变成可用的格子」，也不存在
     * 被特意保留下来的坏条目。</p>
     *
     * <p><b>这个结论在构造的那一刻就定死了</b>（见 {@link #loadedSuspicious}）：
     * 玩家可以随时把仓库里的东西取空，那时 {@link WarehouseStore#entries()} 为空是<b>正常的</b>，
     * 不能反过来说它是空壳 —— 实测踩过：载入 2 条合法数据 → 玩家清空 → 闸门误报、
     * 整个仓库再也访问不了。true 空仓库（新世界 / 玩家自己清空的）不会误报。</p>
     */
    public boolean isSuspiciouslyEmpty() {
        return this.loadedSuspicious;
    }

    /** 从存档里一共读到了多少条（含读不懂的）。0 表示文件本来就是空的 / 新建的。 */
    public int loadedCount() {
        return this.loadedEntryCount;
    }

    /** 载入时读不懂的条数 */
    public int loadedBrokenCount() {
        return this.loadedBrokenCount;
    }

    /** 读不懂、但仍会原样写回的那些条目条数 */
    public int brokenCount() {
        return this.brokenEntries.size();
    }

    /**
     * 任何改动都要走这里：让统计缓存与「数量排序」视图缓存失效，并标记存档为脏。
     *
     * <p>注意<b>不动</b> {@code sortedGeneration}：删格子（取空）与改数量都不会破坏
     * 基础顺序，只有「新增一种物品」才会（那由 {@link #invalidateOrder()} 单独负责）。
     * 这样普通的取出/存入不会触发一次无谓的重排。</p>
     */
    /**
     * 库存里有一件物品的账动了（{@link WarehouseStore} 的原语回调这里）。
     *
     * <p>只记「哪些产物受影响」，具体重算合并到下一次读 —— 见 {@link ExchangePlanner}。</p>
     */
    void noteChanged(Item item) {
        this.planner.noteChanged(item);
    }

    /** 基础顺序变了：与可兑条目归并出来的统一展示序作废。 */
    void dropUnifiedOrder() {
        this.unifiedOrder = null;
    }

    /** 顺序重排之后存档内容变了（条目没变，但文件里的排列会更新），要标脏。 */
    void saveDirty() {
        this.setDirty();
    }

    /** 整体清空没有逐件记账的机会：让下一次重算把每个产物都算一遍。 */
    void bustCraftCache() {
        this.planner.bustCraftCache();
    }

    void markChanged() {
        this.store.invalidateStats();
        this.amountOrder = null;
        // 库存一动，「能兑出什么、能兑多少」就全变了。
        //
        // offers 只标脏、**不置空**：置空会让「同一 tick 内的下一次读」立刻重算一次，
        // 而一次重算约 1.6 ms。20 个玩家在同一 tick 里各做一次动作、各刷新一次界面，
        // 就是 20 次重算 ≈ 30 ms（实测占掉 61% 的 tick 预算）。重算按 tick 合并，
        // 见 ExchangePlanner#offers()。
        //
        // unifiedOrder 必须**立刻**作废：它存的是 entries 的下标，取空一格就会让后面
        // 全部前移，留着旧数组轻则显示错格、重则数组越界。它重建只要一次 O(n) 归并
        // （几十微秒），不是瓶颈，这里不许偷懒。
        this.planner.markStale();
        this.unifiedOrder = null;
        this.setDirty();
    }

    // ------------------------------------------------------------------ 序列化输出

    /**
     * 写盘用的条目列表：仓库里的每一格 + 读不出来的原文（原样带回去）。
     *
     * <p>坏原文排在最后，顺序稳定；它们不参与仓库的任何逻辑，只是「借道」存续。</p>
     */
    List<Decoded> decodedEntries() {
        List<Decoded> list = new ArrayList<>(this.store.entries().size() + this.brokenEntries.size());
        for (Entry entry : this.store.entries()) {
            list.add(new Decoded.Ok(
                    new RawEntry(Optional.of(entry.template()), Optional.empty(), Optional.of(entry.amount()))));
        }
        for (net.minecraft.nbt.Tag raw : this.brokenEntries) {
            list.add(new Decoded.Broken(raw));
        }
        return list;
    }
}
