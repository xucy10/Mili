package fun.bm.mili.nexus.chunk;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.nexus.NexusConfig;
import fun.bm.mili.lmili.thread.regiontick.RegionTickContext;
import fun.bm.mili.nexus.protocol.WireType;
import fun.bm.mili.nexus.server.NexusManager;
import fun.bm.mili.nexus.server.NexusSession;
import io.papermc.paper.threadedregions.RegionizedWorldData;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * 区块需求预测与保守预取。
 *
 * <p><b>做法</b>：只在已订阅的玩家上，用水平速度外推未来 chunk；预测落在
 * 其它 region 时也只用 Moonrise 的 {@code moonrise$loadChunksAsync}（与既有
 * {@code PlayerChunkPreloader} 完全相同的 API），不新增任何绕过原版区块生命周期的
 * 加载路径，不直接写 world 数据。
 *
 * <p><b>线程</b>：{@link #onRegionTick} 由 {@code EntityTickDispatcher} 在区域
 * tick 线程调用；入站回执/订阅由网络线程调用。两处只通过 {@code synchronized}
 * 的追踪器与并发容器交互。
 */
public final class NexusChunkIntelligence {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 单个玩家的订阅参数。 */
    public record Subscription(int radiusChunks, int lookaheadChunks, boolean enabled) {
    }

    private final NexusManager manager;
    private final ConcurrentHashMap<UUID, Subscription> subscriptions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ChunkStateTracker> trackers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> lastRequestedChunk = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, AtomicInteger> tickCounters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Integer> lastPushTicks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, PredictedMark> lastPredictions = new ConcurrentHashMap<>();

    private final LongAdder prefetchRequests = new LongAdder();
    private final LongAdder generatedChunks = new LongAdder();
    private final LongAdder acksReceived = new LongAdder();
    private final LongAdder predictionSkips = new LongAdder();
    private final LongAdder clampedValues = new LongAdder();

    private volatile boolean enabled = true;

    public NexusChunkIntelligence(final NexusManager manager) {
        this.manager = manager;
    }

    public void setEnabled(final boolean enabled) {
        this.enabled = enabled;
        if (!enabled) {
            this.subscriptions.clear();
            this.lastRequestedChunk.clear();
            this.lastPredictions.clear();
        }
    }

    public boolean isRunning() {
        return this.enabled && NexusConfig.chunkPredictionEnabled
                && this.manager != null && this.manager.isEnabled();
    }

    /**
     * 区域 tick 钩子 —— 必须只在区域 tick 线程调用。
     */
    public void onRegionTick(final ServerLevel level, final RegionizedWorldData data,
                             final RegionTickContext context) {
        if (!isRunning() || data == null) {
            return;
        }
        try {
            runPrediction(level, data);
        } catch (final Throwable t) {
            LOGGER.warn("[Nexus][Chunk] prediction pass failed: {}", t.toString());
        }
    }

    private void runPrediction(final ServerLevel level, final RegionizedWorldData data) {
        final List<ServerPlayer> players = data.getLocalPlayers();
        if (players.isEmpty()) {
            return;
        }
        final int interval = Math.max(1, NexusConfig.chunkPredictionIntervalTicks);
        final int pushInterval = Math.max(1, NexusConfig.chunkStatePushIntervalTicks);
        for (final ServerPlayer player : players) {
            final UUID id = player.getUUID();
            final Subscription subscription = this.subscriptions.get(id);
            if (subscription == null || !subscription.enabled()) {
                continue;
            }
            final int tick = this.tickCounters.computeIfAbsent(id, k -> new AtomicInteger())
                    .getAndIncrement();
            if (tick % interval != 0) {
                continue;
            }

            final Vec3 motion = player.getDeltaMovement();
            final var pos = player.blockPosition();
            final ChunkPredictor.Prediction prediction = ChunkPredictor.predict(
                    pos.getX(), pos.getZ(), motion.x, motion.z, subscription.lookaheadChunks());
            if (prediction == null) {
                this.predictionSkips.increment();
                continue;
            }

            final long predictedKey = ChunkMessages.ChunkKey.pack(prediction.chunkX(), prediction.chunkZ());
            final Long previous = this.lastRequestedChunk.get(id);
            if (previous != null && previous == predictedKey) {
                continue;
            }

            final ChunkStateTracker tracker = this.trackers.computeIfAbsent(id,
                    k -> new ChunkStateTracker(Math.max(64, NexusConfig.chunkPredictionMaxTrackedPerPlayer),
                            600_000L));
            tracker.markRequested(predictedKey);

            final int radius = clamp(subscription.radiusChunks(), 0, 8,
                    NexusConfig.chunkPredictionRadiusChunks);
            final int radiusBlocks = radius * 16;
            final BlockPos center = new BlockPos(
                    (prediction.chunkX() << 4) + 8, pos.getY(), (prediction.chunkZ() << 4) + 8);
            final Consumer<List<ChunkAccess>> onLoad = chunks -> {
                if (chunks == null || chunks.isEmpty()) {
                    return;
                }
                for (final ChunkAccess chunk : chunks) {
                    try {
                        if (tracker.markGenerated(chunk.getPos().pack())) {
                            this.generatedChunks.increment();
                        }
                    } catch (final Throwable t) {
                        LOGGER.debug("[Nexus][Chunk] markGenerated failed: {}", t.toString());
                    }
                }
            };

            ((ChunkSystemServerLevel) level).moonrise$loadChunksAsync(
                    center, radiusBlocks, Priority.NORMAL, onLoad);
            this.lastRequestedChunk.put(id, predictedKey);
            this.lastPredictions.put(id, new PredictedMark(prediction.chunkX(), prediction.chunkZ()));
            this.prefetchRequests.increment();

            final Integer lastPush = this.lastPushTicks.get(id);
            if (lastPush == null || tick - lastPush >= pushInterval) {
                this.lastPushTicks.put(id, tick);
                pushState(player, tracker);
            }
        }
    }

    /** 处理来自客户端的区块相关消息。 */
    public void handleInbound(final NexusSession session, final WireType type, final byte[] payload) {
        if (!isRunning()) {
            session.sendError(fun.bm.mili.nexus.protocol.HandshakeMessages.ErrorCode.FORBIDDEN,
                    "chunk intelligence disabled");
            return;
        }
        if (!session.hasCapability(fun.bm.mili.nexus.protocol.CapabilitySet.CHUNK_INTELLIGENCE)) {
            session.sendError(fun.bm.mili.nexus.protocol.HandshakeMessages.ErrorCode.FORBIDDEN,
                    "chunk capability not negotiated");
            return;
        }
        switch (type) {
            case CHUNK_SUBSCRIBE -> {
                final ChunkMessages.ChunkSubscribe subscribe;
                try {
                    subscribe = ChunkMessages.ChunkSubscribe.decode(payload);
                } catch (final Throwable t) {
                    session.sendError(fun.bm.mili.nexus.protocol.HandshakeMessages.ErrorCode.INVALID_REQUEST,
                            "bad chunk subscribe");
                    return;
                }
                if (subscribe.enable()) {
                    final int radius = clamp(subscribe.radiusChunks(), 0, 8,
                            NexusConfig.chunkPredictionRadiusChunks);
                    final int lookahead = clamp(subscribe.lookaheadChunks(), 0, 8,
                            NexusConfig.chunkPredictionLookaheadChunks);
                    this.subscriptions.put(session.playerId(),
                            new Subscription(radius, lookahead, true));
                } else {
                    this.subscriptions.remove(session.playerId());
                    this.lastRequestedChunk.remove(session.playerId());
                    this.lastPredictions.remove(session.playerId());
                }
                pushState(session.player(), trackerFor(session.playerId()));
            }
            case CHUNK_ACK -> {
                try {
                    final ChunkMessages.ChunkAck ack = ChunkMessages.ChunkAck.decode(payload);
                    final ChunkStateTracker tracker = this.trackers.get(session.playerId());
                    if (tracker != null && tracker.markAcked(ack.pack())) {
                        this.acksReceived.increment();
                    }
                } catch (final Throwable t) {
                    session.sendError(fun.bm.mili.nexus.protocol.HandshakeMessages.ErrorCode.INVALID_REQUEST,
                            "bad chunk ack");
                }
            }
            case CHUNK_PREDICT_QUERY -> pushState(session.player(), trackerFor(session.playerId()));
            default -> session.sendError(fun.bm.mili.nexus.protocol.HandshakeMessages.ErrorCode.INVALID_REQUEST,
                    "unexpected chunk message: " + type);
        }
    }

    private ChunkStateTracker trackerFor(final UUID id) {
        return this.trackers.computeIfAbsent(id,
                k -> new ChunkStateTracker(Math.max(64, NexusConfig.chunkPredictionMaxTrackedPerPlayer),
                        600_000L));
    }

    private void pushState(final ServerPlayer player, final ChunkStateTracker tracker) {
        final NexusSession session = this.manager == null ? null : this.manager.sessionFor(player.getUUID());
        if (session == null || !session.isHandshaked()) {
            return;
        }
        final ChunkStateTracker.Snapshot snapshot = tracker.snapshot();
        final PredictedMark mark = this.lastPredictions.get(player.getUUID());
        final ChunkMessages.ChunkStateUpdate update = new ChunkMessages.ChunkStateUpdate(
                snapshot.requested(), snapshot.generated(), snapshot.acked(), snapshot.pending(),
                mark == null ? 0 : mark.chunkX(), mark == null ? 0 : mark.chunkZ(), mark != null);
        if (!session.send(WireType.CHUNK_STATE_UPDATE, update.encode())) {
            LOGGER.debug("[Nexus][Chunk] state push dropped for {} (outbound limit)", session.playerName());
        }
    }

    /** 周期清理：释放长期未推进状态的追踪条目。 */
    public void reap() {
        final var iterator = this.trackers.entrySet().iterator();
        while (iterator.hasNext()) {
            final var entry = iterator.next();
            final ChunkStateTracker tracker = entry.getValue();
            tracker.pruneStale();
            if (tracker.snapshot().tracked() == 0) {
                iterator.remove();
                this.lastRequestedChunk.remove(entry.getKey());
                this.lastPredictions.remove(entry.getKey());
                this.tickCounters.remove(entry.getKey());
                this.lastPushTicks.remove(entry.getKey());
            }
        }
    }

    public void onPlayerQuit(final UUID playerId) {
        this.subscriptions.remove(playerId);
        this.trackers.remove(playerId);
        this.lastRequestedChunk.remove(playerId);
        this.lastPredictions.remove(playerId);
        this.tickCounters.remove(playerId);
        this.lastPushTicks.remove(playerId);
    }

    public void shutdown() {
        this.subscriptions.clear();
        this.trackers.clear();
        this.lastRequestedChunk.clear();
        this.lastPredictions.clear();
        this.tickCounters.clear();
        this.lastPushTicks.clear();
    }

    public String diagnostics() {
        long tracked = 0;
        long generated = 0;
        long acked = 0;
        for (final ChunkStateTracker tracker : this.trackers.values()) {
            final ChunkStateTracker.Snapshot snapshot = tracker.snapshot();
            tracked += snapshot.tracked();
            generated += snapshot.generated();
            acked += snapshot.acked();
        }
        return String.format("subscriptions=%d tracked=%d generated=%d acked=%d prefetches=%d "
                        + "generatedCallbacks=%d acks=%d skips=%d clamped=%d",
                this.subscriptions.size(), tracked, generated, acked,
                this.prefetchRequests.sum(), this.generatedChunks.sum(),
                this.acksReceived.sum(), this.predictionSkips.sum(), this.clampedValues.sum());
    }

    private int clamp(final int value, final int min, final int max, final int fallback) {
        if (value < min || value > max) {
            // 越界回落是可观测事件；此前只声明不累加，诊断会恒显示 0。
            this.clampedValues.increment();
            return Math.max(min, Math.min(max, fallback));
        }
        return value;
    }

    /** 最近一次成功预测的区块坐标（record 提供 {@code chunkX()/chunkZ()} 访问器）。 */
    private record PredictedMark(int chunkX, int chunkZ) {
    }
}
