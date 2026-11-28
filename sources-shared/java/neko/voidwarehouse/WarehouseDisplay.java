package neko.voidwarehouse;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;

/**
 * 「可兑 / 可合成条目」这一格<b>长什么样</b>：显示名、lore（账单、一次能拿多少、缺料）、
 * 盒模式那一套操作行。
 *
 * <h2>为什么单独一层</h2>
 * <p>这里全是<b>纯函数</b>：只吃 {@link ExchangeOffer} 与几个开关，只吐 {@link ItemStack}，
 * 一个状态都不碰、一个库存都不查（要库存的地方由调用方算好传进来，见
 * {@link #buildCatalogDisplay} 的 {@code inStock}）。它原来和 2200 行的库存逻辑挤在一个类里，
 * 但读它的时机永远是「渲染一格」，与「扣多少账」毫无关系。</p>
 *
 * <h2>边界</h2>
 * <ul>
 *   <li><b>在这里</b>：文案与数字怎么摆 —— 动词（合成 / 拆出）、账单行、缺料行、
 *       一次能拿多少、盒模式操作行；</li>
 *   <li><b>不在这里</b>：展示序（{@link WarehouseDisplayOrder}，要同时看库存与可兑表）、
 *       数量的真值（恒取 {@link ExchangeOffer} 里规划器算出来的数，不许自己乘）。</li>
 * </ul>
 *
 * <p>🔴 <b>所有数量都来自 offer</b>：无论「右键：兑换 64 个」还是「交出 1 盒（N 个）」，
 * 数字都不许在本类里现算 —— {@code min(堆叠上限, 可兑数量)} 这类算式在「仓库里只有上级」时
 * 会高估（9 个铜块时它给 64，实际只能给 63）。界面写出一个做不到的数，跟可兑数量写死一样，
 * 都属于「凭空常数」。</p>
 */
public final class WarehouseDisplay {

    private WarehouseDisplay() {
    }
    public static ItemStack buildExchangeDisplay(ExchangeOffer offer, boolean boxMode, boolean en) {
        // 两类虚拟条目共用这一套渲染，只有「动词」和「角标」不同 —— 其余（数量、账单、
        // 一次能拿多少、盒模式那一套）逐字相同，所以不复制一份方法，只把词换掉。
        // 「兑换」说的是仓库替你做了一次换算，「合成」说的是仓库替你摆了合成格，
        // 对玩家来说这一步的差别就在于「用的是哪套规则」，角标承担这个信息。
        String verb = offer.craft() ? VoidWarehouseText.tr(en, "合成", "craft")
                : VoidWarehouseText.tr(en, "兑换", "exchange");
        String tag = offer.craft() ? VoidWarehouseText.tr(en, "（可合成）", " (craftable)")
                : VoidWarehouseText.tr(en, "（可兑）", " (exch.)");

        ItemStack stack = offer.template().copyWithCount(1);
        stack.set(DataComponents.CUSTOM_NAME,
                VoidWarehouseText.tinted(offer.template().getHoverName(), VoidWarehouseText.FACT)
                        .append(VoidWarehouseText.line(tag, VoidWarehouseText.FACT)));

        List<Component> lore = new ArrayList<>(4);
        lore.addAll(exchangeSummary(offer, en));

        // 操作行：与普通格一样的说法，口径统一（盒模式下就换成盒模式那一套）
        if (boxMode) {
            // 盒里实际能装多少：同样来自规划器（offer.boxed），不是「容量」也不是
            // 「min(可兑数量, 容量)」。可兑数量可能远超一盒（上限由库存推出来，不是固定值），
            // 所以这里必须写「实际装进去的个数」。
            long packed = offer.boxed().longValue();
            lore.add(VoidWarehouseText.line(en
                    ? "Left-click: hand out 1 box (" + VoidWarehouseText.count(packed) + " items)"
                    : "左键：交出 1 盒（" + VoidWarehouseText.count(packed) + " 个）",
                    VoidWarehouseText.ACTION_RGB));
            lore.add(VoidWarehouseText.line(
                    VoidWarehouseText.tr(en, "右键：按数量取货", "Right-click: withdraw by amount"),
                    VoidWarehouseText.ACTION_RGB));
        } else {
            // 普通模式的两行（左键 1 个 / 右键一组）与合成页<b>同一份实现</b>：
            // 以前这里另抄了一遍，2026-11-21 改口径时就得改两处 —— 现在只剩一处。
            normalActionLines(lore, offer, verb, en);
        }
        lore.add(VoidWarehouseText.line(offer.craft()
                ? VoidWarehouseText.tr(en, "仓库里没有这种物品，靠已学会的配方扣原料取出",
                "Not in stock: taken by consuming ingredients of a known recipe")
                : VoidWarehouseText.tr(en, "仓库里没有这种物品，靠合成兑换取出",
                "Not in stock: taken via crafting exchange"),
                VoidWarehouseText.NOTE));

        stack.set(DataComponents.LORE, new ItemLore(lore));
        return stack;
    }

