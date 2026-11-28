package neko.voidwarehouse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配方扣料引擎的纯逻辑单测（S1-2）。
 *
 * <p>咬的契约：</p>
 * <ul>
 *   <li>模型校验（空原料 / 数量 &lt; 1 / 空产物 一律拒绝）；</li>
 *   <li>编码是<b>内容本身</b>：同内容两条配方折叠成一条（配方本的去重就靠它）；</li>
 *   <li>encode → decode 往返逐字段相等，坏数据返回 null 且不抛；</li>
 *   <li>{@code maxCraftable} 与 {@code plan} 同源：说能做 N 个就真能做出 N 个；</li>
 *   <li>「先吃库存再合成」：家底够时不往下钻；不够时才顺着已学配方扣叶子；</li>
 *   <li>成环必须<b>终止并判不可行</b>，不能递归到栈溢出。</li>
 * </ul>
 */
class VoidWarehouseRecipesTest {

    private static final String PLANKS = "minecraft:oak_planks";
    private static final String LOG = "minecraft:oak_log";
    private static final String STICK = "minecraft:stick";
    private static final String TABLE = "minecraft:crafting_table";

    private static BigInteger bi(long v) {
        return BigInteger.valueOf(v);
    }

    private static Map<String, BigInteger> stock(Object... pairs) {
        Map<String, BigInteger> map = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], bi(((Number) pairs[i + 1]).longValue()));
        }
        return map;
    }

    private static VoidWarehouseRecipes.Recipe recipe(String output, int outCount, Object... candCount) {
        List<VoidWarehouseRecipes.Part> parts = new ArrayList<>();
        for (int i = 0; i < candCount.length; i += 2) {
            parts.add(new VoidWarehouseRecipes.Part((List<String>) candCount[i],
                    ((Number) candCount[i + 1]).intValue()));
        }
        return new VoidWarehouseRecipes.Recipe(null, output, outCount, parts);
    }

    private static VoidWarehouseRecipes.Recipe logToPlanks() {
        return recipe(PLANKS, 4, List.of(LOG), 1);
    }

    private static VoidWarehouseRecipes.Tree tree(VoidWarehouseRecipes.Recipe... recipes) {
        return VoidWarehouseRecipes.Tree.compile(
                VoidWarehouseRecipes.byOutput(List.of(recipes)));
    }

    // ------------------------------------------------------------------ 模型校验

    @Test
    @DisplayName("原料：候选为空 / 数量 < 1 一律拒绝")
    void partValidation() {
        assertThrows(IllegalArgumentException.class,
                () -> new VoidWarehouseRecipes.Part(List.of(), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new VoidWarehouseRecipes.Part(List.of(LOG), 0));
    }

    @Test
    @DisplayName("配方：空产物 / 产出数 < 1 / 空原料 一律拒绝")
    void recipeValidation() {
        List<VoidWarehouseRecipes.Part> ok = List.of(new VoidWarehouseRecipes.Part(List.of(LOG), 1));
        assertThrows(IllegalArgumentException.class,
                () -> new VoidWarehouseRecipes.Recipe(null, "", 1, ok));
        assertThrows(IllegalArgumentException.class,
                () -> new VoidWarehouseRecipes.Recipe(null, PLANKS, 0, ok));
        assertThrows(IllegalArgumentException.class,
                () -> new VoidWarehouseRecipes.Recipe(null, PLANKS, 1, List.of()));
    }

    // ------------------------------------------------------------------ 编码

    @Test
    @DisplayName("标识 = 内容：同内容两条配方在集合里只有一条")
    void recipeIdIsContent() {
        VoidWarehouseRecipes.Recipe a = logToPlanks();
        VoidWarehouseRecipes.Recipe b = logToPlanks();
        assertEquals(a.recipeId(), b.recipeId());
        // 注意：不能写 Set.of(a, b) —— 它遇到重复元素会直接抛 IAE。
        // 这里要证明的是「进集合只留一条」，所以用 HashSet 数大小。
        assertEquals(1, new java.util.HashSet<>(List.of(a, b)).size(),
                "同内容必须折叠成一条（配方本去重靠它）");
        assertEquals(a.recipeId(), VoidWarehouseRecipes.encode(a));
    }

    @Test
    @DisplayName("encode → decode 往返逐字段相等（含多候选原料）")
    void encodeDecodeRoundTrip() {
        VoidWarehouseRecipes.Recipe original = recipe(PLANKS, 4,
                List.of(LOG, "minecraft:birch_log"), 1);
        String encoded = VoidWarehouseRecipes.encode(original);
        VoidWarehouseRecipes.Recipe decoded = VoidWarehouseRecipes.decode(encoded);
        assertNotNull(decoded);
        assertEquals(original.output(), decoded.output());
        assertEquals(original.outputCount(), decoded.outputCount());
        assertEquals(original.parts(), decoded.parts());
        assertEquals(original.recipeId(), decoded.recipeId(), "往返后标识必须逐字节一致");
    }

    @Test
    @DisplayName("decode 坏数据返回 null，不抛异常（一条坏存档不该让整个仓库读不出来）")
    void decodeGarbageIsNull() {
        assertNull(VoidWarehouseRecipes.decode(null));
        assertNull(VoidWarehouseRecipes.decode(""));
        assertNull(VoidWarehouseRecipes.decode("no-semicolon"));
        assertNull(VoidWarehouseRecipes.decode("output*1;"));
        assertNull(VoidWarehouseRecipes.decode("output;log×1"));
        assertNull(VoidWarehouseRecipes.decode("output*1;log"));
        assertNull(VoidWarehouseRecipes.decode("output*0;log×1"));
    }

    @Test
    @DisplayName("decodeAll 跳过坏的、保持好顺序")
    void decodeAllSkipsBadKeepsOrder() {
        String a = VoidWarehouseRecipes.encode(recipe("minecraft:a", 1, List.of(LOG), 1));
        String b = VoidWarehouseRecipes.encode(recipe("minecraft:b", 1, List.of(LOG), 1));
        List<VoidWarehouseRecipes.Recipe> out = VoidWarehouseRecipes.decodeAll(
                List.of(a, "garbage", b));
        assertEquals(2, out.size());
        assertEquals("minecraft:a", out.get(0).output());
        assertEquals("minecraft:b", out.get(1).output());
    }

    // ------------------------------------------------------------------ 能做几个 / 怎么做

    @Test
    @DisplayName("maxCraftable：3 原木 → 12 木板（产出数 4 要算进去）")
    void maxCraftableCountsOutputAmount() {
        VoidWarehouseRecipes.Tree tree = tree(logToPlanks());
        VoidWarehouseRecipes.RecipeNode node = tree.recipeNodeOf(logToPlanks());
        assertNotNull(node);
        assertEquals(bi(12), VoidWarehouseRecipes.maxCraftable(
                tree, node, tree.arrayOf(stock(LOG, 3))));
    }

    @Test
    @DisplayName("maxCraftable：没料就是 0，不是 null")
    void maxCraftableZeroWithoutStock() {
        VoidWarehouseRecipes.Tree tree = tree(logToPlanks());
        VoidWarehouseRecipes.RecipeNode node = tree.recipeNodeOf(logToPlanks());
        assertEquals(BigInteger.ZERO, VoidWarehouseRecipes.maxCraftable(
                tree, node, tree.arrayOf(stock())));
    }

    @Test
    @DisplayName("plan：取 5 个木板 → 做 2 次，扣 2 原木，多出的 3 个入账回仓库")
    void planReportsCraftsConsumedAndSurplus() {
        VoidWarehouseRecipes.Tree tree = tree(logToPlanks());
        VoidWarehouseRecipes.RecipeNode node = tree.recipeNodeOf(logToPlanks());
        VoidWarehouseRecipes.Plan plan = VoidWarehouseRecipes.plan(
                tree, node, bi(5), tree.arrayOf(stock(LOG, 3)));
        assertNotNull(plan);
        assertEquals(bi(2), plan.crafts());
        assertEquals(bi(2), plan.consumed().get(LOG));
        assertEquals(bi(3), plan.surplus().get(PLANKS), "2 次做出 8 个，只要 5 个 ⇒ 余 3 个入账");
    }

    @Test
    @DisplayName("plan：料不够返回 null（整次拒绝，仓库一个字节都不动）")
    void planIsNullWhenShort() {
        VoidWarehouseRecipes.Tree tree = tree(logToPlanks());
        VoidWarehouseRecipes.RecipeNode node = tree.recipeNodeOf(logToPlanks());
        assertNull(VoidWarehouseRecipes.plan(tree, node, bi(4), tree.arrayOf(stock())));
    }

    @Test
    @DisplayName("先吃库存再合成：2 木板 + 1 原木做 1 个工作台 → 扣 2 木板 + 钻 1 原木，余 2 木板入账")
    void planPrefersExistingStockThenDrills() {
        VoidWarehouseRecipes.Recipe planks = logToPlanks();
        VoidWarehouseRecipes.Recipe table = recipe(TABLE, 1, List.of(PLANKS), 4);
        VoidWarehouseRecipes.Tree tree = tree(planks, table);
        VoidWarehouseRecipes.RecipeNode node = tree.recipeNodeOf(table);
        assertNotNull(node);

        VoidWarehouseRecipes.Plan plan = VoidWarehouseRecipes.plan(
                tree, node, bi(1), tree.arrayOf(stock(PLANKS, 2, LOG, 1)));
        assertNotNull(plan);
        assertEquals(bi(1), plan.crafts());
        // 家里现成的 2 个木板先吃掉，不够的 2 个靠 1 原木做一次（出 4 个，用 2 个）
        assertEquals(bi(2), plan.consumed().get(PLANKS), "先把库存的 2 个木板吃掉");
        assertEquals(bi(1), plan.consumed().get(LOG), "差 2 个才需要钻一层原木");
        assertEquals(bi(2), plan.surplus().get(PLANKS), "做 4 个用 2 个 ⇒ 余 2 个入账");
    }

    @Test
    @DisplayName("往下钻：只给原木、要木板 → 顺着已学配方扣原木")
    void drillsDownIntoLearnedRecipe() {
        VoidWarehouseRecipes.Tree tree = tree(logToPlanks());
        VoidWarehouseRecipes.RecipeNode node = tree.recipeNodeOf(logToPlanks());
        VoidWarehouseRecipes.Plan plan = VoidWarehouseRecipes.plan(
                tree, node, bi(4), tree.arrayOf(stock(LOG, 1)));
        assertNotNull(plan);
        assertEquals(bi(1), plan.crafts());
        assertEquals(bi(1), plan.consumed().get(LOG));
    }

    @Test
    @DisplayName("成环：A ← B、B ← A 必须终止并判不可行（不递归爆栈）")
    void cycleTerminatesAndFails() {
        VoidWarehouseRecipes.Recipe aFromB = recipe("minecraft:a", 1, List.of("minecraft:b"), 1);
        VoidWarehouseRecipes.Recipe bFromA = recipe("minecraft:b", 1, List.of("minecraft:a"), 1);
        VoidWarehouseRecipes.Tree tree = tree(aFromB, bFromA);
        VoidWarehouseRecipes.RecipeNode node = tree.recipeNodeOf(aFromB);
        assertNotNull(node);

        assertEquals(BigInteger.ZERO, VoidWarehouseRecipes.maxCraftable(
                tree, node, tree.arrayOf(stock())));
        assertNull(VoidWarehouseRecipes.plan(tree, node, bi(1), tree.arrayOf(stock())));
    }

    @Test
    @DisplayName("stockClosure：把可往下钻的候选一起取出来（只取叶子会漏掉原木）")
    void stockClosureIncludesDrillDownCandidates() {
        VoidWarehouseRecipes.Recipe planks = logToPlanks();
        VoidWarehouseRecipes.Recipe table = recipe(TABLE, 1, List.of(PLANKS), 4);
        Map<String, List<VoidWarehouseRecipes.Recipe>> byOutput =
                VoidWarehouseRecipes.byOutput(List.of(planks, table));
        Map<String, BigInteger> amounts = stock(PLANKS, 0, LOG, 7);

        Map<String, BigInteger> closure = VoidWarehouseRecipes.stockClosure(
                table, byOutput, id -> amounts.getOrDefault(id, BigInteger.ZERO));

        assertTrue(closure.containsKey(PLANKS), "闭包至少要有直接原料");
        assertTrue(closure.containsKey(LOG), "闭包必须带上「木板 ← 原木」那条能钻下去的原料");
        assertEquals(bi(7), closure.get(LOG));
    }

    @Test
    @DisplayName("byOutput：同一产物的多条配方按输入顺序分组，不重排")
    void byOutputGroupsWithoutReordering() {
        VoidWarehouseRecipes.Recipe first = recipe(PLANKS, 4, List.of(LOG), 1);
        VoidWarehouseRecipes.Recipe second = recipe(PLANKS, 4, List.of("minecraft:birch_log"), 1);
        Map<String, List<VoidWarehouseRecipes.Recipe>> map =
                VoidWarehouseRecipes.byOutput(List.of(first, second));
        assertEquals(List.of(first, second), map.get(PLANKS));
    }
}
