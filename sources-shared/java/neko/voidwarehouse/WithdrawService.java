package neko.voidwarehouse;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.ChargedProjectiles;
import net.minecraft.world.item.component.ItemContainerContents;

/**
 * 「执行一份账」与「取货」—— {@code VoidWarehouseData#withdraw} 这一族的实现。
 *
 * <h2>为什么单独一层</h2>
 * <p>取货这件事有三条互斥规则叠在一起：① 成品有货就扣成品、①' 干净容器现场装一个、
 * ② 否则按兑换 / 配方扣料。三条规则之间的<b>顺序就是语义</b>（有货绝不兑换），
 * 而它们原来和 2600 行的库存读写挤在一起，读代码时看不出这是一段可以独立推理的流程。</p>
 *
 * <h2>边界</h2>
 * <ul>
 *   <li><b>在这里</b>：规则顺序、交付量 == 扣账量、先全验再全扣、装饰形态的拒绝；</li>
 *   <li><b>不在别处乱写</b>：真正改库存仍然只走 Data 的
 *       {@code consume} / {@code produce} / {@code takeExact} / {@code restore} ——
 *       本类不碰 Data 的任何字段，只调那几扇门。</li>
 * </ul>
 *
 * <p>🔴 {@code payloadOf} 故意不在这里：三个组件流的 API 三版三种叫法，那 20 行留在
 * 版本层（{@link VoidWarehouseData#payloadOf}）才是诚实的。</p>
 */
public final class WithdrawService {

    private final VoidWarehouseData data;

    public WithdrawService(VoidWarehouseData data) {
        this.data = data;
    }

    /**
     * 执行一份兑换计划（{@link VoidWarehouseData#planExchange} 的结果）。
     *
     * <p><b>原子</b>：计划里的每一笔一次性改完，最后只标一次脏。中途不存在「扣了铁粒还没退回铁锭」
     * 这种半截状态 —— 因为计划本身是一份完整的账，没有任何一步需要读仓库的中间状态。</p>
     *
     * <p><b>回滚也走这里</b>：把计划的 {@link VoidWarehouseExchange.Plan#negate()} 再执行一遍，
     * 加减量精确到个位数地反向抵消。背包放不下要退回时就是这么做 ——
     * 不需要重新规划（重新规划时库存已经变了，算出来的账和刚才那一笔未必一样）。</p>
     */
    public void applyExchange(VoidWarehouseExchange.Plan plan) {
        if (plan == null || plan.isEmpty()) {
            return;
        }
        for (VoidWarehouseExchange.Delta delta : plan.deltas()) {
            Item item = VoidWarehouseData.resolveItem(delta.itemId());
            if (item == null) {
                // 启动时已经复核过表，这里正常到不了；真到了也只是跳过这一笔（绝不清零）
                continue;
            }
            BigInteger change = delta.change();
            if (change.signum() > 0) {
                this.data.produce(item, change);
            } else if (change.signum() < 0) {
                Entry entry = this.data.find(new ItemStack(item));
                if (entry != null) {
                    this.data.consume(entry, change.negate());
                }
            }
        }
        this.data.markChanged();
    }

