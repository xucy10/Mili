package fun.bm.mili.utils.misc;

import fun.bm.mili.config.modules.experiment.CrossRegionHelperConfig;
import fun.bm.mili.lmili.runtime.exec.ManagedExecutors;
import fun.bm.mili.lmili.thread.runtime.message.CrossRegionMessage;
import fun.bm.mili.lmili.thread.runtime.message.RegionMailboxManager;
import fun.bm.mili.utils.region.RegionTaskIdRegistry;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.LivingEntity;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

public class CrossRegionHelper {

    private static final AtomicLong eventIdGen = new AtomicLong(0);
    private static final LongAdder eventsProcessed = new LongAdder();
    private static final LongAdder eventsDropped = new LongAdder();
    private static final LongAdder batchesDispatched = new LongAdder();
    private static final LongAdder regionQueueOverflows = new LongAdder();

    private static final int BATCH_SIZE = 64;

    public abstract static class Event {
        public final long id;
        public final RegionizedWorldData sourceRegion;
        public final RegionizedWorldData targetRegion;
        public final long tickStamp;
        // Mili start - task UUID for cross-region parameter passing traceability
        public final UUID taskUuid;
        // Mili end
        // Mili start - P2 接入：邮箱补投计数（防溢出事件在队列/邮箱间无限弹跳）
        transient int mailboxSpillCount;
        // Mili end

        protected Event(RegionizedWorldData src, RegionizedWorldData tgt, long tick) {
            this.id = eventIdGen.incrementAndGet();
            this.sourceRegion = src;
            this.targetRegion = tgt;
            this.tickStamp = tick;
            // Mili start - allocate UUID for this cross-region event
            this.taskUuid = RegionTaskIdRegistry.allocateAndRegister("cross-region-event", src);
            // Mili end
        }

        // Mili start - constructor for events with a pre-existing task UUID (e.g. passthrough from RegionBalancer)
        protected Event(RegionizedWorldData src, RegionizedWorldData tgt, long tick, UUID existingTaskUuid) {
            this.id = eventIdGen.incrementAndGet();
            this.sourceRegion = src;
            this.targetRegion = tgt;
            this.tickStamp = tick;
            this.taskUuid = existingTaskUuid;
        }
        // Mili end
    }

    public static class RedstoneSignal extends Event {
        public final BlockPos pos;
        public final BlockPos neighbor;
        public final Direction dir;

        public RedstoneSignal(BlockPos pos, BlockPos neighbor, Direction dir,
                              RegionizedWorldData src, RegionizedWorldData tgt, long tick) {
            super(src, tgt, tick);
            this.pos = pos;
            this.neighbor = neighbor;
            this.dir = dir;
        }
    }

    public static class EntityDamageSync extends Event {
        public final UUID sourceUUID;
        public final UUID targetUUID;
        public final DamageSource damageSource;

        public EntityDamageSync(UUID sourceUUID, UUID targetUUID, DamageSource ds,
                                RegionizedWorldData src, RegionizedWorldData tgt, long tick) {
            super(src, tgt, tick);
            this.sourceUUID = sourceUUID;
            this.targetUUID = targetUUID;
            this.damageSource = ds;
        }
    }

    public static class EntityEnterRegion extends Event {
        public final UUID entityUUID;

        public EntityEnterRegion(UUID entityUUID, RegionizedWorldData src,
                                 RegionizedWorldData tgt, long tick) {
            super(src, tgt, tick);
            this.entityUUID = entityUUID;
        }
    }

    public static class EntityLeaveRegion extends Event {
        public final UUID entityUUID;

        public EntityLeaveRegion(UUID entityUUID, RegionizedWorldData src,
                                 RegionizedWorldData tgt, long tick) {
            super(src, tgt, tick);
            this.entityUUID = entityUUID;
        }
    }

    private static final int MAX_QUEUE_SIZE = 10000;
    private static final BlockingQueue<Event> inboundQueue =
            new LinkedBlockingQueue<>(MAX_QUEUE_SIZE);

    private static final ConcurrentHashMap<RegionizedWorldData, ConcurrentLinkedQueue<Event>>
            pendingByRegion = new ConcurrentHashMap<>();

    private static volatile boolean running = false;
    private static volatile long lastDropWarning = 0;

    private static Thread dispatcherThread;

