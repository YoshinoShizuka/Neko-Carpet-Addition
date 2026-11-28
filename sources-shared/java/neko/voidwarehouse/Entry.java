package neko.voidwarehouse;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;

/**
 * 仓库里的一格 = 一种物品 + 一个无上限的数量。
 *
 * <p>{@code template} 的数量恒为 1，只当「长什么样」的样板；真品数量在 {@code amount}。
 * 展示堆叠缓存（带 lore）<b>按语言各存一份</b>（双语版：中文 / 英文玩家看同一个格，
 * tooltip 各是各的语言），数量一变四份一起失效重建。</p>
 */
public final class Entry {
    private final ItemStack template;
    private BigInteger amount;
    private ItemStack displayZh;
    private ItemStack displayEn;
    /** 潜影盒模式下的展示堆叠（操作说明是「交出盒子」那套，与普通模式不是一回事） */
    private ItemStack boxDisplayZh;
    private ItemStack boxDisplayEn;

    Entry(ItemStack template, BigInteger amount) {
        // 只留一份数量为 1 的样板，彻底切断与原堆叠的实例关联（防复制）
        this.template = template.copyWithCount(1);
        this.amount = amount.signum() <= 0 ? BigInteger.ONE : amount;
    }

    /** 样板：数量恒为 1，数据组件完整 */
    public ItemStack template() {
        return this.template;
    }

    /** 真实数量，任意精度 */
    public BigInteger amount() {
        return this.amount;
    }

    /** 该物品一组有多少个（原版上限，16 / 64 / 1，取决于物品本身） */
    public int maxStack() {
        return Math.max(1, this.template.getMaxStackSize());
    }

    /** 累加数量。{@link BigInteger} 没有上限，永远不会溢出、也不会饱和 */
    void add(BigInteger delta) {
        if (delta.signum() <= 0) {
            return;
        }
        this.amount = this.amount.add(delta);
        this.invalidateDisplays();
    }

    void subtract(BigInteger delta) {
        if (delta.signum() <= 0) {
            return;
        }
        this.amount = this.amount.subtract(delta);
        if (this.amount.signum() < 0) {
            this.amount = BigInteger.ZERO;
        }
        this.invalidateDisplays();
    }

    /**
     * 展示缓存全部作废。
     *
     * <p>双语版（方案 B）：缓存按语言各存一份（中文玩家与英文玩家看同一个格，
     * tooltip 各是各的语言），所以一作废就是四份全废 —— 数量一变，
     * 「数量：」行本来就要重写，留着旧语言的也没有意义。</p>
     */
    private void invalidateDisplays() {
        this.displayZh = null;
        this.displayEn = null;
        this.boxDisplayZh = null;
        this.boxDisplayEn = null;
    }

    /** 普通模式的展示堆叠（带数量与操作提示），<b>按语言各缓存一份</b>，复用 */
    public ItemStack display(boolean en) {
        ItemStack cached = en ? this.displayEn : this.displayZh;
        if (cached == null) {
            cached = buildDisplay(this.template, this.amount, false, en);
            if (en) {
                this.displayEn = cached;
            } else {
                this.displayZh = cached;
            }
        }
        return cached;
    }

    /**
     * 潜影盒模式的展示堆叠，<b>按语言各缓存一份</b>，复用。
     *
     * <p>这里<b>不是</b>在普通说明后面追加几行 —— 而是换一套说明：盒模式下
     * 「左键取出 1 个 / 右键取出一整组」<b>根本不成立</b>（左键交出的是一整盒），
     * 留着它们既占地方又误导人。两套说明各自精简，行数都控制在 5 行以内。</p>
     */
    public ItemStack displayInBoxMode(boolean en) {
        ItemStack cached = en ? this.boxDisplayEn : this.boxDisplayZh;
        if (cached == null) {
            cached = buildDisplay(this.template, this.amount, true, en);
            if (en) {
                this.boxDisplayEn = cached;
            } else {
                this.boxDisplayZh = cached;
            }
        }
        return cached;
    }

