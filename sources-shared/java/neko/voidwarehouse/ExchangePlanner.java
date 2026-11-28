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
 *       包括 9 合 1 换算、配方递归扣料、和两者的上限计算；</li>
 *   <li><b>不在这里</b>：执行那张账（{@code VoidWarehouseData#applyExchange}）、
 *       可兑表缓存（{@code exchangeOffers()}）、以及任何库存写入。</li>
 * </ul>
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
    VoidWarehouseRecipes.Node node = this.data.craftTree.node(itemId);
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
            BigInteger maxOut = VoidWarehouseRecipes.maxCraftable(this.data.craftTree, recipe, stock, this.data.craftScratch);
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
    BigInteger[] stock = this.data.craftTree.stockArray(recipe, this.data::amountOfId);
    if (fromStock.signum() > 0) {
        // 只在这个槽位「确实取到了」时才扣 —— 与旧实现「闭包里没有它就不扣」逐条对齐。
        int slot = this.data.craftTree.slotOf(itemId);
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
    VoidWarehouseRecipes.Plan plan = VoidWarehouseRecipes.plan(this.data.craftTree, recipe, wantOut, stock, this.data.craftScratch);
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
}