    /**
     * 普通模式的操作行：<b>左键 1 个、右键一组</b> —— 合成页与仓库页共用这一份。
     *
     * <p>「一组」不写死 64：一次到底能拿多少必须问规划器（{@link ExchangeOffer#bulk()}）。
     * 仓库里只有 9 个铁粒时它给 1（此时左右键结果相同，合成一行说；
     * 分开写两行「左键 1 个 / 右键 1 个」只会占地方），只有上级可拆时它给 63
     * （拆 7 块正好 63；要 64 就得拆 8 块、仓库里留下零头）。
     * 照抄 {@code min(堆叠上限, 可兑数量)} 会在这些情况下高估 —— 那是 1.0.15 修过的老毛病。</p>
     */
    private static void normalActionLines(List<Component> lore, ExchangeOffer offer, String verb, boolean en) {
        int max = Math.max(1, offer.template().getMaxStackSize());
        long bulk = offer.bulk().longValue();
        if (bulk <= 1) {
            // 这一格一共只兑得出 1 个：左右键结果相同，合并一行说，别让人以为右键能多拿。
            lore.add(VoidWarehouseText.line(
                    VoidWarehouseText.tr(en, "左键 / 右键：" + verb + " 1 个",
                            "Left-click / Right-click: " + verb + " 1"),
                    VoidWarehouseText.ACTION_RGB));
            return;
        }
        lore.add(VoidWarehouseText.line(
                VoidWarehouseText.tr(en, "左键：" + verb + " " + VoidWarehouseData.LEFT_CLICK_AMOUNT + " 个",
                        "Left-click: " + verb + " " + VoidWarehouseData.LEFT_CLICK_AMOUNT),
                VoidWarehouseText.ACTION_RGB));
        if (bulk >= max) {
            lore.add(VoidWarehouseText.line(
                    VoidWarehouseText.tr(en, "右键：" + verb + " " + max + " 个",
                            "Right-click: " + verb + " " + max),
                    VoidWarehouseText.ACTION_RGB));
        } else if (bulk >= offer.obtainable().longValue()) {
            // 仓库里一共就这么多可兑 —— 一次就能全拿走
            lore.add(VoidWarehouseText.line(en
                    ? "Right-click: " + verb + " " + VoidWarehouseText.count(bulk)
                    + " (as many as " + (offer.craft() ? "craftable" : "available") + ")"
                    : "右键：" + verb + " " + VoidWarehouseText.count(bulk)
                    + " 个（最多" + (offer.craft() ? "做得出" : "兑得出") + "这么多）",
                    VoidWarehouseText.ACTION_RGB));
        } else {
            // 仓库里能兑更多，但一次取不到一组 —— 因为上级只能按整块拆
            lore.add(VoidWarehouseText.line(en
                    ? "Right-click: " + verb + " " + VoidWarehouseText.count(bulk)
                    + " (whole blocks only, no leftovers)"
                    : "右键：" + verb + " " + VoidWarehouseText.count(bulk)
                    + " 个（按整块拆，不留零头）",
                    VoidWarehouseText.ACTION_RGB));
        }
    }

