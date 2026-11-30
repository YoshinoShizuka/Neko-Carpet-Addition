package neko.voidwarehouse;

import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import neko.voidwarehouse.search.SearchNetwork;

import java.math.BigInteger;
import java.util.Set;

/**
 * 虚空仓库的容器界面（分页 + 每种物品一格）。
 *
 * <p>继续继承原版 {@link ChestMenu} 并复用 {@code MenuType.GENERIC_9x6}：槽位数量、玩家背包位置
 * 完全与原版大箱子一致，客户端可以是纯原版（方案 A 的关键）。</p>
 *
 * <h2>布局（尺寸没变，仍是 6 行 × 9 列）</h2>
 * <pre>
 *   第 1..5 行  →  本页仓库内容，45 格（下标 0..44），每格一种物品
 *   第 6   行   →  固定导航行，9 格（下标 45..53），以页码为轴左右镜像：
 *                  45 红玻璃片  46 红玻璃片  47 潜影盒模式  48 上一页◀  49 页码
 *                  50 下一页▶   51 数量排序   52 红玻璃片    53 红玻璃片
 *   再往下      →  玩家背包 3 行 + 快捷栏 1 行（原版位置，未改动）
 * </pre>
 *
 * <h2>点击语义（服务端权威）</h2>
 * <pre>
 *   仓库格 左键                     取出 1 个，直接放进玩家背包
 *   仓库格 右键（光标空）            取出一组（最多该物品的 maxStackSize），直接放进背包
 *   仓库格 右键（光标拿着同种物品）   把这些物品放入仓库（数量累加到同一格）
 *   仓库格 右键（光标拿着别的物品）   原版语义：什么都不做
 *   仓库格 双击                     同左键，仍只取出 1 个（连点误判成双击时不会掏走一整组）
 *   Shift 点击仓库格                取出一组进背包；背包装不下的部分原样退回仓库
 *   Shift 点击背包格                整组存入仓库（同类合并到同一格，数量累加）
 *   数字键（点着仓库格按 1-9）       把快捷栏那一格整组存入仓库
 *   导航行                          上一页 / 下一页 + 两个模式开关响应左键单击；红玻璃占位格点了什么都不做
 *   创造模式中键克隆                被拦截，绝不克隆
 *   丢弃（Q）                       光标为空时不动仓库；光标有东西时仍按原版丢弃光标上那一份
 * </pre>
 *
 * <h2>排列顺序（槽位 51 的开关，图标是罗盘）</h2>
 * <p>仓库的默认顺序<b>只取决于物品本身</b>，按<b>创造模式物品栏顺序</b>排
 * （见 {@link VoidWarehouseSort}）—— 与「谁先存进来」彻底无关，所以
 * <b>取空之后再存回来还是待在原来的位置</b>，不会掉到队尾。</p>
 * <p>开关打开后换成<b>数量从大到小</b>排列（{@link WarehouseDisplayOrder#byAmount()}）：
 * 数量相同的物品仍按创造栏顺序，所以不会互相抖动。<b>它只改显示</b>，
 * 仓库里存放的东西一个字都不动，关掉就立刻回到创造栏顺序。</p>
 *
 * <h2>潜影盒模式（槽位 47 的开关）</h2>
 * <p>开关打开后，<b>取出动作都改成「交出装满的潜影盒」</b>：</p>
 * <ul>
 *   <li><b>左键 / 双击 / Shift 点击仓库格</b> → 交出 1 个装满的潜影盒；</li>
 *   <li><b>右键仓库格</b> → 发起「按数量取货」：提示玩家在聊天栏输入数量，
 *       按数量拆成若干满盒 + 散货一次性给出（见 {@link VoidWarehouseWithdraw}）。</li>
 * </ul>
 *
 * <pre>
 *   取出 1 盒 = 扣「该物品」min(库存, 27 × 堆叠上限) 个
 *              + 扣 2 个潜影壳 + 扣 1 个箱子
 * </pre>
 *
 * <p>三条边界：</p>
 * <ul>
 *   <li><b>库存不足一盒</b> → 交出<b>装不满</b>的盒子（有多少装多少），不做部分拒绝；</li>
 *   <li><b>潜影壳 / 箱子不够</b> → <b>整次操作拒绝</b>，只发一条提示，仓库一点不动；</li>
 *   <li><b>背包塞不下那个盒子</b> → <b>先试放、再扣账</b>，放不下就整次放弃，
 *       绝不会出现「扣了料却拿不到盒子」。</li>
 * </ul>
 *
 * <p>两个开关都是<b>每个玩家各自</b>的：状态存在按玩家 UUID 持久化的
 * {@link VoidWarehouseViews.View} 里（页码也在同一份），所以
 * <b>关掉界面再打开、甚至重连回来，开关和页码都还是离开时的样子</b>，
 * 而别人开了什么开关永远不会影响我这页。</p>
 *
 * <p><b>取出永远不进光标</b>：本版所有「取出」都是直接写进玩家背包
 * （{@link #withdrawToInventory} / {@link #withdrawShulkerBox}），物品不会悬浮在鼠标上；
 * 背包放不下的部分原样退回仓库，既不丢也不会凭空产生。</p>
 *
 * <h2>防复制 / 防丢失的八道闸门</h2>
 * <ol>
 *   <li>{@link VoidWarehousePageContainer#canPlaceItem(int, ItemStack)} 恒为 false，
 *       原版任何「往槽位里放东西」的路径（拖拽 / Shift / 双击）都被挡在门外；</li>
 *   <li>{@link VoidWarehousePageContainer#setItem(int, ItemStack)} 忽略写入，
 *       原版就算绕过第一道也改不动仓库的账目；</li>
 *   <li>{@code NavSlot} 的 {@code mayPickup/mayPlace/allowModification} 全是 false，
 *       按钮图标既拿不走也放不进；</li>
 *   <li>「视图格 → 仓库格」只有 {@link VoidWarehousePageContainer#slotIndexOf(int)} 一处换算，
 *       取物品的每条路径都用它重新解析一次索引，所以数量排序也不会点错格；</li>
 *   <li>所有取出/放入都在本类里显式走 {@code data.take()} / {@code data.insert()}，
 *       并且只用 {@code copyWithCount} 造新实例，绝不把同一个 {@link ItemStack} 挂在两处。</li>
 *   <li>{@link #syncAllViewers(Player)} 一律走 {@code sendAllDataToRemote()}（全量重发 + 强行
 *       对齐服务端的 {@code RemoteSlot}），客户端自己预测出来的错误顺序会被<b>立刻覆盖</b>，
 *       不会出现「界面显示的顺序和仓库实际顺序不一致」；</li>
 *   <li>潜影盒取出的顺序是「先把盒子放进背包 → 放进去了才扣账」，绝不反过来。</li>
 *   <li>漏斗出料时「每格最后 1 个」永不被搬走（见 {@link VoidWarehouseExtractor}）：
 *       仓库的账可以归零，漏斗里的分类物一定还剩 1 个，下游容器吸不走。</li>
 * </ol>
 */
public class VoidWarehouseMenu extends ChestMenu {
    /** 只在「占位图标漏进背包」这种本该不可能发生的路径上说话（见 #purgePlaceholders） */
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("carpet_neko_addition/void_warehouse");
    // 聊天提示统一走 VoidWarehouseText.info()：亮金前缀 + 灰色正文，一眼能和普通聊天分开；
    // 正文里的关键数字用 VoidWarehouseText.key() 标亮绿。
    // 双语版（方案 B）：消息一律在发送时按玩家语言构造（msgXxx() 实例方法），
    // 不再是静态常量 —— 前缀与正文都跟着打开者的语言走。

    /** 打开这个界面的玩家客户端语言是不是英语（构造时定死；界面交互只来自打开者本人） */
    private final boolean en;

    private final VoidWarehouseData data;
    private final VoidWarehousePageContainer pageContainer;
    private final ResourceKey<Level> openDimension;

    public VoidWarehouseMenu(int syncId, Inventory playerInventory, VoidWarehouseData data, Player opener) {
        // 注意：super(...) 必须是第一条语句，所以这里直接 new 一个页面容器传进去，
        // 构造完再通过 ChestMenu#getContainer() 取回来。
        // 页码 + 两个开关是「开界面这个玩家自己的」，所以按 opener 取他那份持久化的视图状态
        // （VoidWarehouseViews.viewFor 是静态调用，可以在 super(...) 的参数里用）。
        super(MenuType.GENERIC_9x6, syncId, playerInventory,
                new VoidWarehousePageContainer(data, VoidWarehouseViews.viewFor(opener),
                        VoidWarehouseText.isEnglish(opener instanceof ServerPlayer serverPlayer ? serverPlayer : null)),
                6);

        this.en = VoidWarehouseText.isEnglish(opener instanceof ServerPlayer serverPlayer ? serverPlayer : null);
        this.data = data;
        this.pageContainer = (VoidWarehousePageContainer) this.getContainer();
        this.openDimension = opener.level().dimension();

        this.installNavSlots();
    }