    /**
     * 造展示堆叠：两种模式共用「数据行」，各自接自己的「操作行」。
     *
     * @param boxMode 潜影盒模式？决定操作行说的是「取出」还是「交出盒子」
     * @param en      看这个格子的玩家客户端语言是不是英语（tooltip 按它取词）
     */
    private static ItemStack buildDisplay(ItemStack template, BigInteger amount, boolean boxMode, boolean en) {
        int max = Math.max(1, template.getMaxStackSize());
        // 格子里永远只画一个：count = 1 时原版不会渲染右下角的数字。
        // 真实数量往往远超一组、甚至到亿级，画在格子里既不合理也会糊到隔壁格，
        // 所以格子只当图标用，真实数量写在下面的 lore 里。
        ItemStack stack = template.copyWithCount(1);
        List<Component> lore = new ArrayList<>(5);

        // ---- 数据行：数量 +（够多时的）盒 / 组 / 个换算 ----
        // 「数量：」标签用浅灰、数字用亮金 —— 分段着色。玩家扫 tooltip 找的是「有多少」，
        // 让数字跳出来、标签退到背景里；整行一个颜色时两者会互相抢视线。
        // 亮金 #FFD700 不在原版 16 色枚举里（GOLD 偏橙），所以走 RGB 重载。
        lore.add(VoidWarehouseText.pair(VoidWarehouseText.tr(en, "数量：", "Count: "), VoidWarehouseText.LABEL_RGB,
                format(amount), VoidWarehouseText.VALUE_RGB));
        String packing = describePacking(amount, max, en);
        if (packing != null) {
            lore.add(VoidWarehouseText.line(packing, VoidWarehouseText.VALUE_RGB));
        }

        // ---- 操作行：两种模式各说各的，绝不混着显示 ----
        // 整行统一青色（ACTION_RGB）：与上面金色的数字行形成明确分层，
        // 一眼分得出「哪行是数据、哪行是能做的事」。
        if (boxMode) {
            int capacity = VoidWarehouseShulker.capacity(template);
            lore.add(VoidWarehouseText.line(
                    VoidWarehouseText.tr(en,
                            "左键：交出 1 盒（" + VoidWarehouseText.count(capacity) + " 个）",
                            "Left-click: hand out 1 box (" + VoidWarehouseText.count(capacity) + " items)"),
                    VoidWarehouseText.ACTION_RGB));
            lore.add(VoidWarehouseText.line(
                    VoidWarehouseText.tr(en, "右键：按数量取货", "Right-click: withdraw by amount"),
                    VoidWarehouseText.ACTION_RGB));
            // 这里原先还有一行，写明装盒要额外消耗多少个潜影壳与箱子（红色）。玩家要求去掉：
            // 物品格是「拿东西」的地方，代价那行挤进来只会让人以为「取这一份要额外掏材料」。
            // 材料账本身没变，说明留在「潜影盒模式」开关那个图标的 tooltip 上（VoidWarehouseNav）。
        } else if (max > 1) {
            lore.add(VoidWarehouseText.line(
                    VoidWarehouseText.tr(en, "左键：取出 " + VoidWarehouseData.LEFT_CLICK_AMOUNT + " 个", "Left-click: take " + VoidWarehouseData.LEFT_CLICK_AMOUNT),
                    VoidWarehouseText.ACTION_RGB));
            // 直接写数字而不是「1 组（64 个）」：玩家真正要读的是「右键给我多少个」，
            // 括号里那个数字和「组」说的是同一件事，绕一道反而更慢。
            lore.add(VoidWarehouseText.line(
                    VoidWarehouseText.tr(en,
                            "右键：取出 " + max + " 个",
                            "Right-click: take " + max),
                    VoidWarehouseText.ACTION_RGB));
        } else {
            // 不可堆叠物品（剑、工具…）左右键都是取 1 个，合成一行说，不重复两遍
            lore.add(VoidWarehouseText.line(
                    VoidWarehouseText.tr(en, "左键 / 右键：取出 1 个", "Left-click / Right-click: take 1"),
                    VoidWarehouseText.ACTION_RGB));
        }

        stack.set(DataComponents.LORE, new ItemLore(lore));
        return stack;
    }

