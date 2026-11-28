package neko.voidwarehouse;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 9 合 1 引擎的纯逻辑单测（S1-2）。
 *
 * <p>这里只咬<b>契约</b>，不咬实现细节：</p>
 * <ul>
 *   <li>构造器该拒的必须拒（比例 &lt; 2、两端相同、没有方向）；</li>
 *   <li>计划执行后<b>任何物品都不许变负</b>（不凭空造物）；</li>
 *   <li>{@code planMax} 的结果必须「真做得到」且「不超过上限」，并且<b>不因可行性跳档而少给</b>；</li>
 *   <li>{@code negate()} 必须能精确回滚。</li>
 * </ul>
 *
 * <p>其中「铜块 → 铜锭 63/9/18」三条是<b>历史 bug 的回归</b>：早先用二分，落进「10~17 凑不出」
 * 的洞里，对上限 64 只给出 9 —— 玩家看到的是「右键第一下给 9 个，第二下才给一组」。
 * 这三条断言就是那次修复的守卫，改动 {@code planMax} 的收敛方式必须让它们保持绿。</p>
 */
class VoidWarehouseExchangeTest {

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

    private static VoidWarehouseExchange.Table table() {
        return VoidWarehouseExchange.Table.of(VoidWarehouseExchange.EDGES,
                VoidWarehouseExchange.MULTI_RECIPES);
    }

    private static VoidWarehouseExchange.Plan plan(String item, long want, Map<String, BigInteger> stock) {
        return VoidWarehouseExchange.plan(table(), item, bi(want), VoidWarehouseExchange.Stock.of(stock));
    }

    private static VoidWarehouseExchange.Plan planMax(String item, long limit, Map<String, BigInteger> stock) {
        return VoidWarehouseExchange.planMax(table(), item, bi(limit), VoidWarehouseExchange.Stock.of(stock));
    }

    /** 计划执行后，任何物品的库存都不许变负 —— 「不凭空造物」的唯一可执行形式。 */
    private static void assertConserved(String what, VoidWarehouseExchange.Plan plan,
                                        Map<String, BigInteger> before) {
        assertNotNull(plan, what + "：计划不该为 null");
        Map<String, BigInteger> after = new HashMap<>(before);
        for (VoidWarehouseExchange.Delta delta : plan.deltas()) {
            after.merge(delta.itemId(), delta.change(), BigInteger::add);
        }
        for (Map.Entry<String, BigInteger> e : after.entrySet()) {
            assertTrue(e.getValue().signum() >= 0,
                    () -> what + "：执行后 " + e.getKey() + " 变成 " + e.getValue() + "（凭空造物）");
        }
    }

    private static BigInteger deltaOf(VoidWarehouseExchange.Plan plan, String item) {
        for (VoidWarehouseExchange.Delta delta : plan.deltas()) {
            if (delta.itemId().equals(item)) {
                return delta.change();
            }
        }
        return BigInteger.ZERO;
    }

    // ------------------------------------------------------------------ 构造器契约

    @Test
    @DisplayName("兑换边：比例必须 >= 2（1:1 不是合成）")
    void edgeRejectsRatioBelowTwo() {
        assertThrows(IllegalArgumentException.class,
                () -> new VoidWarehouseExchange.Edge("a", "b", 1, "r", null));
    }

    @Test
    @DisplayName("兑换边：两端不能是同一个物品")
    void edgeRejectsSameEndpoints() {
        assertThrows(IllegalArgumentException.class,
                () -> new VoidWarehouseExchange.Edge("a", "a", 9, "r", null));
    }

    @Test
    @DisplayName("兑换边：至少要有 combine / split 一个方向")
    void edgeRejectsNoDirection() {
        assertThrows(IllegalArgumentException.class,
                () -> new VoidWarehouseExchange.Edge("a", "b", 9, null, null));
    }

    // ------------------------------------------------------------------ 基本规划

    @Test
    @DisplayName("want <= 0：返回空计划而不是 null（调用方不该为此走拒绝分支）")
    void nonPositiveWantIsEmptyPlan() {
        VoidWarehouseExchange.Plan plan = plan("iron_ingot", 0, stock("iron_nugget", 9));
        assertNotNull(plan);
        assertEquals(0, plan.amount().signum());
        assertTrue(plan.isEmpty());
    }

    @Test
    @DisplayName("表里没有的物品：返回 null（调用方据此整次拒绝）")
    void unknownItemIsNull() {
        assertNull(plan("minecraft:not_a_real_item", 1, stock()));
        assertNull(plan("not_a_real_item", 1, stock("not_a_real_item", 99)));
    }

    @Test
    @DisplayName("9 个下级合 1 个上级：只扣下级，目标不进仓库账")
    void combineConsumesLowerTierOnly() {
        Map<String, BigInteger> before = stock("iron_nugget", 9);
        VoidWarehouseExchange.Plan plan = plan("iron_ingot", 1, before);
        assertEquals(bi(1), plan.amount());
        assertEquals(bi(-9), deltaOf(plan, "iron_nugget"));
        // 合成出来的直接给玩家：仓库侧没有 +1
        assertEquals(BigInteger.ZERO, deltaOf(plan, "iron_ingot"));
        assertConserved("铁粒合金锭", plan, before);
    }

    @Test
    @DisplayName("1 个上级拆成 9 个下级：只扣上级")
    void splitConsumesUpperTierOnly() {
        Map<String, BigInteger> before = stock("iron_block", 1);
        VoidWarehouseExchange.Plan plan = plan("iron_ingot", 9, before);
        assertEquals(bi(9), plan.amount());
        assertEquals(bi(-1), deltaOf(plan, "iron_block"));
        assertConserved("铁块拆铁锭", plan, before);
    }