    /**
     * <b>合成页</b>专用的渲染：同一个「可兑 / 可合成」条目，动作行换成合成页那一套。
     *
     * <p>与 {@link #buildExchangeDisplay} 的差别只有一处：不再写「仓库里没有这种物品」
     * 那一行 —— 合成页的内容<b>与存量无关</b>，很多条目现在仓库里就有，照抄那句话会是假的。</p>
     *
     * <p><b>取货数量两边完全一致</b>：左键 1 个、右键一组、Shift 一组、盒模式一盒（右键改输入数量）。
     * 曾经这里左键写「一组」，于是同一个动作在仓库页给 1 个、在合成页给 64 个 ——
     * 数量不该跟着页签变（2026-11-20 明确要求）；「一组」这个量挪到右键才合理，
     * 因为仓库页的右键本来就是取一组（2026-11-21 玩家指出）。</p>
     *
     * <p>数量、账单仍然全部来自 {@link #exchangeSummary} 与 {@code offer.obtainable()} /
     * {@code offer.boxed()}（规划器算出来的真值），没有在这里重新推一遍算式。</p>
     */
    public static ItemStack buildCatalogDisplay(ExchangeOffer offer, boolean boxMode, long inStock, boolean en) {
        String verb = offer.craft() ? VoidWarehouseText.tr(en, "合成", "craft")
                : VoidWarehouseText.tr(en, "兑换", "exchange");
        // 做不出来的条目：角标直接写「缺料」并且用红色 —— 名字那一行是玩家扫列表时
        // 唯一一定会读到的位置，缺料信息不能只藏在 tooltip 的第二屏。
        boolean craftable = offer.obtainable().signum() > 0;
        String tag = !craftable
                ? VoidWarehouseText.tr(en, "（缺料）", " (missing)")
                : (offer.craft() ? VoidWarehouseText.tr(en, "（可合成）", " (craftable)")
                : VoidWarehouseText.tr(en, "（可兑）", " (exch.)"));
        ChatFormatting tagColor = craftable ? VoidWarehouseText.FACT : VoidWarehouseText.COST;

        ItemStack stack = offer.template().copyWithCount(1);
        stack.set(DataComponents.CUSTOM_NAME,
                VoidWarehouseText.tinted(offer.template().getHoverName(), tagColor)
                        .append(VoidWarehouseText.line(tag, tagColor)));

        List<Component> lore = new ArrayList<>(6);
        lore.addAll(exchangeSummary(offer, en));

        if (!craftable) {
            // 0 个的时候「左键：合成 0 个」是无意义的噪音，还会让人以为点了能拿到东西。
            // 换成一句下一步该做什么 —— 缺料清单就在上面几行，标红的那几项就是答案。
            lore.add(VoidWarehouseText.line(
                    VoidWarehouseText.tr(en,
                            "凑齐上面标红的原料后，左键即可合成",
                            "Gather the red ingredients above, then left-click to craft"),
                    VoidWarehouseText.NOTE));
        } else if (boxMode) {
            lore.add(VoidWarehouseText.line(en
                            ? "Left-click: hand out 1 box (" + VoidWarehouseText.count(offer.boxed()) + " items)"
                            : "左键：交出 1 盒（" + VoidWarehouseText.count(offer.boxed()) + " 个）",
                    VoidWarehouseText.ACTION_RGB));
            // 盒模式的右键仍是「输入数量」：一盒一盒拿太粗，玩家常常只差几百个。
            lore.add(VoidWarehouseText.line(
                    VoidWarehouseText.tr(en, "右键：按数量取货", "Right-click: withdraw by amount"),
                    VoidWarehouseText.ACTION_RGB));
        } else {
            // 🔴 普通模式：<b>左键 1 个、右键一组</b>（2026-11-21 玩家要求）。
            //    这里不许再写「按数量取货」：同一页两套口径，玩家点右键会被界面骗去输数字。
            normalActionLines(lore, offer, verb, en);
        }
        // 仓库里真有这个物品时补一行存量：合成页列的是「还能做多少」，
        // 不写清「现在已经有多少」，玩家会以为手里那些凭空没了。
        // 存量由调用方（界面容器）从仓库读，静态方法这里不碰数据实例。
        if (inStock > 0) {
            lore.add(VoidWarehouseText.line(en
                            ? "Already stored: " + VoidWarehouseText.count(BigInteger.valueOf(inStock))
                            : "仓库已有 " + VoidWarehouseText.count(BigInteger.valueOf(inStock)),
                    VoidWarehouseText.VALUE));
        }
        stack.set(DataComponents.LORE, new ItemLore(lore));
        return stack;
    }