    /**
     * 把总数换算成「X 盒 X 组 X 个」，方便玩家一眼估出要带几个潜影盒出门。
     *
     * <p>换算口径与 {@link VoidWarehouseShulker} 完全一致：
     * <b>1 盒 = 27 格 × 该物品的堆叠上限</b>（圆石 1728、末影珍珠 432），
     * <b>1 组 = 该物品的堆叠上限</b>。所以 5000 个圆石 = 2 盒 24 组 8 个。</p>
     *
     * <p><b>这是精确换算而不是估算，所以不带「≈」</b> —— 加约等于号会让人以为数字不准。</p>
     *
     * <p><b>不足一组时返回 {@code null}</b>（那行就不显示）：库存只有 30 个圆石时
     * 写「0 盒 0 组 30 个」纯属噪音。末尾余数为 0 时也省略那一段，
     * 于是「整盒」显示成「3 盒」而不是「3 盒 0 组 0 个」。</p>
     *
     * <p><b>不可堆叠物品（剑、工具…）特殊处理</b>：它们一组就等于 1 个，写「N 组」
     * 纯属废话，所以只在够一盒（27 个）时才显示，而且只说「几盒 + 几个」，
     * 不出现「组」这一级。</p>
     *
     * <p>全程用 {@link BigInteger} 做除法（{@code divideAndRemainder}），
     * 亿级数量也不会溢出 —— 数量本身是任意精度的，换算不能先把它降级成 long。</p>
     */
    private static String describePacking(BigInteger amount, int max, boolean en) {
        // 门槛：够「一组」才值得换算。不可堆叠物品一组 = 1 个，此时只有「盒」有意义，
        // 所以门槛抬到「一盒」（27 个）。
        BigInteger threshold = BigInteger.valueOf(
                max > 1 ? max : VoidWarehouseShulker.BOX_SLOTS);
        if (amount.compareTo(threshold) < 0) {
            return null;
        }
        BigInteger boxCapacity = BigInteger.valueOf((long) VoidWarehouseShulker.BOX_SLOTS * max);
        BigInteger[] byBox = amount.divideAndRemainder(boxCapacity);
        BigInteger boxes = byBox[0];
        BigInteger stacks = BigInteger.ZERO;
        BigInteger loose = byBox[1];
        if (max > 1) {
            BigInteger[] byStack = loose.divideAndRemainder(BigInteger.valueOf(max));
            stacks = byStack[0];
            loose = byStack[1];
        }
        // 中文「X 盒 Y 组 Z 个」三段连排；英文对应用 "X box(es) Y stacks Z pc"，
        // 单位词用复数含糊化（box(es)/stack(s)）避免为单复数再做一次 BigInteger 比较
        String boxUnit = en ? " box(es) " : " 盒 ";
        String stackUnit = en ? " stack(s) " : " 组 ";
        String looseUnit = en ? " pc" : " 个";
        StringBuilder text = new StringBuilder();
        if (boxes.signum() > 0) {
            text.append(format(boxes)).append(boxUnit);
        }
        if (max > 1 && stacks.signum() > 0) {
            text.append(format(stacks)).append(stackUnit);
        }
        if (loose.signum() > 0) {
            text.append(format(loose)).append(looseUnit);
        }
        return text.toString().trim();
    }

    /** 千分位展示，{@code %,d} 原生支持 BigInteger */
    private static String format(BigInteger amount) {
        return String.format(Locale.ROOT, "%,d", amount);
    }
}
