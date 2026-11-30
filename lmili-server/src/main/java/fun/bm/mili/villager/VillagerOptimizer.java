package fun.bm.mili.villager;

import fun.bm.mili.config.modules.optimizations.VillagerOptimizerConfig;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Villager;
import org.bukkit.event.Listener;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.util.Set;

/**
 * 村民优化器 —— 协调 AI 控制、事件处理、补货逻辑。
 *
 * <p>内部委托给：
 * <ul>
 *   <li>{@link VillagerAIController} —— AI 状态控制</li>
 *   <li>{@link VillagerEventHandler} —— Bukkit 事件监听</li>
 *   <li>{@link VillagerRestockProcessor} —— 补货逻辑</li>
 * </ul>
 */
public final class VillagerOptimizer implements Listener {

    private static volatile VillagerOptimizer instance;
    private static org.bukkit.scheduler.BukkitTask processTask;

    private final VillagerAIController aiController;
    private final VillagerEventHandler eventHandler;
    private final VillagerRestockProcessor restockProcessor;

    private final NamespacedKey lobotomizedKey;
    private final NamespacedKey wakeByCommandKey;
    private final NamespacedKey forceLobotomizedKey;
    private final NamespacedKey lastRestockCheckDayTimeKey;
    private final NamespacedKey lastRestockTickKey;
    private final NamespacedKey restocksTodayKey;

    private VillagerOptimizer(Plugin plugin) {
        Plugin activePlugin = plugin;
        this.lobotomizedKey = new NamespacedKey(activePlugin, "mili_lobotomized");
        this.wakeByCommandKey = new NamespacedKey(activePlugin, "mili_wake");
        this.forceLobotomizedKey = new NamespacedKey(activePlugin, "mili_force_lobotomy");
        this.lastRestockCheckDayTimeKey = new NamespacedKey(activePlugin, "mili_last_restock");
        // 修复：新增单调游戏刻基线。旧键存的是世界时钟，被 /time set、睡眠跳时和
        // advance_time=false 破坏，不能用作"经过时间"的基准。
        this.lastRestockTickKey = new NamespacedKey(activePlugin, "mili_last_restock_tick");
        this.restocksTodayKey = new NamespacedKey(activePlugin, "mili_restocks_today");

        this.aiController = new VillagerAIController(plugin, lobotomizedKey, wakeByCommandKey, forceLobotomizedKey);
        this.eventHandler = new VillagerEventHandler(aiController);
        this.restockProcessor = new VillagerRestockProcessor(plugin, lastRestockCheckDayTimeKey, lastRestockTickKey, restocksTodayKey);
    }

    public static synchronized void init(Plugin plugin) {
        if (!VillagerOptimizerConfig.enabled || instance != null) return;
        instance = new VillagerOptimizer(plugin);
        Plugin activePlugin = plugin;
        Bukkit.getPluginManager().registerEvents(instance.eventHandler, activePlugin);

        // Scan existing villagers（登记需读写实体 PDC，必须派发到各村民所属 region 线程）
        for (org.bukkit.World world : Bukkit.getWorlds()) {
            for (Entity entity : world.getEntities()) {
                if (entity instanceof Villager villager) {
                    // Mili start - fix: 启动扫描发生在全局 tick 上下文，addVillager 会触碰
                    // 实体状态；改为派发到该村民所属 region tick 线程执行。
                    instance.aiController.runOnEntityThread(villager,
                            () -> instance.aiController.addVillager(villager));
                    // Mili end
                }
            }
        }

        // Start chunk processing task
        processTask = new BukkitRunnable() {
            @Override
            public void run() {
                if (instance != null) {
                    instance.aiController.processChunks();
                    // Process restock for inactive villagers（同样必须发生在属主 region 线程）
                    for (Villager villager : instance.aiController.getInactiveVillagers()) {
                        // Mili start - fix: tryRestock 内部直接读实体（工作站/交易），不能在
                        // 全局 tick 线程执行；旧的前置 isValid/isDead 检查也是实体访问，一并
                        // 收进派发任务内。
                        instance.aiController.runOnEntityThread(villager,
                                () -> instance.restockProcessor.tryRestock(villager));
                        // Mili end
                    }
                }
            }
        }.runTaskTimer(activePlugin, 5L, 5L);

        activePlugin.getLogger().info("[Mili] VillagerOptimizer initialized");
    }

    public static VillagerOptimizer getInstance() {
        return instance;
    }

    public static void shutdown() {
        if (instance != null) {
            if (processTask != null) {
                processTask.cancel();
                processTask = null;
            }
            instance.aiController.shutdown();
            instance = null;
        }
    }

    // ========================================================================
    // Public API
    // ========================================================================

    public Set<Villager> getActiveVillagers() {
        return aiController.getActiveVillagers();
    }

    public Set<Villager> getInactiveVillagers() {
        return aiController.getInactiveVillagers();
    }

    public void toggleLobotomy(Villager villager) {
        // Mili start - fix: PDC 读写、setAware/addPotionEffect 都受 moonrise 属主线程校验约束，
        // 而本入口可能在命令/全局线程被调用。统一派发到该村民所属的 region tick 线程执行。
        aiController.runOnEntityThread(villager, () -> toggleLobotomyOnEntityThread(villager));
        // Mili end
    }

    private void toggleLobotomyOnEntityThread(final Villager villager) {
        var pdc = villager.getPersistentDataContainer();
        if (aiController.getInactiveVillagers().contains(villager)) {
            // Activate
            pdc.remove(lobotomizedKey);
            pdc.remove(forceLobotomizedKey);
            pdc.set(wakeByCommandKey, PersistentDataType.BYTE, (byte) 1);
            aiController.activate(villager);
        } else {
            // Lobotomize
            pdc.remove(wakeByCommandKey);
            pdc.set(forceLobotomizedKey, PersistentDataType.BYTE, (byte) 1);
            aiController.lobotomize(villager);
        }
    }
}
