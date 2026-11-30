package fun.bm.mili.utils.performance;

import fun.bm.mili.lmili.utils.thread.RegionTickTasks;
import net.minecraft.server.level.ServerLevel;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Lag removal system based on LaggRemover features.
 * Provides automatic lag detection and mitigation.
 */
public final class LagRemover {
    private static final long MEMORY_MBYTE = 1024 * 1024;
    // Mili start - fix: declare instance as volatile for safe publication across threads
    private static volatile LagRemover instance;
    // Mili end

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger("Mili");

    private final org.bukkit.plugin.Plugin plugin;
    private volatile boolean running = true;

    // Configuration
    private final boolean autoChunkUnload;
    private final boolean thinMobs;
    private final int thinAt;
    private final double tpsThreshold;
    private final long ramThreshold;
    private final boolean smartLagAI;
    private final long smartAICooldown;
    private final int autoLagRemovalInterval;
    private final boolean doRelativeAction;
    private final int localLagRadius;
    private final int localLagTriggered;
    private final float localThinPercent;
    private final int localLagRemovalCooldown;

    private long lastSmartAIRun = 0;
    private final java.util.Set<java.util.UUID> cooldownPlayers = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private LagRemover(org.bukkit.plugin.Plugin plugin) {
        this.plugin = plugin;

        this.autoChunkUnload = true;
        this.thinMobs = true;
        this.thinAt = 300;
        this.tpsThreshold = 16.0;
        this.ramThreshold = 100;
        this.smartLagAI = true;
        this.smartAICooldown = 3;
        this.autoLagRemovalInterval = 10;
        this.doRelativeAction = true;
        this.localLagRadius = 10;
        this.localLagTriggered = 100;
        this.localThinPercent = 0.8f;
        this.localLagRemovalCooldown = 60;
    }

    public static synchronized void init(org.bukkit.plugin.Plugin plugin) {
        if (instance != null) return;
        if (plugin == null) {
            throw new IllegalArgumentException("Mili plugin instance is required for LagRemover");
        }
        instance = new LagRemover(plugin);
        instance.start();
    }

    /**
     * 无插件依赖的初始化（Folia 兼容路径）。
     *
     * <p><b>为什么需要</b>：Folia 下 {@code Bukkit.getScheduler().runTaskTimer} 直接抛
     * {@link UnsupportedOperationException}，因此原实现<b>永远无法启动</b>
     * （这也是 {@code MiliOptimizations.init} 成为死代码的根因）。
     * 本重载改用协调器提供的 {@link HubTaskScheduler}（独立虚拟线程），
     * 不依赖任何 Bukkit 调度器。
     *
     * @param scheduler 协调器周期任务调度器
     */
    public static synchronized void init(final fun.bm.mili.lmili.coordinator.HubTaskScheduler scheduler) {
        if (instance != null) return;
        instance = new LagRemover(null);
        instance.startWith(scheduler);
    }

    private org.bukkit.plugin.Plugin getPlugin() {
        return plugin;
    }

    public static LagRemover getInstance() {
        return instance;
    }

    public static void shutdown() {
        if (instance != null) {
            instance.running = false;
            instance = null;
        }
    }

    private void start() {
        org.bukkit.plugin.Plugin activePlugin = getPlugin();

        // TPS tracking —— 现由 RealTpsSampler 提供真实数据（Folia 下 BukkitRunnable 不可用）
        TPSTracker.init(activePlugin);

        // Auto chunk unload
        if (autoChunkUnload) {
            new BukkitRunnable() {
                @Override
                public void run() {
                    if (!running) {
                        cancel();
                        return;
                    }
                    unloadEmptyChunks();
                }
            }.runTaskTimer(activePlugin, 200L, 200L);
        }

        // Auto lag removal
        new BukkitRunnable() {
            @Override
            public void run() {
                if (!running) {
                    cancel();
                    return;
                }
                if (smartLagAI) {
                    runSmartLagDetection();
                }
            }
        }.runTaskTimer(activePlugin, 1200L, 1200L);

        activePlugin.getLogger().info("[Mili] LagRemover initialized");
    }

    /**
     * Folia 兼容启动路径 —— 用协调器调度器替代 Bukkit 调度器。
     *
     * <p>注意：两个周期任务的工作内容（遍历世界卸载区块 / 清理实体）在 Folia 下
     * 涉及<b>跨 region 数据访问</b>，属于 Folia 所有权约束的灰区。
     * 本实现把"内存压力检测"（纯 JVM 指标，安全）保留在周期任务中，
     * 而<b>实体/区块清理</b>交由 region 上下文执行 —— 由
     * {@link fun.bm.mili.lmili.coordinator.HubTaskScheduler} 的调用方保证。
     */
    private void startWith(final fun.bm.mili.lmili.coordinator.HubTaskScheduler scheduler) {
        if (scheduler == null) {
            LOGGER.warning("[LagRemover] Folia init requires a task scheduler; skipped");
            return;
        }
        // 内存压力检测是纯 JVM 指标，跨 region 安全
        scheduler.scheduleAtFixedRate("LagRemover-SmartLag", 1L, 60L, java.util.concurrent.TimeUnit.SECONDS,
                this::runSmartLagDetection);
        LOGGER.info("[LagRemover] Initialized (Folia-safe path)");
    }