    /**
     * 取出最多 {@code want} 个 {@code sample}：<b>有货就直接扣成品，成品一件都没有时才走兑换</b>。
     *
     * <p>「有货就绝不兑换」在这里是结构性保证：{@link #withdraw} 一进来先看成品库存，
     * 只要 {@code > 0} 就立刻走老路返回，后面那些兑换代码根本不会被执行。
     * 所以玩家不会遇到「明明有铁锭，取的时候却被扣了铁粒」。</p>
     *
     * <p>取不满时按「有多少给多少」返回（不是整次失败）—— 这一条是给界面右键
     * 「取一组」和打印机补货用的，它们要的是「尽量给」。</p>
     *
     * @return 结果对象；取不到任何东西时 {@link Withdrawal#isEmpty()} 为 {@code true}
     */
    public Withdrawal withdraw(ItemStack sample, BigInteger want) {
        if (sample == null || sample.isEmpty() || want == null || want.signum() <= 0) {
            return new Withdrawal(this.data, sample, ItemStack.EMPTY, null);
        }
        int cap = Math.max(1, sample.getMaxStackSize());
        BigInteger limit = want.min(BigInteger.valueOf(cap));

        // ① 成品有货：走老路，绝不兑换
        Entry entry = this.data.find(sample);
        if (entry != null && entry.amount().signum() > 0) {
            int ask = limit.min(BigInteger.valueOf(Integer.MAX_VALUE)).intValue();
            ItemStack taken = this.data.takeStack(sample, ask);
            return new Withdrawal(this.data, sample, taken, null);
        }

        // ①' 仓库里没有「这个形态」，但它是「本体 + 挂着的东西」—— 现场装一个。
        //
        // 为什么必须排在 ② 之前：满装潜影盒、装填好的弩、装了东西的收纳袋，
        // 它们**永远不可能在仓库里是一格**（insert 会把盒子拆成内容物 + 2 壳 + 1 箱，
        // 只有空盒才整盒入库），所以 ① 一定错过。而 ② 要求「配方本里学过潜影盒」——
        // 原版把东西塞进盒子**根本不需要配方**，这个依赖没有任何道理：
        // 2026-11-15 玩家实测，仓库里上百万只空盒 + 上亿件材料，满盒照样一个都出不来，
        // 因为配方本里没有潜影盒那一条（九合一表里也没有潜影盒）。
        //
        // 🔴 带装饰的形态（改名 / 附魔 / 耐久 / 药水 / lore…）**一笔都不做**。
        //
        // 仓库只认 (物品, 数量)，装饰一个都复现不出来：
        //   · 交白板（洁净本体）= 偷偷把玩家的单子换成别的形态；
        //   · 交原样 = 每个 tick 免费复制一份装饰（出料口 20 次/秒）。
        // 两条都是错的，所以这里直接拒绝 —— 玩家要的是「不出来」，不是「出来个像的」。
        // 注意：只在 ① 之后拦（仓库里真有这一形态时，精确匹配原样交还是允许的）。
        if (hasDecoration(sample)) {
            return new Withdrawal(this.data, sample, ItemStack.EMPTY, null);
        }

        // 干净的容器 + 装着实物 → 现场装一个：本体与实物各扣一份。
        // （干净的样本没有实物可挂，压根走不到这里 —— 那是 ② 的普通兑换 / 配方路径。）
        ItemStack clean = shellOf(sample);
        List<ItemStack> attached = VoidWarehouseData.payloadOf(sample);
        if (!attached.isEmpty() && this.data.amountExact(clean).signum() > 0
                && this.hasPayload(attached, 1)) {
            this.data.takeExact(clean, 1);
            this.takePayload(attached, 1);
            return new Withdrawal(this.data, sample, sample.copyWithCount(1), null, attached);
        }

        // ② 成品一件都没有：规则允许时用 9 合 1 兑换 / 按已学配方扣料
        VoidWarehouseExchange.Plan plan = this.data.planExchangeMax(sample, limit);
        if (plan == null || plan.amount().signum() <= 0) {
            return new Withdrawal(this.data, sample, ItemStack.EMPTY, null);
        }
        // 🔴 「收什么价」与「给什么货」必须对上号 —— 照抄 sample 有两种错法，方向相反。
        //
        // 走到这一段的前提就是 find(sample) 没命中 —— 仓库里压根没有「这种形态」，
        // sample 只是调用方手里拿着的一件东西（出料漏斗格子里的标本、界面上的一格图标、
        // 打印机图纸里的一格）。兑换与配方扣料能复现的只有 (物品, 数量)：
        //
        //   · 身上**挂着实物**的（装满的潜影盒 1728 件、装填好的弩、装了东西的收纳袋）：
        //     整份复制 = 盒里那些实物白送。出料漏斗 20 次/秒，这就是 2026-11
        //     玩家实测的「刷物品」；
        //   · 身上**没有实物**的（空盒、改过名的、附魔的）：整份复制 = 把改名与附魔
        //     白送一遍，那部分没有任何材料账可以对，等于凭空复制。
        //
        // 所以按「身上有没有挂着实物」分两种交法：
        //   · 有 → **原样交出那一件**，代价是盒里那些实物也要从仓库里扣（见 takePayload）。
        //     这是玩家要的口径：盒子怎么进漏斗就怎么出，账一分不差；
        //   · 没有 → 交**纯净产物**，与 produce() 的「找零本来就是合成产物，
        //     不可能带附魔或改名」同一条口径。
        //
        // 仓库里真有某种形态时走的是上面 ① 的精确匹配 —— 那条路原样交还，不受影响。
        Item product = VoidWarehouseData.resolveItem(plan.itemId());
        if (product == null) {
            // 解析不出产物就**别执行计划**：扣了料却交不出货，比整次拒绝更坏
            return new Withdrawal(this.data, sample, ItemStack.EMPTY, null);
        }
        int amount = plan.amount().intValue();
        List<ItemStack> payload = VoidWarehouseData.payloadOf(sample);
        this.applyExchange(plan);
        if (payload.isEmpty()) {
            return new Withdrawal(this.data, sample, new ItemStack(product, amount), plan);
        }
        // 盒里的实物按「物品 + 数据组件」逐份扣：装的可能是附魔书、改过名的物品，
        // 只按物品扣会把别人的账算到它头上。扣不出来就整笔退回 ——
        // 交一个空盒出去等于把玩家的盒子吞了，比整次拒绝更坏。
        if (!this.takePayload(payload, amount)) {
            this.applyExchange(plan.negate());
            return new Withdrawal(this.data, sample, ItemStack.EMPTY, null);
        }
        // 原样交出：这份副本身上每一件东西都付过钱了
        return new Withdrawal(this.data, sample, sample.copyWithCount(amount), plan, payload);
    }