    // ------------------------------------------------------------------ 消息（双语）

    private Component msgFull() {
        return VoidWarehouseText.info(this.en, "虚空仓库已满，放不进去了", "Void Warehouse is full");
    }

    private Component msgRescued() {
        return VoidWarehouseText.info(this.en,
                "背包已满，手上的物品已存入虚空仓库",
                "Inventory full — carried items went into the Void Warehouse");
    }

    private Component msgInvFull() {
        return VoidWarehouseText.info(this.en,
                "背包已满，放不下的留在虚空仓库",
                "Inventory full — what didn't fit stays in the Void Warehouse");
    }

    private Component msgRejected() {
        return VoidWarehouseText.info(this.en,
                "带额外数据的物品（耐久 / 附魔 / 改名）拒收",
                "Rejected: items with extra data (durability / enchantments / custom names)");
    }

    /**
     * 仓库终端被拒收。
     *
     * <p>单独一条文案，而不是复用「仓库已满」：那一句会让玩家以为清一清背包就能存进去，
     * 于是反复尝试。终端是<b>永远</b>存不进去的 —— 它是钥匙，不是货。</p>
     */
    private Component msgTerminal() {
        return VoidWarehouseText.info(this.en,
                "仓库终端本身不能存进仓库（它是打开仓库的钥匙）",
                "The warehouse terminal itself cannot be stored");
    }

    private Component msgBoxRejected() {
        return VoidWarehouseText.info(this.en,
                "盒内有带额外数据的物品，整盒拒收",
                "Rejected: the box contains items with extra data");
    }

    private Component msgNoBoxParts() {
        return VoidWarehouseText.info(this.en,
                VoidWarehouseText.body("潜影壳或箱子不足，无法装盒（每盒需 潜影壳 ×")
                        .append(VoidWarehouseText.key(String.valueOf(VoidWarehouseShulker.SHELL_COST)))
                        .append(VoidWarehouseText.body(" + 箱子 ×"))
                        .append(VoidWarehouseText.key(String.valueOf(VoidWarehouseShulker.CHEST_COST)))
                        .append(VoidWarehouseText.body("）")),
                VoidWarehouseText.body("Not enough shells or chests to pack a box (per box: Shell ×")
                        .append(VoidWarehouseText.key(String.valueOf(VoidWarehouseShulker.SHELL_COST)))
                        .append(VoidWarehouseText.body(" + Chest ×"))
                        .append(VoidWarehouseText.key(String.valueOf(VoidWarehouseShulker.CHEST_COST)))
                        .append(VoidWarehouseText.body(")")));
    }

    private Component msgBoxInvFull() {
        return VoidWarehouseText.info(this.en,
                "背包放不下盒子，本次取消（仓库未扣减）",
                "No room for the box — cancelled (nothing was deducted)");
    }

    private Component switchMessage(String zhName, String zhState, String enName, String enState) {
        return VoidWarehouseText.info(this.en, VoidWarehouseText.body(
                        VoidWarehouseText.tr(this.en, zhName, enName) + "：")
                .append(VoidWarehouseText.key(VoidWarehouseText.tr(this.en, zhState, enState))));
    }

    private Component msgShulker(boolean on) {
        return this.switchMessage("潜影盒模式", on ? "开" : "关",
                "Shulker Mode", on ? "On" : "Off");
    }

    private Component msgSort(boolean on) {
        return this.switchMessage("数量排序", on ? "开" : "关",
                "Sort by Amount", on ? "On" : "Off");
    }

    /**
     * 把第 6 行的 9 个槽位替换成不可拾取、不可放置的 {@link NavSlot}。
     *
     * <p>{@code AbstractContainerMenu#slots} 是 {@code public final NonNullList<Slot>}，
     * 元素可替换。坐标 / 容器下标 / 行内下标全部沿用原版已经算好的值，界面观感完全不变。</p>
     */
    private void installNavSlots() {
        for (int i = 0; i < VoidWarehouseData.TOTAL_SLOTS; i++) {
            Slot original = this.slots.get(i);
            if (i < VoidWarehouseData.NAV_START) {
                // 本页内容格：可能是真物品，也可能是屏障占位符。占位（屏障）不可拾取、不可放置
                this.slots.set(i, new PlaceholderSlot(original.container, original.getContainerSlot(), original.x, original.y));
            } else {
                this.slots.set(i, new NavSlot(original.container, original.getContainerSlot(), original.x, original.y));
            }
        }
    }

    /** 导航行专用槽位：既不给出、也不接收物品 */
    static final class NavSlot extends Slot {
        NavSlot(Container container, int slot, int x, int y) {
            super(container, slot, x, y);
        }

        @Override
        public boolean mayPickup(Player player) {
            return false;
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return false;
        }

        @Override
        public boolean allowModification(Player player) {
            return false;
        }
    }

    /**
     * 仓库内容格专用槽位。
     *
     * <p>它背后的 {@link VoidWarehousePageContainer} 对「空格子」返回屏障占位图标，
     * 所以这里按「装着的东西是不是屏障」动态决定能不能被客户端预测拾取：</p>
     * <ul>
     *   <li>真物品 → {@code mayPickup} 为 true，客户端照常预测、服务端在 {@link #clicked} 里处理取出；</li>
     *   <li>屏障占位 → {@code mayPickup} 为 false，客户端<b>连预测都不做</b>，
     *       点上等于点了空气，纯占位符；</li>
     * </ul>
     * <p>{@code mayPlace} / {@code allowModification} 一律 false（仓库格本就不接收原版写入）。</p>
     */
    static final class PlaceholderSlot extends Slot {
        PlaceholderSlot(Container container, int slot, int x, int y) {
            super(container, slot, x, y);
        }

        @Override
        public boolean mayPickup(Player player) {
            return this.getItem().getItem() != Items.BARRIER;
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return false;
        }

        @Override
        public boolean allowModification(Player player) {
            return false;
        }
    }

    // ------------------------------------------------------------------ 生命周期

    /**
     * 对应 Yarn 的 {@code canUse}。返回 false 时原版会在下一次 tick 安全地关掉界面
     * （{@code ServerPlayer#tick} 里就是 {@code if (!containerMenu.stillValid(this)) closeContainer()}），
     * 而本类的 {@link #removed(Player)} 不会丢弃仓库内容，所以关掉不会丢东西。
     *
     * <p><b>这里刻意没有「离打开位置不能超过 8 格」这类距离限制</b>。
     * 曾经有（对齐原版箱子的 8 格），但那是把虚拟仓库当成了「世界里的一个方块容器」：
     * 玩家鞘翅滑翔时右键开界面，飞出 8 格后界面就被原版强行关掉（约两秒），
     * 疾跑 / 骑马 / 划船同理。而实际上：</p>
     * <ul>
     *   <li>触发物是<b>手里的物品</b> —— {@link VoidWarehouseTrigger#isVoidWarehouse} 只判
     *       「工作台 + 自定义名」，对空气右键也能开，压根没有「容器方块」可以走远；</li>
     *   <li>内容存在 {@link VoidWarehouseData}（按维度的 SavedData）里，不在任何方块上。</li>
     * </ul>
     * 所以位置在语义上就是不相关的量，拿来当闸门只会误伤。仍然保留的三道闸门是：
     * 规则开关、玩家存活、维度一致（跨维度时坐标没有可比性，且仓库数据本身就是按维度存的）。
     */
    @Override
    public boolean stillValid(Player player) {
        // 规则被关掉时，已经打开的界面也要安全关闭
        if (!VoidWarehouseSettings.voidWarehouse) {
            return false;
        }
        if (!player.isAlive()) {
            return false;
        }
        // 切维度校验：跨维度时坐标没有可比性，直接让界面失效
        return player.level().dimension().equals(this.openDimension);
    }

