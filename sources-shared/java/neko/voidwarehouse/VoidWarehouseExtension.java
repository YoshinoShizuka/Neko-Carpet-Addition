package neko.voidwarehouse;

import carpet.CarpetExtension;
import carpet.CarpetServer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import neko.automending.TranslationLoader;
import neko.voidwarehouse.restock.PrinterPlaceNotifier;
import neko.voidwarehouse.restock.VoidWarehouseRestockSettings;

import java.util.Map;

/**
 * 虚空仓库的 Carpet 扩展。
 *
 * <p>与 {@code AutoMendingExtension} 并存，各自注册自己的规则类；
 * 这样不需要改动 AutoMending 的任何逻辑。</p>
 */
public class VoidWarehouseExtension implements CarpetExtension {
    private static final VoidWarehouseExtension INSTANCE = new VoidWarehouseExtension();

    private VoidWarehouseExtension() {
    }

    public static void init() {
        CarpetServer.manageExtension(INSTANCE);
    }

    @Override
    public void onGameStarted() {
        CarpetServer.settingsManager.parseSettingsClass(VoidWarehouseSettings.class);
        // 补货规则单独成类：它只存在于能用 Fabric networking 的那几个版本
        CarpetServer.settingsManager.parseSettingsClass(VoidWarehouseRestockSettings.class);
    }

    /**
     * 把本模组 {@code assets/carpet_neko_addition/lang/<lang>.json} 里的规则名与描述交给 Carpet。
     *
     * <p><b>这是 Carpet 扩展的契约，不是可选项</b>：Carpet 在 {@code SettingsManager} 构造时
     * 遍历每个扩展调一次，把结果并进它的翻译表；而 {@code ParsedRule} 的描述
     * <b>是在解析规则那一刻就从这张表里快照下来的</b>
     * （{@code Translations.trOrNull("carpet.rule.<名字>.desc")}），之后换语言也不会重新取。
     * 所以扩展不实现它，规则就会被解析成「没有描述」。</p>
     *
     * <p>之前这几个键是被 {@code neko.automending.AutoMendingExtension#canHasTranslations}
     * 顺带注册的（两条规则共用同一个 lang 文件），表面上能显示。但那是一条<b>没有人写下来的
     * 隐式依赖</b>：哪天 autoMending 那个扩展被拆出去、被条件注册、或者换了 lang 文件，
     * 虚空仓库这六条规则会一起「没有描述」，而且不会有任何报错。
     * 「每条规则各自一个扩展」的规矩本来就要求各自把契约实现完整，所以这里补上。</p>
     */
    @Override
    public Map<String, String> canHasTranslations(String lang) {
        return TranslationLoader.load(lang);
    }

    /**
     * 规则被关掉时，已打开的界面必须安全关闭。
     *
     * <p>{@code closeContainer()} 会让原版调用 {@code removed()}，
     * 而 {@code removed()} 会把光标上的物品放回背包（塞不下就存进仓库），
     * 所以仓库内容会原地留在存档里，不会掉落也不会清空。</p>
     *
     * <h2>顺带做 9 合 1 兑换表的惰性绑定</h2>
     * <p>配方是<b>跟着数据包重载</b>的，服务器构造完成的那一刻还不一定读好，
     * 所以不能挂在 {@code onGameStarted} 上。第一次 tick 时按真实配方复核一遍静态表
     * （见 {@link VoidWarehouseExchangeBootstrap}），之后每个 tick 只是一次引用比较。</p>
     */
    @Override
    public void onTick(MinecraftServer server) {
        // 「可兑表」的重算按 tick 合并，需要一个 tick 戳（见 VoidWarehouseData#serverTick）。
        // 写在这里、且在任何提前返回之前：规则关着时也要推进，否则重新打开时会拿到很旧的名单。
        // 是 static 调用，不碰 VoidWarehouse.data()，所以不会牵动「空壳闸门」那条异常路径。
        VoidWarehouseData.noteServerTick(server.getTickCount());

        // 库存变动后主动补发搜索目录（开着界面时客户端不会自己再要一次）。
        // 放在规则判断之前：关规则那一刻攒下的改动也要发出去。
        neko.voidwarehouse.search.SearchNetwork.tickCatalog(server);

        // 「方块掉落物直接进虚空仓库」的聊天提示：按玩家汇总、每秒最多一条（见 VoidWarehouseBlockDrops#tick）。
        // 必须在「规则关着就提前 return」之前 —— 规则刚被关掉时，攒下的那几条也要发出去。
        VoidWarehouseBlockDrops.tick(server);

        // 「直接放置从仓库扣料」的聊天提示：同一套「按玩家汇总、每秒最多一条」
        // （见 PrinterPlaceNotifier#tick）。直放是全模组最高频的动作（实机峰值 34 次/秒），
        // 一次一条会把聊天栏刷穿。同样必须在「规则关着就提前 return」之前。
        PrinterPlaceNotifier.tick(server);

        if (VoidWarehouseSettings.voidWarehouse && VoidWarehouseSettings.voidWarehouseExchange) {
            VoidWarehouseExchangeBootstrap.tick(server);
        }
        if (VoidWarehouseSettings.voidWarehouse) {
            return;
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player.containerMenu instanceof VoidWarehouseMenu) {
                player.closeContainer();
            }
        }
    }

    /**
     * 数据包重载（{@code /reload}）会换掉整张配方表，上一次的复核结论必须作废重做。
     *
     * <p>不作废的后果很隐蔽：管理员用数据包删掉某条 9 合 1 配方，玩家那边却还能兑 ——
     * 而「执行兑换」是不走 {@code RecipeManager} 的（我们自己按静态表扣账），
     * 所以这件事只有启动期这一道校验能拦住。</p>
     */
    @Override
    public void onReload(MinecraftServer server) {
        VoidWarehouseExchangeBootstrap.invalidate();
    }
}
