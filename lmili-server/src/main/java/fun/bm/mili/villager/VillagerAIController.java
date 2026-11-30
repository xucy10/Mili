package fun.bm.mili.villager;

import fun.bm.mili.config.modules.optimizations.VillagerOptimizerConfig;
import fun.bm.mili.lmili.utils.thread.RegionTickTasks;
import fun.bm.mili.lmili.utils.thread.RegionTickTasks.EntityChunkRef;
import fun.bm.mili.utils.performance.TPSTracker;
import org.bukkit.Chunk;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Villager;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.jetbrains.annotations.NotNull;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 村民 AI 控制器 —— 管理村民 AI 状态和活跃度判定。
 */
public final class VillagerAIController {

    private final NamespacedKey lobotomizedKey;
    private final NamespacedKey wakeByCommandKey;
    private final NamespacedKey forceLobotomizedKey;

    private final Set<Villager> activeVillagers = ConcurrentHashMap.newKeySet();
    private final Set<Villager> inactiveVillagers = ConcurrentHashMap.newKeySet();
    private final Map<Chunk, Long> changedChunks = new ConcurrentHashMap<>();
    private final VillagerActivityPolicy activityPolicy;
    private final BlockClassifier blockClassifier;

    private volatile boolean shuttingDown = false;
    private long lastProcessTime = 0;

    /** 每轮最多重新判定的活跃村民数：异步派发有队列成本，超出部分顺延到下一轮。 */
    private static final int MAX_ACTIVE_EVAL_PER_ROUND = 256;
    private long evalRound = 0L;

    public VillagerAIController(org.bukkit.plugin.Plugin plugin,
                                 NamespacedKey lobotomizedKey,
                                 NamespacedKey wakeByCommandKey,
                                 NamespacedKey forceLobotomizedKey) {
        this.lobotomizedKey = lobotomizedKey;
        this.wakeByCommandKey = wakeByCommandKey;
        this.forceLobotomizedKey = forceLobotomizedKey;
        this.blockClassifier = BlockClassifier.fromServerRegistry();

        Set<String> exemptNames = new HashSet<>();
        for (String name : VillagerOptimizerConfig.alwaysActiveNames) {
            exemptNames.add(name.toLowerCase());
        }

        this.activityPolicy = new VillagerActivityPolicy(
                VillagerOptimizerConfig.lobotomizePassengers,
                VillagerOptimizerConfig.onlyProfessions,
                VillagerOptimizerConfig.onlyWithExperience,
                VillagerOptimizerConfig.checkRoof,
                VillagerOptimizerConfig.ignoreStuckInDoors,
                VillagerOptimizerConfig.ignoreNonSolidBlocks,
                exemptNames,
                blockClassifier
        );
    }

    /**
     * 实体定位器：从 Bukkit 实体解析其当前所属区块。
     *
     * <p>抽成可替换字段是为了让单测能在没有 Minecraft 运行时的环境下验证派发行为；
     * 生产默认实现是 {@link RegionTickTasks#locate}（内部使用不受线程检查约束的 raw 句柄）。</p>
     */
    @FunctionalInterface
    interface EntityLocator {
        EntityChunkRef locate(org.bukkit.entity.Entity entity);
    }

    static volatile EntityLocator entityLocator = RegionTickTasks::locate;

    /**
     * 把针对单个村民的操作交给其所在 chunk 的属主 region tick 线程执行。
     *
     * <p>实体状态访问（{@code customName} / {@code getLocation} / {@code setAware} /
     * PDC 读写 …）在 moonrise 补丁下要求调用线程拥有该实体所属的 region；而本模块的周期
     * 任务跑在 LMili 的全局 tick 队列上（不归属任何 region），直接访问会被拒绝并打印
     * ERROR + 完整栈。因此所有触实体的操作都必须经由此方法派发。</p>
     *
     * <p>任务体内先复核实体仍在目标 chunk，若等待期间已跨区则改投新位置（最多两次）。
     * 拿不到实体定位时静默跳过本轮，绝不回退到当前线程执行。</p>
     */
    public void runOnEntityThread(@NotNull final Villager villager, @NotNull final Runnable action) {
        runOnEntityThread(villager, action, 0);
    }

    private void runOnEntityThread(final Villager villager, final Runnable action, final int depth) {
        try {
            final EntityChunkRef ref = entityLocator.locate(villager);
            if (ref == null) return;
            RegionTickTasks.dispatch(ref.level(), ref.chunkX(), ref.chunkZ(), () -> {
                if (!villager.isValid()) {
                    removeVillager(villager);
                    return;
                }
                // Mili start - fix: 投递等待期间实体可能跨过 region 边界，需复核后改投
                if (depth < 2) {
                    final EntityChunkRef now = entityLocator.locate(villager);
                    if (now != null && (now.chunkX() != ref.chunkX() || now.chunkZ() != ref.chunkZ())) {
                        runOnEntityThread(villager, action, depth + 1);
                        return;
                    }
                }
                // Mili end
                try {
                    action.run();
                } catch (final Throwable t) {
                    // fail-safe：与模块既有容错策略一致，单实体失败不影响其它村民
                }
            });
        } catch (final Throwable t) {
            // fail-safe：调度设施不可用时放弃本轮，不回退到当前线程
        }
    }