    /**
     * <b>只走合成</b>地取出最多 {@code want} 个 {@code sample}：合成页专用
     * （左键 1 个、右键一组、双击 1 个、Shift 一组，全都走这一条）。
     *
     * <h2>为什么不能复用 {@link #withdraw}</h2>
     * <p>{@code withdraw} 的第一条规则是「成品有货就直接扣成品」—— 那条规则对补货、
     * 漏斗、按量取货都是对的（现成的东西没有理由再做一遍），但<b>合成页的左键</b>
     * 语义恰好相反：玩家点的是「可合成 580 个」那一格，要的就是「扣原料、给我新做的」。
     * 复用旧路径会出现「界面写 580、点一下只交 64 个库存、原料一个没动」——
     * 数字与行为对不上（2026-11-20 玩家实测）。所以这里<b>跳过 ① 与 ①'</b>，
     * 也不走 9 合 1，只问 {@code VoidWarehouseData#planCraftedMax}。</p>
     *
     * <h2>为什么不做装饰 / 现场装那两条</h2>
     * <p>合成页条目的样板恒为 {@code new ItemStack(item)}（无数据组件），配方扣料也只能
     * 复现「物品 + 数量」。带装饰的样本一笔都不做，与 {@link #withdraw} 第 ①' 段同一条口径：
     * 交白板是偷换形态，交原样是白送装饰。</p>
     *
     * <p>做不出来（缺料、配方本没学过、规则没开）时返回 {@link Withdrawal#isEmpty()}，
     * 仓库零变化 —— 界面那边是无操作，不会报错也不会扣一半。</p>
     */
    public Withdrawal withdrawCrafted(ItemStack sample, BigInteger want) {
        if (sample == null || sample.isEmpty() || want == null || want.signum() <= 0) {
            return new Withdrawal(this.data, sample, ItemStack.EMPTY, null);
        }
        if (!VoidWarehouseData.craftEnabled() || hasDecoration(sample)) {
            return new Withdrawal(this.data, sample, ItemStack.EMPTY, null);
        }
        int cap = Math.max(1, sample.getMaxStackSize());
        BigInteger limit = want.min(BigInteger.valueOf(cap));
        VoidWarehouseExchange.Plan plan = this.data.planCraftedMax(sample, limit);
        if (plan == null || plan.amount().signum() <= 0) {
            return new Withdrawal(this.data, sample, ItemStack.EMPTY, null);
        }
        Item product = VoidWarehouseData.resolveItem(plan.itemId());
        if (product == null) {
            // 解析不出产物就别执行计划：扣了料却交不出货，比整次拒绝更坏
            return new Withdrawal(this.data, sample, ItemStack.EMPTY, null);
        }
        int amount = plan.amount().intValue();
        this.applyExchange(plan);
        // 合成产物恒为纯净物品（配方只能复现「物品 + 数量」），不带 payload，
        // 所以这里不需要 takePayload 那一套；计划本身已经把原料扣干净了。
        return new Withdrawal(this.data, sample, new ItemStack(product, amount), plan);
    }

