package fun.bm.mili.chunk;

import org.bukkit.plugin.Plugin;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Mili start - per-tick context handed to every {@link ChunkPhase}.
 * Carries the dependencies that are not per-world: the owning plugin instance and the
 * shared unload counter.
 */
public final class ChunkPhaseContext {

    private final Plugin plugin;
    private final AtomicLong totalUnloads;

    public ChunkPhaseContext(Plugin plugin, AtomicLong totalUnloads) {
        this.plugin = plugin;
        this.totalUnloads = totalUnloads;
    }

    public Plugin plugin() {
        return plugin;
    }

    public AtomicLong totalUnloads() {
        return totalUnloads;
    }
}