    /**
     * 对应 Yarn 的 {@code onClosedByPlayer}。
     *
     * <p><b>仓库本体在这里绝不被动到</b>：内容存在 {@link VoidWarehouseData} 里，从不挂在菜单上，
     * 所以玩家关闭界面 / 下线 / 切维度 / 死亡 / 被踢出时，仓库内容既不会掉落也不会被清空。</p>
     *
     * <p>唯一要处理的是<b>光标上那一份</b>：原版 {@code AbstractContainerMenu#removed} 会把它
     * 放回背包（背包满就丢地上），我们覆写掉了整个方法，如果不自己处理，那一份会凭空消失。
     * 这里的顺序是「先放回背包 → 再存入仓库 → 绝不丢地上」，所以既不会丢也不会凭空产生。</p>
     */
    @Override
    public void removed(Player player) {
        // 关界面是最后一道闸：占位图标一旦漏进背包 / 光标，在这里清掉再走。
        // 必须放在下面那个「光标是空的就直接 return」之前 —— 空光标是最常见的情形。
        this.purgePlaceholders(player);
        ItemStack carried = this.getCarried();
        if (carried.isEmpty()) {
            return;
        }
        this.setCarried(ItemStack.EMPTY);

        ItemStack rest = carried.copy();
        this.moveItemStackTo(rest, VoidWarehouseData.TOTAL_SLOTS, this.slots.size(), true);
        if (rest.isEmpty()) {
            return;
        }
        if (this.data.insert(rest)) {
            // 背包塞不下：仓库无上限，一定装得下，比丢到地上安全
            if (player instanceof ServerPlayer serverPlayer) {
                serverPlayer.sendSystemMessage(this.msgRescued());
            }
            return;
        }
        // 带数据的物品进不了仓库：按原版的兜底「先塞背包、塞不下才丢地上」还给他
        player.getInventory().placeItemBackInInventory(rest);
        this.reportReject(rest, player);
    }

    // ------------------------------------------------------------------ 点击

    @Override
    public void clicked(int slotId, int button, ContainerInput input, Player player) {
        if (slotId < 0 || slotId >= VoidWarehouseData.TOTAL_SLOTS) {
            // 玩家背包格 / 点空白处 / 丢弃等非仓库槽位：原版行为
            super.clicked(slotId, button, input, player);
            return;
        }

        // 拖拽（QUICK_CRAFT）：交还原版以保持它的状态机一致。
        // 安全：内容格与导航行的 mayPlace 都是 false，原版不会把它们加进拖拽列表。
        if (input == ContainerInput.QUICK_CRAFT) {
            super.clicked(slotId, button, input, player);
            return;
        }

        // ---- 第 6 行：导航行 ----
        if (slotId >= VoidWarehouseData.NAV_START) {
            int rowIndex = slotId - VoidWarehouseData.NAV_START;
            boolean acted = false;
            if (input == ContainerInput.PICKUP && button == 0) {
                if (VoidWarehouseNav.isScreenToggle(rowIndex)) {
                    this.switchScreen(player);
                    acted = true;
                } else if (VoidWarehouseNav.isShulkerToggle(rowIndex)) {
                    this.toggleShulkerMode(player);
                    acted = true;
                } else if (VoidWarehouseNav.isSortToggle(rowIndex)) {
                    this.toggleAmountSort(player);
                    acted = true;
                } else if (VoidWarehouseNav.isPageButton(rowIndex)) {
                    // 翻页 / 换页时页码没动就什么都没发（见 flipPage 的早退），
                    // 这一下同样要把客户端的预测摁掉
                    acted = this.flipPage(slotId);
                }
            }
            // 红色玻璃片占位格，以及其它任何输入：不做任何操作。
            // 但<b>客户端已经按原版语义预测过了</b>（它眼里这就是个能捡的玻璃片），
            // 所以必须把 54 格全量发回去把那一帧预测摁掉，否则占位图标会留在客户端背包里。
            if (!acted) {
                this.discardPrediction(player);
            }
            return;
        }

        // ---- 第 1..5 行：本页内容（仓库格 / 合成页条目）----
        // 「这一格是谁」只解析这一次，后面渲染 / 取出 / 存入全都用这一个值 ——
        // 数量排序、以及条目会随库存出现 / 消失，都会让两次解析给出不同结果。
        DisplaySlot target = this.slotAt(slotId);
        if (target.isEmpty()) {
            // 空格子（屏障占位符）：任何输入都无响应，纯占位。
            // 🔴 但「无响应」不等于「什么都不用做」：客户端是纯原版大箱子，它不认识
            //    PlaceholderSlot#mayPickup，看见格子里的屏障就照常做本地预测 ——
            //    Shift 一下就把「屏障」搬进了客户端背包。这里必须全量重发，
            //    用服务端的绝对真相把那一帧预测摁掉，并顺手清掉已经漏进背包的占位图标。
            this.discardPrediction(player);
            return;
        }
        // 🔴 只有<b>真的落到实物上</b>的那一下才算「玩家在动手」（2026-11-30 实机反馈）：
        //    取空一格之后那一格是空洞，玩家会去点它（想确认是不是取没了），
        //    满页的空格子也常被顺手点到。以前这里在「判空」之前就记账，于是每一次空点
        //    都把空闲计时清零，IDLE_TICKS（40 tick = 2 秒）永远攒不满 —— 空洞和它那片「禁止符号」
        //    就一直赖在界面上（玩家原话：「当物品取出后会出现这个情况」）。
        //    挪到判空之后记账，空点不再延长空洞；真在取货的那几下照样不重排。
        this.pageContainer.noteInteraction();
        // 潜影盒模式下，所有「取出」动作都换成交出 1 个装满的潜影盒；
        // 「存入」的路径（数字键、Shift 点背包格）完全不受影响。
        boolean boxMode = this.pageContainer.shulkerMode();

        // 🔴 合成页的<b>取货数量</b>：普通模式左键 1 个、右键<b>一组</b>（2026-11-21 玩家要求），
        //    双击 1 个、Shift 一组；盒模式左键一盒、右键输入数量。
        //    差别只在「从哪儿拿」—— 合成页的配方条目一律强制合成（扣原料，不吃成品库存）。
        //
        //    曾经这里左键给一组（`offer.bulk()`），理由是「合成本来是批量动作」。
        //    结果同一个「点一下」在仓库页给 1 个、在合成页给 64 个，玩家换个页签
        //    拿到的数量就变了（2026-11-20 明确要求两边一致）。批量取有三条路：
        //    右键（一组）、Shift（一组）、盒模式右键（输入数量）。
        boolean catalog = this.pageContainer.craftScreen();

        switch (input) {
            case PICKUP -> {
                if (button == 0) {
                    if (boxMode) {
                        // 合成页的「可合成」条目在盒模式下也必须走合成（见下面 forceCraft 的说明）
                        this.withdrawShulkerBox(target, player, catalog && isCraftOffer(target));
                    } else {
                        // 🔴 <b>两个界面同一个答案</b>：左键取 VoidWarehouseData.LEFT_CLICK_AMOUNT 个。
                        //    以前这里按页签分成两条（仓库页 1 个 / 合成页一组），
                        //    于是「点一下」换个页签拿到的数量就变了（2026-11-20 明确要求一致）。
                        //    现在只剩一条路径：数量同源，差别只在 forceCraft ——
                        //    合成页的配方条目<b>强制走合成</b>：即使仓库里有现货，也扣原料、
                        //    交新做的；否则「可合成 N 个」点下去只是把库存扣掉，原料一个没动，
                        //    数字与行为对不上（2026-11-20 玩家实测）。
                        this.withdrawFrom(target, VoidWarehouseData.LEFT_CLICK_AMOUNT, player,
                                catalog && isCraftOffer(target));
                    }
                } else if (button == 1) {
                    if (boxMode) {
                        // 潜影盒模式下右键：发起「按数量取货」请求 —— 玩家在聊天栏输入数量，
                        // 一次性取出 N 个（拆成满盒 + 散货）。见 VoidWarehouseWithdraw。
                        //
                        // request 会<b>主动把这个界面关掉</b>（聊天栏被界面盖着就没法输入），
                        // 所以这里必须直接 return：菜单此刻已经不存在了，再往下走
                        // syncAllViewers 就是对着一个已关闭的菜单发包。
                        // 取完货由 VoidWarehouseWithdraw 自己把界面开回来（页码/开关都还在）。
                        // 合成页的条目必须走强制合成（扣原料），普通格照旧先吃现货 ——
                        // 判据与左键 / Shift 完全相同，只是这条路的记账在 Withdraw 里做。
                        if (player instanceof ServerPlayer serverPlayer) {
                            VoidWarehouseWithdraw.request(serverPlayer, target.template(),
                                    catalog && isCraftOffer(target));
                        }
                        return;
                    } else if (catalog) {
                        // 合成页普通模式：右键<b>取一组</b>（2026-11-21 玩家要求）。
                        // 与仓库页右键、Shift 同一口径：一次尽量给到一组。wanted = 0 就是
                        //「该物品一组」—— 具体给多少由 withdrawCrafted 按原料收敛，不写死 64。
                        // 仍然不发起聊天栏输入、也不关界面：想按数量取是盒模式那条路。
                        this.withdrawFrom(target, 0, player, catalog && isCraftOffer(target));
                    } else {
                        this.withdrawOrStore(target, player);
                    }
                } else {
                    this.discardPrediction(player);
                    return;
                }
                this.syncAllViewers(player);
            }
            case PICKUP_ALL -> {
                // 双击（PICKUP_ALL）在普通模式下<b>仍只取 1 个</b>，和左键一致：
                // 客户端对同一槽位 <250ms 的快速连点会判定成「双击」，如果这里取一组，
                // 玩家想连点取几个「1 个」时会莫名其妙被掏走一整组。想取一组用右键或 Shift。
                // 潜影盒模式交出一盒。
                // 双击同样遵守「合成页 = 合成」：合成页上的配方条目一律扣原料
                boolean craftPick = catalog && isCraftOffer(target);
                if (boxMode) {
                    this.withdrawShulkerBox(target, player, craftPick);
                } else {
                    this.withdrawFrom(target, 1, player, craftPick);
                }
                this.syncAllViewers(player);
            }
            case QUICK_MOVE -> {
                // Shift 点击仓库格：潜影盒模式交出一盒，普通模式取一组
                if (boxMode) {
                    this.withdrawShulkerBox(target, player);
                } else {
                    this.quickMoveStack(player, slotId);
                }
                this.syncAllViewers(player);
            }
            case SWAP -> {
                // 数字键：把快捷栏那一格整组存入仓库（模式只改变「取出」，存入不动）
                this.storeHotbarStack(button, player);
                this.syncAllViewers(player);
            }
            case THROW -> {
                // 光标上有东西：原版语义（丢光标那一份），与仓库无关。
                if (!this.getCarried().isEmpty()) {
                    super.clicked(slotId, button, input, player);
                    // 原版只丢光标那一份，但客户端对「丢弃一格」同样做过预测，收一下尾
                    this.discardPrediction(player);
                    return;
                }
                // 光标为空 = 玩家对着仓库格按了丢弃键：把仓库里的物品丢到地上
                // （neko-client 0.5.9 的「快速丢弃」走这条）。客户端对 THROW 的预测是
                // 「槽位数量减少 + 生成掉落物」，所以服务端必须真的扣库存并发实体 ——
                // 只要这里不做事，客户端就只会闪一帧，随后被 syncAllViewers 打回原样。
                this.dropFromWarehouse(target, player, button);
                this.syncAllViewers(player);
            }
            case CLONE -> {
                // 拒绝：创造模式中键克隆是唯一能凭空造物的路径。
                // 拒绝之后同样要重发：客户端已经克隆了一份在光标上。
                this.discardPrediction(player);
            }
            default -> {
                // 未来的新输入类型：一律不处理，宁可无操作也不冒险
                this.discardPrediction(player);
            }
        }
    }

