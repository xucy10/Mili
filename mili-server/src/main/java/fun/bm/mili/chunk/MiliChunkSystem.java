package fun.bm.mili.chunk;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.optimizations.ChunkSystemConfig;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.World;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class MiliChunkSystem {

    private MiliChunkSystem() {}

    // Mili start - fix: use AtomicBoolean for thread-safe init/shutdown
    private static final AtomicBoolean initialized = new AtomicBoolean(false);
    // Mili end
    // Mili start - fix: Folia migration — the maintenance pass is driven by a
    // GlobalRegionScheduler ScheduledTask instead of a legacy BukkitTask.
    private static volatile ScheduledTask mainRegionTask;
    // Mili end
    // Mili start - removed the unused AsyncChunkProcessor: it had zero callers and performed
    // world.getChunkAt() on a private worker thread, which violates Folia's region ownership.

    private static final ConcurrentHashMap<World, WorldChunkData> worldData = new ConcurrentHashMap<>();

    // Mili start - ordered chunk maintenance stages
    private static final List<ChunkPhase> CHUNK_PHASES = List.of(
            new ChunkHotnessUpdater(),
            new ChunkLifecycleManager(),
            new ChunkViewDistanceOptimizer()
    );
    // Mili end
    // Mili end

    private static final AtomicLong totalChunkLoads = new AtomicLong(0);
    private static final AtomicLong totalChunkUnloads = new AtomicLong(0);
    private static final AtomicLong cacheHits = new AtomicLong(0);
    private static final AtomicLong cacheMisses = new AtomicLong(0);

    public static void init(org.bukkit.plugin.Plugin plugin) {
        // Mili start - fix: CAS-based init to prevent double initialization race
        if (!ChunkSystemConfig.enabled) return;
        if (!initialized.compareAndSet(false, true)) return;
        // Mili end

        if (plugin == null) {
            initialized.set(false);
            throw new IllegalArgumentException("Mili plugin instance is required for MiliChunkSystem");
        }

        for (World world : Bukkit.getWorlds()) {
            registerWorld(world);
        }

        // Mili start - fix: Folia migration. Bukkit.getScheduler() throws
        // UnsupportedOperationException under Folia, so the 1-tick maintenance pass moves to the
        // global region scheduler. The body only reads and dispatches region work — see #tick.
        mainRegionTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(
                plugin,
                task -> {
                    if (!initialized.get()) {
                        task.cancel();
                        return;
                    }
                    tick(plugin);
                },
                1L,
                1L
        );
        // Mili end

        LogUtils.getLogger().info(
                "[Mili] MiliChunkSystem v3.0 initialized (chunk worker on unified Mili-Sched pool)"
        );
    }

    public static void shutdown() {
        // Mili start - fix: CAS-based shutdown to prevent double shutdown race
        if (!initialized.compareAndSet(true, false)) return;
        // Mili end

        if (mainRegionTask != null) {
            mainRegionTask.cancel();
            mainRegionTask = null;
        }

        worldData.clear();

        LogUtils.getLogger().info("[Mili] MiliChunkSystem shutdown complete");
    }

    // Mili start - fix: Folia migration. This pass runs on the global region thread. It is
    // deliberately limited to reads plus dispatch:
    //   - ChunkHotnessUpdater: reads player positions and the loaded-chunk list only;
    //   - ChunkLifecycleManager: selects candidates here, but performs the keep-alive check and
    //     Chunk#unload() on the region that owns each chunk (unload asserts region ownership);
    //   - ChunkViewDistanceOptimizer: World#setViewDistance is a world-level setting applied
    //     through the chunk system with no region assertion, so it stays on this thread.
    private static void tick(org.bukkit.plugin.Plugin plugin) {
        long startNanos = System.nanoTime();

        final ChunkPhaseContext phaseContext = new ChunkPhaseContext(plugin, totalChunkUnloads);
        for (Map.Entry<World, WorldChunkData> entry : worldData.entrySet()) {
            World world = entry.getKey();
            WorldChunkData data = entry.getValue();
            // Mili start - phase pipeline: a failing stage is isolated per world instead of
            // aborting the whole pass (same policy as MiliOptimizations.initModule).
            for (ChunkPhase phase : CHUNK_PHASES) {
                try {
                    phase.execute(world, data, phaseContext);
                } catch (Throwable e) {
                    LogUtils.getLogger().error("[Mili] Chunk phase '" + phase.name() + "' failed", e);
                }
            }
        }
        // Mili end

        long elapsedNanos = System.nanoTime() - startNanos;
        if (elapsedNanos > 5_000_000L) {
            LogUtils.getLogger().warn(
                    "[Mili] Chunk system tick took {}ms", elapsedNanos / 1_000_000L
            );
        }
    }
    // Mili end

    public static void registerWorld(World world) {
        worldData.computeIfAbsent(world, w -> new WorldChunkData(w));
    }

    public static void unregisterWorld(World world) {
        worldData.remove(world);
    }

    public static ChunkHotness getChunkHotness(World world, int chunkX, int chunkZ) {
        WorldChunkData data = worldData.get(world);
        if (data == null) return null;
        return data.getHotness(chunkX, chunkZ);
    }

    public static Map<String, Object> getStats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("total_chunk_loads", totalChunkLoads.get());
        stats.put("total_chunk_unloads", totalChunkUnloads.get());
        stats.put("cache_hits", cacheHits.get());
        stats.put("cache_misses", cacheMisses.get());
        stats.put("registered_worlds", worldData.size());

        long totalHotChunks = 0;
        long activeChunks = 0;
        for (WorldChunkData data : worldData.values()) {
            totalHotChunks += data.getTotalHotChunks();
            activeChunks += data.getActiveChunks();
        }
        stats.put("hot_chunks", totalHotChunks);
        stats.put("active_chunks", activeChunks);

        return stats;
    }
}