    /**
     * 按 {@link VoidWarehouseData#payloadOf} 的结果扣账：{@code units} 份，每份都照单全收。
     *
     * <p><b>先全验、再全扣</b>：扣了圆石才发现附魔书不够，这种半截状态与
     * 「扣了料交不出货」一样不可接受。数量按「物品 + 数据组件」精确匹配
     * （与 {@code VoidWarehouseData#amountExact} / {@code VoidWarehouseData#takeExact} 同一口径）。</p>
     *
     * @param units 要交出几份（潜影盒恒为 1 —— 盒子的堆叠上限就是 1）
     * @return {@code false} = 有一份不够，此时<b>一个字节都没扣</b>
     */
    private boolean takePayload(List<ItemStack> payload, int units) {
        if (!this.hasPayload(payload, units)) {
            return false;
        }
        for (ItemStack part : payload) {
            int need = payloadNeed(part, units)
                    .min(BigInteger.valueOf(Integer.MAX_VALUE)).intValue();
            this.data.takeExact(part, need);
        }
        return true;
    }

    /**
     * 只验不扣：{@code units} 份里每一份实物都够吗。
     *
     * <p>抽出来是因为 ①' 段要「先验壳体、再验实物、两样都够才一起扣」——
     * 先扣壳体再发现实物不够，就会留下一笔扣了壳却没交货的死账。</p>
     */
    private boolean hasPayload(List<ItemStack> payload, int units) {
        if (units <= 0 || payload.isEmpty()) {
            return false;
        }
        for (ItemStack part : payload) {
            if (this.data.amountExact(part).compareTo(payloadNeed(part, units)) < 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * 这个形态身上是不是挂着「仓库复现不出来」的东西。
     *
     * <p>判据很直白：把<b>装着的东西</b>（{@code CONTAINER} /
     * {@code CHARGED_PROJECTILES} / {@code BUNDLE_CONTENTS}）全部摘掉之后，
     * 还和洁净本体不一致吗 —— 不一致就说明剩下的都是装饰（改名、附魔、耐久、
     * 药水、lore…），而装饰没有材料账可对。</p>
     *
     * <p>干净的满盒<b>不算</b>：它唯一的差异就是那条容器组件，摘掉之后与本体逐字节相同。</p>
     */
    private static boolean hasDecoration(ItemStack sample) {
        if (sample == null || sample.isEmpty()) {
            return false;
        }
        ItemStack bare = stripContents(sample.copy());
        bare.setCount(1);
        ItemStack base = stripContents(shellOf(sample));
        return !ItemStack.isSameItemSameComponents(bare, base);
    }

    /**
     * 把「装着的东西」全部摘掉 —— {@code CONTAINER} / {@code CHARGED_PROJECTILES} /
     * {@code BUNDLE_CONTENTS}。
     *
     * <p>🔴 <b>空容器组件也要摘</b>：26.x 里潜影盒的默认组件表本来就带一个空的
     * {@code CONTAINER}，所以「摘掉容器的满盒」与「新建的空盒」永远不相等 ——
     * 两个都摘掉之后才比得出「装饰」。</p>
     */
    private static ItemStack stripContents(ItemStack stack) {
        stack.remove(DataComponents.CONTAINER);
        stack.remove(DataComponents.CHARGED_PROJECTILES);
        stack.remove(DataComponents.BUNDLE_CONTENTS);
        return stack;
    }

    /**
     * 这件东西「本体」的洁净形态：同一个物品、零组件、1 个。
     *
     * <p>满装潜影盒的本体就是那只空盒（颜色由物品本身决定），装填好的弩就是那把空弩。
     * 用 {@code new ItemStack(item, 1)} 而不是「copy 一份再去掉某个组件」，是为了把
     * 改名 / 附魔 / 耐久 / 空容器组件这些<b>没有材料账可对</b>的东西一次抹干净 ——
     * 与兑换交纯净产物是同一条口径。</p>
     */
    static ItemStack shellOf(ItemStack sample) {
        if (sample == null || sample.isEmpty()) {
            return ItemStack.EMPTY;
        }
        return new ItemStack(sample.getItem(), 1);
    }

    /** {@code units} 份里，某一份实物一共要多少个 */
    private static BigInteger payloadNeed(ItemStack part, int units) {
        return BigInteger.valueOf(part.getCount()).multiply(BigInteger.valueOf(units));
    }
}