    /**
     * 「服务端决定这一下什么都不做」的统一收尾。
     *
     * <h2>为什么不能只是 {@code return}</h2>
     * <p>本界面在客户端眼里是<b>纯原版 6 行大箱子</b> —— 它用原版 {@code AbstractContainerMenu}
     * 的预测算法先改自己的本地视图，再把点击包发上来。服务端如果什么都不回，客户端就<b>永远
     * 停在那次预测上</b>：屏障占位图标被 Shift 进背包、或被光标带走，看起来就是「卡进背包了」。
     * 所以每一条「拒绝」的路径都必须把 54 格全量发回去，用绝对真相覆盖客户端的本地预测。</p>
     *
     * <h2>为什么还要清一遍背包</h2>
     * <p>重发只覆盖<b>菜单里的槽位</b>；真要有一份占位图标经别的路径（旧版本残留、别的模组的
     * 预测）落进背包，光重发是抹不掉的。这里按「屏障 + 我们那段文案」精确识别
     * （见 {@link VoidWarehousePageContainer#isPlaceholder}），玩家自己存的屏障不受影响。</p>
     */
    private void discardPrediction(Player player) {
        this.purgePlaceholders(player);
        this.syncAllViewers(player);
    }

    /** 把漏进玩家背包的<b>占位图标</b>清掉；真正的物品与玩家自己的屏障一律不碰 */
    private void purgePlaceholders(Player player) {
        if (player == null) {
            return;
        }
        var inventory = player.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (VoidWarehousePageContainer.isPlaceholder(stack)) {
                inventory.setItem(i, ItemStack.EMPTY);
                LOGGER.warn("虚空仓库：清掉背包第 {} 格里的占位图标（{} × {}）—— 客户端预测漏出来的",
                        i, stack.getCount(), stack.getItem());
            }
        }
        ItemStack carried = this.getCarried();
        if (VoidWarehousePageContainer.isPlaceholder(carried)) {
            this.setCarried(ItemStack.EMPTY);
            LOGGER.warn("虚空仓库：清掉光标上的占位图标（{} × {}）",
                    carried.getCount(), carried.getItem());
        }
    }

    /**
     * Ctrl + Alt + 左键（由客户端识别后走 {@code fill_request} 通道发来）：把这一格的物品
     * <b>取出到背包放不下为止</b>。逻辑本身在 {@link VoidWarehouseWithdraw#fill}，
     * 这里只负责三件事：<b>校验 slotId</b>、<b>解析这一格是什么</b>、<b>取完刷新给所有人</b>。
     *
     * <h2>为什么校验放在菜单里</h2>
     * <p>{@code slotId} 是客户端说的，<b>必须当成不可信输入</b>。而「哪些 slotId 是仓库内容格」
     * 只有菜单自己知道（导航行从 {@link VoidWarehouseData#NAV_START} 开始、
     * 后面还有玩家背包格）。放在这里就与 {@link #clicked} 用<b>同一套边界</b>，
     * 不会出现「点击能走的格子，这条通道能走到别的格子」这种错位。</p>
     *
     * <h2>为什么取完要 {@code syncAllViewers}</h2>
     * <p>仓库的每个查看者都共享同一份库存 —— 一个人取走 1728 个圆石，
     * 别人界面上的数量必须立刻跟着变。这与翻页/排序/取货是同一条收尾规矩。</p>
     */
    public void fillToBackpack(ServerPlayer player, int slotId) {
        // ① 只认第 1..5 行的内容格。负值、导航行、玩家背包格一律不动。
        if (slotId < 0 || slotId >= VoidWarehouseData.NAV_START) {
            return;
        }
        this.pageContainer.noteInteraction();
        // ② 这一格现在到底是什么，只解析一次（数量排序 / 条目都会让它随时间变）
        DisplaySlot target = this.slotAt(slotId);
        if (target.isEmpty()) {
            return;
        }
        // ③ 模式由<b>服务端</b>自己读（跟着这个玩家的界面走），不听客户端的
        // 合成页的条目同样要扣原料 —— 否则「Ctrl+Alt 填满」在这一页会退化成吃成品库存
        VoidWarehouseWithdraw.fill(player, target.template(), this.pageContainer.shulkerMode(),
                this.pageContainer.craftScreen() && isCraftOffer(target));
        this.syncAllViewers(player);
    }

    /**
     * 翻页。页码是<b>每个玩家各自</b>的（存在 {@link VoidWarehouseViews} 里，关界面也保留），
     * 所以只重发自己这一个菜单。
     *
     * <p>客户端是纯原版的 {@code ChestMenu}，它会把「点到箭头」预测成一次拾取，
     * 于是光标上会闪一下箭头图标。这里用 {@link #syncAllViewers}（全量重发）而不是差异包，
     * 客户端拿到的就是 54 格的绝对真相，预测连同光标状态一起被摁回来 ——
     * 所以只是极短的一帧回弹，不会留下错误状态。</p>
     *
     * @return 真的换了页并发包了（{@code false} = 到头了，什么都没发，调用方要自己收尾）
     */
    private boolean flipPage(int slotId) {
        int rowIndex = slotId - VoidWarehouseData.NAV_START;
        int pageCount = this.pageContainer.pageCount();
        int current = this.pageContainer.page();

        // 只剩「上一页 / 下一页」两种翻页（首页 / 末页按钮已去掉，见 VoidWarehouseNav）
        int target = switch (rowIndex) {
            case VoidWarehouseNav.SLOT_PREV -> current - 1;
            case VoidWarehouseNav.SLOT_NEXT -> current + 1;
            default -> current;
        };
        target = Math.max(0, Math.min(target, pageCount - 1));
        if (target == current) {
            return false;
        }
        this.pageContainer.setPage(target);
        // 只有本菜单的槽位内容变了（页码是本玩家私有的）
        this.sendAllDataToRemote();
        return true;
    }

    /**
     * 切换潜影盒模式（槽位 47 的开关）。
     *
     * <p>状态存在<b>按玩家持久化的</b> {@link VoidWarehouseViews.View} 里：
     * 别人开了开关不会影响我，而我关掉界面再打开、甚至重连回来，开关还是我离开时的样子。</p>
     */
    /**
     * 底栏第 45 格：仓库页 ↔ 合成页。
     *
     * <p>两个界面共用同一个菜单、同一套 54 格 —— 只是内容源与页码不同
     * （见 {@link VoidWarehousePageContainer}）。所以这里不需要开关界面，
     * 改一下视图状态再全量重发就够了；玩家的背包、光标、潜影盒模式一样都不动。</p>
     *
     * <p>页码各自存一份（合成页七百多条，与库存页数根本不是一个量级），
     * 来回切不会把对方顶到越界。</p>
     */
    private void switchScreen(Player player) {
        boolean craft = !this.pageContainer.craftScreen();
        this.pageContainer.setCraftScreen(craft);
        if (player instanceof ServerPlayer serverPlayer) {
            // 文案交给 switchMessage 自己按语言取词：它内部就是 tr(this.en, 中文, 英文)，
            // 这里再套一层 tr 只会让人以为「传进去的是已经翻译好的字符串」。
            serverPlayer.sendSystemMessage(this.switchMessage("合成页", craft ? "已打开" : "已关闭",
                    "Crafting Page", craft ? "opened" : "closed"));
        }
        this.syncAllViewers(player);
    }

    private void toggleShulkerMode(Player player) {
        boolean enabled = !this.pageContainer.shulkerMode();
        this.pageContainer.setShulkerMode(enabled);
        this.sendAllDataToRemote();
        if (player instanceof ServerPlayer serverPlayer) {
            serverPlayer.sendSystemMessage(this.msgShulker(enabled));
        }
    }

    /**
     * 切换「数量排序」（槽位 51 的罗盘开关）。
     *
     * <p>状态同样是<b>按玩家持久化</b>的，所以「关掉界面再打开」不会把开关复位。</p>
     *
     * <p>切换后必须整页重发，因为本页 45 格<b>整体换人</b>了 ——
     * 不只是刷新图标，而是每一格指向的仓库格号都变了。</p>
     *
     * <p>页码不需要夹取：排序只改变「第 n 格放谁」，不改变 {@code entryCount()}，
     * 所以 {@code pageCount()} 与切换前一模一样。</p>
     */
    private void toggleAmountSort(Player player) {
        boolean enabled = !this.pageContainer.amountSort();
        this.pageContainer.setAmountSort(enabled);
        this.sendAllDataToRemote();
        this.message(player, this.msgSort(enabled));
    }

    /**
     * 潜影盒模式下的取出：交出<b>1 个</b>潜影盒。
     *
     * <p>顺序是「先算量 → 先查料 → 把盒子放进背包 → 放成功了才扣账」，全程
     * <b>all-or-nothing</b>：任何一步不满足就整次放弃，仓库不会被扣掉一个物品。
     * 这样绝不会出现「扣了 2 个潜影壳却因为背包满而没拿到盒子」这种账目错乱。</p>
     *
     * <p><b>盒子里装多少个</b>：真实格与「可兑」虚拟条目都按<b>一盒容量</b>封顶
     * （27 组），也就是说「尽量装满」。料 / 库存不够装满时给出一个装了实际数量的盒子，
     * 两种格子的口径完全一致 —— 虚拟条目<b>不会</b>退化成「只给一组」。</p>
     *
     * <p><b>为什么不能先「试放」再真放</b>：{@code moveItemStackTo} 不是演练，
     * 它真的会往槽位里写。拿一份副本去试放，等于把盒子放进背包一次、再放一次 ——
     * 直接复制出一个盒子（这个坑是被自检抓出来的）。所以这里的做法是
     * <b>直接放真的那一份</b>，{@code box} 是「放完之后还剩多少」。
     * 潜影盒的 {@code maxStackSize} 恒为 1，放进背包这件事天然只有「整个放进去」和
     * 「一个都没放进去」两种结果，所以「放完不为空」就等于「一点都没放进去」。</p>
     */
    private void withdrawShulkerBox(DisplaySlot target, Player player) {
        this.withdrawShulkerBox(target, player, false);
    }

    /**
     * @param forceCraft {@code true} = 合成页的配方条目：这一盒的货必须<b>靠扣原料做出来</b>，
     *                   不许拿仓库现成的那几个抵数（口径见
     *                   {@link VoidWarehouseData#withdrawCrafted}）。盒材料与外盒的账不变。
     */
    private void withdrawShulkerBox(DisplaySlot target, Player player,
                                    boolean forceCraft) {
        if (target.isEmpty()) {
            return;
        }
        ItemStack template = target.template();

        // ⓪ 这一格<b>本身就是潜影盒</b> → 不装盒，直接按散盒交出 1 个（与普通模式同一口径）。
        //
        //    为什么不能照常装：pack() 是直接 set(CONTAINER, ...) 造盒子，绕过原版
        //    「潜影盒不能装进潜影盒」的检查，于是会造出「装着 N 个潜影盒的潜影盒」——
        //    玩家把外层打开就等于凭空多出 1 个盒子。更糟的是外盒的材料账
        //    （planBoxMaterials 空盒优先）恰好也从这一格算，而下面的 take() 会先把这一格
        //    取空、把格子移除，consumeBoxMaterials 便再也扣不到，于是外盒一分钱不付。
        //    实测：仓库 5 个空盒 → 交出「1 个装着 5 个空盒的盒子」（实收 6 个）→ 送回仓库
        //    变成 5 个空盒 + 2 壳 + 1 箱，来回几轮壳和箱就无限增长（2026-11 事故）。
        //    盒子本来就是盒子，没有再装一道的理由。见 VoidWarehouseShulker#isBoxable。
        //
        //    ⚠️ 「格子本身是做盒子的材料」（潜影壳 / 箱子）<b>不在这条里</b>：它们可以装盒，
        //    但材料账必须先把「马上要交出去的那批」刨掉，见下面 ② 的预留。见 isBoxPart。
        if (!VoidWarehouseShulker.isBoxable(template)) {
            this.withdrawFrom(target, 0, player, forceCraft);
            return;
        }

        long capacity = VoidWarehouseShulker.capacity(template);

        // ① 这一格现在能拿出多少个 + （可兑条目）这一笔账怎么扣。
        //    真实格看库存、可兑条目看「现在能兑出多少」，两者都按<b>一盒容量</b>封顶。
        //
        //    ⚠️ 可兑条目这里的上限必须是「容量」而不是 offer.obtainable() 直接取 min：
        //    obtainable 是按「一盒容量」规划出来的（见 VoidWarehouseData#exchangeOffers），
        //    这里重新按容量规划一次，兼作「库存从缓存算出来到现在有没有变」的新鲜度校验 ——
        //    规划是只读的，所以放在最前面也不会动到任何账。
        long available;
        VoidWarehouseExchange.Plan exchange = null;
        if (target.entry() != null) {
            available = target.entry().amount().min(BigInteger.valueOf(capacity)).longValue();
        } else {
            // 合成页的配方条目：盒子里这 N 个必须靠扣原料做出来，不能拿库存抵
            exchange = forceCraft
                    ? this.data.planCraftedMax(target.template(), BigInteger.valueOf(capacity))
                    : this.data.planExchangeMax(target.template(), BigInteger.valueOf(capacity));
            // 🔴 <b>交付量直接取计划量</b>，绝不自己再算一遍：盒子装几个、账上扣几份料
            //    必须是<b>同一个数</b>。曾经这里写的是 `min(exchange.amount(), capacity)`，
            //    看着等价，但下面 ② 的预留还会再改一次 available，而 applyExchange 用的是
            //    这份 exchange —— 那就是「盒里 2 个、账上扣 864 个的料」（2026-11-23 P0）。
            available = exchange == null ? 0L : exchange.amount().longValue();
        }
        if (available <= 0) {
            return;
        }

        // ② 盒子材料够不够？—— 优先消耗仓库里现成的空潜影盒，不够的那些才动用潜影壳 + 箱子。
        //    必须与「聊天按数量取货」用同一份算法（WarehouseBoxes.planBoxMaterials），
        //    否则玩家会遇到「库里有空盒，却在界面里被要求补潜影壳」的分裂行为。
        WarehouseBoxes.BoxMaterials plan = this.data.planBoxMaterials(1);
        // 🔴 目标物本身就是盒子材料（潜影壳 / 箱子）：这一盒的成本只能从那批货<b>之外</b>出。
        //    所以先把要交出去的量收一点、留够 plan 里的壳 / 箱 —— 否则取走整整一盒容量之后
        //    仓库里那 2 壳 + 1 箱恰好归零，consumeBoxMaterials 只留一条 WARN，
        //    等于「1 个箱子换 1 个潜影盒」（见 VoidWarehouseShulker#isBoxPart）。
        //    例：仓库 1728 壳 + 1 箱 → 交出的那盒装 <b>1726</b> 个，另扣 2 壳 + 1 箱，账是平的。
        //    ⚠️ 但这条预留<b>只对「货从现货里出」成立</b>：合成页的配方条目是<b>现做</b>的，
        //    仓库里那几个箱子一个都不会少，拿现货量去收口只会把「能造 864 个」压成
        //    「现货 2 个」（P0 的另一半，见 VoidWarehouseWithdraw 第 ② 段的同一口径）。
        boolean leavingFromStock = !forceCraft;
        if (VoidWarehouseShulker.isBoxPart(template) && leavingFromStock) {
            long reserve = (template.is(Items.SHULKER_SHELL) ? plan.shells() : 0)
                    + (template.is(Items.CHEST) ? plan.chests() : 0);
            long have = this.data.amountExact(template)
                    .min(BigInteger.valueOf(Long.MAX_VALUE)).longValue();
            long capped = Math.min(available, Math.max(0L, have - reserve));
            if (capped <= 0) {
                this.message(player, this.msgNoBoxParts());
                return;
            }
            if (capped != available) {
                available = capped;
                // 🔴 数量一改，那份「凑够 available 个」的账就作废了 —— <b>必须重规划</b>。
                //    不重规划就是「盒里 2 个、账上扣 864 个的料」，与上面 ① 同一条不变式。
                //    ⚠️ 但只对「货是从计划里来的」成立。真实格（{@code target.entry() != null}）
                //    根本没有 exchange 这一份账：它按数量从库存里拿，amountExact 收口之后
                //    那个数就是真值。在这里无脑重规划会去问「潜影壳能不能兑换 1726 个」——
                //    壳不在兑换表里，planExchangeMax 直接给 null，于是「点壳装盒」整条路
                //    被自己的收口掐死（FillSelfCheck E13 实测：给 0 盒，正确答案是 1 盒装 1726 个）。
                if (exchange != null) {
                    exchange = this.data.planExchangeMax(template, BigInteger.valueOf(available));
                    if (exchange == null || exchange.amount().signum() <= 0) {
                        this.message(player, this.msgNoBoxParts());
                        return;
                    }
                    available = Math.min(available, exchange.amount().longValue());
                }
            }
        }
        // 🔴 最后一道闸：<b>盒里装的量 == 账上扣的量</b>。破了就整次放弃 ——
        //    宁可什么也不给，也绝不允许「交付与扣账不同源」这种凭空造物 / 凭空吞货。
        if (exchange != null && exchange.amount().longValue() != available) {
            System.out.println("[虚空仓库] WARN 盒装取货的交付量与计划量不同源，整次放弃：available="
                    + available + " plan=" + exchange.amount());
            return;
        }
        if (!this.data.hasBoxMaterials(plan, leavingFromStock ? template : ItemStack.EMPTY,
                BigInteger.valueOf(available))) {
            this.message(player, this.msgNoBoxParts());
            return;
        }

        // ③ 盒子里的东西必须在<b>把盒子放进背包之前</b>就规划好（就是上面的 exchange）。
        //    反过来做的话，万一规划失败，盒子已经进了玩家背包、仓库却一个字节都没扣 ——
        //    那就是凭空造物。这一条是这条路唯一的凭空造物入口，所以单独盯住。
        //    盒子装的就是 available 个，而 exchange 正是「凑够 available 个」的那份账，
        //    两者同源，不会出现「盒子里有 64 个、账上只扣了 2 个」这种错位。

        // ④ 真的把盒子放进背包。放不下（背包满）时 box 会原封不动剩在手上 ——
        //    此时仓库还一个字节都没动，直接放弃即可。
        ItemStack box = VoidWarehouseShulker.pack(template, (int) available);
        this.moveItemStackTo(box, VoidWarehouseData.TOTAL_SLOTS, this.slots.size(), true);
        if (!box.isEmpty()) {
            this.message(player, this.msgBoxInvFull());
            return;
        }

        // ⑤ 盒子已经进背包了，这才扣账。三步都不能失败（① ② ③ 已验过），但顺序有讲究：
        //    取出物品必须排在最前 —— 扣空盒 / 壳 / 箱会移除别的格子、让 entries 前移，
        //    若先扣材料再按 realIndex 取物，那个下标就可能已经指向别的物品了。
        if (exchange != null) {
            this.data.applyExchange(exchange);
        } else {
            // 按格子对象扣：界面「位置钉住」之后那一页记的是 Entry 本身，没有稳定下标
            this.data.takeEntry(target.entry(), (int) available);
        }
        this.data.consumeBoxMaterials(plan);
    }

    /**
     * 右键：光标空 → 取一组进背包；光标上拿着同一种物品 → 存进仓库；拿着别的物品 → 什么都不做。
     *
     * <p>「存入」走 {@link VoidWarehouseData#insert(ItemStack)}：同一种物品只会占一格，
     * 数量直接累加，所以在第 5 页放东西也会合并到第 1 页那一格上。
     * <b>「可兑」虚拟条目不支持存入</b>：它背后根本没有一格，把东西「存进去」
     * 没有任何现实含义（真要存就直接存那件物品本身，物品列表里自然会多出它的一格）。</p>
     */
    private void withdrawOrStore(DisplaySlot target, Player player) {
        if (target.isEmpty()) {
            return;
        }
        ItemStack carried = this.getCarried();
        if (!carried.isEmpty() && target.entry() != null
                && ItemStack.isSameItemSameComponents(carried, target.template())) {
            // 光标上就是同一种物品：直接存进仓库（数量累加到同一格）
            this.insert(carried, player);
            return;
        }
        this.withdrawFrom(target, target.entry() != null ? target.entry().maxStack() : 0, player);
    }

    /**
     * 合成页里这一格是不是「配方合成」条目。
     *
     * <p>只有它才谈得上「强制合成」；9 合 1 条目背后没有配方，只能按兑换走。
     * 仓库页的条目 {@code offer() == null}，恒为 {@code false}。</p>
     */
    private static boolean isCraftOffer(DisplaySlot target) {
        return target != null && target.offer() != null && target.offer().craft();
    }

    /**
     * 取出到<b>玩家背包</b>（不经过光标，物品不会悬浮在鼠标上）。
     *
     * <p>走 {@link VoidWarehouseData#withdraw}：成品有货就直接扣成品，
     * 成品一件都没有且规则允许时改用 9 合 1 兑换。<b>背包塞不下的部分原样退回仓库</b>，
     * 绝不丢、也不会凭空产生 —— 兑换那条路的退回是「整笔账反向执行 + 按实际用量重做」，
     * 精确到个位数，不是靠猜该退回哪个物品。</p>
     *
     * @param wanted 想要几个（{@code <= 0} 时按「该物品一组」算）
     */
    private void withdrawFrom(DisplaySlot target, int wanted, Player player) {
        this.withdrawFrom(target, wanted, player, false);
    }

    /**
     * @param forceCraft {@code true} = 合成页取货（左键 / 右键 / 双击 / Shift）：
     *                    <b>跳过成品库存与 9 合 1，只按配方扣原料</b>。
     *                   语义是「替我合成」，不是「从仓库拿现货」—— 见
     *                   {@link VoidWarehouseData#withdrawCrafted} 的说明。
     */
    private void withdrawFrom(DisplaySlot target, int wanted, Player player,
                              boolean forceCraft) {
        if (target.isEmpty() || player == null) {
            return;
        }
        ItemStack template = target.template();
        int ask = wanted > 0 ? wanted : Math.max(1, template.getMaxStackSize());
        Withdrawal withdrawal = forceCraft
                ? this.data.withdrawCrafted(template, BigInteger.valueOf(ask))
                : this.data.withdraw(template, BigInteger.valueOf(ask));
        if (withdrawal.isEmpty()) {
            return;
        }
        ItemStack moved = withdrawal.stack();
        this.moveItemStackTo(moved, VoidWarehouseData.TOTAL_SLOTS, this.slots.size(), true);
        if (moved.isEmpty()) {
            return;
        }
        // 背包塞不下：把没放下的那部分还回仓库（走 returnUnplaced，不受筛选规则影响，绝不丢东西）
        // 🔴 传 0 = 「保留 0 个」= 剩余全部退回。
        //   不能写成「已放下的数量」：moved 与 withdrawal.stack() 是同一个 ItemStack 引用，
        //   moveItemStackTo 已经就地 shrink 了它，所以 withdrawal.taken() 此刻已经等于「剩余」，
        //   taken() - moved.getCount() 恒为 0 —— 结果是对的，但那个算式是假的，会误导后来的人。
        withdrawal.returnUnplaced(0);
        if (player instanceof ServerPlayer serverPlayer) {
            serverPlayer.sendSystemMessage(this.msgInvFull());
        }
    }

    // ------------------------------------------------------------------ 快速丢弃

    /** 一次「整格丢弃」最多交出去多少件（= 64 个掉落物实体）。再多就分批，玩家再按一次。 */
    private static final int MAX_DROP_PER_ACTION = 4096;

    /**
     * 把仓库里这一格丢到玩家脚下（QuickCraft「快速丢弃」的仓库版）。
     *
     * <h2>为什么不复用 {@link #withdrawFrom}</h2>
     * <p>那条路是「取到背包」，背包塞不下就退回仓库；丢弃<b>不占背包</b>，必须真的生成
     * 掉落物。两者唯一的共同点是「都从仓库扣账」，所以这里同样走
     * {@link VoidWarehouseData#withdraw}，只是拿到堆叠后交给 {@code drop} 而不是
     * {@code moveItemStackTo}。</p>
     *
     * <h2>数量口径必须与客户端预测一致</h2>
     * <p>{@code button == 0} 丢 1 个；其它值丢<b>整格</b> —— 26.3 原版
     * {@code AbstractContainerMenu#doClick} 对 THROW 的 {@code button != 0} 就是
     * 「取该槽全部数量」，客户端预测与服务端这里必须是同一个答案，否则会出现
     * 「先少一整格、再被同步打回」的回弹。</p>
     *
     * <p>整格最多交出去 {@value #MAX_DROP_PER_ACTION} 件：一次生成上千个掉落物实体
     * 会把客户端卡住，剩下的留在仓库，玩家再按一次即可。</p>
     */
    private void dropFromWarehouse(DisplaySlot target, Player player, int button) {
        if (target == null || target.isEmpty() || player == null) {
            return;
        }
        // 只有真实库存格能丢。合成页的「可兑 / 可合成」条目背后没有现货，
        // 丢它等于凭空造物（与 CLONE 分支同一条拒绝理由）。
        Entry entry = target.entry();
        if (entry == null) {
            return;
        }
        int maxStack = entry.maxStack();
        // 三种点击语义，必须与客户端（原版 + neko-client）逐个对齐：
        //   button 0 → 1 个         （原版 Q）
        //   button 1 → 一组         （原版 Ctrl+Q。仓库一格可能上万，按 maxStack 收口，
        //                            而不是「整格」——那正是 0.5.9 首版被玩家报「丢大量」的原因）
        //   button 2 → 整格         （neko-client 的 Shift+Q，单次上限 MAX_DROP_PER_ACTION）
        int want = switch (button) {
            case 0 -> 1;
            case 1 -> maxStack;
            default -> entry.amount().min(BigInteger.valueOf(MAX_DROP_PER_ACTION)).intValue();
        };
        // 🔴 必须按「一组」循环扣：仓库的取货入口（withdraw / takeStack）单次最多给
        //    一个 maxStackSize，一次要 5000 个只会给你 64 个。这里直接走 takeEntry
        //    （只扣现货、不触发 9 合 1）—— 丢弃不该「先合成再丢掉」。
        int remaining = want;
        while (remaining > 0) {
            int n = Math.min(maxStack, remaining);
            int taken = this.data.takeEntry(entry, n);
            if (taken <= 0) {
                break;
            }
            dropOneStack(player, entry.template().copyWithCount(taken));
            remaining -= taken;
        }
    }

    /** 这一代 {@code ServerPlayer} 继承 {@code Player#drop(ItemStack, boolean)}，直接调即可。 */
    private static void dropOneStack(Player player, ItemStack stack) {
        if (stack.isEmpty() || !(player.level() instanceof ServerLevel level)) {
            return;
        }
        // 不调 ServerPlayer#drop：26.3 的签名在版本之间换过（Prediction / 两个 boolean），
        // 而且客户端预测也会走到同一条路 —— 手工造实体能保证「只有服务端生成一份」。
        ItemEntity entity = new ItemEntity(level,
                player.getX(), player.getY() + 0.3, player.getZ(), stack.copy());
        entity.setDefaultPickUpDelay();
        entity.setThrower(player);
        level.addFreshEntity(entity);
    }

    /**
     * 把 {@code stack} 尽可能塞进仓库。{@code stack} 会被就地清空，
     * 调用方（例如玩家的背包槽位）随后看到的就是剩余数量。
     *
     * <p>被筛选规则拒收时堆叠原样不动，并给玩家一条明确的提示 ——
     * 否则玩家只会看到「东西没进仓库」而不知道为什么。</p>
     */
    private void insert(ItemStack stack, Player player) {
        if (stack.isEmpty()) {
            return;
        }
        if (this.data.insert(stack)) {
            return;
        }
        this.reportReject(stack, player);
    }

    // ------------------------------------------------------------------ Shift 点击

    /**
     * 重写原版的 {@link ChestMenu#quickMoveStack}。
     *
     * <p>两个方向都自己算：</p>
     * <ul>
     *   <li>仓库 → 背包：取出一组；背包塞不下的部分<b>原样退回仓库</b>，绝不丢；</li>
     *   <li>背包 → 仓库：整组存入（同类合并到同一格），不经过原版的 moveItemStackTo，
     *       因为原版不认识「一种物品一格、数量无上限」这套规则。</li>
     * </ul>
     * 原版会把目标范围算成 0..53（含导航行），这也是必须重写的原因之一：不改的话
     * Shift 点击可能把物品塞进按钮格里。
     *
     * <h2>为什么两个方向都返回 {@link ItemStack#EMPTY}</h2>
     * <p>原版 {@code doClick} 的 {@code QUICK_MOVE} 分支是个循环：
     * <b>只要返回值不为空、且和那一格现在装的是同一种物品，就会再调一次</b>。
     * 我们如果把「刚搬走的那些」返回去，Shift 点击仓库格就会一直被循环调用，
     * 直到把那一整格（可能上万个）全掏进背包 —— 而文档承诺的是「取出一组」。
     * 返回空栈等于告诉原版「没有更多可搬的了」，于是<b>一次点击 = 正好一组</b>，
     * 普通模式与潜影盒模式行为一致、与排序模式无关。</p>
     *
     * <p>两个方向最后都做一次 {@link #syncAllViewers(Player)}：背包 → 仓库这条路是被原版
     * {@code doClick} 间接调用的，我们没法在 {@code clicked} 里统一收口；
     * 而它恰恰是最需要「全量重发」的一条路（客户端对 Shift 点击的预测与我们的真实语义
     * 完全不是一回事，见 {@link #syncAllViewers(Player)} 的说明）。</p>
     */
    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        if (index < 0 || index >= this.slots.size()) {
            return ItemStack.EMPTY;
        }
        Slot slot = this.slots.get(index);
        if (slot == null || !slot.hasItem()) {
            return ItemStack.EMPTY;
        }

        // 导航行不可移动（NavSlot 本身也会挡住，这里是二重保险）
        if (index >= VoidWarehouseData.NAV_START && index < VoidWarehouseData.TOTAL_SLOTS) {
            return ItemStack.EMPTY;
        }

        if (index < VoidWarehouseData.NAV_START) {
            DisplaySlot target = this.slotAt(index);
            if (target.isEmpty()) {
                return ItemStack.EMPTY;
            }
            // Shift 点击同样遵守「合成页 = 合成」：配方条目扣原料，9 合 1 条目照旧兑换
            boolean craftPick = this.pageContainer.craftScreen() && isCraftOffer(target);
            // 潜影盒模式：Shift 点击同样是「交出 1 个满潜影盒」
            if (this.pageContainer.shulkerMode()) {
                this.withdrawShulkerBox(target, player, craftPick);
                this.syncAllViewers(player);
                return ItemStack.EMPTY;
            }
            // ---- 仓库 → 玩家背包：取出一组 ----
            // 这一格是谁只解析这一次（数量排序 + 可兑条目都让视图↔数据是动态映射）
            this.withdrawFrom(target, 0, player, craftPick);
            this.syncAllViewers(player);
            return ItemStack.EMPTY;
        }

        // ---- 玩家背包 → 仓库：整组存入 ----
        ItemStack slotItem = slot.getItem();
        if (!this.data.insert(slotItem)) {
            // 带数据的物品 / 盒内带数据的潜影盒被拒收：槽位原样留在背包里，并说明原因
            this.reportReject(slotItem, player);
            return ItemStack.EMPTY;
        }
        // 收下时 insert 已把 slotItem 就地清空
        slot.setByPlayer(ItemStack.EMPTY);
        this.syncAllViewers(player);
        return ItemStack.EMPTY;
    }

    // ------------------------------------------------------------------ 工具

    /** 给玩家发一条聊天栏提示（非服务端玩家 / 自检里手工造的玩家直接忽略） */
    private void message(Player player, Component text) {
        if (player instanceof ServerPlayer serverPlayer) {
            serverPlayer.sendSystemMessage(text);
        }
    }

    /**
     * 说清楚「为什么没进仓库」。
     *
     * <p>三条拒绝理由长相完全不同，提示也分开：</p>
     * <ul>
     *   <li>潜影盒 → 是<b>盒子里</b>混了带数据的物品（盒子本身不是问题）；</li>
     *   <li>普通物品而且带数据组件 → 是它自己不合格；</li>
     *   <li>其余 → 落到「仓库已满」这条理论兜底（数量无上限，正常到不了）上。</li>
     * </ul>
     */
    private void reportReject(ItemStack stack, Player player) {
        Component text;
        if (VoidWarehouseTrigger.isVoidWarehouse(stack)) {
            text = this.msgTerminal();
        } else if (VoidWarehouseShulker.isShulkerBox(stack)) {
            text = this.msgBoxRejected();
        } else if (!VoidWarehouseData.isStorable(stack)) {
            text = this.msgRejected();
        } else {
            text = this.msgFull();
        }
        this.message(player, text);
    }

    /**
     * 数字键交换：把快捷栏第 {@code hotbarIndex} 格整组存入仓库。
     * 快捷栏那一格是空的就什么都不做；被筛选规则拒收时原样留在快捷栏里。
     */
    private void storeHotbarStack(int hotbarIndex, Player player) {
        Slot hotbar = this.hotbarSlot(hotbarIndex);
        if (hotbar == null || !hotbar.hasItem()) {
            return;
        }
        ItemStack moving = hotbar.getItem().copy();
        if (!this.data.insert(moving)) {
            this.reportReject(moving, player);
            return;
        }
        // 收下时 insert 已把 moving 就地清空，写回去等价于清空那一格
        hotbar.set(moving);
        hotbar.setChanged();
    }

    /** 按容器内下标找玩家快捷栏槽位（不依赖槽位排列顺序） */
    private Slot hotbarSlot(int hotbarIndex) {
        for (int i = VoidWarehouseData.TOTAL_SLOTS; i < this.slots.size(); i++) {
            Slot candidate = this.slots.get(i);
            if (candidate.container instanceof Inventory && candidate.getContainerSlot() == hotbarIndex) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 本页第 {@code slotId} 格背后到底是什么：真实库存格、9 合 1「可兑」虚拟条目、或空。
     *
     * <p>唯一的一处「这一格是谁」的换算（{@link VoidWarehousePageContainer#slotAt(int)}）。
     * 菜单里所有取物品的路径都<b>先调它一次、把结果存进局部变量</b>，
     * 之后渲染、扣账、判定都用同一个值 ——
     * 避免「解析两次、中间顺序变了导致点到 A 却取走 B」，
     * 也避免「渲染时是可兑条目、点击时却按真实格处理」。</p>
     */
    private DisplaySlot slotAt(int slotId) {
        return this.pageContainer.slotAt(slotId);
    }

    // ------------------------------------------------------------------ 搜索过滤（客户端搜索框的落点）

    /**
     * 挂上 / 清除本玩家的搜索过滤并全量重发（{@code neko.voidwarehouse.search} 通道调到这里）。
     *
     * <p>客户端模组把「中文 / 拼音命中」的物品 id 集合发上来（中文匹配只能在客户端做），
     * 这里解析出的 {@code Item} 集合交给页面容器；<b>空集合 = 清除过滤</b>。
     * 过滤只改「这一页装谁」，布局、导航行、点击语义一个字节不动 ——
     * 与创造模式物品栏搜索同构。纯原版客户端永远不发这条通道，此方法永不生效。</p>
     *
     * <p>之后走 {@link #sendAllDataToRemote()} 全量重发，与翻页 / 排序切换同一条路：
     * 过滤可能让整页 45 格整体换人（甚至页数变小），差异包不足以表达。</p>
     */
    public void applySearchFilter(Set<Item> filter) {
        this.pageContainer.setSearchFilter(filter);
        this.sendAllDataToRemote();
    }

    /**
     * 配方本被删过：钉住的那一页<b>立刻</b>作废并全量重发
     * （{@code neko.voidwarehouse.recipe} 通道调到这里）。
     *
     * <p>不能等 {@code IDLE_TICKS}（2 秒）：合成页那一格挂着的 {@code ExchangeOffer}
     * 是惰性算源，闭包捕获的是<b>删除前</b>的配方树 —— 窗口内点它仍会按旧表出料，
     * 等于「删掉的配方还能用」。所以删除成功后必须马上重建这一页。</p>
     *
     * <p>走 {@link #sendAllDataToRemote()} 而不是发差异，理由与翻页 / 排序 / 搜索过滤
     * 同一条：整页 45 格可能整体换人，差异包不足以表达。</p>
     */
    public void refreshAfterRecipesChanged() {
        this.pageContainer.invalidatePin();
        this.sendAllDataToRemote();
    }

    /** 搜索通道建目录用：当前菜单背后那份仓库数据（{@code SearchNetwork} 调用） */
    public VoidWarehouseData data() {
        return this.data;
    }

    /**
     * 把这次改动立刻推给所有正在看同一个仓库的玩家。
     *
     * <h2>为什么是「全量重发」而不是「发差异」</h2>
     * <p>26.3 的菜单同步换成了<b>预测 + 校验</b>机制：服务端每个槽位维护一个
     * {@code RemoteSlot}（{@code 服务端以为客户端手里是什么}），只有它和当前内容
     * <b>不一致</b>时才发差异包（{@code AbstractContainerMenu#broadcastChanges}）。
     * 而客户端在点下去的那一刻会<b>自己先跑一遍原版逻辑做预测</b>，然后把改过的槽位
     * 哈希上报（{@code HashedStack}）。</p>
     *
     * <p>问题在于：本仓库的客户端是个<b>纯原版大箱子</b>，它的预测（把物品塞进某个格子）
     * 和我们的真实语义（数量累加到「一种物品一格」上、整个页面按数量重排）完全不是一回事。
     * 一旦预测的结果和服务端某几个槽位的值「碰巧一致」，差异包就不会发，
     * 客户端就<b>永久停在自己的错误顺序上，直到关掉界面重开</b> —— 这正是
     * 「数量排序开着，新存了东西但排列没跟着变」这个 bug 的真正来源。</p>
     *
     * <p>{@link AbstractContainerMenu#sendAllDataToRemote()} 正好治这个病：它把
     * <b>全部 54 格重新取一遍当前内容</b>（{@code Slot#getItem()} → 我们的容器 →
     * 永远是当前正确顺序），用 {@code RemoteSlot#force(...)} 把服务端的「以为」直接
     * 摁成事实，再发一个全量内容包。客户端拿到的就是绝对真相，任何预测残留都被覆盖掉。
     * 代价只是一次点击多几十个物品的网络量，完全可以忽略。</p>
     */
    private void syncAllViewers(Player actor) {
        if (!(actor instanceof ServerPlayer serverPlayer)) {
            this.sendAllDataToRemote();
            return;
        }
        MinecraftServer server = serverPlayer.level().getServer();
        if (server == null) {
            this.sendAllDataToRemote();
            return;
        }
        boolean synced = false;
        for (ServerPlayer other : server.getPlayerList().getPlayers()) {
            if (other.containerMenu instanceof VoidWarehouseMenu menu && menu.data == this.data) {
                menu.sendAllDataToRemote();
                // 目录跟着库存走：光重发 54 格不够，客户端搜索索引还是旧的那份。
                SearchNetwork.pushCatalog(other, this.data);
                synced = true;
            }
        }
        if (!synced) {
            this.sendAllDataToRemote();
            SearchNetwork.pushCatalog(serverPlayer, this.data);
        }
    }
}