    @Test
    @DisplayName("库存不够：plan 返回 null，绝不给一个「少给点」的计划")
    void insufficientReturnsNull() {
        assertNull(plan("iron_ingot", 1, stock("iron_nugget", 8)));
        assertNull(plan("iron_ingot", 1, stock()));
    }

    @Test
    @DisplayName("negate() 精确回滚：先后执行等于什么都没发生")
    void negateRestoresStockExactly() {
        // 取 18 = 整整 2 块铁块。不要去取 20：那样得拆 3 块（27 个）再退回 7 个零头，
        // 引擎按「取出不该改变仓库构成形态」的口径会直接判不可行（返回 null）。
        Map<String, BigInteger> before = stock("iron_block", 3);
        VoidWarehouseExchange.Plan plan = plan("iron_ingot", 18, before);
        assertNotNull(plan);
        assertEquals(bi(-2), deltaOf(plan, "iron_block"));

        Map<String, BigInteger> after = new HashMap<>(before);
        for (VoidWarehouseExchange.Delta delta : plan.deltas()) {
            after.merge(delta.itemId(), delta.change(), BigInteger::add);
        }
        for (VoidWarehouseExchange.Delta delta : plan.negate().deltas()) {
            after.merge(delta.itemId(), delta.change(), BigInteger::add);
        }
        assertEquals(before, after, "回滚后必须与执行前逐项相同");
    }

    // ------------------------------------------------------------------ isRealConversion

    @Test
    @DisplayName("isRealConversion：纯取现货 = false；真动了别的格 = true")
    void realConversionSemantics() {
        // 兔子皮：仓库里就有，计划只是把它自己取出来 —— 这不是「可合成」
        Map<String, BigInteger> hide = stock("rabbit_hide", 8);
        assertFalse(VoidWarehouseExchange.isRealConversion(plan("rabbit_hide", 8, hide), "rabbit_hide"));

        // 铁粒 → 铁锭：动了别的格
        assertTrue(VoidWarehouseExchange.isRealConversion(
                plan("iron_ingot", 1, stock("iron_nugget", 9)), "iron_ingot"));

        assertFalse(VoidWarehouseExchange.isRealConversion(null, "iron_ingot"));
    }

    // ------------------------------------------------------------------ planMax：跳档与上界

    @Test
    @DisplayName("planMax 结果不超过上限，且真的拿得到")
    void planMaxRespectsLimitAndIsFeasible() {
        Map<String, BigInteger> before = stock("iron_nugget", 1000);
        VoidWarehouseExchange.Plan plan = planMax("iron_ingot", 10, before);
        assertNotNull(plan);
        assertTrue(plan.amount().compareTo(bi(10)) <= 0, "不得超过上限");
        assertTrue(plan.amount().signum() > 0);
        assertConserved("planMax 铁锭", plan, before);
    }

    @Test
    @DisplayName("回归：9 个铜块 / 上限 10 → 给 9（10~17 是一条凑不出的洞）")
    void planMaxStopsAtFeasibleGap() {
        Map<String, BigInteger> before = stock("copper_block", 9);
        assertEquals(bi(9), planMax("copper_ingot", 10, before).amount());
    }

    @Test
    @DisplayName("回归：9 个铜块 / 上限 18 → 给 18（洞之后重新可行）")
    void planMaxResumesAfterGap() {
        Map<String, BigInteger> before = stock("copper_block", 9);
        assertEquals(bi(18), planMax("copper_ingot", 18, before).amount());
    }

    @Test
    @DisplayName("回归：9 个铜块 / 上限 64 → 给 63（拆 7 块，留 2 块，零头为 0）")
    void planMaxDoesNotOverProduce() {
        Map<String, BigInteger> before = stock("copper_block", 9);
        VoidWarehouseExchange.Plan plan = planMax("copper_ingot", 64, before);
        assertEquals(bi(63), plan.amount());
        assertEquals(bi(-7), deltaOf(plan, "copper_block"), "只许拆用得完的整块");
        assertEquals(BigInteger.ZERO, deltaOf(plan, "copper_ingot"), "零头不该退回仓库");
        assertConserved("planMax 63", plan, before);
    }

    @Test
    @DisplayName("planMax 在完全没有货时返回 null（不显示「可兑」）")
    void planMaxIsNullWhenNothing() {
        assertNull(planMax("iron_ingot", 64, stock()));
        assertNull(planMax("iron_ingot", 64, stock("diamond", 1000)));
    }

    // ------------------------------------------------------------------ 表本身

    @Test
    @DisplayName("表是纯函数：同一份边建两次，物品集合完全一致")
    void tableIsDeterministic() {
        VoidWarehouseExchange.Table a = table();
        VoidWarehouseExchange.Table b = table();
        assertEquals(a.items(), b.items());
        assertTrue(a.items().contains("iron_ingot"));
        assertTrue(a.items().contains("bone_meal"));
        assertTrue(a.items().size() >= 80, "表里应有 80+ 个物品，实际 " + a.items().size());
    }

    @Test
    @DisplayName("多原料配方（海晶灯）只在原料齐全时成立")
    void multiRecipeRequiresAllInputs() {
        // 只给海晶碎片、不给海晶棱镜：凑不出海晶灯
        assertNull(plan("sea_lantern", 1, stock("prismarine_shard", 5 * 3)));
        // 原料齐全才成立
        Map<String, BigInteger> full = stock("prismarine_shard", 5 * 3, "prismarine_crystals", 4 * 3);
        VoidWarehouseExchange.Plan plan = plan("sea_lantern", 3, full);
        assertNotNull(plan, "原料齐全是 3 个海晶灯应当成立");
        assertConserved("海晶灯", plan, full);
    }
}