    /**
     * 账目本体。只有一项原料时是一句话 —— {@code 可合成 2 个，用 绿宝石 18 个} /
     * {@code 可拆出 9 个，拆 铁块 1 个}；两项以上转清单，见下方「两种排法」。
     *
     * <p>配色与聊天提示同一套：<b>无关紧要的文字灰、关键数字亮绿</b>。
     * 「哪个是要拿的量、哪个是要付的量」靠紧挨着的词就能读出来。</p>
     *
     * <h2>两种排法：一项写完，多项成清单</h2>
     * <p>原版 tooltip <b>不会自动折行</b> —— 一行有多长，框就撑多宽，撑出屏幕的部分直接被裁掉。
     * 配方扣料的账目动辄六七种原料（灰色地毯那种：线 / 骨粉 / 凋灵玫瑰 / 白色羊毛 / 黑色染料 /
     * 白色染料 / 骨头），拼成一行一百多个半角宽，右边必然看不见。所以按项数分两种排法：</p>
     * <pre>
     *   一项：可合成 2 个，用 绿宝石 18 个          ← 一句话写完，不为一项摆个清单
     *
     *   多项：可合成 3,708 个                      ← 首行只写「能拿多少」
     *         - 线 9,136 个                        ← 一项一行，横向永远不会出界
     *         - 骨粉 2 个
     *         - 凋灵玫瑰 1,154 个
     * </pre>
     *
     * <p><b>为什么不是「能兑几个」+「消耗什么」两行</b>：玩家反馈过那是<b>双排冗余</b>
     * —— 两行说的是同一件事，分成两行反而要来回对数字。清单不是那个东西：首行只有
     * 「能拿多少」，下面每行是<b>一项原料</b>，逐项左对齐，扫一眼就能把账对上。</p>
     *
     * <p><b>拆零场景用「拆 / 找回」分组</b>（{@code - 拆 铁块 1 个} / {@code - 找回 铁锭 8 个}）：
     * 一进一出写在同一套缩进里，不用回头读第一句就知道哪行是掏出去的、哪行是找回来的。</p>
     *
     * <p><b>账目里一项都解析不出来</b>时只留「可合成 N 个」，不留孤零零的「，用 」。</p>
     */
    private static List<Component> exchangeSummary(ExchangeOffer offer, boolean en) {
        // 做不出来的配方条目：首行说明状态，下面列完整原料清单，缺料的行整行红色。
        // 这条路不参与「可合成 N 个」的排版 —— 0 个写出来只会让人以为界面坏了。
        if (offer.obtainable().signum() <= 0) {
            return shortfallSummary(offer, en);
        }
        boolean split = splitsFromAbove(offer);
        List<MutableComponent> costs = ledgerChunks(offer, true, en);
        List<MutableComponent> refunds = ledgerChunks(offer, false, en);

        MutableComponent head = VoidWarehouseText.body(split
                ? VoidWarehouseText.tr(en, "可拆出 ", "Uncraftable now: ")
                : VoidWarehouseText.tr(en, "可合成 ", "Craftable now: "));
        head.append(VoidWarehouseText.key(VoidWarehouseText.count(offer.obtainable())));
        head.append(VoidWarehouseText.body(en ? " pc" : " 个"));

        List<Component> lines = new ArrayList<>(costs.size() + refunds.size() + 1);
        int total = costs.size() + refunds.size();
        if (total == 0) {
            lines.add(head);
            return lines;
        }
        if (total == 1) {
            // 只有一项：仍然一句话写完 —— 为一项摆个清单，只是把同一句话拆成两行
            String tag = !costs.isEmpty()
                    ? (split ? VoidWarehouseText.tr(en, "，拆 ", ", uncraft ")
                            : VoidWarehouseText.tr(en, "，用 ", ", using "))
                    : VoidWarehouseText.tr(en, "，找回 ", ", refunds ");
            head.append(VoidWarehouseText.body(tag)).append(costs.isEmpty() ? refunds.get(0) : costs.get(0));
            lines.add(head);
            return lines;
        }
        // 两项以上：一项一行
        lines.add(head);
        String costTag = split ? VoidWarehouseText.tr(en, "拆 ", "uncraft ") : "";
        for (MutableComponent chunk : costs) {
            lines.add(ledgerLine(costTag, chunk));
        }
        String refundTag = VoidWarehouseText.tr(en, "找回 ", "refund ");
        for (MutableComponent chunk : refunds) {
            lines.add(ledgerLine(refundTag, chunk));
        }
        return lines;
    }