    public static void init() {
        if (running) return;
        running = true;

        // Mili start - fix: 裸线程纳入受管体系（统一命名 daemon + 关停兼底）
        dispatcherThread = ManagedExecutors.daemonThread("cross-region-helper", () -> {
        com.mojang.logging.LogUtils.getClassLogger().info("[Mili] CrossRegionHelper started");

        while (running) {
            try {
                Event event = inboundQueue.poll(
                        CrossRegionHelperConfig.queuePollTimeoutMs, TimeUnit.MILLISECONDS);

                if (event == null) continue;

                dispatchToTarget(event);

                int batchCount = 1;
                while (batchCount < BATCH_SIZE) {
                    Event next = inboundQueue.poll();
                    if (next == null) break;
                    dispatchToTarget(next);
                    batchCount++;
                }
                if (batchCount > 1) {
                    batchesDispatched.increment();
                }
                eventsProcessed.add(batchCount);

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable e) {
                // Mili start - fix: catch Throwable (not just Exception) to prevent dispatcher thread death on Error (e.g. StackOverflowError)
                com.mojang.logging.LogUtils.getClassLogger()
                        .warn("[Mili] CrossRegionHelper dispatch error", e);
            }
        }

        com.mojang.logging.LogUtils.getClassLogger().info("[Mili] CrossRegionHelper stopped");
    });

        dispatcherThread.setPriority(Thread.NORM_PRIORITY - 1);
        dispatcherThread.start();
    }

    private static void dispatchToTarget(Event event) {
        if (event.targetRegion == null) {
            // Mili start - fix: unregister UUID when event has no target region
            RegionTaskIdRegistry.unregister(event.taskUuid);
            // Mili end
            return;
        }

        ConcurrentLinkedQueue<Event> queue = pendingByRegion.computeIfAbsent(
                event.targetRegion, k -> new ConcurrentLinkedQueue<>());

        int maxPending = CrossRegionHelperConfig.maxPendingEventsPerRegion;

        if (queue.size() >= maxPending) {
            // Mili start - P2 接入：被挤出的最旧事件改投 RegionMailbox（下一 tick 补投），
            // 连续溢出超阈值才真正丢弃 —— 防止事件在队列/邮箱间无限弹跳
            Event evicted = queue.poll();
            if (evicted != null) {
                spillToMailbox(evicted);
            }
            // Mili end
            regionQueueOverflows.increment();
        }

        queue.add(event);
    }

    public static void submit(Event event) {
        if (!CrossRegionHelperConfig.enabled || event == null) return;

        if (!inboundQueue.offer(event)) {
            // Mili start - P2 接入：总队列满不再直接丢弃 —— 溢出到 RegionMailbox，
            // 下一 tick 由目标 region owner 线程补投递；邮箱不可用时才注销 + 丢弃
            spillToMailbox(event);
            // Mili end
        }
    }

    // Mili start - P2 接入：RegionMailbox 溢出通道
    /**
     * 把事件溢出到目标 region 的邮箱（下一 tick 由 owner 线程补投递）。
     *
     * <p>同一事件最多补投 {@code MAX_MAILBOX_RETRY} 次；超过视为持续过载，
     * 退回原语义（注销 taskUuid + 计丢弃），防止事件在队列/邮箱间无限弹跳。
     * 邮箱不可用（容量上限）时同样退回原语义。</p>
     */
    private static final int MAX_MAILBOX_RETRY = 2;

    private static void spillToMailbox(Event event) {
        if (event == null) return;
        event.mailboxSpillCount++;
        if (event.mailboxSpillCount > MAX_MAILBOX_RETRY
                || event.targetRegion == null) {
            RegionTaskIdRegistry.unregister(event.taskUuid);
            eventsDropped.increment();
            warnDrop();
            return;
        }
        try {
            CrossRegionMessage message = new CrossRegionMessage(
                    System.identityHashCode(event.sourceRegion),
                    System.identityHashCode(event.targetRegion),
                    0L,
                    () -> retryDispatch(event),
                    CrossRegionMessage.MessagePriority.HIGH);
            if (!RegionMailboxManager.send(event.targetRegion, message)) {
                RegionTaskIdRegistry.unregister(event.taskUuid);
                eventsDropped.increment();
                warnDrop();
            }
        } catch (Throwable t) {
            // 邮箱路径故障不能反向影响事件源线程
            RegionTaskIdRegistry.unregister(event.taskUuid);
            eventsDropped.increment();
        }
    }

