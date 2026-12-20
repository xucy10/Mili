package fun.bm.mili.villager;

import fun.bm.mili.config.modules.optimizations.VillagerOptimizerConfig;
import fun.bm.mili.performance.TPSTracker;
import org.bukkit.*;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Villager;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import fun.bm.mili.performance.LagRemover;

/**
 * Advanced villager AI optimizer combining LaggRemover and VillagerLobotomizer features.
 * Disables AI for trapped villagers while preserving trading functionality.
 */
public final class VillagerOptimizer {
    // Mili start - fix: instance 字段不是 volatile，可能导致多线程可见性问题
    private static volatile VillagerOptimizer instance;
    // Mili end

    // Mili start - fix: 定时任务在 shutdown 中从不取消，导致任务泄漏。
    // Folia migration: the task is now a region-scheduler ScheduledTask instead of a
    // legacy BukkitTask (Bukkit.getScheduler() throws under Folia).
    private static volatile ScheduledTask processTask;
    // Mili end

    private final Plugin plugin;
    private final NamespacedKey lobotomizedKey;
    private final NamespacedKey wakeByCommandKey;
    private final NamespacedKey forceLobotomizedKey;
    // Mili start - extracted collaborators (event surface + restock scheduling)
    private final VillagerEventHandler eventHandler;
    private final VillagerRestockProcessor restockProcessor;
    // Mili end

    private final Set<Villager> activeVillagers = ConcurrentHashMap.newKeySet();
    private final Set<Villager> inactiveVillagers = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> villagerTaskIntervals = new ConcurrentHashMap<>();
    private final Map<Chunk, Long> changedChunks = new ConcurrentHashMap<>();
    private final VillagerActivityPolicy activityPolicy;
    private final BlockClassifier blockClassifier;

    private volatile boolean shuttingDown = false;
    private long lastProcessTime = 0;

