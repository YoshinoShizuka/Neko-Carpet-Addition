package neko.voidwarehouse;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * 兑换 / 配方扣料的<b>规划器</b> —— 只算账，不动库存。
 *
 * <p>从 {@link VoidWarehouseData} 里拆出来的第一块（S5 第 2 刀）。原来它和库存读写、
 * 可兑表缓存挤在同一个 4000 行的类里，「规划是纯函数」这个性质既看不出来也没法验证。</p>
 *
 * <h2>边界</h2>
 * <ul>
 *   <li><b>在这里</b>：把「要多少个」翻译成一张账（{@link VoidWarehouseExchange.Plan}），
 *       包括 9 合 1 换算、配方递归扣料、和两者的上限计算；以及<b>可兑表本身</b>
 *       （{@link #offers()}、配方缓存、脏集合、按 tick 合并）；</li>
 *   <li><b>不在这里</b>：执行那张账（{@code VoidWarehouseData#applyExchange}）、
 *       任何库存写入、以及仓库页的展示序（{@code unifiedOrder} / {@code amountOrder}）。</li>
 * </ul>
 *
 * <p>与 Data 的接口刻意做窄：Data 只在库存 / 配方本变化时调五个失效口
 * （{@link #markStale()} / {@link #noteChanged(Item)} / {@link #invalidateOffers()} /
 * {@link #bustCraftCache()} / {@link #rebuildTree(Map)}），读表走 {@link #revalidate()}
 * ＋ {@link #offers()}。缓存怎么失效、什么时候重算，全部留在本类内部。</p>
 *
 * <p>构造时只保存引用，<b>不读任何状态</b> —— 所以 Data 可以在字段初始化阶段就建它。</p>
 */
final class ExchangePlanner {

    private final VoidWarehouseData data;

    ExchangePlanner(VoidWarehouseData data) {
        this.data = data;
    }

    /**
     * 给兑换引擎看的库存快照。
     *
     * <p>只数<b>纯净物品</b>（{@link #amountOf(Item)} 的口径）：兑换表描述的全是原版合成，
     * 附魔书、药水、改过名的工具<b>不算</b>「同类物品」，拿它们来合成等于把数据丢掉。</p>
     *
     * <p>做成快照而不是让引擎直接回调仓库，是因为一次规划要把整个递归走几十上百次，
     * 每次都去查索引既慢，更麻烦的是<b>规划期间仓库必须冻住</b> ——
     * 否则「先算出来 3 个可行、执行时库存已经变了」就会变成一次部分成功。</p>
     */
    public Map<String, BigInteger> exchangeStock() {
        VoidWarehouseExchange.Table table = VoidWarehouseExchange.active();
        Map<String, BigInteger> stock = new HashMap<>();
        for (String itemId : table.items()) {
            Item item = VoidWarehouseExchangeBootstrap.itemOf(itemId);
            stock.put(itemId, item == null ? BigInteger.ZERO : this.data.amountOf(item));
        }
        return stock;
    }

    /**
     * 规划「用兑换<b>正好</b>拿到 {@code want} 个 {@code sample}」。
     *
     * <p>只读、不改仓库。返回 {@code null} 的三种情形：规则没开 / 这件物品不在兑换表里 /
     * 现有库存凑不出来（凑不出来时仓库<b>一个字节都没动</b>，调用方据此整次拒绝）。</p>
     */
    public VoidWarehouseExchange.Plan planExchange(ItemStack sample, BigInteger want) {
        return this.planExchange(sample, want, false);
    }

    /**
     * 规划「用兑换<b>最多</b>拿到 {@code limit} 个」—— 拿不满就拿能拿的最大值。
     *
     * <p>界面上右键「取一组」用的是这一个：仓库里只有 10 个铁粒时，
     * 点铁锭那一格给出 1 个（不是「凑不出 64 个所以整次失败」）。</p>
     */
    public VoidWarehouseExchange.Plan planExchangeMax(ItemStack sample, BigInteger limit) {
        return this.planExchange(sample, limit, true);
    }

    /**
     * 规划「<b>不管成品库存、纯靠扣原料</b>最多做 {@code limit} 个」—— 合成页专用。
     *
     * <p>与 {@link #planExchangeMax} 的差别是<b>两条都不走</b>：既不看成品库存（不抵现成货），
     * 也不走 9 合 1 兑换（那会把「合成」偷偷变成「换算」）。只剩配方扣料一条路。</p>
     *
     * <p>返回 {@code null} 表示做不出来（含配方本里没有这件物品、或缺料）——
     * 调用方据此整次拒绝，仓库一个字节都不动。</p>
     */
    public VoidWarehouseExchange.Plan planCraftedMax(ItemStack sample, BigInteger limit) {
        if (!VoidWarehouseData.craftEnabled()) {
            return null;
        }
        return this.planCraft(sample, limit, true, true);
    }

    private VoidWarehouseExchange.Plan planExchange(ItemStack sample, BigInteger amount, boolean allowPartial) {
        if (sample == null || sample.isEmpty() || amount == null || amount.signum() <= 0) {
            return null;
        }
        // ① 9 合 1 兑换（原版换算，有完整价值体系）
        if (VoidWarehouseData.exchangeEnabled()) {
            VoidWarehouseExchange.Plan plan = this.planNineInOne(sample, amount, allowPartial);
            if (plan != null) {
                return plan;
            }
        }
        // ② 配方扣料（玩家亲手合成过的配方，只做一层）
        //    排在 9 合 1 之后：9 合 1 是「原版真有这条换算」，口径最硬、谁也改不了；
        //    配方扣料是「玩家自己做过的那一次」，灵活但没有价值体系。
        //    两者都命中时按更硬的走，这样「铁粒换铁锭」永远不会被某条奇怪的玩家配方挤掉。
        if (VoidWarehouseData.craftEnabled()) {
            return this.planCraft(sample, amount, allowPartial);
        }
        return null;
    }

    /** 9 合 1 的规划（原来 {@code planExchange} 的全部内容，抽出来给上面那两级用） */
    private VoidWarehouseExchange.Plan planNineInOne(ItemStack sample, BigInteger amount, boolean allowPartial) {
        String itemId = VoidWarehouseExchangeBootstrap.idOf(sample.getItem());
        if (itemId == null) {
            return null;
        }
        VoidWarehouseExchange.Table table = VoidWarehouseExchange.active();
        if (!table.contains(itemId)) {
            return null;
        }
        VoidWarehouseExchange.Stock stock = VoidWarehouseExchange.Stock.of(this.exchangeStock());
        return allowPartial
                ? VoidWarehouseExchange.planMax(table, itemId, amount, stock)
                : VoidWarehouseExchange.plan(table, itemId, amount, stock);
    }

    /**
     * 规划「按已学配方扣料拿到 {@code amount} 个 {@code sample}」。
     *
     * <p>返回的是一份 {@link VoidWarehouseExchange.Plan} —— 这是本功能最省事的一点：
     * <b>计划只是一串「谁加多少、谁减多少」</b>，它的来源（9 合 1 换算出来的，还是照配方扣出来的）
     * 对执行层完全不可见。于是 {@code applyExchange} / {@code Withdrawal} / 回滚 / 漏斗 /
     * 打印机这<b>五条既有链路一行都不用改</b>，配方扣料天然接在它们身上。</p>
     *
     * <h2>成品已有库存时必须先扣库存</h2>
     * <p>这里最容易出错的地方：{@code amount} 是「一共要给玩家多少」，其中<b>已经躺在仓库里</b>
     * 的那部分不该再做一遍 —— 否则「仓库里有 5 个活塞、取 10 个」会变成扣 10 份原料
     * 却只拿走 5 个新做的，多出来的 5 个凭空蒸发（或者反过来凭空出现，取决于账怎么写）。
     * 所以三笔账分开记：</p>
     * <ul>
     *   <li>仓库现成的 {@code fromStock} 个 → <b>扣掉</b>（产物那一项负 {@code fromStock}）；</li>
     *   <li>剩下 {@code need} 个，按配方做 {@code crafts} 次 → 原料负扣；</li>
     *   <li>做出来的比要的多（木板这种一次 4 个）→ 多出来的 {@code surplus} <b>入账</b>回仓库。</li>
     * </ul>
     * <p>三笔合起来净值恰好是「仓库少了原料、多了余量，玩家拿到 amount 个」，一个字节不差。</p>
     */
    private VoidWarehouseExchange.Plan planCraft(ItemStack sample, BigInteger amount, boolean allowPartial) {
        return this.planCraft(sample, amount, allowPartial, false);
    }

    /**
     * {@link #planCraft(ItemStack, BigInteger, boolean)} 的完整版。
     *
     * @param ignoreStock {@code true} = <b>完全不看成品库存</b>，{@code amount} 全部靠扣原料做出来。
     *                    合成页要的就是这个口径：玩家站在「合成页」上取货，
     *                    意思是「替我合成」，不是「从仓库里拿现货」。老口径会把仓库里
     *                    那 64 个直接交出去 —— 界面写着「可合成 580」，点一下只少了 64 个库存，
     *                    原料一个没动，玩家看到的数与拿到的货对不上（2026-11-20 玩家实测反馈）。
     */
    private VoidWarehouseExchange.Plan planCraft(ItemStack sample, BigInteger amount, boolean allowPartial,
                                                 boolean ignoreStock) {
        String itemId = VoidWarehouseRecipeBook.idOf(sample.getItem());
        if (itemId == null) {
            return null;
        }
        // 候选配方直接从树上拿：Node 里已经是「这个产物的全部配方」的数组，
        // 不必再按 id 去 recipesByOutput 里查一次哈希。
        VoidWarehouseRecipes.Node node = this.tree.node(itemId);
        if (node == null || node.recipes.length == 0) {
            return null;
        }
        Item product = VoidWarehouseRecipeBook.itemOf(itemId);
        if (product == null) {
            return null;
        }
        // ignoreStock = 合成页的「强制合成」：现成库存<b>一个都不许抵</b>。
        // 其余调用方（补货 / 按量取货 / 漏斗）仍然走「先吃库存、缺的才做」，行为不变。
        BigInteger have = this.data.amountOf(product);
        BigInteger fromStock = ignoreStock ? BigInteger.ZERO : have.min(amount);
        BigInteger need = amount.subtract(fromStock);

        // 成品本身已经够（或刚好够）—— 不需要做任何合成，只把库存这几笔记进账里。
        // 这条路正常走不到（调用方都是「成品没货」才来问），但留着它是为了「账永远完整」：
        // 缺了这段，那些调用方一旦改成「不管有没有货都先问一句」，就会扣了原料还留着成品。
        if (need.signum() <= 0) {
            if (fromStock.signum() <= 0) {
                return null;
            }
            Map<String, BigInteger> deltas = new java.util.LinkedHashMap<>();
            deltas.merge(itemId, fromStock.negate(), BigInteger::add);
            return this.toExchangePlan(itemId, fromStock, deltas);
        }

        // 同一件物品可能有多条已学配方（用橡木木板做过一次、用云杉木板又做过一次）。
        // 挑哪一条，「尽量给」与「要多少给多少」是两条不同的规则：
        //
        //   · 「尽量给」（右键取一组 / 取一盒）：先挑<b>做得最多</b>的那条。
        //     界面上的「可合成 N 个」是 collectCraftOffers 取的「各候选 maxCraftable 的最大值」，
        //     执行时若按别的规则挑，就会出现「界面写 64、右键实际只给 1」—— 那是 1.0.15 修过的
        //     一处真偏差。**两边的口径必须始终是同一个**，别再各写一套。
        //   · 精确请求（左键取 1 个 / 打印机按需取）：没有「最多」可言，按学会顺序逐条试，
        //     第一条能一次性满足的就是它 —— 顺序稳定，账才稳定。
        if (allowPartial) {
            VoidWarehouseRecipes.RecipeNode bestRecipe = null;
            BigInteger[] bestStock = null;
            BigInteger bestOut = BigInteger.ZERO;
            for (VoidWarehouseRecipes.RecipeNode recipe : node.recipes) {
                BigInteger[] stock = this.craftStock(recipe, itemId, fromStock);
                BigInteger maxOut = VoidWarehouseRecipes.maxCraftable(this.tree, recipe, stock, this.scratch);
                // 严格大于才换：持平取先学会的那条，与 collectCraftOffers 的 tie-break 保持一致
                if (maxOut.compareTo(bestOut) > 0) {
                    bestOut = maxOut;
                    bestRecipe = recipe;
                    bestStock = stock;
                }
            }
            if (bestRecipe == null) {
                return null;   // 哪一条都做不出来
            }
            return this.planCraftWith(bestRecipe, bestStock, itemId, fromStock, need.min(bestOut));
        }
        for (VoidWarehouseRecipes.RecipeNode recipe : node.recipes) {
            BigInteger[] stock = this.craftStock(recipe, itemId, fromStock);
            VoidWarehouseExchange.Plan plan = this.planCraftWith(recipe, stock, itemId, fromStock, need);
            if (plan != null) {
                return plan;
            }
        }
        return null;
    }

    /**
     * 某条配方可用的料：仓库闭包 + 把<b>已经划给玩家的</b> {@code fromStock} 个产物先扣掉。
     *
     * <p>不扣就会出问题：像「产物自己就是原料」的配方（地图缩放：1 地图 + 8 纸 → 1 地图；
     * 地图复制：1 地图 + 1 空地图 → 2 地图；潜影盒染色同理）会把同一份库存数两遍 ——
     * 一份算给玩家、一份算进配方，那就是凭空造物。扣掉之后这类配方的结果是「做不出来」
     * （保守失败），而不是「做出来了但账对不上」。</p>
     */
    private BigInteger[] craftStock(VoidWarehouseRecipes.RecipeNode recipe, String itemId,
                                    BigInteger fromStock) {
        // 闭包版：只问「这条配方用得到的那几十样东西」，而不是整棵树一千多个槽位。
        // 取货是玩家点一下就走的路径，把它变成「每次问一千多样」会白白多花约 0.2 ms。
        BigInteger[] stock = this.tree.stockArray(recipe, this.data::amountOfId);
        if (fromStock.signum() > 0) {
            // 只在这个槽位「确实取到了」时才扣 —— 与旧实现「闭包里没有它就不扣」逐条对齐。
            int slot = this.tree.slotOf(itemId);
            if (slot >= 0 && stock[slot] != null) {
                stock[slot] = stock[slot].subtract(fromStock).max(BigInteger.ZERO);
            }
        }
        return stock;
    }

    /**
     * 用<b>指定的某一条</b>配方把 {@code wantOut} 个做出来，收成一份可执行计划。
     *
     * <p>规划失败返回 {@code null}（调用方决定「换下一条」还是「整次拒绝」）。</p>
     *
     * <p>玩家真正拿到手上的「新做出来的」数量就是 {@code wantOut}：为什么不再写
     * {@code produced − surplus} —— 往下钻之后 surplus 是一个 map（每一层都可能做出零头），
     * 拿它跟单个数字比就错了。而按定义，做 crafts 次、给 wantOut 个，玩家拿到的就是 wantOut 个，
     * 多做的部分全部记在 surplus 里回仓库。这两个写法必须等价，所以自检里有一条
     * 「账平」断言盯着它（做出来的 − 入账的 == 玩家拿到的）。</p>
     */
    private VoidWarehouseExchange.Plan planCraftWith(VoidWarehouseRecipes.RecipeNode recipe,
                                                     BigInteger[] stock, String itemId,
                                                     BigInteger fromStock, BigInteger wantOut) {
        VoidWarehouseRecipes.Plan plan = VoidWarehouseRecipes.plan(this.tree, recipe, wantOut, stock, this.scratch);
        if (plan == null) {
            return null;
        }
        Map<String, BigInteger> deltas = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, BigInteger> entry : plan.consumed().entrySet()) {
            deltas.merge(entry.getKey(), entry.getValue().negate(), BigInteger::add);
        }
        // 余量全部入账（含根产物做多的零头，以及往下钻时中间产物多出来的部分）
        for (Map.Entry<String, BigInteger> entry : plan.surplus().entrySet()) {
            if (entry.getValue().signum() > 0) {
                deltas.merge(entry.getKey(), entry.getValue(), BigInteger::add);
            }
        }
        deltas.merge(itemId, fromStock.negate(), BigInteger::add);
        return this.toExchangePlan(itemId, fromStock.add(wantOut), deltas);
    }

    /**
     * 把一份「物品 → 增减」的账收成 {@link VoidWarehouseExchange.Plan}。
     *
     * <p>顺手做两件事，都是为了让 {@code applyExchange} 那边一行不用改：</p>
     * <ol>
     *   <li><b>合并同 id</b>：配方扣料里产物可能同时出现在「扣库存」和「收余量」两笔里
     *       （比如拿木板取木板），合并之后每件物品最多出现一次，账目和 tooltip 都不会重复列；</li>
     *   <li><b>丢掉净零</b>：{@code 0} 的增减没有任何意义，留着只会让 {@code isEmpty()} 判错。</li>
     * </ol>
     */
    private VoidWarehouseExchange.Plan toExchangePlan(String itemId, BigInteger amount,
                                                      Map<String, BigInteger> deltas) {
        List<VoidWarehouseExchange.Delta> out = new ArrayList<>(deltas.size());
        for (Map.Entry<String, BigInteger> entry : deltas.entrySet()) {
            if (entry.getValue().signum() != 0) {
                out.add(new VoidWarehouseExchange.Delta(entry.getKey(), entry.getValue()));
            }
        }
        return new VoidWarehouseExchange.Plan(itemId, amount, out);
    }
    // ------------------------------------------------------------------ 可兑表的缓存

    /**
     * 「可兑」条目缓存（{@link #offers()}）。
     *
     * <p>算一次要跑 53 次规划，而规划本身是几十次递归 —— 放在渲染路径上每次重算虽然也就毫秒级，
     * 但界面一帧要问 45 次「这一格是谁」，累起来就不划算了。所以缓存，由
     * {@link VoidWarehouseData#markChanged()} 在库存有任何改动时整体作废。</p>
     */
    private List<ExchangeOffer> offers;

    /**
     * 库存变过、{@link #offers} 可能已经不准了。
     *
     * <p>与「直接把 {@link #offers} 置空」的区别，就是本字段存在的唯一理由：
     * 置空之后再读，<b>同一个 tick 内</b>就会被逼着重算一次；而一次重算约 1.6 ms
     * （40 条可兑时要跑 40 次规划）。20 名玩家在同一个 tick 里各入库一次、各刷新一次界面，
     * 就是 20 次重算 ≈ 30 ms ≈ 61% 的 tick 预算 —— 这是实测出来的峰值。
     * 所以这里只标「脏」，真正的重算按 tick 合并（见 {@link #offers()}）。</p>
     */
    private boolean offersStale;

    /** {@link #offers} 是在哪个 tick 上算出来的（与 {@link VoidWarehouseData#nowTick()} 同口径） */
    private long offersTick = Long.MIN_VALUE;

    /** 开关 / 配方本指纹的上一份，见 {@link #virtualEntrySignature()} */
    private int exchangeCacheSignature;

    /**
     * 库存变动过的物品，等下一次重算「可合成」条目时消费掉。
     *
     * <p><b>为什么要记「是谁变了」，而不是只标一个脏位</b>：{@link VoidWarehouseData#markChanged()}
     * 之后重算的是<b>整张</b>可兑表 —— 满本（1236 条配方、746 个产物）一次 22 ms。但玩家取走
     * 1 个圆石，真正会变的产物只有 13 个（实测：按物品统计的平均值，占 746 个产物的 1.7%），
     * 其余 733 个的账一个字都不会变。记下变的是谁，就只需要重算那 13 个。</p>
     *
     * <p>往里记的只有 Data 的三个库存原语：{@code consume}（整个仓库唯一一处「减少数量」）、
     * {@code produce}、{@code put}（增加端），各自调一次 {@link #noteChanged(Item)}。
     * {@code entries} 的其它写入路径只有构造期的 {@code absorb}，那时缓存还没建过，天然是整批重算。
     * 所以这个集合是<b>完备</b>的 —— 少记一处的后果是那件物品相关的产物一直显示旧数字，
     * 不会有别的表现（O8 断言咬的就是这一条）。</p>
     *
     * <p>存 {@link Item} 而不是 id 字符串：这三个原语在取货路径上，一次兑换要改好几格，
     * 而 {@code idOf} 每次都要 {@code Identifier.toString()} 分配一个字符串。
     * 转成 id 只在重算时做一次。</p>
     */
    private final java.util.Set<Item> changedItems = new java.util.HashSet<>();

    /**
     * 每个产物当前的「可合成」条目（{@code itemId → 条目}）；{@code null} 值 = 此刻做不出来。
     *
     * <p>键集恒等于 {@code recipesByOutput} 的键集：有配方就占一格，做不出来就是 {@code null}。
     * <b>「仓库里有货」也必须占一格</b>，否则「数量从 0 变成 1」这个事件就无处标记 ——
     * 而它正是产物从「可合成」消失的触发条件。</p>
     *
     * <p>用 {@link java.util.LinkedHashMap} 且只在整批重算时重新建表：增量更新走的 {@code put}
     * 对已有键<b>不改顺序</b>，于是「同一份库存、同一份配方本」无论走过多少次增量，
     * 遍历顺序都和整批重算一致 —— 展示序稳定靠的是这一条，不是靠排序兜底
     * （{@link VoidWarehouseSort#rankOf} 对每件物品给出唯一秩，同秩时的先后由遍历序决定）。</p>
     */
    private Map<String, ExchangeOffer> craftOffers = new java.util.LinkedHashMap<>();

    /**
     * 产物 id → <b>影响它结果的那些物品 id</b>（依赖集）。只在配方本换版时重建。
     *
     * <p>= 产物自己 ＋ 它每条候选配方整条闭包的全部物品。产物自己必须在里面：
     * 「仓库里有货就不出虚拟格」这条闸门看的是它自己的数量，而绝大多数配方并不把
     * 自己的产物当原料（活塞用的是木板，不是活塞），它很可能不在自己的闭包里。</p>
     *
     * <p>反查方向（物品 → 产物）<b>故意不建索引</b>：一次改动只有一两个物品、产物有几百个，
     * 直接拿脏物品去问每个产物的依赖集是 {@code 产物数 × 脏数} 次哈希查找
     * （满本 746 × 2 ≈ 30 µs），比维护一张反查表省事得多，也不会出现「表没同步」这种事故。
     * 脏物品超过 {@link #CRAFT_DIRTY_LIMIT} 时直接整批重算。</p>
     */
    private Map<String, java.util.Set<String>> craftDeps = new java.util.LinkedHashMap<>();

    /** {@link #craftOffers} / {@link #craftDeps} 是按哪一版配方本算出来的（与 {@code data.recipeGeneration()} 对照） */
    private int craftCacheGeneration = -1;

    /**
     * 下一次必须整批重算。
     *
     * <p>目前只有 {@link VoidWarehouseData#clearContent()} 会置它：那一处把仓库整体清空，
     * 没有逐件记账的机会。置了它也不必重建依赖集（配方结构没变），只是把每个产物都算一遍。</p>
     */
    private boolean craftCacheBusted;

    /**
     * 脏物品多到这个数就放弃增量、整批重算。
     *
     * <p>增量判定的成本是 {@code 产物数 × 脏物品数}；脏物品多到这个量级时，
     * 整批重算（每个产物跑一遍配方探针）反而更省。96 的依据：满本产物 746 个，
     * 96 × 746 ≈ 7 万次哈希查找 ≈ 1 ms，已经接近整批重算的量级。</p>
     */
    private static final int CRAFT_DIRTY_LIMIT = 96;

    /**
     * 预编译的配方树（与 {@code data.recipesByOutput} 同步重建，见 {@link #rebuildTree(Map)}）。
     *
     * <p>树的<b>结构</b>只由配方本决定、与库存无关，所以它与分组表一起在配方本换版时
     * 编译一次；之后每条「能做几个」都在树上灌数量（数组下标），不再做十万级的字符串哈希。
     * 详见 {@link VoidWarehouseRecipes.Tree}。</p>
     */
    private VoidWarehouseRecipes.Tree tree = VoidWarehouseRecipes.Tree.compile(Map.of());

    /**
     * 与 {@link #tree} 配套的模拟草稿纸（数组长度必须与树一致，配方本换版时一起重建）。
     *
     * <p>它让 866 条候选配方的「能做几个」共用同一批数组，省掉每条六组「与树同长」的
     * 分配与清零 —— 实测占这条路总耗时的 11%。详见 {@link VoidWarehouseRecipes.Scratch}。</p>
     */
    private VoidWarehouseRecipes.Scratch scratch = new VoidWarehouseRecipes.Scratch(this.tree);

    // ------------------------------------------------------------------ 失效口（Data 只认这五个）

    /**
     * 库存变了：只标脏，不置空。
     *
     * <p>置空会让「同一 tick 内的下一次读」立刻重算一次，而一次重算约 1.6 ms。20 个玩家在
     * 同一 tick 里各做一次动作、各刷新一次界面，就是 20 次重算 ≈ 30 ms（实测占掉 61%
     * 的 tick 预算）。重算按 tick 合并，见 {@link #offers()}。</p>
     */
    void markStale() {
        this.offersStale = true;
    }

    /** 记一件「数量变过」的物品，下一次重算合成条目时只碰依赖它的产物。 */
    void noteChanged(Item item) {
        if (item != null) {
            this.changedItems.add(item);
        }
    }

    /**
     * 配方本变了（学一条 / 删一批）。
     *
     * <p>{@link #revalidate()} 的指纹里已经含配方本修订号，所以单看表的话这一句是冗余的
     * （变异自检实测：只删它，删完立刻不可得那 12 条仍全绿 —— 真正兜底的是指纹）。
     * 留着是为了让「增」与「删」两条收尾能逐行对照着读。</p>
     */
    void invalidateOffers() {
        this.offers = null;
    }

    /**
     * 仓库被整体清空：没有逐件记账的机会，让下一次重算把每个产物都算一遍。
     *
     * <p>依赖集不用重建 —— 配方结构没变，只是全部库存归零。脏集合必须一起清：
     * 它只在 {@link #rebuildCraftCache()} 里被消费，留着会让下一次增量重算多算一堆。</p>
     */
    void bustCraftCache() {
        this.craftCacheBusted = true;
        this.changedItems.clear();
    }

    /**
     * 配方本换版：树与草稿纸一起重建。
     *
     * <p>两者必须始终描述同一份配方本，分开重建迟早会错一拍（草稿纸的数组长度由树决定）。</p>
     */
    void rebuildTree(Map<String, List<VoidWarehouseRecipes.Recipe>> recipesByOutput) {
        this.tree = VoidWarehouseRecipes.Tree.compile(recipesByOutput);
        this.scratch = new VoidWarehouseRecipes.Scratch(this.tree);
    }

    // ------------------------------------------------------------------ 可兑表

    /**
     * 开关或配方本变过就把缓存整体作废；返回 {@code true} 表示「Data 那两个展示序缓存也该清」。
     *
     * <p>库存改动走 {@link VoidWarehouseData#markChanged()} 已经清过一次，但<b>规则开关不走那条路</b>
     * —— 它是 {@code /carpet voidWarehouseExchange false} 直接改的静态字段。
     * 少了这一下，关掉规则后界面上那些「可兑」幽灵格会一直留着。</p>
     *
     * <p>这里<b>必须真作废、不能只标脏</b>（不像 {@code markChanged}）：否则关掉规则后
     * 那些幽灵格还要多挂一个 tick。开销就是一次 int 比较（外加两次布尔读），
     * 所以可以放在每次取表之前。</p>
     *
     * <p>展示序那两个缓存（{@code unifiedOrder} / {@code amountOrder}）留在 Data 里：
     * 它们是仓库页的东西，不是可兑表的东西，所以这里只回一个布尔值让 Data 自己去清。</p>
     */
    boolean revalidate() {
        int signature = this.virtualEntrySignature();
        if (this.exchangeCacheSignature == signature) {
            return false;
        }
        this.exchangeCacheSignature = signature;
        this.offers = null;
        this.offersStale = false;
        this.offersTick = Long.MIN_VALUE;
        return true;
    }

    /**
     * 影响「虚拟条目」内容的全部开关的指纹：两个规则开关 + 配方本修订号。
     *
     * <p>为什么要合成一个 int 而不是分别比较：三个开关任意一个变了，{@link #offers} 与
     * Data 的 {@code unifiedOrder} 都必须整体作废，而 {@code amountOrder} 的<b>长度</b>依赖
     * {@code unifiedOrder}，忘了清哪个都会留下幽灵格或者下标越界。
     * 合成一个「只要变了就整体清空」的指纹，漏清的可能性从「三处」降成「一处」。</p>
     */
    private int virtualEntrySignature() {
        int signature = this.data.recipeGeneration() << 2;
        if (VoidWarehouseSettings.voidWarehouse) {
            if (VoidWarehouseSettings.voidWarehouseExchange) {
                signature |= 1;
            }
            if (VoidWarehouseSettings.voidWarehouseCraft) {
                signature |= 2;
            }
        }
        return signature;
    }

    /**
     * 合成页的全部内容（9 合 1 可兑 + 已学配方可合成），按创造模式物品栏顺序排好
     * （缓存，任何改动即失效）。
     *
     * <p>调用方只有一个：{@link VoidWarehouseData#exchangeOffers()}，而且它已经先调过
     * {@link #revalidate()} 并把展示序缓存清好了 —— 所以这里不再管开关指纹。</p>
     *
     * <p><b>入选条件（2026-11-20 改）</b>：9 合 1 条目仍然是「现在真的兑得出至少 1 个」；
     * 但<b>配方条目不再要求做得出来</b> —— 有配方的产物一律列出，做不出的那几条
     * {@code obtainable == 0}，由 tooltip 把缺料的行标红。玩家明确要求「缺原料不要隐藏」：
     * 藏起来他既不知道这件东西有配方，也不知道到底差什么。代价是清单变长（满本约 746 条），
     * 但合成页本来就是「我还能做多少」的目录，而不是「现在立刻能拿什么」的清单。</p>
     *
     * <p>旧口径（截至 2026-11-17）是「只列现在真的做得出的」，理由是会混进几百条做不动的噪音；
     * 现在用「红色缺料提示」替代「隐藏」，噪音换成了可行动的信息。</p>
     *
     * <p>🔴 <b>「这件物品仓库里已经有了」不再让它消失</b>（2026-11-17）。老版本有这条，
     * 结果玩家存了两块铁锭就再也看不到「铁锭」的合成条目 —— 想再做六十块也做不到，
     * 而合成页存在的理由恰恰是「我已经有了一点，还想做更多」。
     * 当初加这条是为了避免同一件东西占两格（玩家会以为能拿两份），这个顾虑现在由
     * <b>页面分离</b>解决：仓库页只画真实格，合成页只画这一份清单，两格永远不会同页出现。</p>
     *
     * <p><b>两类的先后与去重</b>：9 合 1 先算，配方扣料后算，且<b>已有 9 合 1 条目的物品
     * 不再生成配方条目</b> —— 同一件东西在界面上出现两格（一格写「可兑」一格写「可合成」）
     * 会让玩家以为能拿两份。优先级给 9 合 1，因为它是「原版真有这条换算」，
     * 有完整价值体系防刷，口径比玩家自选配方更硬。</p>
     */
    List<ExchangeOffer> offers() {
        if (this.offers != null
                && (!this.offersStale || this.offersTick == VoidWarehouseData.nowTick())) {
            // 第二个条件就是「按 tick 合并」的全部内容：
            //   · 本 tick 已经算过一次 → 这一 tick 里再怎么改库存，返回的仍是这一份；
            //   · 界面只在 tick 边界渲染，所以同一 tick 内所有人看到的本来就是同一帧，
            //     多算的那 N−1 次纯属浪费（每次 1.6 ms）。
            // 下一个 tick 的第一次读会因为 offersTick != nowTick 而重算，最多旧一 tick。
            //
            // 这是**有意的取舍**：用「最多 1 tick 的陈旧」换「tick 时间有上界」。
            // 拿旧名单去点击是安全的 —— 取出路径一律重新规划（VoidWarehouseMenu#withdrawFrom
            // → data.withdraw() / #withdrawShulkerBox → planExchangeMax），凑不出来就是空操作，
            // 不会凭空造物；名单下标也有界检查（见 displaySlotAt），不会越界。
            return this.offers;
        }
        // 「标脏了、但其实什么都没变」是一条真实且高频的路径：容器的 setChanged() 会调
        // markChanged()，而它在一个格子的点击里能被调好几次。这种情况直接沿用上一份 ——
        // 9 合 1 与配方扣料都是库存的纯函数，库存没变就没有任何理由重算。
        //
        // 判据是 changedItems 为空：三个原语只要真的动了数量就一定记过账，
        // 所以「空」等价于「一格都没变」（完备性见 changedItems 的注释）。
        // craftCacheBusted 必须一起看：clearContent() 会把库存整体清空并置起这个标志，
        // 但它<b>不逐件记账</b>（changedItems 是空的），少了这个判断就会把上一份
        // 「还带着已经不存在的物品」的表当新表返回。这个洞是写完自检才想到的 ——
        // M 组每次都先 clearContent() 再灌料，脏集合立刻又非空，正好盖住了它。
        if (this.offers != null && this.changedItems.isEmpty() && !this.craftCacheBusted) {
            this.offersStale = false;
            this.offersTick = VoidWarehouseData.nowTick();
            return this.offers;
        }
        List<ExchangeOffer> built = new ArrayList<>();
        if (VoidWarehouseData.exchangeEnabled()) {
            this.collectNineInOneOffers(built);
        }
        if (VoidWarehouseData.craftEnabled()) {
            this.rebuildCraftCache();
            // 已经有 9 合 1 条目的物品不重复出现（见本方法的注释）。
            //
            // <b>比较之前必须先把两边的 id 口径统一</b>：9 合 1 表的 itemId 只留 path
            // （{@code "iron_ingot"}，见 VoidWarehouseExchangeBootstrap），而 collectCraftOffers
            // 手里的是 VoidWarehouseRecipeBook.idOf 给的全名（{@code "minecraft:iron_ingot"}）。
            // 拿 path 去 contains 全名<b>永远为 false</b> —— 这段去重曾经一次都没生效过：
            // 只要玩家学了一条「铁锭 → 铁块」这种恰好也在 9 合 1 表里的配方，同一件东西就会
            // 占两格（一格写「可兑」一格写「可合成」），玩家会以为能拿两份。之前没暴露，是因为
            // 手头的语料里 9 合 1 与配方本没有交集。两边唯一的共同真相是 Item 对象本身，
            // 所以只在边界上翻译一次；翻译不出来的（这个版本没这件物品）原样留着，至少不比丢。
            java.util.Set<String> taken = new java.util.HashSet<>(built.size() * 2);
            for (ExchangeOffer offer : built) {
                // 先补命名空间再翻译。<b>不能</b>拿 9 合 1 的 itemOf 直接吃全名：
                // Identifier#withDefaultNamespace 对已经带冒号的字符串会拼成
                // {@code minecraft:minecraft:iron_block} 并当场抛 IdentifierException
                // （实测过，把整组自检炸掉了）。而 RecipeBook.itemOf 走 tryParse，
                // 两种口径都认，于是这里是唯一需要知道口径差异的地方。
                String raw = offer.itemId();
                String full = raw.indexOf(':') >= 0 ? raw : "minecraft:" + raw;
                String canonical = VoidWarehouseRecipeBook.idOf(VoidWarehouseRecipeBook.itemOf(full));
                taken.add(canonical != null ? canonical : raw);
            }
            this.collectCraftOffers(built, taken);
        }
        built.sort(java.util.Comparator.comparingInt(offer -> VoidWarehouseSort.rankOf(offer.template())));
        this.offers = List.copyOf(built);
        this.offersStale = false;
        this.offersTick = VoidWarehouseData.nowTick();
        return this.offers;
    }

    /** 收集 9 合 1 的「可兑」条目（原 {@code exchangeOffers} 的主体） */
    private void collectNineInOneOffers(List<ExchangeOffer> built) {
        VoidWarehouseExchange.Table table = VoidWarehouseExchange.active();
        VoidWarehouseExchange.Stock stock = VoidWarehouseExchange.Stock.of(this.exchangeStock());
        for (String itemId : table.items()) {
            Item item = VoidWarehouseExchangeBootstrap.itemOf(itemId);
            // 🔴 这里曾经还有一条 `amountOf(item) > 0 → continue`：仓库里只要有 1 个，
            //    这一条「可兑」就整体消失。它本来是为了避免同一件东西占两格
            //    （真实格 + 可兑格，玩家以为能拿两份）—— 可「已经有两块铁锭，
            //    想再做六十块」也被一起堵死了，而合成页正是为这件事存在的。
            //    现在仓库页只画真实格（见 unifiedOrder），两格根本不会同时出现在同一页，
            //    这条早退没有存在理由。
            if (item == null) {
                continue;
            }
            // 可兑数量的上限<b>由本族库存推出来</b>，不是一个固定值。
            // 曾经写死过「一组 64」（盒模式下永远只装 1/27 盒），又改成「一盒容量 1728」
            // （仓库里只有 81 个铁锭时，铁块那格显示 1728 —— 跟仓库里有什么毫无关系）。
            // 两次都被玩家指出不合理。见 VoidWarehouseExchange#maxObtainable。
            // 顺带的好事：本族没料时上界是 0，直接跳过，省掉一次注定失败的规划。
            BigInteger cap = VoidWarehouseExchange.maxObtainable(table, itemId, stock);
            if (cap.signum() <= 0) {
                continue;
            }
            VoidWarehouseExchange.Plan plan = VoidWarehouseExchange.planMax(table, itemId, cap, stock);
            if (plan == null || plan.amount().signum() <= 0) {
                continue;
            }
            // 🔴 2026-11-22：只有「账目里扣了别的物品」才算可兑 / 可合成。
            //
            // 这条挡的是「仓库里有什么就列什么」：4:1 原料族（兔子皮 / 蜜脾 / 海晶碎片 /
            // 红砖 / 下界砖 …）的原料侧、以及只能拆不能合的骨头，原版都没有反向配方；
            // 可它们的库存会被 maxObtainable 算成「可兑数量」，plan 也只是把目标自己
            // 从仓库里取出来 —— 界面于是写出「可合成 8 个，用 兔子皮 8 个」。
            // 玩家 2026-11-22 报的就是这条：「明明不支持逆向合成，却出现在合成页」。
            //
            // 判据必须是「这份计划」而不是「这张表能不能造」：后者只证明理论上能造，
            // 证明不了现在真能造（仓库里一块兔子皮都没有时，皮革那格同样只是自己的库存）。
            if (!VoidWarehouseExchange.isRealConversion(plan, itemId)) {
                // 账目只动了它自己。两种可能，必须分开处理：
                //   ① 原版根本没有反向配方（兔子皮 / 蜜脾 / 红砖 …）—— 这一格纯属把仓库页
                //      抄到合成页，整条丢掉；
                //   ② 有配方，只是「现货先把这一格撑起来了」—— 海晶灯 8 个 + 碎片 8 + 晶体 8
                //      时上限只算到 1（多原料配方的硬顶），取 1 个正好被现货满足，账目就只剩
                //      海晶灯自己。要救回来：把目标自己的库存当 0 再问一次，
                //      问得出几个就是真能造几个（见 VoidWarehouseExchange#planMaxFromIngredients）。
                plan = VoidWarehouseExchange.planMaxFromIngredients(table, itemId, cap, stock);
                if (plan == null || plan.amount().signum() <= 0
                        || !VoidWarehouseExchange.isRealConversion(plan, itemId)) {
                    continue;
                }
            }
            // 「一次取货实际能拿到多少」一律交给规划器收敛，**不许自己算**：
            // min(堆叠上限, obtainable) 会给出 64，而真值是 63（按整块拆、不留零头，
            // 见 VoidWarehouseExchange#drain 第 ③ 条路）。这两个数写反就是「tooltip 说 64、
            // 实际给 63」—— 跟玩家连着报两次的「凭空常数」是同一类毛病。
            ItemStack sample = new ItemStack(item);
            // 两个「一次能取多少」交给惰性算源（见 ExchangeOffer#bulkSource 的说明）：
            // 建表时不问规划器，只有真正要画 / 真正要取货的时候才问，且只问一次。
            BigInteger obtainable = plan.amount();
            int bulkCap = Math.max(1, sample.getMaxStackSize());
            int boxCap = VoidWarehouseShulker.capacity(sample);
            built.add(new ExchangeOffer(itemId, sample, obtainable,
                    () -> takeAmount(table, itemId, obtainable, bulkCap, stock),
                    () -> takeAmount(table, itemId, obtainable, boxCap, stock),
                    plan.deltas(), false));
        }
    }

    /**
     * 把缓存里<b>根本没有配方</b>（{@code null}）的产物滤掉，其余按遍历序交给上层排序。
     *
     * <p>⚠️ 2026-11-20 起「此刻做不出来」不再等于 {@code null}：那种条目现在是
     * {@code obtainable == 0} 的正常条目，必须留在清单里（缺料行要在 tooltip 里标红）。</p>
     *
     * <p>{@code taken} 是本次 9 合 1 已经占掉的物品 id —— 同一件东西在界面上出现两格
     * 会让玩家以为能拿两份，优先级给 9 合 1（理由见 {@link #offers()}）。</p>
     *
     * <p><b>{@code taken} 的口径必须与 {@code offer.itemId()} 一致</b>（这里一律是全命名空间）。
     * 曾经这里装的是 9 合 1 的 path 口径，而比的是全名 —— {@code Set#contains} 恒为
     * {@code false}，整段去重是死代码。翻译放在调用方而不是这里，是因为只有
     * {@link #offers()} 同时看得见两种口径。</p>
     *
     * <p>滤在<b>取表时</b>而不是算的时候：9 合 1 的条目每个 tick 都可能变，
     * 但那不该让配方账重算一遍。</p>
     */
    private void collectCraftOffers(List<ExchangeOffer> built, java.util.Set<String> taken) {
        for (ExchangeOffer offer : this.craftOffers.values()) {
            if (offer == null || taken.contains(offer.itemId())) {
                continue;
            }
            built.add(offer);
        }
    }

    /**
     * 只重算<b>受影响的那些产物</b>的「可合成」条目。
     *
     * <h2>为什么不是「按 (配方, 库存版本) 缓存到 tick 级」</h2>
     * <p>原本的设计是给 {@code maxCraftable} 加一张 {@code (recipeId, stockVersion)} 的缓存，
     * 让列表与取货路径共用。实测<b>命中率 0%</b>：一次取货必然改库存，
     * {@link VoidWarehouseData#markChanged()} 随之推进版本，于是「同一个版本里再问同一条配方」
     * 在真实操作序列里根本不会发生（60 次取货、65 次调用，重复 0 次）。真正在重复的是
     * <b>整张表</b>：改一格库存，746 个产物全部重算，而其中只有 13 个的结果会变。</p>
     *
     * <h2>凭什么「只有 13 个会变」</h2>
     * <p>产物的结果只依赖它候选配方<b>整条闭包</b>里那些物品的数量（外加它自己的数量，
     * 决定它出不出现在界面上）。把这张依赖集记下来，改动一格就只碰「依赖集里含那一格」的产物
     * —— 实测平均 13.0 个（占 746 个产物的 1.7%），中位数 1~5 个，最坏是
     * {@code minecraft:oak_log}：184 个（24.7%），所以最坏情况也不会退化成整批。</p>
     *
     * <p>依赖集只在配方本换版时重建（{@link #buildCraftDeps()}）：闭包由配方结构决定，
     * 与数量无关，库存怎么变都不会改变依赖关系。</p>
     */
    private void rebuildCraftCache() {
        if (this.craftCacheGeneration != this.data.recipeGeneration()) {
            this.craftDeps = this.buildCraftDeps();
            this.craftOffers = new java.util.LinkedHashMap<>(Math.max(16, this.craftDeps.size() * 2));
            // 一次取好整棵树的库存，全部产物共用 —— 这是本版最实的一笔：
            // 旧路径是「每条配方各取一次闭包」，满本合计 7,478 次 amountOfId、866 个 HashMap。
            // 每条配方各取一次闭包（满本 866 次）—— 不能几条配方共用一份：
            // 同名产物的多条配方共用会让闭包的深度预算互相挤占，深层链会算少。
            for (String itemId : this.craftDeps.keySet()) {
                this.craftOffers.put(itemId, this.computeCraftOffer(itemId));
            }
        } else if (this.craftCacheBusted || this.changedItems.size() > CRAFT_DIRTY_LIMIT) {
            // 每条配方各取一次闭包（满本 866 次）—— 不能几条配方共用一份：
            // 同名产物的多条配方共用会让闭包的深度预算互相挤占，深层链会算少。
            for (String itemId : this.craftDeps.keySet()) {
                this.craftOffers.put(itemId, this.computeCraftOffer(itemId));
            }
        } else if (!this.changedItems.isEmpty()) {
            java.util.Set<String> dirty = new java.util.HashSet<>(this.changedItems.size() * 2);
            for (Item item : this.changedItems) {
                String itemId = VoidWarehouseRecipeBook.idOf(item);
                if (itemId != null) {
                    dirty.add(itemId);
                }
            }
            for (Map.Entry<String, java.util.Set<String>> entry : this.craftDeps.entrySet()) {
                java.util.Set<String> deps = entry.getValue();
                boolean hit = false;
                for (String itemId : dirty) {
                    if (deps.contains(itemId)) {
                        hit = true;
                        break;
                    }
                }
                if (hit) {
                    this.craftOffers.put(entry.getKey(), this.computeCraftOffer(entry.getKey()));
                }
            }
        }
        // 三个分支共用这一处收口：中途抛异常时 generation 不会前进、脏集合也不会被清掉，
        // 下一次自然是整批重来 —— 失败方向必须是「多算」而不是「少算」。
        this.craftCacheGeneration = this.data.recipeGeneration();
        this.craftCacheBusted = false;
        this.changedItems.clear();
    }

    /**
     * 产物 id → 影响它结果的物品 id 集合。
     *
     * <p>配方本空时返回空表。除此之外每一项<b>必然</b>包含产物自己（理由见
     * {@link #craftDeps}），再并上每条候选配方整条闭包的键集 ——
     * 只要键集不要值，因为键集由配方结构决定、与数量无关。</p>
     */
    private Map<String, java.util.Set<String>> buildCraftDeps() {
        Map<String, java.util.Set<String>> deps = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, List<VoidWarehouseRecipes.Recipe>> group
                : this.data.recipesByOutput().entrySet()) {
            java.util.Set<String> items = new java.util.HashSet<>();
            items.add(group.getKey());
            for (VoidWarehouseRecipes.Recipe recipe : group.getValue()) {
                items.addAll(VoidWarehouseRecipes.stockClosure(recipe, this.data.recipesByOutput(),
                        key -> BigInteger.ZERO).keySet());
            }
            deps.put(group.getKey(), items);
        }
        return deps;
    }

    /**
     * 算一个产物此刻的「可合成」条目（仓库里没货、且有已学配方、且<b>此刻真的做得出来</b>）。
     *
     * <h2>为什么这里不用 9 合 1 的「探针」那一套</h2>
     * <p>9 合 1 的 {@code planMax} 要从上界往下逐个试，因为「能拿 5 个不一定能拿 4 个」（拆整块会跳档）。
     * 配方扣料<b>没有这个跳档</b>：原料按倍数扣，能做 {@code n} 次就一定能做 {@code 1..n} 次
     * （{@code ceil} 是单调的，往下钻的层数也只会变少）。所以这里只需要一次上界 + 一次二分，
     * 探针数是 {@code ⌈log₂(上界+1)⌉}，而不是把上界一路试到 63、62……</p>
     *
     * <p>⚠️ 这里以前写的是「上界虚高最多退 64 次，正常数据里第一次就成」——<b>那句话是错的</b>，
     * 而且是本轮压测直接证伪的：满本 1236 条配方、每种原料上万时，上界的相对误差只有 6%~33%，
     * 但真值本身在万位，于是<b>绝对</b>虚高也在千位（实测 P50 = 3,328 次），64 次退让永远走不到，
     * 21% 的配方被判成「做不出」而整格从界面消失。改成二分之后，探针数与虚高多少无关。
     * 详见 {@code docs/配方本满本并发测试报告.md}。</p>
     */
    private ExchangeOffer computeCraftOffer(String itemId) {
        Item item = VoidWarehouseRecipeBook.itemOf(itemId);
        // 与 collectNineInOneOffers 同一条口径：不再因为「仓库里已经有」而返回 null。
        // 合成页要回答的是「我现在还能再做几个」，那是个与存量无关的问题。
        if (item == null) {
            return null;
        }
        VoidWarehouseRecipes.Node node = this.tree.node(itemId);
        if (node == null || node.recipes.length == 0) {
            return null;
        }
        // 同一产物可能有多条配方：取「做得最多」的那一条来算上限与账单，
        // 与 planCraft 的「逐条试、第一条能做的就用」不冲突 —— 那边保证能给出至少这么多个。
        // 🔴 每条配方各取一次闭包，绝不共用：同名产物的多条配方一旦共用一份闭包，
        // 遍历时先扫到的分支会把中间产物标成「已访问」，后扫到的深层分支因此钻不下去，
        // 闭包比逐条取更浅 —— 表现就是「仓库里明明有原料却算成做不了」。
        // 判据见 Tree#stockArray 与离线审计的 D 组（差异集合必须与 R3 完全相同）。
        VoidWarehouseRecipes.RecipeNode best = null;
        BigInteger maxOut = BigInteger.ZERO;
        BigInteger[] bestStock = null;
        for (VoidWarehouseRecipes.RecipeNode recipe : node.recipes) {
            BigInteger[] stock = this.tree.stockArray(recipe, this.data::amountOfId);
            BigInteger out = VoidWarehouseRecipes.maxCraftable(this.tree, recipe, stock, this.scratch);
            if (out.compareTo(maxOut) > 0) {
                maxOut = out;
                best = recipe;
                bestStock = stock;
            }
        }
        if (best == null || maxOut.signum() <= 0) {
            // 🔴 现在<b>不再隐藏</b>：做不出来的产物照样进清单（obtainable = 0），
            // 由 tooltip 把缺料的行标红。玩家要求「缺原料不要藏起来」——
            // 藏起来的话他既不知道这件东西有配方，也不知道到底差什么。
            //
            // 诊断取「学会顺序里的第一条」：{@link #planCraft} 的精确请求正是按这个顺序
            // 逐条试，两处口径一致，于是界面说缺的料，就是真点下去会走的那条配方缺的料。
            // 诊断本身是惰性的（ExchangeOffer#shortfall），建表时只挂一个算源，不跑模拟。
            VoidWarehouseRecipes.RecipeNode chosen = node.recipes[0];
            ItemStack sample = new ItemStack(item);
            return new ExchangeOffer(itemId, sample, BigInteger.ZERO,
                    () -> BigInteger.ZERO, () -> BigInteger.ZERO, List.of(), true,
                    () -> this.missingOf(chosen));
        }
        // 账单 = 做满 maxOut 个要扣的原料（全部是负数）。余量不入账目：
        // tooltip 的「用 X 12 个」说的是成本，「找回」那一段对配方扣料是噪音
        // （产物多出来的部分会静静回到仓库，玩家不需要为此读一行字）。
        VoidWarehouseRecipes.Plan plan =
                VoidWarehouseRecipes.plan(this.tree, best, maxOut, bestStock, this.scratch);
        if (plan == null) {
            return null;
        }
        List<VoidWarehouseExchange.Delta> cost = new ArrayList<>(plan.consumed().size());
        for (Map.Entry<String, BigInteger> entry : plan.consumed().entrySet()) {
            if (entry.getValue().signum() > 0) {
                cost.add(new VoidWarehouseExchange.Delta(entry.getKey(), entry.getValue().negate()));
            }
        }
        ItemStack sample = new ItemStack(item);
        // 一次动作实际能拿多少：配方扣料是「做 n 次就给 n 份」，没有拆整块的跳档，
        // 所以这里就是「上限与可做数量的较小者」—— 这个算式在<b>这条路径上</b>是精确的，
        // 与 9 合 1 那边必须问规划器的情况不同（理由见 takeAmount 的注释）。
        long maxStack = Math.max(1, sample.getMaxStackSize());
        BigInteger bulk = maxOut.min(BigInteger.valueOf(maxStack));
        BigInteger boxed = maxOut.min(BigInteger.valueOf(Math.max(1, VoidWarehouseShulker.capacity(sample))));
        return new ExchangeOffer(itemId, sample, maxOut, bulk, boxed, cost, true);
    }

    /**
     * 「做一次这条配方缺什么」—— 只为 tooltip 服务，<b>惰性调用</b>。
     *
     * <p>库存快照必须与规划时同一口径：{@code stockArray} 取整条闭包，
     * 与 {@link #computeCraftOffer} 里算 {@code maxCraftable} 用的是同一个方法。
     * 缺料诊断跑的是同一个模拟器（见 {@code VoidWarehouseRecipes#shortfall}），
     * 所以「界面标红的那几项」与「规划器判定失败的那几项」按定义一致。</p>
     */
    private VoidWarehouseRecipes.Shortfall missingOf(VoidWarehouseRecipes.RecipeNode recipe) {
        BigInteger[] stock = this.tree.stockArray(recipe, this.data::amountOfId);
        return VoidWarehouseRecipes.shortfall(this.tree, recipe, BigInteger.ONE,
                stock, this.scratch);
    }

    /**
     * 一次取货动作（左键一盒 / 右键一组）<b>实际能拿到多少</b>：把上限交给规划器收敛，取回真值。
     *
     * <p>为什么不直接写 {@code min(上限, obtainable)}：那个算式在「仓库里只有上级」时会高估 ——
     * 9 个铜块、一组 64，算式给 64，而实际只能给 63（拆 7 块 = 63；要 64 就得拆 8 块、
     * 把 8 个零头留在仓库里，而这个动作已经被否掉了）。
     * 所以 tooltip 上的每一个数字都要走这里，宁可多跑一次规划，也不让界面写出一个做不到的数。</p>
     */
    private static BigInteger takeAmount(VoidWarehouseExchange.Table table, String itemId,
                                         BigInteger obtainable, long cap,
                                         VoidWarehouseExchange.Stock stock) {
        BigInteger limit = obtainable.min(BigInteger.valueOf(Math.max(1, cap)));
        if (limit.signum() <= 0) {
            return BigInteger.ZERO;
        }
        VoidWarehouseExchange.Plan plan = VoidWarehouseExchange.planMax(table, itemId, limit, stock);
        return plan == null ? BigInteger.ZERO : plan.amount();
    }

}
