package fun.bm.mili.carpet;

import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityRemoveEvent;
import org.leavesmc.leaves.plugin.MinecraftInternalPlugin;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Carpet TIS compat: {@code commandLifeTime} (+ {@code lifeTimeTrackerConsidersMobcap}).
 *
 * <p>Aggregates how long entities of each type stay alive. Instead of keeping a per-entity record,
 * the age is read from the entity's own {@code tickCount} when it is removed, so memory stays
 * bounded by the number of entity types. With {@code lifeTimeTrackerConsidersMobcap} on, only
 * mobs (the things that consume the mob cap) are counted.
 */
public final class LifeTimeTracker {

    private static final MinecraftInternalPlugin OWNER = MinecraftInternalPlugin.INSTANCE;

    public static volatile boolean enabled = false;
    public static volatile boolean considersMobcap = true;

    private static final Map<org.bukkit.entity.EntityType, Stats> STATS = new ConcurrentHashMap<>();
    private static Listener listener;

    private LifeTimeTracker() {
    }

    public static Map<org.bukkit.entity.EntityType, Stats> stats() {
        return STATS;
    }

    public static void reset() {
        STATS.clear();
    }

    public static void ensureListener() {
        if (listener == null) {
            listener = new Listener() {
                @EventHandler(priority = EventPriority.MONITOR)
                public void onRemove(final EntityRemoveEvent event) {
                    record(event.getEntity());
                }
            };
            try {
                Bukkit.getPluginManager().registerEvents(listener, OWNER);
            } catch (Throwable t) {
                Bukkit.getLogger().warning("[Mili] Failed to register the lifetime tracker listener: " + t.getMessage());
            }
        }
    }

    public static void releaseListener() {
        if (listener != null) {
            org.bukkit.event.HandlerList.unregisterAll(listener);
            listener = null;
        }
    }

    private static void record(final org.bukkit.entity.Entity entity) {
        if (!enabled || entity == null) {
            return;
        }
        // Use CraftEntity (proven elsewhere in this codebase) rather than CraftMob; the mob check
        // is done on the NMS handle.
        final net.minecraft.world.entity.Entity handle =
                ((org.bukkit.craftbukkit.entity.CraftEntity) entity).getHandle();
        if (considersMobcap && !(handle instanceof net.minecraft.world.entity.Mob)) {
            return;
        }
        final int ticks = handle.tickCount;
        if (ticks <= 0) {
            return;
        }
        STATS.computeIfAbsent(entity.getType(), t -> new Stats()).add(ticks);
    }

    public static final class Stats {
        public long count;
        public long sumTicks;
        public long maxTicks;
        public long minTicks = Long.MAX_VALUE;

        public synchronized void add(final long ticks) {
            this.count++;
            this.sumTicks += ticks;
            this.maxTicks = Math.max(this.maxTicks, ticks);
            this.minTicks = Math.min(this.minTicks, ticks);
        }

        public synchronized double average() {
            return this.count == 0L ? 0.0D : (double) this.sumTicks / (double) this.count;
        }
    }
}
