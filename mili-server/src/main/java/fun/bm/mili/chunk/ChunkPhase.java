package fun.bm.mili.chunk;

import org.bukkit.World;

/**
 * Mili start - one stage of the chunk maintenance pipeline.
 *
 * <p>The three stages (hotness update, lifecycle/unload, view distance) used to be called
 * inline from {@code MiliChunkSystem#tick}. Expressing them as phases makes the order
 * explicit and lets a failing stage be isolated instead of aborting the whole pass.</p>
 */
public interface ChunkPhase {

    /** Stable name used in warnings. */
    String name();

    void execute(World world, WorldChunkData data, ChunkPhaseContext context);
}
