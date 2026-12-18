package fun.bm.mili.lmili.thread.regiontick;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.experiment.EmptyWorldStripperConfig;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Mili start - empty world stripper（空世界剥离器）。
 *
 * <p><b>问题</b>：多世界插件（典型：Multiverse）里，玩家从 A 世界传送到 B 世界后，
 * A 世界仍然加载着大量实体，region tick 照常被调度、worker 池照常被占用，
 * 全服 TPS 与全局 tick 被一起拖垮——尽管那个世界里一个玩家都没有。
 *
 * <p><b>做法</b>：以「整个世界是否没有玩家」为唯一判据，对无玩家且超过宽限期的世界，
 * 跳过其 chunk 随机 tick / 实体 tick / 方块实体 tick 的派发（保留时间、天气、
 * 区块加载/卸载等世界维护逻辑）。任意玩家进入该世界后，下一轮 region tick 立即恢复。
 *
 * <p><b>语义边界</b>：剥离只影响「无人观测」的世界，不做距离衰减、不改动有玩家的世界；
 * 世界内是否有玩家直接读 {@link ServerLevel#players()}（CopyOnWriteArrayList，
 * region 线程读取安全），因此不需要事件统计，也不会出现计数漂移。
 *
 * <p><b>接入点</b>：{@code ServerLevel.mili$tickRegion}（chunk/entity/blockEntity 三处门控）。
 * 判定核心在 {@link EmptyWorldStripDecider}，此处只负责状态维护与指标。
 */
public final class EmptyWorldStripper {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 超过该数量才做惰性清理，避免每 tick 扫描。 */
    private static final int PRUNE_THRESHOLD = 128;

    /** 视为「这个世界已经不存在」的静默时长。 */
    private static final long PRUNE_AFTER_NANOS = 3_600_000_000_000L; // 1h

    private static final ConcurrentHashMap<UUID, EmptyWorldStripDecider.WorldState> STATES = new ConcurrentHashMap<>();

    private static final LongAdder DECISIONS = new LongAdder();
    private static final LongAdder STRIPPED_DECISIONS = new LongAdder();
    private static final LongAdder SKIPPED_CHUNK_TICKS = new LongAdder();
    private static final LongAdder SKIPPED_ENTITY_TICKS = new LongAdder();
    private static final LongAdder SKIPPED_BLOCK_ENTITY_TICKS = new LongAdder();

    private static volatile boolean initialized = false;

    private EmptyWorldStripper() {
    }

    /**
     * 一次评估的结果：三个可独立开关的剥离项。
     */
    public static final class Decision {
        public static final Decision NONE = new Decision(false, false, false);

        public final boolean chunkTicks;
        public final boolean entityTicks;
        public final boolean blockEntities;

        Decision(final boolean chunkTicks, final boolean entityTicks, final boolean blockEntities) {
            this.chunkTicks = chunkTicks;
            this.entityTicks = entityTicks;
            this.blockEntities = blockEntities;
        }

        public boolean any() {
            return this.chunkTicks || this.entityTicks || this.blockEntities;
        }
    }

    public static void init() {
        initialized = true;
        if (EmptyWorldStripperConfig.enabled) {
            LOGGER.info("[LMili][EWS] EmptyWorldStripper enabled: mode={}, grace={}s, throttle={} ticks, strip=[chunk={}, entity={}, blockEntity={}]",
                    EmptyWorldStripperConfig.mode,
                    EmptyWorldStripperConfig.gracePeriodSeconds,
                    EmptyWorldStripperConfig.throttleIntervalTicks,
                    EmptyWorldStripperConfig.stripChunkTicks,
                    EmptyWorldStripperConfig.stripEntityTicks,
                    EmptyWorldStripperConfig.stripBlockEntities);
        }
    }

    public static void shutdown() {
        STATES.clear();
        initialized = false;
    }

    public static boolean isInitialized() {
        return initialized;
    }

    /**
     * 评估某个世界在当前时刻是否应被剥离，并返回需要跳过的 tick 项。
     *
     * @param level 目标世界，null 直接返回「不剥离」
     */
    public static Decision evaluate(@Nullable final ServerLevel level) {
        if (!EmptyWorldStripperConfig.enabled || level == null) {
            return Decision.NONE;
        }

        final EmptyWorldStripDecider.WorldState state = STATES.computeIfAbsent(level.uuid, key -> new EmptyWorldStripDecider.WorldState());
        final long now = System.nanoTime();
        state.lastSeenNanos = now;
        final String worldName = level.bukkitName;
        if (worldName != null && !worldName.isEmpty()) {
            state.worldName = worldName;
        }

        final boolean stripped = EmptyWorldStripDecider.decide(state, !level.players().isEmpty(), now);
        final boolean chunk = stripped && EmptyWorldStripperConfig.stripChunkTicks;
        final boolean entity = stripped && EmptyWorldStripperConfig.stripEntityTicks;
        final boolean blockEntity = stripped && EmptyWorldStripperConfig.stripBlockEntities;
        final Decision decision = chunk || entity || blockEntity
                ? new Decision(chunk, entity, blockEntity)
                : Decision.NONE;

        DECISIONS.increment();
        if (decision.any()) {
            STRIPPED_DECISIONS.increment();
            if (chunk) {
                SKIPPED_CHUNK_TICKS.increment();
            }
            if (entity) {
                SKIPPED_ENTITY_TICKS.increment();
            }
            if (blockEntity) {
                SKIPPED_BLOCK_ENTITY_TICKS.increment();
            }
        }

        pruneIfNeeded(now);
        return decision;
    }

    private static void pruneIfNeeded(final long now) {
        if (STATES.size() <= PRUNE_THRESHOLD) {
            return;
        }
        STATES.entrySet().removeIf(entry -> now - entry.getValue().lastSeenNanos > PRUNE_AFTER_NANOS);
    }

    /**
     * 当前处于剥离态的世界名列表（给诊断命令用）。
     */
    public static List<String> strippedWorldNames() {
        final List<String> result = new ArrayList<>();
        for (final EmptyWorldStripDecider.WorldState state : STATES.values()) {
            if (state.stripped) {
                result.add(state.worldName.isEmpty() ? "?" : state.worldName);
            }
        }
        return result;
    }

    public static Map<String, Object> getStats() {
        final long strippedWorlds = STATES.values().stream().filter(state -> state.stripped).count();
        final Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("enabled", EmptyWorldStripperConfig.enabled);
        stats.put("mode", EmptyWorldStripperConfig.mode.name());
        stats.put("trackedWorlds", STATES.size());
        stats.put("strippedWorlds", strippedWorlds);
        stats.put("decisions", DECISIONS.sum());
        stats.put("strippedDecisions", STRIPPED_DECISIONS.sum());
        stats.put("skippedChunkTicks", SKIPPED_CHUNK_TICKS.sum());
        stats.put("skippedEntityTicks", SKIPPED_ENTITY_TICKS.sum());
        stats.put("skippedBlockEntityTicks", SKIPPED_BLOCK_ENTITY_TICKS.sum());
        final List<String> strippedNames = strippedWorldNames();
        if (!strippedNames.isEmpty()) {
            stats.put("strippedWorldNames", strippedNames);
        }
        return stats;
    }
}