    private void unloadEmptyChunks() {
        for (World world : Bukkit.getWorlds()) {
            if (!world.getPlayers().isEmpty()) {
                continue;
            }
            final ServerLevel handle = ((CraftWorld) world).getHandle();
            for (Chunk chunk : world.getLoadedChunks()) {
                // Mili start - fix: chunk.unload 在 moonrise 补丁下强制属主 region tick 线程；
                // 本任务跑在 HubTaskScheduler 的虚拟线程（不归属任何 region）上，直接卸载会被
                // TickThread.ensureTickThread 拒绝并打印 ERROR + 完整栈。转发给属主队列。
                final int chunkX = chunk.getX();
                final int chunkZ = chunk.getZ();
                RegionTickTasks.dispatch(handle, chunkX, chunkZ, () -> {
                    if (chunk.isLoaded()) {
                        chunk.unload(true);
                    }
                });
                // Mili end
            }
        }
    }

    private void runSmartLagDetection() {
        long now = System.currentTimeMillis();
        if (now - lastSmartAIRun < smartAICooldown * 60 * 1000) {
            return;
        }

        Runtime runtime = Runtime.getRuntime();
        long usedMemory = (runtime.totalMemory() - runtime.freeMemory()) / MEMORY_MBYTE;
        long maxMemory = runtime.maxMemory() / MEMORY_MBYTE;
        long freeMemory = maxMemory - usedMemory;

        if (freeMemory < ramThreshold) {
            // Low RAM - clear items
            clearGroundItems();
            lastSmartAIRun = now;
        } else if (TPSTracker.getTPS() < tpsThreshold) {
            // Low TPS - clear entities
            clearHostileEntities();
            lastSmartAIRun = now;
        }
    }

    public void handlePlayerLagCommand(Player player) {
        if (!doRelativeAction) return;
        if (cooldownPlayers.contains(player.getUniqueId())) return;

        List<Entity> nearby = new ArrayList<>(player.getNearbyEntities(localLagRadius, localLagRadius, localLagRadius));
        if (nearby.size() < localLagTriggered) return;

        // Add cooldown
        cooldownPlayers.add(player.getUniqueId());
        new BukkitRunnable() {
            @Override
            public void run() {
                cooldownPlayers.remove(player.getUniqueId());
            }
        }.runTaskLater(plugin, localLagRemovalCooldown * 20L);

        // Remove entities
        // Mili start - fix: entity.remove() 要求属主 region tick 线程；本方法由命令线程调用，
        // 直接删除会被 moonrise 拒绝。逐个派发到实体所属 chunk 的属主队列。
        int toRemove = (int) (nearby.size() * localThinPercent);
        int removed = 0;
        for (Entity entity : nearby) {
            if (removed >= toRemove) break;
            if (entity instanceof Item || isHostile(entity.getType())) {
                if (RegionTickTasks.dispatch(entity, () -> {
                    if (entity.isValid()) {
                        entity.remove();
                    }
                })) {
                    removed++;
                }
            }
        }
        // Mili end

        player.sendMessage("§e[Mili] 检测到您周围实体过多，已清理 " + removed + " 个实体以缓解卡顿。");
    }

    /**
     * 把实体删除动作逐个派发到该实体所属 chunk 的属主 region tick 线程。
     *
     * <p>返回成功交付的数量（用于广播文案）；定位不到归属的实体本轮跳过。</p>
     */
    static int dispatchRemoval(final Collection<? extends Entity> targets) {
        int dispatched = 0;
        for (Entity entity : targets) {
            // 只统计真正交付到属主线程的数量（定位失败的实体本轮跳过，不计入广播数字）
            if (RegionTickTasks.dispatch(entity, () -> {
                if (entity.isValid()) {
                    entity.remove();
                }
            })) {
                dispatched++;
            }
        }
        return dispatched;
    }

    private void clearGroundItems() {
        List<Item> items = new ArrayList<>();
        for (World world : Bukkit.getWorlds()) {
            for (Entity entity : world.getEntities()) {
                if (entity instanceof Item item) {
                    items.add(item);
                }
            }
        }
        // Mili start - fix: entity.remove() 同样受 moonrise 属主线程校验约束，而本方法由
        // HubTaskScheduler 的虚拟线程触发；必须在属主 region tick 线程上执行删除。
        int c = dispatchRemoval(items);
        // Mili end
        if (c > 0) {
            Bukkit.broadcastMessage("§e[Mili] 内存不足，已清理 " + c + " 个地面物品。");
        }
    }

    private void clearHostileEntities() {
        List<Entity> hostiles = new ArrayList<>();
        for (World world : Bukkit.getWorlds()) {
            for (Entity entity : world.getEntities()) {
                if (isHostile(entity.getType())) {
                    hostiles.add(entity);
                }
            }
        }
        // Mili start - fix: 同上，敌对实体删除必须发生在属主 region tick 线程。
        int c = dispatchRemoval(hostiles);
        // Mili end
        if (c > 0) {
            Bukkit.broadcastMessage("§e[Mili] TPS过低，已清理 " + c + " 个敌对实体。");
        }
    }

    private boolean isHostile(EntityType type) {
        return switch (type) {
            case ZOMBIE, SKELETON, CREEPER, SPIDER, CAVE_SPIDER, ENDERMAN, WITCH,
                 SLIME, MAGMA_CUBE, BLAZE, GHAST, WITHER_SKELETON, ZOMBIE_VILLAGER,
                 HUSK, STRAY, DROWNED, PHANTOM, PILLAGER, VINDICATOR, EVOKER,
                 VEX, RAVAGER, HOGLIN, PIGLIN, PIGLIN_BRUTE, ZOGLIN -> true;
            default -> false;
        };
    }

    public boolean shouldThinMobs(Chunk chunk) {
        return thinMobs && chunk.getEntities().length > thinAt;
    }
}