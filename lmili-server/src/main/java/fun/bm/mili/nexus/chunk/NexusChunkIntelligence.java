package fun.bm.mili.nexus.chunk;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import com.mojang.logging.LogUtils;
import fun.bm.mili.chunk.ChunkKey;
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
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * 区块需求预测与保守预取（位置驱动 + 惰性/积极双档）。
 *
 * <p><b>做法</b>：客户端 Mod 周期上报玩家位置（{@code CHUNK_POSITION}），服务端
 * 以该位置为预测锚点（与服务端本地权威位置交叉校验，偏差过大或上报陈旧时回退
 * 本地数据），用水平速度外推未来 chunk。预测落在其它 region 时也只用 Moonrise
 * 的 {@code moonrise$loadChunksAsync}（与既有 {@code PlayerChunkPreloader} 完全
 * 相同的 API），不新增任何绕过原版区块生命周期的加载路径，不直接写 world 数据。
 *
 * <p><b>两档模式</b>（配置 {@code chunk_prediction_aggressive}）：
 * <ul>
 *   <li>惰性（默认）：只在速度足够且预测 chunk 变化时提交一次预取；</li>
 *   <li>积极：扫描频率 ×4、外推与半径各 +1（夹取上限），并在速度不足时仍按
 *       节流节奏预热当前 chunk 邻域，保证脚下区块就绪。</li>
 * </ul>
 *
 * <p><b>线程与隔离</b>：{@link #onRegionTick} 由 {@code EntityTickDispatcher}
 * 在区域 tick 线程调用；入站回执/订阅/位置上报由网络线程调用。每个玩家的预取
 * 流程独立 {@code try/catch} 隔离——单个玩家的异常不会中断同 region 其他玩家
 * 的扫描，也不会把异常抛回 tick 线程。全部状态经 {@code synchronized} 追踪器
 * 与并发容器交互。
 */
public final class NexusChunkIntelligence {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 位置上报最大可信龄期（毫秒），超过则回退本地权威位置。 */
    private static final long POSITION_MAX_AGE_MS = 2_000L;

    /** 上报位置与本地权威位置的最大允许偏差（方块），超过视为异常上报。 */
    private static final double MAX_POSITION_DEVIATION_BLOCKS = 80.0D;

    /** 积极模式下静止/慢速时的邻域预热最小间隔（tick）。 */
    private static final int WARMUP_INTERVAL_TICKS = 100;

    /** 预测异常日志的最小间隔（毫秒），期间同类只记 debug，避免刷屏。 */
    private static final long PREDICTION_WARN_INTERVAL_MS = 60_000L;

    /** 单个玩家的订阅参数。 */
    public record Subscription(int radiusChunks, int lookaheadChunks, boolean enabled) {
    }

    /** 最近一次位置上报样本。 */
    private record PositionSample(float x, float y, float z, long atMillis) {
    }

    /** 预测锚点（优先客户端上报，校验通过才采用）。 */
    private record Anchor(double x, int y, double z, boolean fromClient) {
    }

    private final NexusManager manager;
    private final ConcurrentHashMap<UUID, Subscription> subscriptions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ChunkStateTracker> trackers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> lastRequestedChunk = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, AtomicInteger> tickCounters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Integer> lastPushTicks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Integer> lastWarmupTicks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, PredictedMark> lastPredictions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, PositionSample> lastPositions = new ConcurrentHashMap<>();

    private final LongAdder prefetchRequests = new LongAdder();
    private final LongAdder prefetchWarmups = new LongAdder();
    private final LongAdder generatedChunks = new LongAdder();
    private final LongAdder acksReceived = new LongAdder();
    /** GENERATED→ACKED 时延统计（毫秒），仅用于诊断，不做任何决策。 */
    private final LongAdder ackDelaySum = new LongAdder();
    private final LongAdder ackDelayCount = new LongAdder();
    private final AtomicLong ackDelayMax = new AtomicLong();
    private final LongAdder predictionSkips = new LongAdder();
    private final LongAdder clampedValues = new LongAdder();
    private final LongAdder positionReports = new LongAdder();
    private final LongAdder positionRejects = new LongAdder();
    private final LongAdder isolatedFailures = new LongAdder();
    private final AtomicLong lastPredictionWarnAt = new AtomicLong(0L);

    private volatile boolean enabled = true;

    public NexusChunkIntelligence(final NexusManager manager) {
        this.manager = manager;
    }

    public void setEnabled(final boolean enabled) {
        this.enabled = enabled;
        if (!enabled) {
            // Mili start - fix（S-25）：停用必须释放全部运行期状态，
            // 与 shutdown 对齐；否则 trackers/tickCounters/lastPushTicks 会随禁用一直残留。
            this.subscriptions.clear();
            this.trackers.clear();
            this.lastRequestedChunk.clear();
            this.lastPredictions.clear();
            this.lastPositions.clear();
            this.tickCounters.clear();
            this.lastPushTicks.clear();
            this.lastWarmupTicks.clear();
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
            logPredictionFailure(t);
        }
    }

    /** 预测失败限流记录：窗口内只发一条 warn，其余仅 debug 并累加计数。 */
    private void logPredictionFailure(final Throwable t) {
        final long now = System.currentTimeMillis();
        final long last = this.lastPredictionWarnAt.get();
        if (now - last >= PREDICTION_WARN_INTERVAL_MS
                && this.lastPredictionWarnAt.compareAndSet(last, now)) {
            LOGGER.warn("[Nexus][Chunk] prediction pass failed (rate-limited): {}", t.toString());
        } else {
            LOGGER.debug("[Nexus][Chunk] prediction pass failed: {}", t.toString());
        }
    }

    private void runPrediction(final ServerLevel level, final RegionizedWorldData data) {
        final List<ServerPlayer> players = data.getLocalPlayers();
        if (players.isEmpty()) {
            return;
        }
        final boolean aggressive = NexusConfig.chunkPredictionAggressive;
        final int interval = Math.max(1, NexusConfig.chunkPredictionIntervalTicks);
        final int cadence = aggressive ? Math.max(1, interval / 4) : interval;
        final int pushInterval = Math.max(1, NexusConfig.chunkStatePushIntervalTicks);
        for (final ServerPlayer player : players) {
            // 单玩家隔离：任何人出问题都不影响同 region 的其他订阅者。
            try {
                runPredictionFor(player, level, aggressive, cadence, interval, pushInterval);
            } catch (final Throwable t) {
                this.isolatedFailures.increment();
                LOGGER.debug("[Nexus][Chunk] player {} prediction isolated: {}",
                        player.getScoreboardName(), t.toString());
            }
        }
    }

    private void runPredictionFor(final ServerPlayer player, final ServerLevel level,
                                  final boolean aggressive, final int cadence, final int interval,
                                  final int pushInterval) {
        final UUID id = player.getUUID();
        final Subscription subscription = this.subscriptions.get(id);
        if (subscription == null || !subscription.enabled()) {
            return;
        }
        final int tick = this.tickCounters.computeIfAbsent(id, k -> new AtomicInteger())
                .getAndIncrement();
        if (tick % cadence != 0) {
            return;
        }

        final Anchor anchor = resolveAnchor(player, id);
        final Vec3 motion = player.getDeltaMovement();
        final int baseLookahead = clamp(subscription.lookaheadChunks(), 0, 8,
                NexusConfig.chunkPredictionLookaheadChunks);
        final int lookahead = aggressive ? Math.min(8, baseLookahead + 1) : baseLookahead;

        final ChunkPredictor.Prediction prediction = ChunkPredictor.predict(
                anchor.x(), anchor.z(), motion.x, motion.z, lookahead);
        if (prediction == null) {
            this.predictionSkips.increment();
            if (aggressive) {
                warmUpNeighborhood(player, level, id, anchor, tick);
            }
            return;
        }

        final long predictedKey = ChunkKey.pack(prediction.chunkX(), prediction.chunkZ());
        final Long previous = this.lastRequestedChunk.get(id);
        if (previous != null && previous == predictedKey) {
            return;
        }

        final ChunkStateTracker tracker = this.trackers.computeIfAbsent(id,
                k -> new ChunkStateTracker(Math.max(64, NexusConfig.chunkPredictionMaxTrackedPerPlayer),
                        600_000L));
        tracker.markRequested(predictedKey);

        final int baseRadius = clamp(subscription.radiusChunks(), 0, 8,
                NexusConfig.chunkPredictionRadiusChunks);
        final int radius = aggressive ? Math.min(8, baseRadius + 1) : baseRadius;
        submitPrefetch(level, player, id, tracker, prediction.chunkX(), prediction.chunkZ(),
                radius, anchor.y());

        final Integer lastPush = this.lastPushTicks.get(id);
        if (lastPush == null || tick - lastPush >= pushInterval) {
            this.lastPushTicks.put(id, tick);
            pushState(player, tracker);
        }
    }

    /**
     * 积极模式下的邻域预热：速度不足时也按节流节奏加载当前 chunk 周围区块。
     */
    private void warmUpNeighborhood(final ServerPlayer player, final ServerLevel level, final UUID id,
                                    final Anchor anchor, final int tick) {
        final Integer lastWarmup = this.lastWarmupTicks.get(id);
        if (lastWarmup != null && tick - lastWarmup < WARMUP_INTERVAL_TICKS) {
            return;
        }
        this.lastWarmupTicks.put(id, tick);
        final int chunkX = ChunkPredictor.floorDiv(anchor.x(), 16.0D);
        final int chunkZ = ChunkPredictor.floorDiv(anchor.z(), 16.0D);
        final int radius = Math.max(0, Math.min(8, NexusConfig.chunkPredictionRadiusChunks));
        final ChunkStateTracker tracker = trackerFor(id);
        submitPrefetch(level, player, id, tracker, chunkX, chunkZ, radius, anchor.y());
        this.prefetchWarmups.increment();
    }

    /** 提交一次保守预取：唯一入口是 Moonrise 异步加载 API。 */
    private void submitPrefetch(final ServerLevel level, final ServerPlayer player, final UUID id,
                                final ChunkStateTracker tracker, final int chunkX, final int chunkZ,
                                final int radius, final int blockY) {
        final int radiusBlocks = radius * 16;
        final BlockPos center = new BlockPos((chunkX << 4) + 8, blockY, (chunkZ << 4) + 8);
        final Consumer<List<ChunkAccess>> onLoad = chunks -> {
            if (chunks == null || chunks.isEmpty()) {
                return;
            }
            // Mili start - fix（S-24）：玩家可能已退出/追踪器已被重建，
            // 旧异步回调不得再更新已经不属于当前会话的 tracker。
            if (this.trackers.get(id) != tracker) {
                return;
            }
            for (final ChunkAccess chunk : chunks) {
                try {
                    // Mili start - fix: 区块键统一使用 fun.bm.mili.chunk.ChunkKey
                    // （x 高 z 低，全服唯一事实源）；注意 Mojang ChunkPos.pack 是 x 低 z 高，
                    // 跨实现传递必须换算，不能直接混用。
                    final var pos = chunk.getPos();
                    if (tracker.markGenerated(ChunkKey.pack(pos.x(), pos.z()))) {
                        this.generatedChunks.increment();
                    }
                } catch (final Throwable t) {
                    LOGGER.debug("[Nexus][Chunk] markGenerated failed: {}", t.toString());
                }
            }
        };
        ((ChunkSystemServerLevel) level).moonrise$loadChunksAsync(
                center, radiusBlocks, Priority.NORMAL, onLoad);
        this.lastRequestedChunk.put(id, ChunkKey.pack(chunkX, chunkZ));
        this.lastPredictions.put(id, new PredictedMark(chunkX, chunkZ));
        this.prefetchRequests.increment();
    }

    /**
     * 解析预测锚点：优先采用通过校验的客户端上报位置，否则回退本地权威位置。
     */
    private Anchor resolveAnchor(final ServerPlayer player, final UUID id) {
        final var pos = player.blockPosition();
        final PositionSample sample = this.lastPositions.get(id);
        if (sample != null) {
            final long age = System.currentTimeMillis() - sample.atMillis();
            final double dx = sample.x() - pos.getX();
            final double dz = sample.z() - pos.getZ();
            final double maxDeviationSq = MAX_POSITION_DEVIATION_BLOCKS * MAX_POSITION_DEVIATION_BLOCKS;
            if (age >= 0L && age <= POSITION_MAX_AGE_MS && dx * dx + dz * dz <= maxDeviationSq) {
                return new Anchor(sample.x(), pos.getY(), sample.z(), true);
            }
        }
        return new Anchor(pos.getX(), pos.getY(), pos.getZ(), false);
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
            case CHUNK_POSITION -> handlePosition(session, payload);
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
                        final long delay = tracker.lastAckDelayMillis();
                        if (delay > 0L) {
                            this.ackDelaySum.add(delay);
                            this.ackDelayCount.increment();
                            this.ackDelayMax.updateAndGet(current -> Math.max(current, delay));
                        }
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

    /** 处理位置上报：格式校验 + 粗范围检查；异常只计数并回 ERROR，不抛给网络线程。 */
    private void handlePosition(final NexusSession session, final byte[] payload) {
        final ChunkMessages.ChunkPosition position;
        try {
            position = ChunkMessages.ChunkPosition.decode(payload);
        } catch (final Throwable t) {
            this.positionRejects.increment();
            session.sendError(fun.bm.mili.nexus.protocol.HandshakeMessages.ErrorCode.INVALID_REQUEST,
                    "bad chunk position");
            return;
        }
        if (!position.valid()
                || Math.abs(position.posX()) > 30_000_000.0F
                || Math.abs(position.posZ()) > 30_000_000.0F) {
            this.positionRejects.increment();
            LOGGER.debug("[Nexus][Chunk] rejected bad position report from {}",
                    session.playerName());
            return;
        }
        this.lastPositions.put(session.playerId(),
                new PositionSample(position.posX(), position.posY(), position.posZ(),
                        System.currentTimeMillis()));
        this.positionReports.increment();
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
                this.lastWarmupTicks.remove(entry.getKey());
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
        this.lastWarmupTicks.remove(playerId);
        this.lastPositions.remove(playerId);
    }

    public void shutdown() {
        this.subscriptions.clear();
        this.trackers.clear();
        this.lastRequestedChunk.clear();
        this.lastPredictions.clear();
        this.tickCounters.clear();
        this.lastPushTicks.clear();
        this.lastWarmupTicks.clear();
        this.lastPositions.clear();
    }

    /** 只读：某玩家的订阅参数（未订阅返回 {@code null}）。 */
    public Subscription subscriptionOf(final UUID playerId) {
        return this.subscriptions.get(playerId);
    }

    /** 只读：某玩家的三态追踪快照（无追踪器返回 {@code null}）。 */
    public ChunkStateTracker.Snapshot trackerSnapshot(final UUID playerId) {
        final ChunkStateTracker tracker = this.trackers.get(playerId);
        return tracker == null ? null : tracker.snapshot();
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
        return String.format("mode=%s subscriptions=%d tracked=%d generated=%d acked=%d prefetches=%d "
                        + "warmups=%d positionReports=%d positionRejects=%d generatedCallbacks=%d "
                        + "acks=%d ackDelayAvg=%d ackDelayMax=%d skips=%d clamped=%d isolatedFailures=%d",
                NexusConfig.chunkPredictionAggressive ? "aggressive" : "lazy",
                this.subscriptions.size(), tracked, generated, acked,
                this.prefetchRequests.sum(), this.prefetchWarmups.sum(),
                this.positionReports.sum(), this.positionRejects.sum(),
                this.generatedChunks.sum(), this.acksReceived.sum(),
                this.ackDelayCount.sum() == 0L ? 0L
                        : this.ackDelaySum.sum() / this.ackDelayCount.sum(),
                this.ackDelayMax.get(),
                this.predictionSkips.sum(), this.clampedValues.sum(),
                this.isolatedFailures.sum());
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
