package neko.voidwarehouse;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.mojang.datafixers.util.Either;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.codecs.RecordCodecBuilder;

import net.minecraft.world.item.ItemStack;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 虚空仓库的<b>存档格式</b>：字段名、一条记录的两种写法、坏条目怎么保留、以及顶层 CODEC。
 *
 * <h2>为什么单独一层</h2>
 * <p>这段代码读的不是「仓库里有什么」，而是「文件里写了什么」—— 它的每一条规则都是为了
 * <b>不丢数据</b>：老字段只读不写、单条解析失败只丢它自己、坏条目原文原样写回。
 * 这些规则与库存语义毫无关系，却原来和 2400 行库存逻辑挤在一起，改一个字段名要在
 * 一堆 {@code consume}/{@code produce} 之间找。</p>
 *
 * <h2>边界</h2>
 * <ul>
 *   <li><b>在这里</b>：{@link #RawEntry}（一格在文件里的样子）、{@link #Decoded}
 *       （解码结果的两种形态）、{@link #ITEMS_CODEC}（逐条独立解析）、{@link #CODEC}、
 *       {@code fromCodec}；</li>
 *   <li><b>不在这里</b>：{@code TYPE} 与 {@code SavedDataType}（id 的写法是版本适配点）、
 *       载入构造函数与「空壳指纹」（那是状态，不是格式）。</li>
 * </ul>
 *
 * <p>🔴 {@code CODEC} 的两个 getter 仍指向 {@link VoidWarehouseData} 的包级方法
 * （{@code decodedEntries} / {@code recipeTextsLines}）—— 格式知道「怎么序列化一格子」，
 * 但不知道「仓库一共有几格」，那个方向必须由 Data 自己给。</p>
 */
public final class WarehouseCodec {

    private WarehouseCodec() {
    }

    private static final String ITEMS_KEY = "items";
    private static final String ITEM_FIELD = "item";
    private static final String COUNT_FIELD = "count";
    /** 旧格式字段名，只用于解码，不再写出 */
    private static final String LEGACY_STACK_FIELD = "stack";

    /**
     * 配方本的<b>当前</b>字段名：一个字符串列表，一条配方一个元素。
     *
     * <p>历史上这里是「全部配方拼成一个字符串」，卡在 {@code StringTag} 的
     * {@code writeUTF} 硬上限 65,535 字节上 —— 实测 975 条顶格，976 条开始就写不出去，
     * 而且失败是静默的（{@code NbtIo$StringFallbackDataOutput} 把内容换成空串，键还在）。
     * 改成一条一个元素之后，单个元素只有几十字节，这个上限再也碰不到；
     * 列表本身的元素计数是 int，不存在上限。</p>
     *
     * <p>为什么不能直接用 {@code Codec.STRING.listOf()}：它「全成或全不成」，实测只要有一个
     * 元素读不出来就整体失败，进而整个 {@code VoidWarehouseData} 解码失败，上层当成
     * 「文件不存在」<b>静默造空仓库并覆盖旧档</b>。这里用的是
     * {@link RecipeLinesCodec#CODEC}，逐元素独立解析、坏元素只丢它自己。</p>
     */
    private static final String RECIPES_LINES_KEY = "learned_recipes_lines";

    /**
     * 配方本的<b>旧</b>字段名（单字符串、{@code '\n'} 分隔）。<b>只读，不再写出。</b>
     *
     * <p>留着它只为一件事：老存档还能读。读完第一次写盘就自动升级成
     * {@link #RECIPES_LINES_KEY}，不需要任何迁移命令，也不需要服主做任何事。</p>
     */
    private static final String RECIPES_KEY = "learned_recipes";

    /** 旧格式里配方行的分隔符（配方文本本身不含换行） */
    static final char RECIPE_SEPARATOR = '\n';

    /**
     * 存档里的一条记录。两种格式都能读：
     * <ul>
     *   <li>新：{@code {"item":{...},"count":1024}}</li>
     *   <li>旧：{@code {"slot":0,"stack":{...64 个...}}}（{@code slot} 走默认忽略，未声明的键不会被读）</li>
     * </ul>
     * 写出去时永远是第一种。{@code count} 兼容 JSON 数字与字符串两种写法：
     * 数值在 {@code long} 范围内写数字（存档可读），超过范围写字符串（不丢精度）。
     */
    record RawEntry(Optional<ItemStack> item, Optional<ItemStack> legacyStack, Optional<BigInteger> count) {
        /**
         * 数量的编解码：读的时候数字、字符串都收；写的时候小数值写数字、大数值写字符串。
         * {@code bitLength() <= 63} 等价于「非负且能用 long 表示」（2^63-1 的位长就是 63）。
         */
        private static final Codec<BigInteger> AMOUNT_CODEC =
                Codec.either(Codec.LONG, Codec.STRING).xmap(
                        either -> either.map(BigInteger::valueOf, RawEntry::parse),
                        value -> value.bitLength() <= 63
                                ? Either.left(value.longValue())
                                : Either.right(value.toString()));

        static final Codec<RawEntry> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                ItemStack.CODEC.optionalFieldOf(ITEM_FIELD).forGetter(RawEntry::item),
                ItemStack.CODEC.optionalFieldOf(LEGACY_STACK_FIELD).forGetter(RawEntry::legacyStack),
                AMOUNT_CODEC.optionalFieldOf(COUNT_FIELD).forGetter(RawEntry::count)
        ).apply(instance, RawEntry::new));

        private static BigInteger parse(String text) {
            try {
                return new BigInteger(text.trim());
            } catch (NumberFormatException e) {
                return BigInteger.ZERO;
            }
        }

        Optional<Entry> toEntry() {
            ItemStack source = this.item.or(() -> this.legacyStack).orElse(null);
            if (source == null || source.isEmpty()) {
                return Optional.empty();
            }
            // 新格式的数量在 count 上（样板数量恒为 1）；旧格式的数量在 stack 里。
            // 取两者的较大值，两种格式都能得到正确的数量。
            BigInteger amount = this.count.orElse(BigInteger.ZERO)
                    .max(BigInteger.valueOf(source.getCount()));
            if (amount.signum() <= 0) {
                amount = BigInteger.ONE;
            }
            return Optional.of(new Entry(source, amount));
        }
    }

    /**
     * 一条记录的解码结果：要么是一条可用记录，要么是一条「读不出来的原文」。
     *
     * <p>为什么要区分这两种 —— 见 {@link #ITEMS_CODEC} 的说明。这是「不让一条坏数据
     * 带走整个仓库」的关键：坏的那条被原样留下来（{@link Broken}），好的一条照常进仓库，
     * 解码<b>永远不会整体失败</b>，于是 {@code computeIfAbsent} 也永远不会把仓库
     * 替换成一个空实例。</p>
     */
    sealed interface Decoded {
        record Ok(RawEntry entry) implements Decoded {
        }

        /** 解析失败的原始 NBT 片段，只为「原样写回」而留，不会进仓库 */
        record Broken(net.minecraft.nbt.Tag raw) implements Decoded {
        }
    }

    /**
     * 日志名与 {@link VoidWarehouseData} 用同一个 —— 读档失败的告警与仓库其他告警
     * 落在同一个 logger 下，服主按名字过滤时不会漏。
     */
    private static final Logger LOGGER = LoggerFactory.getLogger("carpet_neko_addition/void_warehouse");

    /**
     * {@code items} 列表的解码器：<b>逐条独立解码，单条失败不牵连整表</b>。
     *
     * <h2>为什么不能直接用 {@code RawEntry.CODEC.listOf()}</h2>
     * <p>{@code Codec.list} 的语义是「全成或全不成」：只要列表里有<b>任意一条</b>解码
     * 出错，整个 {@code DataResult} 就是 error 状态，{@code readSavedData} 拿到 null，
     * 而 26.3 的 {@code SavedDataStorage.computeIfAbsent} 会把 null 当成「文件不存在」，
     * <b>静默造一个空仓库</b>并标脏，退出时一路覆盖写盘 —— 仓库所有物品就此消失。
     * 那条坏数据可能只是某个模组被卸载后残留的一件物品。</p>
     *
     * <p>所以这里自己做列表解码：逐条 {@code RawEntry.CODEC.parse}，
     * 成功的进 {@link Decoded.Ok}，失败的<b>连同原文一起</b>进 {@link Decoded.Broken}
     * （原文留着是为了写盘时原样写回，不至于因为一个读不懂的条目就把它删掉）。
     * 无论多少条失败，这个方法<b>永远返回 success</b>。</p>
     */
    static final Codec<List<Decoded>> ITEMS_CODEC = new Codec<>() {
        @Override
        public <T> DataResult<com.mojang.datafixers.util.Pair<List<Decoded>, T>> decode(
                DynamicOps<T> ops, T input) {
            return ops.getList(input).map(stream -> {
                List<Decoded> out = new ArrayList<>();
                final int[] failures = {0};
                final int[] index = {0};
                stream.accept(element -> {
                    int at = index[0]++;
                    DataResult<RawEntry> one = RawEntry.CODEC.parse(ops, element);
                    Optional<RawEntry> ok = one.result();
                    if (ok.isPresent()) {
                        out.add(new Decoded.Ok(ok.get()));
                    } else {
                        failures[0]++;
                        // 把失败原因写进日志：以前这条信息只在「整个仓库读不出来」时
                        // 才以一句 Failed to parse 出现，现在精确到「第几条、为什么」。
                        LOGGER.error("虚空仓库第 {} 条记录解码失败，已跳过（其余 {} 条不受影响）：{}",
                                at, out.size(), one.error().map(Object::toString).orElse("未知原因"));
                        // ops 是 NbtOps 时 element 就是 CompoundTag；转成 Tag 存原文。
                        out.add(new Decoded.Broken(element instanceof net.minecraft.nbt.Tag tag
                                ? tag : net.minecraft.nbt.EndTag.INSTANCE));
                    }
                });
                if (failures[0] > 0) {
                    LOGGER.error("虚空仓库共有 {} 条记录解码失败（总 {} 条），已保留可读部分继续运行。",
                            failures[0], out.size());
                }
                return com.mojang.datafixers.util.Pair.of(out, ops.empty());
            });
        }

        @Override
        public <T> DataResult<T> encode(List<Decoded> input, DynamicOps<T> ops, T prefix) {
            com.mojang.serialization.ListBuilder<T> builder = ops.listBuilder();
            for (Decoded decoded : input) {
                if (decoded instanceof Decoded.Ok ok) {
                    builder.add(RawEntry.CODEC.encodeStart(ops, ok.entry()));
                } else if (decoded instanceof Decoded.Broken broken) {
                    // 原文写回：读不懂 ≠ 可以丢。下次说不定就有人能读懂它
                    // （比如那个模组又装回来了），在那之前原样留着。
                    // NbtOps 的元素类型就是 Tag，此时可以直接原样放回去；
                    // 换成别的 ops（理论上不会）时退回「转过去」的通用路径。
                    @SuppressWarnings("unchecked")
                    T raw = (T) broken.raw();
                    builder.add(DataResult.success(raw));
                }
            }
            return builder.build(prefix);
        }
    };

    public static final Codec<VoidWarehouseData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            ITEMS_CODEC
                    .optionalFieldOf(ITEMS_KEY, List.of())
                    .forGetter(VoidWarehouseData::decodedEntries),
            // 新格式：一条配方一个元素。列表本身不设上限，单个元素也远不到 65535
            RecipeLinesCodec.CODEC
                    .optionalFieldOf(RECIPES_LINES_KEY)
                    .forGetter(VoidWarehouseData::recipeTextsLines),
            // 旧格式：只读不写（getter 恒 empty ⇒ OptionalFieldCodec 一个字节都不写这个键）。
            // 见 RECIPES_KEY 的注释：留着它只是为了让老存档还能读进来。
            Codec.STRING
                    .optionalFieldOf(RECIPES_KEY)
                    .forGetter(data -> Optional.<String>empty())
    ).apply(instance, WarehouseCodec::fromCodec));

    /**
     * 两种格式合流的地方：新格式优先，没有新字段才回落到老的单字符串。
     *
     * <p>「两者并存」是升级过程中的正常中间态（写了一半崩了、或者用备份回滚过），
     * 此时以新格式为准 —— 新格式能装下的条数严格更多，信任它。</p>
     */
    private static VoidWarehouseData fromCodec(List<Decoded> items,
                                               Optional<List<String>> recipeLines,
                                               Optional<String> legacyRecipeBlob) {
        if (recipeLines.isPresent()) {
            return new VoidWarehouseData(items, recipeLines.get());
        }
        return new VoidWarehouseData(items, legacyRecipeBlob.orElse(""));
    }

}
