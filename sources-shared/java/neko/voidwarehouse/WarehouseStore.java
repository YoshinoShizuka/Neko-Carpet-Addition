package neko.voidwarehouse;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * 虚空仓库的<b>库存本体</b>：一格里装什么、进多少、出多少、按什么顺序排。
 *
 * <h2>为什么单独一层</h2>
 * <p>这里是整份数据的<b>唯一可变状态</b> —— {@link #entries}（一格一件）与 {@link #index}
 * （物品 → 格的索引桶）。所有增减都必须经过本类，因为「一格扣到 0 要摘掉、索引要跟着摘」
 * 这类不变式以前散在五个方法里各抄一份，靠人眼保证一致；现在只有一份实现。</p>
 *
 * <h2>边界</h2>
 * <ul>
 *   <li><b>在这里</b>：清单与索引、统计缓存、创造栏顺序、入库（含拆潜影盒）、
 *       出库（四个入口）、两个原语（{@link #consume} / {@link #produce}）；</li>
 *   <li><b>不在这里</b>：作废哪些缓存由 {@link VoidWarehouseData} 决定 ——
 *       本类只调它的 {@code markChanged} / {@code noteChanged} / {@code dropUnifiedOrder} /
 *       {@code saveDirty}。库存变了要连带清掉数量序、可兑表、存档脏标记，那是 Data 的知识；</li>
 *   <li><b>也不在这里</b>：展示序（{@code unifiedOrder} 要同时看库存与可兑表）、
 *       空潜影盒材料、配方本、存档格式。</li>
 * </ul>
 *
 * <p>🔴 {@link #consume} / {@link #produce} <b>不标脏</b>：一次兑换要改好几格，
 * 中间标脏会让「数量排序」缓存反复失效重建。调用方负责在最后一笔之后统一收口。</p>
 */
public final class WarehouseStore {

    /** 谁在用这份库存：作废缓存时要回调它（本类不自己决定清哪些缓存）。 */
    private final VoidWarehouseData data;

    /** 唯一数据源：界面、序列化、数量统计全都读这一份清单（<b>永远</b>按 {@link VoidWarehouseSort} 的顺序排好） */
    private final List<Entry> entries = new ArrayList<>();

    /**
     * 物品 → 装它的那些格（增量维护的查找索引，见类注释「性能」一节）。
     *
     * <p>与 {@link #entries} 严格同步：新增一格、删除一格、清空仓库时都会跟着改。
     * 绝大多数物品只有一格，所以每个桶通常就一个元素。</p>
     */
    private final Map<Item, List<Entry>> index = new HashMap<>();

    /** 统计缓存，-1 / null 表示需要重算 */
    private int cachedCount = -1;
    private BigInteger cachedTotal = null;

    /** {@link #entries} 已经按哪一版顺序排好了；与 {@link VoidWarehouseSort#generation()} 不符就要重排 */
    private int sortedGeneration = -1;

    public WarehouseStore(VoidWarehouseData data) {
        this.data = data;
    }

    /**
     * 清单本身（只给同包的 {@link VoidWarehouseData} 用：展示序、序列化出口、载入指纹都要数它）。
     *
     * <p>调用方只许读、不许改 —— 改库存的路径统统在上面那几个方法里。</p>
     */
    List<Entry> entries() {
        return this.entries;
    }

    /** 统计缓存作废（由 Data 的 {@code markChanged} 统一收口，别在别处直接调）。 */
    void invalidateStats() {
        this.cachedCount = -1;
        this.cachedTotal = null;
    }

    /**
     * 统一合并入口：同一种物品只保留一格，数量累加。
     * 老存档里「同类物品散在多格」的情况在这里被折叠成一格。
     */
    void absorb(Entry entry) {
        Entry existing = this.find(entry.template());
        if (existing == null) {
            this.entries.add(entry);
            this.indexEntry(entry);
            this.invalidateOrder();
        } else {
            existing.add(entry.amount());
        }
    }
    /**
     * 按「同 Item + 同数据组件」找那一格；找不到返回 null。
     *
     * <p>先按 {@link Item} 哈希到桶（通常是 1 个元素），再在桶内比对数据组件 ——
     * 所以对「纯净物品」这个主流情况来说就是一次哈希查找，与仓库里有多少种物品无关。</p>
     */
    Entry find(ItemStack stack) {
        List<Entry> bucket = this.index.get(stack.getItem());
        if (bucket == null) {
            return null;
        }
        for (int i = 0; i < bucket.size(); i++) {
            Entry entry = bucket.get(i);
            if (ItemStack.isSameItemSameComponents(entry.template(), stack)) {
                return entry;
            }
        }
        return null;
    }
    /** 新增一格时把它登记进索引 */
    private void indexEntry(Entry entry) {
        this.index.computeIfAbsent(entry.template().getItem(), key -> new ArrayList<>(1)).add(entry);
    }
    /** 删除一格时把它从索引里摘掉（桶空了就把键一起删掉，不让索引白占内存） */
    private void unindexEntry(Entry entry) {
        Item item = entry.template().getItem();
        List<Entry> bucket = this.index.get(item);
        if (bucket == null) {
            return;
        }
        // Entry 没有覆写 equals，所以 List#remove(Object) 按身份移除，正好是我们想要的
        bucket.remove(entry);
        if (bucket.isEmpty()) {
            this.index.remove(item);
        }
    }
    /**
     * 保证 {@link #entries} 按当前顺序键排好。<b>惰性 + 幂等</b>，所有读路径的开头都会调它。
     *
     * <p>用 {@link List#sort}（底层 TimSort）而不是自己写比较 —— 它是<b>稳定排序</b>，
     * 顺序键相同的条目会保持原有相对次序，不会出现「两个物品来回换位」的抖动。
     * 而顺序键本身就是「物品 → 唯一序号」，本来也不会重复。</p>
     *
     * <p>只在版本对不上时才真正动手，所以稳态下每次读只是一次 int 比较；
     * 已经排好的列表再排一次因为 TimSort 能识别有序段，也只是 O(n)。</p>
     */
    void ensureSorted() {
        int generation = VoidWarehouseSort.generation();
        if (this.sortedGeneration == generation) {
            return;
        }
        this.entries.sort(Comparator.comparingInt(entry -> VoidWarehouseSort.rankOf(entry.template())));
        this.sortedGeneration = generation;
        // 基础顺序变了 → 与可兑条目归并出来的统一展示序也作废
        this.data.dropUnifiedOrder();
        // 顺序变了，写出去的存档也就变了（内容没变，但文件里的排列会更新）
        this.data.saveDirty();
    }
    /** 有新格子追加到末尾时调：下次读之前整体重排一次 */
    void invalidateOrder() {
        this.sortedGeneration = -1;
        this.data.dropUnifiedOrder();
    }
    /** 仓库里有多少种物品 = 占了多少格 */
    public int entryCount() {
        this.recompute();
        return this.cachedCount;
    }
    /** 仓库里一共有多少个物品（任意精度，不会溢出） */
    public BigInteger totalAmount() {
        this.recompute();
        return this.cachedTotal;
    }
    private void recompute() {
        if (this.cachedCount >= 0 && this.cachedTotal != null) {
            return;
        }
        BigInteger total = BigInteger.ZERO;
        for (Entry entry : this.entries) {
            total = total.add(entry.amount());
        }
        this.cachedCount = this.entries.size();
        this.cachedTotal = total;
    }
    public boolean isEmpty() {
        this.ensureSorted();
        return this.entries.isEmpty();
    }
    /** 按格号取那一格；越界或空格返回 null */
    public Entry entryAt(int index) {
        if (index < 0) {
            return null;
        }
        this.ensureSorted();
        if (index >= this.entries.size()) {
            return null;
        }
        return this.entries.get(index);
    }
    /** 按格号取展示堆叠（带 lore，中文），空格返回 {@link ItemStack#EMPTY}（诊断 / 自检用） */
    public ItemStack displayAt(int index) {
        Entry entry = this.entryAt(index);
        return entry == null ? ItemStack.EMPTY : entry.display(false);
    }
    /**
     * 入库。<b>潜影盒会被拆开</b>（空盒除外，见 {@link #unpackShulkerBox}），
     * 其余物品（含带数据组件的物品）一律按「同物品 + 同数据组件」入库。</p>
     *
     * <p>同一种物品只会占一格，数量直接累加到那一格上（无上限）；
     * 仓库里还没有这种物品时才新增一格 —— 新格子<b>追加在末尾</b>，位置由下一次读之前的
     * {@link #ensureSorted()} 统一纠正成创造栏顺序，跟「第几个存进来」无关。</p>
     *
     * <p>收下时<b>会就地清空 {@code incoming}</b>（数量置 0）；被拒收时
     * <b>原样不动 {@code incoming}</b>，调用方据此把物品留给玩家 / 留在漏斗里。
     * 内部用 {@code copyWithCount(1)} 造样板，绝不会把同一个 {@link ItemStack} 实例
     * 同时挂在两处，从根上杜绝复制。</p>
     *
     * @return 是否收下（{@code false} = 空物品）
     */
    public boolean insert(ItemStack incoming) {
        if (incoming == null || incoming.isEmpty()) {
            return false;
        }
        // <b>仓库终端本身不是货物</b>：它是打开仓库的钥匙（见 {@link VoidWarehouseTrigger}）。
        // 收进来的话，仓库里就多了一格「取出来又能当终端用」的东西 —— 而它本身只是
        // 改过名的工作台，存进来没有任何收益，只会让玩家困惑「为什么能取出来却存不回去」。
        // 所以从<b>所有</b>入库路径一起挡掉：菜单存入、漏斗进货、方块掉落、打印机返还。
        if (VoidWarehouseTrigger.isVoidWarehouse(incoming)) {
            return false;
        }
        if (VoidWarehouseShulker.isShulkerBox(incoming)) {
            return this.unpackShulkerBox(incoming);
        }
        return this.put(incoming);
    }
    /**
     * 把潜影盒<b>拆开</b>入库：盒内物品按各自数量入库，盒子本身变成
     * {@code 2 个潜影壳 + 1 个箱子}（原版配方）；<b>染色盒再额外吐出 1 个对应颜色的染料</b>
     * （原版：染色盒 = 潜影盒 + 1 染料）。见 {@link VoidWarehouseShulker#dyeOf(ItemStack)}。
     *
     * <p><b>空盒子不拆</b>：一个东西都没装的潜影盒，直接当成普通物品整盒入库
     * （占一格，记 1 个「潜影盒」）。这样玩家手里那个空盒子不会被偷偷换成壳和箱子，
     * 语义也最直观 —— 空盒子就是空盒子。染色空盒同理，整盒入库、颜色原样保留。</p>
     *
     * <p><b>盒内物品照单全收</b>：不再校验盒内物品是否带数据组件（带 NBT 的物品
     * 现在也允许入库），拆出来的每件都按各自数量入库。</p>
     *
     * <p>拆是一个「全成或全不成」的操作：校验全部通过之后才真正写入，中间不存在写一半的情况。</p>
     *
     * @return 是否收下
     */
    private boolean unpackShulkerBox(ItemStack box) {
        if (VoidWarehouseShulker.isEmptyBox(box)) {
            // 空盒子：当普通物品整盒入库（不拆成壳 + 箱）
            this.put(box);
            this.data.markChanged();
            return true;
        }
        List<ItemStack> contents = VoidWarehouseShulker.contentsOf(box);
        // 盒子里装着仓库终端 → 整笔拒收：拆开就等于「绕过 insert 把终端收进仓库」。
        // 拆盒是「全成或全不成」的操作，所以必须在写任何一格之前判完 —— 判在循环里
        // 就只能把已经拆出来的几样留下，反而更难解释。
        for (ItemStack inside : contents) {
            if (VoidWarehouseTrigger.isVoidWarehouse(inside)) {
                return false;
            }
        }
        for (ItemStack inside : contents) {
            // contentsOf 给的是拷贝，put 会把它清空，不会影响到盒子本身
            this.put(inside);
        }
        this.put(new ItemStack(Items.SHULKER_SHELL, VoidWarehouseShulker.SHELL_COST));
        this.put(new ItemStack(Items.CHEST, VoidWarehouseShulker.CHEST_COST));
        // 染色盒：原版是「潜影盒 + 1 染料」合成的，拆开时染料必须一起还回来。
        // 无色盒这里拿到的是 EMPTY，直接跳过（不要 put 一个空堆叠）。
        ItemStack dye = VoidWarehouseShulker.dyeOf(box);
        if (!dye.isEmpty()) {
            this.put(dye);
        }
        // 盒子本身已被「拆解」消耗掉
        box.setCount(0);
        this.data.markChanged();
        return true;
    }
    /**
     * 放进仓库（不做筛选），返回是否成功。
     *
     * <p>只有 {@link #insert} 与 {@link #restore} 会走到这里。</p>
     */
    private boolean put(ItemStack incoming) {
        BigInteger count = BigInteger.valueOf(incoming.getCount());
        this.data.noteChanged(incoming.getItem());
        Entry entry = this.find(incoming);
        if (entry == null) {
            Entry created = new Entry(incoming, count);
            this.entries.add(created);
            this.indexEntry(created);
            // 新格子是追加在末尾的，顺序作废 —— 下次读之前 ensureSorted() 会把它插回正确位置
            this.invalidateOrder();
        } else {
            entry.add(count);
        }
        incoming.setCount(0);
        this.data.markChanged();
        return true;
    }
    /**
     * 回滚专用：把<b>刚刚从仓库里取出来、却没地方放</b>的物品原样放回去。
     *
     * <p>不受筛选规则限制 —— 这些物品本来就在仓库里（可能是本规则生效之前存进来的），
     * 放回去是「归还」而不是「新存」，绝不能让它们卡在筛选规则外丢掉。</p>
     */
    void restore(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        this.put(stack);
    }
    /**
     * 从某一格扣掉 {@code amount} 个；扣到 0 就把这一格连同索引一起摘掉。
     *
     * <p><b>这是整个仓库唯一一处「减少数量」的实现</b>：取出 1 个、取走一组、
     * 聊天按量取货、漏斗出料、打印机补货、装盒扣材料、9 合 1 兑换……全部走这里。
     * 早先这段「{@code subtract} + {@code entries.remove} + {@code unindexEntry}」
     * 在 5 个方法里各抄了一份，靠人眼保证它们一致；现在只有一份，
     * 想漏掉 {@code unindexEntry}（那会导致索引里挂着一格已经不在清单里的幽灵，
     * 后续 {@code find} 返回一个 numbers 已经归零的对象）都不可能。</p>
     *
     * <p><b>不标脏</b>：调用方负责。理由是一次兑换要改好几格，
     * 中间标脏会让「数量排序」视图缓存反复失效重建，纯属浪费。</p>
     */
    void consume(Entry entry, BigInteger amount) {
        // 记账必须先于 subtract：这一格可能因为扣到 0 而被摘掉，摘掉之后照样能拿到 template，
        // 但「先记后改」读起来没有歧义，也不依赖 Entry 的生命周期。
        this.data.noteChanged(entry.template().getItem());
        entry.subtract(amount);
        if (entry.amount().signum() <= 0) {
            // Entry 没有覆写 equals，List#remove(Object) 按身份移除，正好只能摘掉这一格
            this.entries.remove(entry);
            this.unindexEntry(entry);
        }
    }
    /**
     * 给某件<b>纯净物品</b>增加 {@code amount} 个；仓库里还没有这种物品就新开一格。
     *
     * <p>目前唯一的调用方是 9 合 1 兑换里的「找零」：拆一个铁块取出 1 个铁锭，
     * 剩下的 8 个要作为<b>铁锭</b>退回仓库 —— 仓库原来可能一个铁锭都没有，
     * 那就得凭空开出一格来。</p>
     *
     * <p>这里造的是<b>纯净</b>物品（{@code new ItemStack(item)}，无任何数据组件），
     * 与 {@link #insert} 那条「玩家存进来的东西」完全不同：找零本来就是合成产物，
     * 不可能带附魔或改名。所以它<b>不能</b>走 {@code insert}（那条路会拆潜影盒、会判筛选规则），
     * 也不该走 {@code put}（那是给玩家存货用的，语义不同）。</p>
     *
     * <p>同样<b>不标脏</b>，由调用方统一收口。</p>
     */
    void produce(Item item, BigInteger amount) {
        if (item == null || item == Items.AIR || amount.signum() <= 0) {
            return;
        }
        this.data.noteChanged(item);
        Entry entry = this.find(new ItemStack(item));
        if (entry == null) {
            Entry created = new Entry(new ItemStack(item), amount);
            this.entries.add(created);
            this.indexEntry(created);
            // 新格子是追加在末尾的，顺序作废（与 put 一致）
            this.invalidateOrder();
        } else {
            entry.add(amount);
        }
    }
    /**
     * 仓库里现在有多少个「这种<b>纯净</b>物品」。
     *
     * <p>只按物品本身查（不考虑数据组件），因为潜影壳 / 箱子这类装盒原料本来就是纯净物品。
     * 需要按「物品 + 数据组件」精确查时用 {@link #amountExact(ItemStack)}。</p>
     */
    public BigInteger amountOf(Item item) {
        if (item == null || item == Items.AIR) {
            return BigInteger.ZERO;
        }
        Entry entry = this.find(new ItemStack(item));
        return entry == null ? BigInteger.ZERO : entry.amount();
    }
    /**
     * 仓库里这种物品的<b>所有数据组件变体</b>合计多少个。
     *
     * <p>与 {@link #amountOf(Item)} 的区别：{@code amountOf} 走 {@link #find(ItemStack)}，
     * 按「物品 + 数据组件」精确匹配，纯净样板只可能命中纯净那一格；
     * 而取消 NBT 限制之后同一 Item 可能散在多格 —— 附魔书、药水、带自定义名的装备各占一格。
     * 「按物品问有多少」的场景（材料列表、容器填充排队）要的是合计，
     * 否则「仓库里有两百本附魔书却显示 0」。</p>
     *
     * <p>用增量维护的 {@link #index} 桶来查：命中桶时只遍历这一种物品的那几格，
     * 复杂度 O(桶内变体数)，不摊全仓；桶不存在就说明仓库里根本没有这种物品。</p>
     */
    public BigInteger amountOfAllVariants(Item item) {
        if (item == null || item == Items.AIR) {
            return BigInteger.ZERO;
        }
        List<Entry> bucket = this.index.get(item);
        if (bucket == null || bucket.isEmpty()) {
            return BigInteger.ZERO;
        }
        BigInteger total = BigInteger.ZERO;
        for (Entry entry : bucket) {
            total = total.add(entry.amount());
        }
        return total;
    }
    /**
     * 按「物品 + 数据组件」精确查数量（与 {@link #takeExact} 同一口径）。
     *
     * <p>取消 NBT 限制之后，仓库里同一 Item 可能有多格（不同数据组件各一格），
     * 所以「取某个具体堆叠」之前必须用它的样板精确查，而不是 {@link #amountOf(Item)}
     * 那种只按物品查的宽口径。</p>
     */
    public BigInteger amountExact(ItemStack sample) {
        if (sample == null || sample.isEmpty()) {
            return BigInteger.ZERO;
        }
        Entry entry = this.find(sample);
        return entry == null ? BigInteger.ZERO : entry.amount();
    }
    /**
     * 按「纯净物品」扣减数量，用于潜影盒装盒时消耗潜影壳 / 箱子。
     *
     * <p>数量不够时<b>什么都不改</b>并返回 {@code false}，调用方据此放弃整次操作。
     * 扣到 0 的那一格会被移除（与 {@link #take} 一致，不留空洞）。</p>
     */
    public boolean takeItem(Item item, int count) {
        if (count <= 0) {
            return true;
        }
        if (item == null || item == Items.AIR) {
            return false;
        }
        Entry entry = this.find(new ItemStack(item));
        BigInteger need = BigInteger.valueOf(count);
        if (entry == null || entry.amount().compareTo(need) < 0) {
            return false;
        }
        this.consume(entry, need);
        this.data.markChanged();
        return true;
    }
    public static boolean isStorable(ItemStack stack) {
        return stack != null && !stack.isEmpty();
    }
    /**
     * 这个堆叠能不能「交给仓库处理」（可以被 {@link #insert} 收下或拆解）。
     *
     * <p>= 任意非空物品 <b>或</b> 潜影盒（非空潜影盒会被拆开，空盒整盒入库）。
     * 漏斗那类「先筛一遍再决定要不要搬」的调用方要用的是这一个，而不是 {@link #isStorable}。</p>
     */
    public static boolean isInsertable(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        // 仓库终端不收（与 {@link #insert} 同一口径）。放在这里是为了让漏斗的 drain
        // 少白跑一趟 insert，也让「上方容器整格搬」的循环不把终端吸进来又原样吐回去。
        if (VoidWarehouseTrigger.isVoidWarehouse(stack)) {
            return false;
        }
        return VoidWarehouseShulker.isShulkerBox(stack) || isStorable(stack);
    }
    /**
     * 从第 {@code index} 格取出至多 {@code wanted} 个，返回实际取出的数量。
     *
     * <p>取空的那一格会被移除，后面的格子整体前移（「一种物品一格」，不留空洞）。</p>
     */
    public int take(int index, int wanted) {
        return this.takeEntry(this.entryAt(index), wanted);
    }
    /**
     * 按<b>格子对象</b>扣减（不经过下标）。
     *
     * <p>界面上「位置钉住」的那一页记的就是 {@link Entry} 本身：仓库的 {@code entries}
     * 是一个会增删、会重排的 List，下标今天稳定不代表点击那一刻还稳定 ——
     * 而对象身份只要没被扣到 0 就一直有效。所以钉住的路径一律走这里。</p>
     */
    public int takeEntry(Entry entry, int wanted) {
        if (entry == null || wanted <= 0) {
            return 0;
        }
        BigInteger actual = entry.amount().min(BigInteger.valueOf(wanted));
        if (actual.signum() <= 0) {
            return 0;
        }
        this.consume(entry, actual);
        this.data.markChanged();
        // actual <= wanted（int），安全
        return actual.intValue();
    }
    /**
     * 按「分类物」扣减：用手里这个堆叠当<b>样板</b>，从仓库里拿走至多 {@code wanted} 个。
     *
     * <p>与 {@link #take(int, int)} 的区别是「按格号取」和「按拿着的那件东西取」。
     * 漏斗出料时手里只有漏斗格里的那一个分类物，并没有仓库格号 ——
     * 而且仓库的格号会随着取空/入库不断变化，拿格号当凭据不安全，
     * 所以这里用<b>物品 + 数据组件</b>精确匹配（与 {@link #find} 同一套判定，
     * 也就是「仓库里那一格到底存的是不是这种东西」的唯一定义）。</p>
     *
     * <p>取空的那一格会被移除（不留空洞），与其它取出路径完全一致。</p>
     *
     * @return 实际取出的数量（0 = 仓库里没有这种物品，或数量本来就不够/参数非法）
     */
    public int takeExact(ItemStack sample, int wanted) {
        if (sample == null || sample.isEmpty() || wanted <= 0) {
            return 0;
        }
        Entry entry = this.find(sample);
        if (entry == null) {
            return 0;
        }
        BigInteger actual = entry.amount().min(BigInteger.valueOf(wanted));
        if (actual.signum() <= 0) {
            return 0;
        }
        this.consume(entry, actual);
        this.data.markChanged();
        // actual <= wanted（int），安全
        return actual.intValue();
    }
    /**
     * 与 {@link #takeExact} 一样按样板扣减，但<b>把扣下来的东西作为真实堆叠返回</b>。
     *
     * <p>为什么需要它：打印机这类「替玩家把货放进背包」的场景，光知道
     * 「扣成功了」不够 —— 还得拿到那个带完整数据组件的 {@link ItemStack} 才能塞进
     * 背包槽位，否则玩家拿到的是凭空 {@code new ItemStack(item)}，附魔书、
     * 药水一类的数据会在搬运过程中被抹掉。</p>
     *
     * <p>数量不够时返回「能给的最大数量」而不是整批失败 —— 仓库里只剩 3 个圆石时，
     * 能拿 3 个总比一个都拿不到强。</p>
     *
     * @param wanted 想要多少个（会被该物品的原版堆叠上限夹住）
     * @return 取出的堆叠；一件都没有（或参数非法）时返回<b>空堆叠</b>，绝不返回 null
     */
    public ItemStack takeStack(ItemStack sample, int wanted) {
        if (sample == null || sample.isEmpty() || wanted <= 0) {
            return ItemStack.EMPTY;
        }
        Entry entry = this.find(sample);
        if (entry == null) {
            return ItemStack.EMPTY;
        }
        ItemStack template = entry.template();
        int limit = Math.min(wanted, Math.max(1, template.getMaxStackSize()));
        BigInteger actual = entry.amount().min(BigInteger.valueOf(limit));
        if (actual.signum() <= 0) {
            return ItemStack.EMPTY;
        }
        this.consume(entry, actual);
        this.data.markChanged();
        // copyWithCount：切断与 template 的实例关联（template 恒为 1 个样用）
        return template.copyWithCount(actual.intValue());
    }
    /** 清空整个仓库（目前没有界面入口，保留给指令 / 调试使用） */
    public void clearContent() {
        if (this.entries.isEmpty()) {
            return;
        }
        this.entries.clear();
        this.index.clear();
        // 整体清空没有逐件记账的机会：让下一次重算把每个产物都算一遍。
        // 依赖集不用重建 —— 配方结构没变，只是全部库存归零。
        this.data.bustCraftCache();
        this.data.markChanged();
    }

}
