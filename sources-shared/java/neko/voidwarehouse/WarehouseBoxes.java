package neko.voidwarehouse;

import java.math.BigInteger;

import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 装盒要花什么材料：空盒优先，不够的每盒 {@link VoidWarehouseShulker#SHELL_COST} 潜影壳
 * + {@link VoidWarehouseShulker#CHEST_COST} 箱子现做。
 *
 * <h2>为什么单独一层</h2>
 * <p>装盒不是「取货」的一个分支，而是一笔<b>三阶段的账</b>：规划 → 验 → 扣。
 * 这三步必须看得见彼此 —— 2026-11 那次「外盒白送」就是规划把某个空盒算进了材料、
 * 而扣账时那一格已经被取货取空，差额无人认领，于是盒子白送。
 * 所以它们现在住在一个类里，且 {@link #consumeBoxMaterials} 明确写了「少扣了就补壳箱」。</p>
 *
 * <h2>「预留」是什么意思（本类最容易读错的地方）</h2>
 * <p>潜影壳 / 箱子<b>既是货、又是材料</b>。取货口的顺序是「先验材料 → 取货 → 再扣材料」，
 * 所以验材料时必须把<b>马上就要离库的那批货</b>先刨掉（{@code leaving} / {@code leavingCount}），
 * 否则「整盒容量一次取走」会让材料余额恰好归零，盒子却是实打实交到玩家手上了。</p>
 *
 * <p>三条入口因此分得很清楚：</p>
 * <ul>
 *   <li>{@link #hasBoxMaterials(BoxMaterials)}：<b>不预留</b>，只看库存；</li>
 *   <li>{@link #hasBoxMaterials(BoxMaterials, ItemStack, BigInteger)}：<b>预留</b>，取货口一律用这个；</li>
 *   <li>{@link #maxBoxesUpTo(long)}：<b>不预留</b>，只当上界用；真要决定「给几盒」请用
 *       {@link #maxBoxesUpTo(long, ItemStack)}（二分，见那里的注释）。</li>
 * </ul>
 *
 * <h2>边界</h2>
 * <ul>
 *   <li><b>在这里</b>：空盒计数、材料规划、预留后够不够、最多几盒、按账扣材料；</li>
 *   <li><b>不在这里</b>：真正改库存仍然只走 {@link WarehouseStore} 的门
 *       （{@code entries} / {@code consume} / {@code takeItem}），本类一个库存字段都不碰。</li>
 * </ul>
 */
public final class WarehouseBoxes {

    private static final Logger LOGGER = LoggerFactory.getLogger("carpet_neko_addition/void_warehouse");

    private final VoidWarehouseData data;

    public WarehouseBoxes(VoidWarehouseData data) {
        this.data = data;
    }

    /**
     * 仓库里现在有多少个<b>空潜影盒</b>（各种颜色都算）。
     *
     * <p>空潜影盒是「整盒入库」的（见 {@code unpackShulkerBox}），所以它们各自占一格
     * （不同颜色各一格）。这里把所有空盒的格子数量累加，用于「装盒时优先用空盒」：
     * 有空盒就用空盒装，省下潜影壳和箱子。</p>
     */
    public BigInteger emptyBoxCount() {
        BigInteger total = BigInteger.ZERO;
        for (Entry entry : this.data.entries()) {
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
        for (int i = this.data.entries().size() - 1; i >= 0 && taken < wanted; i--) {
            Entry entry = this.data.entries().get(i);
            if (!VoidWarehouseShulker.isEmptyBox(entry.template())) {
                continue;
            }
            int available = entry.amount().min(BigInteger.valueOf(wanted - taken)).intValue();
            if (available <= 0) {
                continue;
            }
            this.data.consume(entry, BigInteger.valueOf(available));
            taken += available;
        }
        if (taken > 0) {
            this.data.markChanged();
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
        BigInteger have = this.data.amountOf(item);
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
        BigInteger craftable = this.data.amountOf(Items.SHULKER_SHELL)
                .divide(BigInteger.valueOf(VoidWarehouseShulker.SHELL_COST))
                .min(this.data.amountOf(Items.CHEST)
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
        if (plan.shells() > 0 && this.data.amountOf(Items.SHULKER_SHELL)
                .compareTo(BigInteger.valueOf(plan.shells())) < 0) {
            return false;
        }
        return plan.chests() <= 0
                || this.data.amountOf(Items.CHEST).compareTo(BigInteger.valueOf(plan.chests())) >= 0;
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
        if (shells > 0 && !this.data.takeItem(Items.SHULKER_SHELL, shells)) {
            LOGGER.warn("潜影壳不足，{} 个未能扣掉（仓库账目会少扣这点材料）", shells);
        }
        if (chests > 0 && !this.data.takeItem(Items.CHEST, chests)) {
            LOGGER.warn("箱子不足，{} 个未能扣掉（仓库账目会少扣这点材料）", chests);
        }
        return taken;
    }

    /** 一次「装盒」操作的材料账：几个用空盒、剩下要多少潜影壳 / 箱子 */
    public record BoxMaterials(int emptyBoxes, int shells, int chests) {
    }

}