    /**
     * 「现在做不出」条目的账目：首行说明状态，下面逐行列出这条配方要什么，
     * <b>仓库给不出的那几行整行标红</b>，并在行尾写出还差多少。
     *
     * <h2>为什么不是「只列缺的那几项」</h2>
     * <p>玩家问的是「为什么做不出」。只列缺的三项，他不知道这条配方本来还要什么，
     * 也不知道差的量占总需求多少；列全量、把缺的标红，一眼就能分清
     * 「我有大半、只差一点」和「我什么都没有」。这也是玩家明确要求的形态：
     * <b>缺料的那一行红色高亮</b>，而不是把缺料单独抽出来。</p>
     *
     * <h2>数量口径</h2>
     * <p>{@code need} 是「做<b>一次</b>」的总需求（中间产物已经按库存展开成叶子）。
     * 缺料量是其中仓库现库存不够的那部分，两者都由同一个模拟器给出
     * （见 {@code VoidWarehouseRecipes#shortfall}），不存在第二个算法。</p>
     */
    private static List<Component> shortfallSummary(ExchangeOffer offer, boolean en) {
        List<Component> lines = new ArrayList<>(8);
        lines.add(VoidWarehouseText.line(
                VoidWarehouseText.tr(en, "缺少原料，暂时做不出", "Missing ingredients — cannot craft yet"),
                VoidWarehouseText.COST));
        VoidWarehouseRecipes.Shortfall shortfall = offer.shortfall();
        if (shortfall == null || shortfall.need().isEmpty()) {
            // 连诊断都拿不到（理论上走不到）：至少把状态说清楚，不留一条空清单。
            return lines;
        }
        for (Map.Entry<String, BigInteger> entry : shortfall.need().entrySet()) {
            Item item = VoidWarehouseData.resolveItem(entry.getKey());
            if (item == null) {
                continue;
            }
            BigInteger lacking = shortfall.missing().getOrDefault(entry.getKey(), BigInteger.ZERO);
            Component name = new ItemStack(item).getHoverName();
            String amount = VoidWarehouseText.count(entry.getValue());
            if (lacking.signum() > 0) {
                // 整行红：标签、物品名、需求数量、差额全都用 COST 语义色。
                // 数量也在这里退成红色（而不是保留亮金）—— 这一行要传达的是「不够」，
                // 混两种颜色会让玩家以为只有数字部分是问题。
                lines.add(VoidWarehouseText.tinted(Component.literal("- "), VoidWarehouseText.COST)
                        .append(VoidWarehouseText.tinted(name, VoidWarehouseText.COST))
                        .append(VoidWarehouseText.tinted(
                                Component.literal(" " + amount + VoidWarehouseText.tr(en, " 个", " pc")
                                        + VoidWarehouseText.tr(en,
                                        "（缺 " + VoidWarehouseText.count(lacking) + " 个）",
                                        " (short " + VoidWarehouseText.count(lacking) + ")")),
                                VoidWarehouseText.COST)));
            } else {
                MutableComponent line = VoidWarehouseText.body("- ");
                line.append(VoidWarehouseText.body(name));
                line.append(VoidWarehouseText.body(" "));
                line.append(VoidWarehouseText.key(amount));
                line.append(VoidWarehouseText.body(en ? " pc" : " 个"));
                lines.add(line);
            }
        }
        return lines;
    }

    /** 清单里的一行：{@code - [标签] 物品 数量 个}（标签只有拆零场景才有） */
    private static Component ledgerLine(String tag, MutableComponent chunk) {
        MutableComponent line = VoidWarehouseText.body("- " + tag);
        line.append(chunk);
        return line;
    }