    /**
     * 登记村民。<b>必须在实体所属 region tick 线程上调用</b>（事件回调或 {@link #runOnEntityThread}）。
     */
    public void addVillager(Villager villager) {
        if (shuttingDown) return;

        PersistentDataContainer pdc = villager.getPersistentDataContainer();
        boolean isForce = pdc.has(forceLobotomizedKey, PersistentDataType.BYTE);
        boolean isWake = pdc.has(wakeByCommandKey, PersistentDataType.BYTE);

        if (isForce) {
            lobotomize(villager);
        } else if (isWake) {
            activate(villager);
        } else {
            boolean wasLobotomized = VillagerOptimizerConfig.persistState &&
                    pdc.has(lobotomizedKey, PersistentDataType.BYTE);
            if (wasLobotomized) {
                lobotomize(villager);
            } else {
                activate(villager);
            }
        }
    }

    public void removeVillager(Villager villager) {
        activeVillagers.remove(villager);
        inactiveVillagers.remove(villager);
    }

    public void activate(Villager villager) {
        villager.setAware(true);
        villager.removePotionEffect(PotionEffectType.WATER_BREATHING);
        if (VillagerOptimizerConfig.silentLobotomized) {
            villager.setSilent(false);
        }
        activeVillagers.add(villager);
        inactiveVillagers.remove(villager);
    }

    public void lobotomize(Villager villager) {
        villager.setAware(false);
        villager.addPotionEffect(new PotionEffect(PotionEffectType.WATER_BREATHING, Integer.MAX_VALUE, 0, false, false, false));
        if (VillagerOptimizerConfig.silentLobotomized) {
            villager.setSilent(true);
        }
        activeVillagers.remove(villager);
        inactiveVillagers.add(villager);

        if (VillagerOptimizerConfig.persistState) {
            villager.getPersistentDataContainer().set(lobotomizedKey, PersistentDataType.BYTE, (byte) 1);
        }
    }

    public void onChunkChanged(Chunk chunk) {
        changedChunks.put(chunk, System.currentTimeMillis());
    }

    public boolean shouldBeActive(Villager villager) {
        String name = "";
        if (villager.customName() != null) {
            name = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(villager.customName()).toLowerCase();
        }

        org.bukkit.Location loc = villager.getLocation();
        VillagerState state = new VillagerState(
                name,
                villager.isSwimming(),
                villager.isSleeping(),
                villager.getVehicle() != null,
                villager.getProfession() == Villager.Profession.NONE,
                villager.getVillagerExperience(),
                loc.getBlockX(),
                loc.getBlockY(),
                loc.getBlockZ()
        );

        BlockGrid grid = new BlockGrid(villager.getWorld(), state.blockX(), state.blockY(), state.blockZ(), 1);
        return activityPolicy.shouldBeActive(state, grid);
    }

    public void processChunks() {
        if (shuttingDown) return;

        // TPS-based interval scaling
        long checkInterval = VillagerOptimizerConfig.checkInterval;
        if (VillagerOptimizerConfig.tpsScaleEnabled && TPSTracker.getTPS() < VillagerOptimizerConfig.tpsScaleThreshold) {
            checkInterval = (long) (checkInterval * VillagerOptimizerConfig.tpsScaleFactor);
        }

        long now = System.currentTimeMillis();
        if (now - lastProcessTime < checkInterval * 50) {
            if (changedChunks.size() > 1000) {
                changedChunks.clear();
            }
            return;
        }
        lastProcessTime = now;

        // Process changed chunks（chunk API 无属主线程检查，可安全取实体列表）
        Iterator<Map.Entry<Chunk, Long>> it = changedChunks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Chunk, Long> entry = it.next();
            it.remove();
            Chunk chunk = entry.getKey();
            if (!chunk.isLoaded()) {
                continue;
            }

            for (org.bukkit.entity.Entity entity : chunk.getEntities()) {
                if (entity instanceof Villager villager && inactiveVillagers.contains(villager)) {
                    // Mili start - fix: 判定涉及实体状态读取（customName/location/BlockGrid），
                    // 必须派发到该村民所属 region tick 线程，不能在全局 tick 线程直接执行。
                    runOnEntityThread(villager, () -> {
                        if (shouldBeActive(villager)) {
                            activate(villager);
                        }
                    });
                    // Mili end
                }
            }
        }

        // Process active villagers（轮转抽样，逐实体派发到属主线程）
        if (activeVillagers.isEmpty()) return;
        final List<Villager> snapshot = new ArrayList<>(activeVillagers);
        final int budget = Math.min(MAX_ACTIVE_EVAL_PER_ROUND, snapshot.size());
        for (int i = 0; i < budget; i++) {
            final int index = (int) (((evalRound++) & Long.MAX_VALUE) % snapshot.size());
            final Villager villager = snapshot.get(index);
            runOnEntityThread(villager, () -> {
                if (!villager.isValid() || villager.isDead()) {
                    removeVillager(villager);
                    return;
                }
                if (!shouldBeActive(villager)) {
                    lobotomize(villager);
                }
            });
        }
    }

    public void shutdown() {
        shuttingDown = true;
        activeVillagers.clear();
        inactiveVillagers.clear();
        changedChunks.clear();
    }

    public Set<Villager> getActiveVillagers() {
        return Collections.unmodifiableSet(activeVillagers);
    }

    public Set<Villager> getInactiveVillagers() {
        return Collections.unmodifiableSet(inactiveVillagers);
    }

    public Set<Villager> getAllTrackedVillagers() {
        Set<Villager> all = new HashSet<>(activeVillagers);
        all.addAll(inactiveVillagers);
        return all;
    }

    public NamespacedKey getLobotomizedKey() {
        return lobotomizedKey;
    }

    public NamespacedKey getWakeByCommandKey() {
        return wakeByCommandKey;
    }

    public NamespacedKey getForceLobotomizedKey() {
        return forceLobotomizedKey;
    }
}