    /**
     * 在目标 region owner 线程上补投递溢出事件（RegionMailbox drain 时调用）。
     * 走正常 dispatchToTarget 路径 —— 若此时目标队列仍有空间则入队，
     * 否则再次溢出（受 MAX_MAILBOX_RETRY 约束）。
     */
    public static void retryDispatch(Event event) {
        if (event == null) return;
        if (event.targetRegion == null) {
            RegionTaskIdRegistry.unregister(event.taskUuid);
            return;
        }
        dispatchToTarget(event);
    }

    private static void warnDrop() {
        long now = System.currentTimeMillis();
        if (now - lastDropWarning > 5000) {
            lastDropWarning = now;
            com.mojang.logging.LogUtils.getClassLogger()
                    .warn("[Mili] CrossRegionHelper overflow beyond mailbox retry, dropping events (suppressing for 5s)");
        }
    }
    // Mili end

    public static void submitRedstoneCrossRegion(ServerLevel level, BlockPos pos,
                                                  BlockPos neighbor, Direction dir) {
        if (!CrossRegionHelperConfig.enabled || level == null) return;

        RegionizedWorldData srcRegion = level.getCurrentWorldData();
        if (srcRegion == null) return;

        // Mili fix: tgtRegion must be resolved from the neighbor block's chunk,
        // NOT from the current thread (which is the source region).
        // The old code used level.getCurrentWorldData() for both src and tgt,
        // making srcRegion == tgtRegion always true, so cross-region redstone
        // signals were NEVER dispatched.
        //
        // Correct approach: use the regioniser to find the region owning the
        // neighbor chunk, then retrieve its RegionizedWorldData.
        final int neighborChunkX = neighbor.getX() >> 4;
        final int neighborChunkZ = neighbor.getZ() >> 4;
        var neighborRegion = level.regioniser.getRegionAtUnsynchronised(neighborChunkX, neighborChunkZ);
        if (neighborRegion == null) return; // neighbor region not found

        RegionizedWorldData tgtRegion = neighborRegion.getData()
                .getOrCreateRegionizedDataPublic(level.worldRegionData);
        if (tgtRegion == null) return;
        if (srcRegion == tgtRegion) return; // not cross-region, skip

        submit(new RedstoneSignal(pos, neighbor, dir, srcRegion, tgtRegion, level.getGameTime()));
    }

    public static void submitDamageCrossRegion(LivingEntity source, LivingEntity target,
                                                DamageSource damageSource, long tick) {
        if (!CrossRegionHelperConfig.enabled || source == null ||
                target == null || damageSource == null) return;

        // Mili fix: srcRegion comes from the current thread (caller's region).
        // tgtRegion must be resolved from the target entity's chunk position,
        // NOT from getCurrentWorldData() which always returns the caller's region.
        ServerLevel srcLevel = (ServerLevel) source.level();
        ServerLevel tgtLevel = (ServerLevel) target.level();

        RegionizedWorldData srcRegion = srcLevel.getCurrentWorldData();
        if (srcRegion == null) return;

        int tgtChunkX = target.blockPosition().getX() >> 4;
        int tgtChunkZ = target.blockPosition().getZ() >> 4;
        var tgtRegionObj = tgtLevel.regioniser.getRegionAtUnsynchronised(tgtChunkX, tgtChunkZ);
        if (tgtRegionObj == null) return;

        RegionizedWorldData tgtRegion = tgtRegionObj.getData()
                .getOrCreateRegionizedDataPublic(tgtLevel.worldRegionData);
        if (tgtRegion == null) return;
        if (srcRegion == tgtRegion) return;

        submit(new EntityDamageSync(source.getUUID(), target.getUUID(),
                damageSource, srcRegion, tgtRegion, tick));
    }

    public static ConcurrentLinkedQueue<Event> consumePending(RegionizedWorldData target) {
        if (!CrossRegionHelperConfig.enabled || target == null) return null;
        ConcurrentLinkedQueue<Event> queue = pendingByRegion.remove(target);
        // Mili start - unregister task UUIDs for consumed events
        if (queue != null) {
            for (Event event : queue) {
                RegionTaskIdRegistry.unregister(event.taskUuid);
            }
        }
        // Mili end
        return queue;
    }