    /**
     * 把账目拆成一项一块：{@code 线 9,136 个}。只拆不排，排版交给
     * {@link #exchangeSummary(ExchangeOffer, boolean)}。
     *
     * <p>必须走 {@link #resolveItem}：账单里可能混着配方本那套「带命名空间的 id」
     * （配方扣料的条目就是这样），直接喂给 9 合 1 的解析器会拼出非法标识。
     * 解析不出来的项直接跳过 —— 宁可少写一项，也不能在 tooltip 里塞一坨非法字符。</p>
     *
     * <p>物品名保持成组件（{@code getHoverName()}），<b>不 {@code getString()}</b> ——
     * 否则专用服务器上会解析成英文名（见 {@link VoidWarehouseText#tinted(Component, ChatFormatting)}）。</p>
     */
    private static List<MutableComponent> ledgerChunks(ExchangeOffer offer, boolean negatives, boolean en) {
        List<MutableComponent> chunks = new ArrayList<>(4);
        for (VoidWarehouseExchange.Delta delta : offer.totalCost()) {
            if (negatives != (delta.change().signum() < 0)) {
                continue;
            }
            Item item = VoidWarehouseData.resolveItem(delta.itemId());
            if (item == null) {
                continue;
            }
            MutableComponent chunk = Component.empty();
            chunk.append(VoidWarehouseText.body(new ItemStack(item).getHoverName()));
            chunk.append(VoidWarehouseText.body(" "));
            chunk.append(VoidWarehouseText.key(VoidWarehouseText.count(delta.change().abs())));
            chunk.append(VoidWarehouseText.body(en ? " pc" : " 个"));
            chunks.add(chunk);
        }
        return chunks;
    }

    /**
     * 这份账目是「拆上级找零」还是「向上合成」？
     *
     * <p>判据是<b>被扣走的物品在兑换表里的价值</b>（{@code 9 个下级 = 1 个上级} 那个价值）：
     * 比目标物品值钱 = 拆零，比目标便宜 = 合成。只要被扣的里面有一个比目标值钱，
     * 就按拆零说 —— 这是能让玩家一眼看懂的口径，
     * 因为「拆」和「用」指向的是完全不同的仓库格子。</p>
     *
     * <p>为什么不用「层级」：表里现在同时有 9:1 与 4:1 两种比例，
     * 海晶石和海晶石砖离海晶碎片都只有一跳，但一个值 4、一个值 9 ——
     * 层级分不出谁大谁小，价值才分得出。</p>
     */
    private static boolean splitsFromAbove(ExchangeOffer offer) {
        // 配方扣料的条目一律算「可合成」：它扣的全是配方原料，不存在「拆上级」这回事。
        // 不加这一句的话，产物恰好也在兑换表里时（比如铁锭），会被拿去做价值比较，
        // 万一某个原料比它值钱，界面就会把「扣 4 个圆石合成活塞」写成「可拆出」。
        if (offer.craft()) {
            return false;
        }
        VoidWarehouseExchange.Table table = VoidWarehouseExchange.active();
        if (!table.contains(offer.itemId())) {
            return false;
        }
        BigInteger target = table.valueOf(offer.itemId());
        for (VoidWarehouseExchange.Delta delta : offer.totalCost()) {
            if (delta.change().signum() < 0 && table.contains(delta.itemId())
                    && table.valueOf(delta.itemId()).compareTo(target) > 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 这个堆叠允不允许存进虚空仓库。
     *
     * <p>规则：<b>只要非空就收</b>。带 NBT（数据组件）的物品 —— 受损工具 / 附魔物品 /
     * 改过名的物品 / 药水 / 写了字的书 —— 现在<b>一律放行</b>，不再在仓库这一层做筛选。
     * 「一格一种形态」仍然成立：带不同数据组件的物品各占一格，数量照常无上限。</p>
     *
     * <p>是否放行某个物品，改由<b>玩家自己在漏斗里过滤</b>（分类物白名单，见
     * {@link VoidWarehouseHopper} / {@link VoidWarehouseClassifier}），仓库本身不替玩家做主。</p>
     *
     * <p><b>潜影盒是例外</b>：它虽然常常带 {@code CONTAINER} 组件，但不走这条路 ——
     * 它在 {@link #insert} 里就被拆成原料了，见 {@link #isInsertable}。</p>
     */

}