    private VillagerOptimizer(Plugin plugin) {
        this.plugin = plugin;
        Plugin activePlugin = getPlugin();
        this.lobotomizedKey = new NamespacedKey(activePlugin, "mili_lobotomized");
        this.wakeByCommandKey = new NamespacedKey(activePlugin, "mili_wake");
        this.forceLobotomizedKey = new NamespacedKey(activePlugin, "mili_force_lobotomy");
        this.blockClassifier = BlockClassifier.fromServerRegistry();
        this.eventHandler = new VillagerEventHandler(this);
        this.restockProcessor = new VillagerRestockProcessor(plugin);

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

    public static synchronized void init(Plugin plugin) {
        if (!VillagerOptimizerConfig.enabled || instance != null) return;
        instance = new VillagerOptimizer(plugin);
        Plugin activePlugin = instance.getPlugin();
        Bukkit.getPluginManager().registerEvents(instance.eventHandler, activePlugin);

        // Mili start - fix: Folia migration. addVillager() mutates the villager
        // (setAware / potion effect / PDC), which must happen on the region thread owning the
        // villager. The scan itself is a read, but every registration is dispatched per entity.
        // MiliOptimizations.init() now self-bootstraps from the first region tick (see
        // FoliaSchedulerAdapter#isRunning), i.e. after world load, so this scan does see the
        // worlds; ChunkLoadEvent remains the path for chunks that load later.
        for (World world : Bukkit.getWorlds()) {
            for (Entity entity : world.getEntities()) {
                if (entity instanceof Villager villager) {
                    instance.onOwningThread(villager, () -> instance.addVillager(villager));
                }
            }
        }
        // Mili end

        // Mili start - fix: 保存定时任务引用以便在 shutdown 中取消；Folia migration:
        // the legacy BukkitRunnable timer is replaced by the global region scheduler.
        // The body only scans and dispatches, it never touches a villager directly.
        processTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(activePlugin, task -> {
            VillagerOptimizer active = instance;
            if (active == null || active.shuttingDown) {
                task.cancel();
                return;
            }
            active.processChunks();
        }, 5L, 5L);
        // Mili end

        // Mili start - fix: same trap as LagRemover — the internal stub plugin's logger is
        // not safe to use; log through the shared Mili logger instead.
        Logger.getLogger("Mili").info("[Mili] VillagerOptimizer initialized");
        // Mili end
    }

    // Mili start - fix: Folia migration helper — run a villager mutation on the region thread
    // that owns the villager. A villager that is already retired is dropped from tracking.
    private void onOwningThread(Villager villager, Runnable action) {
        if (villager == null) return;
        try {
            // Fully qualified: Mili has its own fun.bm.mili.scheduler.EntityScheduler, and
            // lenient imports would make this ambiguous.
            io.papermc.paper.threadedregions.scheduler.EntityScheduler scheduler = villager.getScheduler();
            if (scheduler == null) {
                removeVillager(villager);
                return;
            }
            scheduler.run(getPlugin(), task -> {
                if (shuttingDown || instance == null) return;
                action.run();
            }, () -> removeVillager(villager));
        } catch (Throwable ignored) {
            // villager retired between the scan and the dispatch
        }
    }
    // Mili end

    private Plugin getPlugin() {
        return plugin;
    }

    public static VillagerOptimizer getInstance() {
        return instance;
    }

    public static void shutdown() {
        if (instance != null) {
            instance.shuttingDown = true;
            // Mili start - fix: shutdown 中取消定时任务并置空引用
            if (processTask != null) {
                processTask.cancel();
                processTask = null;
            }
            // Mili end
            instance = null;
        }
    }

    // ========================================================================
    // Core Logic
    // ========================================================================

    public void addVillager(Villager villager) {
        if (shuttingDown || !getPlugin().isEnabled()) return;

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

    private void activate(Villager villager) {
        villager.setAware(true);
        villager.removePotionEffect(PotionEffectType.WATER_BREATHING);
        if (VillagerOptimizerConfig.silentLobotomized) {
            villager.setSilent(false);
        }
        activeVillagers.add(villager);
        inactiveVillagers.remove(villager);
    }

    private void lobotomize(Villager villager) {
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

    private void processChunks() {
        if (shuttingDown) return;

        // TPS-based interval scaling
        long checkInterval = VillagerOptimizerConfig.checkInterval;
        if (VillagerOptimizerConfig.tpsScaleEnabled && TPSTracker.getTPS() < VillagerOptimizerConfig.tpsScaleThreshold) {
            checkInterval = (long) (checkInterval * VillagerOptimizerConfig.tpsScaleFactor);
        }

        long now = System.currentTimeMillis();
        if (now - lastProcessTime < checkInterval * 50) { // convert ticks to ms (1 tick = 50ms)
            // Mili start - fix: 提前返回时不清理 changedChunks，可能无限增长导致 OOM
            if (changedChunks.size() > 1000) {
                changedChunks.clear();
            }
            // Mili end
            return;
        }
        lastProcessTime = now;

        // Process changed chunks
        Iterator<Map.Entry<Chunk, Long>> it = changedChunks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Chunk, Long> entry = it.next();
            Chunk chunk = entry.getKey();
            if (!chunk.isLoaded()) {
                it.remove();
                continue;
            }
            // Mili start - fix: Folia migration — Chunk#getEntities() and every villager mutation
            // must run on the region owning the chunk, so the whole pass is dispatched instead of
            // executed on this (global) thread.
            dispatchChunkScan(chunk);
            // Mili end
            it.remove();
        }

        // Process active villagers
        for (Villager villager : activeVillagers) {
            if (!villager.isValid() || villager.isDead()) {
                removeVillager(villager);
                continue;
            }
            // Mili start - fix: Folia migration — re-evaluate and lobotomize on the owning region
            // thread; isValid()/isDead() are plain reads used only to prune the tracking set.
            onOwningThread(villager, () -> {
                if (!villager.isValid() || villager.isDead()) {
                    removeVillager(villager);
                } else if (!shouldBeActive(villager)) {
                    lobotomize(villager);
                }
            });
            // Mili end
        }

        // Process inactive villagers (restocking)
        for (Villager villager : inactiveVillagers) {
            if (!villager.isValid() || villager.isDead()) {
                removeVillager(villager);
                continue;
            }
            // Mili start - fix: Folia migration — restock() writes the PDC and the recipe list,
            // so it runs on the owning region thread too.
            onOwningThread(villager, () -> {
                if (!villager.isValid() || villager.isDead()) {
                    removeVillager(villager);
                } else {
                    restockProcessor.tryRestock(villager);
                }
            });
            // Mili end
        }
    }

    // Mili start - fix: Folia migration helper — re-scan a changed chunk on the region that owns
    // it, so Chunk#getEntities() and the resulting activate()/lobotomize() are region-local.
    private void dispatchChunkScan(Chunk chunk) {
        if (chunk == null) return;
        try {
            Bukkit.getRegionScheduler().run(getPlugin(), chunk.getWorld(), chunk.getX(), chunk.getZ(), task -> {
                if (shuttingDown || instance == null) return;
                for (Entity entity : chunk.getEntities()) {
                    if (entity instanceof Villager villager
                            && inactiveVillagers.contains(villager)
                            && shouldBeActive(villager)) {
                        activate(villager);
                    }
                }
            });
        } catch (Throwable ignored) {
            // world unloaded between the scan and the dispatch
        }
    }
    // Mili end

    private boolean shouldBeActive(Villager villager) {
        String name = "";
        if (villager.customName() != null) {
            name = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(villager.customName()).toLowerCase();
        }

        // Mili start - fix: call getLocation() once to prevent race condition between multiple calls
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
        // Mili end

        BlockGrid grid = new BlockGrid(villager.getWorld(), state.blockX(), state.blockY(), state.blockZ(), 1);
        return activityPolicy.shouldBeActive(state, grid);
    }

    // ========================================================================
    // Public API
    // ========================================================================

    // Mili start - package bridges used by VillagerEventHandler
    void markChunkChanged(Chunk chunk) {
        changedChunks.put(chunk, System.currentTimeMillis());
    }

    boolean isActive(Villager villager) {
        return activeVillagers.contains(villager);
    }

    boolean hasWakeFlag(Villager villager) {
        return villager.getPersistentDataContainer().has(wakeByCommandKey, PersistentDataType.BYTE);
    }

    boolean hasForceLobotomizedFlag(Villager villager) {
        return villager.getPersistentDataContainer().has(forceLobotomizedKey, PersistentDataType.BYTE);
    }
    // Mili end

    public Set<Villager> getActiveVillagers() {
        return Collections.unmodifiableSet(activeVillagers);
    }

    public Set<Villager> getInactiveVillagers() {
        return Collections.unmodifiableSet(inactiveVillagers);
    }

    public void toggleLobotomy(Villager villager) {
        PersistentDataContainer pdc = villager.getPersistentDataContainer();
        if (inactiveVillagers.contains(villager)) {
            // Activate
            pdc.remove(lobotomizedKey);
            pdc.remove(forceLobotomizedKey);
            pdc.set(wakeByCommandKey, PersistentDataType.BYTE, (byte) 1);
            activate(villager);
        } else {
            // Lobotomize
            pdc.remove(wakeByCommandKey);
            pdc.set(forceLobotomizedKey, PersistentDataType.BYTE, (byte) 1);
            lobotomize(villager);
        }
    }
}