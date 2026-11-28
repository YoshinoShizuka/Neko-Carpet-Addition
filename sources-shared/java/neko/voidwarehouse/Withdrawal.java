package neko.voidwarehouse;

import java.math.BigInteger;
import java.util.List;

import net.minecraft.world.item.ItemStack;

/**
 * 一次「从仓库取出若干个」的结果，并且<b>可以精确撤销</b>。
 *
 * <h2>为什么要一个专门的类型</h2>
 * <p>「取出」在界面 / 打印机 / 漏斗三条路上都必须是 all-or-nothing：
 * 先把东西挪进背包，挪不下就<b>一点都不能扣</b>。历史上这件事靠
 * {@code take(...)} 之后再来一句 {@link VoidWarehouseData#restore}，
 * 之所以成立，是因为扣的和退的<b>是同一种物品</b>，加回去就完事了。</p>
 *
 * <p>9 合 1 兑换打破了这个前提：那次操作可能扣了 9 个铁粒、还退回了 8 个铁锭，
 * 是<b>一笔多物品的账</b>。想撤销，唯一的正确做法是把整笔账反向执行一遍
 * （{@link VoidWarehouseExchange.Plan#negate()}），再按真正放进背包的数量重新规划一次 ——
 * 而不是去猜「该退回哪个物品多少个」。</p>
 *
 * <h2>两条路互斥</h2>
 * <ul>
 *   <li>{@link #viaExchange()} 为 {@code false}：走的是老路，直接扣成品，
 *       撤销就是 {@link VoidWarehouseData#restore}；</li>
 *   <li>{@link #viaExchange()} 为 {@code true}：走的是兑换，撤销就是「反向执行 + 重做
 *       实际用掉的那部分」。<b>成品有货时绝不会走到这条</b>（见 {@link #withdraw}）。</li>
 * </ul>
 */
public final class Withdrawal {
    private final VoidWarehouseData data;
    private final ItemStack sample;
    private final ItemStack stack;
    private final VoidWarehouseExchange.Plan plan;
    /** 原样交出时替「盒里那些实物」付过的账（<b>单份</b>；同一件物品已合并计数） */
    private final List<ItemStack> payload;

    Withdrawal(VoidWarehouseData data, ItemStack sample, ItemStack stack,
               VoidWarehouseExchange.Plan plan) {
        this(data, sample, stack, plan, List.of());
    }

    Withdrawal(VoidWarehouseData data, ItemStack sample, ItemStack stack,
               VoidWarehouseExchange.Plan plan, List<ItemStack> payload) {
        this.data = data;
        this.sample = sample;
        this.stack = stack;
        this.plan = plan;
        this.payload = payload == null ? List.of() : payload;
    }

    /** 一件都没取到 */
    public boolean isEmpty() {
        return this.stack.isEmpty();
    }

    /** 实际取出了多少个 */
    public int taken() {
        return this.stack.getCount();
    }

    /** 取出的堆叠（带完整数据组件，可直接塞进背包 / 漏斗） */
    public ItemStack stack() {
        return this.stack;
    }

    /** 这次是通过 9 合 1 兑换拿到的吗 */
    public boolean viaExchange() {
        return this.plan != null;
    }

    /**
     * 把「没真正用出去的那部分」还回仓库。
     *
     * @param kept 真正放进了背包 / 漏斗的数量（{@code 0} = 整笔撤销）
     */
    public void returnUnplaced(int kept) {
        int keep = Math.max(0, Math.min(kept, this.stack.getCount()));
        int back = this.stack.getCount() - keep;
        if (back <= 0 || this.sample == null) {
            return;
        }
        if (this.plan == null) {
            if (this.payload.isEmpty()) {
                // 直接扣成品那条：把剩下的原样放回去（归还语义，不受任何筛选规则影响）
                this.data.restore(this.sample.copyWithCount(back));
                return;
            }
            // ①' 现场装的那条：本体与盒内实物是**分开付过钱**的，必须分开退。
            // 少了这一步，下游一拒收就整盒消失（而那只空壳的账已经扣掉了）。
            this.data.restore(VoidWarehouseData.shellOf(this.sample).copyWithCount(back));
            for (ItemStack part : this.payload) {
                long n = (long) part.getCount() * back;
                if (n > 0) {
                    this.data.restore(part.copyWithCount((int) Math.min(Integer.MAX_VALUE, n)));
                }
            }
            return;
        }
        // 兑换那条：先把整笔账反向执行（此时仓库回到取货前的状态），
        // 再按「真正用掉的 keep 个」重新规划并执行一次。
        // 库存完全相同 ⇒ 规划是确定性的 ⇒ 重新算出来的账和刚才那笔一字不差。
        this.data.applyExchange(this.plan.negate());
        // 🔴 原样交出的那笔还要把盒里的实物一起退回去：那是按件付过钱的。
        // 少了这一步，下游一拒收就凭空少掉一整盒东西（而外盒的材料却退了回来）。
        // 放在反向执行之后：一个是纯净物品的加减，一个是带组件的归还，互不影响，
        // 但先退大账、再退零头，读起来不会让人误以为实物是从兑换计划里出来的。
        for (ItemStack part : this.payload) {
            long n = (long) part.getCount() * back;
            if (n > 0) {
                this.data.restore(part.copyWithCount((int) Math.min(Integer.MAX_VALUE, n)));
            }
        }
        if (keep <= 0) {
            return;
        }
        VoidWarehouseExchange.Plan redo =
                this.data.planExchange(this.sample, BigInteger.valueOf(keep));
        if (redo == null) {
            // 理论上不可能（刚才的规划连更大的量都能满足）。真出现了也绝不凭空补货：
            // 宁可少给玩家 keep 个，也不让仓库的账对不上。
            return;
        }
        this.data.applyExchange(redo);
    }
}
