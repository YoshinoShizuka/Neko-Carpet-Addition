package neko.voidwarehouse;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 配方本：玩家真的合成过的那些配方，一条 = 一行文本。
 *
 * <h2>为什么单独一层</h2>
 * <p>它是一份<b>独立于库存的状态</b>：库存变了不影响它，它变了库存不动。唯一的耦合是
 * 「本子里多一条配方 → 合成页可能多一格可兑条目」，那是 Data 决定的（见
 * {@code onRecipeBookChanged}），本子不自己清别人的缓存。</p>
 *
 * <p>与 {@link VoidWarehouseRecipeBook} 的分工：那个是<b>工具</b>（把真实合成格翻译成
 * {@link VoidWarehouseRecipes.Recipe}、物品 id 双向映射、{@code MAX_RECIPES} 常量）；
 * 这个才是<b>本子本身</b>（存了什么、学、忘、按产物查、浏览序）。</p>
 *
 * <h2>四种结局为什么是枚举</h2>
 * <p>{@link #learn} 只回一个 {@code boolean}，可 {@code false} 藏着三种完全不同的原因
 * （规则没开 / 已经记过 / 本子满了），玩家该看到的东西也完全不同。所以多开一条能说清的路
 * （{@link #learnWithResult}），旧的布尔版保留原语义。</p>
 *
 * <h2>边界</h2>
 * <ul>
 *   <li><b>在这里</b>：文本集、解码后的对象、按产物分组、生成号、两个派生缓存、满本告警；</li>
 *   <li><b>不在这里</b>：可兑表 / 展示序 / 数量序 / 存档脏标记 —— 那是 Data 的知识，
 *       本子只在改完之后喊一声 {@code data.onRecipeBookChanged()}。</li>
 * </ul>
 */
public final class LearnedRecipes {

    private static final Logger LOGGER = LoggerFactory.getLogger("carpet_neko_addition/void_warehouse");

    private final VoidWarehouseData data;

    public LearnedRecipes(VoidWarehouseData data) {
        this.data = data;
    }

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
     * 配方本被改过几次。数字一变，{@code offers} 与 {@link WarehouseDisplayOrder} 里的展示序就整体作废。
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

    /** 产物 id → 已学会的配方（派生缓存，与 {@link #recipes} 同步重建）。见 {@link VoidWarehouseData#recipesByOutput()}。 */
    Map<String, List<VoidWarehouseRecipes.Recipe>> byOutput() {
        return this.recipesByOutput;
    }

    /**
     * 读档用：把解码出来的一批行灌进本子（<b>不是</b> {@link #learn}）。
     *
     * <p>与 learn 的差别是全部重点：不判开关、不判重复、不判上限、<b>不动生成号</b>、
     * 不喊 {@code onRecipeBookChanged()}、不标脏 —— 读档本来就发生在「还没人用过这份数据」的
     * 时候，那时候标脏只会让刚打开的世界立刻写一次盘。</p>
     */
    void load(List<String> recipeLines) {
        this.recipes = List.copyOf(VoidWarehouseRecipes.decodeAll(recipeLines));
        this.recipeTexts.clear();
        for (VoidWarehouseRecipes.Recipe recipe : this.recipes) {
            this.recipeTexts.add(recipe.recipeId());
        }
        this.recipesByOutput = VoidWarehouseRecipes.byOutput(this.recipes);
        this.data.rebuildCraftTree(this.recipesByOutput);
    }

    /** 存档里怎么写（一条一个元素；空本子返回 empty，让新档里压根没有这个键）。 */
    Optional<List<String>> textsLines() {
        if (this.recipeTexts.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(List.copyOf(this.recipeTexts));
    }

    /** 把 {@link #recipeTexts} 重新解成对象与分组（学一条、读档各调一次；条数很少，代价可忽略） */
    private void rebuildRecipes() {
        this.recipes = List.copyOf(VoidWarehouseRecipes.decodeAll(this.recipeTexts));
        this.recipesByOutput = VoidWarehouseRecipes.byOutput(this.recipes);
        // 树跟着分组表一起重建：两者必须始终描述同一份配方本，分开重建迟早会错一拍。
        this.data.rebuildCraftTree(this.recipesByOutput);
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
        if (!VoidWarehouseData.craftEnabled() || recipe == null) {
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
        this.data.onRecipeBookChanged();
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
        this.data.onRecipeBookChanged();
        return List.copyOf(removed);
    }

}
