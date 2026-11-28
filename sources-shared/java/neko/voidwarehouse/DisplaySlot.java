package neko.voidwarehouse;

import net.minecraft.world.item.ItemStack;

/**
 * 一个展示格背后的东西：真实库存格、可兑虚拟条目、或空。
 *
 * <p>三种形态打平成一个类型，是因为界面层的 45 个格子要一起渲染、一起响应点击，
 * 分成两条并行的映射（真实一套、虚拟一套）会让「第几格是谁」这件事出现两个真相。</p>
 */
public final class DisplaySlot {
    private static final DisplaySlot EMPTY = new DisplaySlot(-1, null, null);

    private final int realIndex;
    private final Entry entry;
    private final ExchangeOffer offer;

    private DisplaySlot(int realIndex, Entry entry, ExchangeOffer offer) {
        this.realIndex = realIndex;
        this.entry = entry;
        this.offer = offer;
    }

    /** 空的展示格 */
    public static DisplaySlot empty() {
        return EMPTY;
    }

    /** 真实库存格（{@code realIndex} = 它在 {@code entries} 里的下标；-1 表示「只认对象」） */
    public static DisplaySlot ofEntry(Entry entry, int realIndex) {
        return entry == null ? EMPTY : new DisplaySlot(realIndex, entry, null);
    }

    /** 「可兑 / 可合成」虚拟条目（只出现在合成页） */
    public static DisplaySlot ofOffer(ExchangeOffer offer) {
        return offer == null ? EMPTY : new DisplaySlot(-1, null, offer);
    }

    /** 这个是空的吗 */
    public boolean isEmpty() {
        return this.entry == null && this.offer == null;
    }

    /** 这是「可兑」虚拟条目吗 */
    public boolean isExchange() {
        return this.offer != null;
    }

    /** 真实格在 {@code entries} 里的下标；虚拟条目与空格都是 {@code -1} */
    public int realIndex() {
        return this.realIndex;
    }

    /** 真实库存格；虚拟条目与空格返回 {@code null} */
    public Entry entry() {
        return this.entry;
    }

    /** 可兑条目；真实格与空格返回 {@code null} */
    public ExchangeOffer offer() {
        return this.offer;
    }

    /** 这一格的样板堆叠（真实格给库存样板、虚拟条目给那件物品），空格返回 {@link ItemStack#EMPTY} */
    public ItemStack template() {
        if (this.entry != null) {
            return this.entry.template();
        }
        return this.offer == null ? ItemStack.EMPTY : this.offer.template();
    }
}