    public static ConcurrentLinkedQueue<Event> onRegionTick(ServerLevel level,
                                                            RegionizedWorldData data) {
        if (!CrossRegionHelperConfig.enabled || data == null) return null;
        // Mili start - P2 接入：先把邮箱中溢出的跨区事件补投递回正常路径。
        // 本方法由 patch 在目标 region owner 线程的 tick 边界调用，满足
        // RegionMailbox.processAll 的 owner 线程契约；补投后立即走 consumePending，
        // 溢出事件与本 tick 正常事件同批处理（不跨 tick 延迟）。
        RegionMailboxManager.drain(data);
        // Mili end
        return consumePending(data);
    }

    public static int pendingCount(RegionizedWorldData region) {
        ConcurrentLinkedQueue<Event> q = pendingByRegion.get(region);
        return q != null ? q.size() : 0;
    }

    public static int inboundQueueSize() { return inboundQueue.size(); }

    // Mili start - find events associated with a task UUID
    /**
     * Find the source region for a given task UUID.
     * Useful for region schedulers to trace where a cross-region event originated.
     */
    public static RegionizedWorldData findSourceRegionForTaskUuid(UUID taskUuid) {
        if (taskUuid == null) return null;
        // Check inbound queue
        for (Event event : inboundQueue) {
            if (taskUuid.equals(event.taskUuid)) {
                return event.sourceRegion;
            }
        }
        // Check pending by region
        for (ConcurrentLinkedQueue<Event> queue : pendingByRegion.values()) {
            for (Event event : queue) {
                if (taskUuid.equals(event.taskUuid)) {
                    return event.sourceRegion;
                }
            }
        }
        return null;
    }
    // Mili end

    public static int totalPendingAcrossRegions() {
        int total = 0;
        for (ConcurrentLinkedQueue<Event> q : pendingByRegion.values()) {
            total += q.size();
        }
        return total;
    }

    public static void onRegionUnload(RegionizedWorldData data) {
        if (data != null) {
            // Mili start - P2 接入：同步清理该 region 的邮箱（复核 S2 —— 此前 unloaded
            // region 的邮箱残留：强引用 RegionizedWorldData + 邮箱内事件 taskUuid 永不注销）
            RegionMailboxManager.unregister(data);
            // Mili end
            ConcurrentLinkedQueue<Event> removed = pendingByRegion.remove(data);
            if (removed != null && !removed.isEmpty()) {
                // Mili start - unregister task UUIDs for dropped events
                for (Event event : removed) {
                    RegionTaskIdRegistry.unregister(event.taskUuid);
                }
                // Mili end
                com.mojang.logging.LogUtils.getClassLogger()
                        .debug("[Mili] Dropped {} events for unloaded region", removed.size());
            }
        }
    }

    public static Map<String, Object> getStats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("inbound_queue_size", inboundQueue.size());
        stats.put("tracked_regions", pendingByRegion.size());
        stats.put("total_pending_events", totalPendingAcrossRegions());
        stats.put("running", running);
        stats.put("events_processed", eventsProcessed.sum());
        stats.put("events_dropped", eventsDropped.sum());
        stats.put("batches_dispatched", batchesDispatched.sum());
        stats.put("region_queue_overflows", regionQueueOverflows.sum());

        long totalEventsProcessed = 0;
        for (ConcurrentLinkedQueue<Event> q : pendingByRegion.values()) {
            totalEventsProcessed += q.size();
        }
        stats.put("total_events_in_queues", totalEventsProcessed);

        return stats;
    }

    public static void shutdown() {
        running = false;
        if (dispatcherThread != null) {
            dispatcherThread.interrupt();
            try {
                dispatcherThread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        // Mili start - fix: 允许重启 —— 从受管注册表注销线程
        ManagedExecutors.unregisterThread("cross-region-helper");
        // Mili end

        // Mili start - unregister task UUIDs for all remaining events
        for (Event event : inboundQueue) {
            RegionTaskIdRegistry.unregister(event.taskUuid);
        }
        for (ConcurrentLinkedQueue<Event> queue : pendingByRegion.values()) {
            for (Event event : queue) {
                RegionTaskIdRegistry.unregister(event.taskUuid);
            }
        }
        // Mili end

        inboundQueue.clear();
        pendingByRegion.clear();

        com.mojang.logging.LogUtils.getClassLogger().info("[Mili] CrossRegionHelper shutdown");
    }
}