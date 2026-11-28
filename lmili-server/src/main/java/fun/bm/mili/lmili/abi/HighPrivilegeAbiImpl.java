package fun.bm.mili.lmili.abi;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.abi.AbiCapability;
import fun.bm.mili.lmili.api.abi.AbiDeclaration;
import fun.bm.mili.lmili.api.abi.ClientPresence;
import fun.bm.mili.lmili.api.abi.HighPrivilegeAbi;
import fun.bm.mili.lmili.api.abi.LmiliAbi;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginRuntimeContext;
import fun.bm.mili.lmili.thread.scheduler.PluginSchedulerBridge;
import fun.bm.mili.lmili.thread.scheduler.api.RegionTask;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 高权限 ABI 的服务端实现 —— LMili 唯一特权通道。
 *
 * <p><b>客户端位置感知</b>：协议层（TISCM）在客户端上报时调用
 * {@link #updatePresence(ClientPresence)}，本实现维护
 * {@code UUID -> ClientPresence} 注册表；高权限插件可查询任意在线客户端的
 * 最新位置/能力，并据此预测其即将进入的 region。</p>
 *
 * <p><b>预测性调度</b>：{@link #predictedRegionId(UUID, int)} 用玩家速度向量
 * 外推 {@code lookaheadChunks} 个 chunk；{@link #preloadChunks} 把
 * {@code moonrise$loadChunksAsync} 投递到<b>目标 region 线程</b>（经统一调度器），
 * 使区块加载与玩家移动并行，消除跨界 spike。</p>
 *
 * <p><b>权限</b>：每个高权限方法先走 {@link #requireCaller(PluginId)}
 * （要求 {@code PermissionLevel.ADMIN}）并校验插件声明的对应
 * {@link AbiCapability}；失败返回 {@code false} 并告警。</p>
 */
public final class HighPrivilegeAbiImpl implements HighPrivilegeAbi {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 客户端快照注册表（协议层写入，插件读取）。 */
    private final ConcurrentHashMap<UUID, ClientPresence> presences = new ConcurrentHashMap<>();

    /**
     * 插件区块 ticket 及其到期 tick（key = chunkKey，value = 到期信息）。
     * TTL 释放由 {@link #evictStale(long)} 惰性执行（tick 驱动，避免引入额外调度路径）。
     */
    private final ConcurrentHashMap<Long, TicketEntry> tickets = new ConcurrentHashMap<>();

    /** 过期 presence 清理阈值（tick）。 */
    private static final long STALE_TICKS = 20L * 60L; // 1 分钟

    public HighPrivilegeAbiImpl() {
        LOGGER.info("[lmili-abi] high-privilege ABI installed "
                + "(client link / predictive schedule / chunk preload / plugin ticket)");
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    // ---- presence --------------------------------------------------------

    @Override
    public @NotNull Optional<ClientPresence> presenceOf(@NotNull final UUID playerId) {
        if (playerId == null) return Optional.empty();
        return Optional.ofNullable(presences.get(playerId));
    }

    @Override
    public @NotNull List<ClientPresence> presences() {
        return new ArrayList<>(presences.values());
    }

    @Override
    public void updatePresence(@NotNull final ClientPresence presence) {
        if (presence == null) return;
        presences.put(presence.playerId(), presence);
    }

    @Override
    public int removePresence(@NotNull final UUID playerId) {
        if (playerId == null) return 0;
        return presences.remove(playerId) != null ? 1 : 0;
    }

    /**
     * 惰性维护：清理过期 presence、释放到期 ticket。每个 global tick 由 TISCM 采样路径驱动。
     * @return 清理的 presence 数
     */
    public int evictStale(final long currentTick) {
        int removed = 0;
        for (final var e : presences.entrySet()) {
            if (e.getValue().isStale(currentTick, STALE_TICKS)) {
                if (presences.remove(e.getKey(), e.getValue())) removed++;
            }
        }
        for (final var e : tickets.entrySet()) {
            if (currentTick >= e.getValue().releaseTick) {
                if (tickets.remove(e.getKey(), e.getValue())) {
                    e.getValue().release();
                }
            }
        }
        return removed;
    }

    // ---- 权限 -------------------------------------------------------------

    /**
     * 校验调用方：ADMIN 等级 + 声明了指定能力。
     * @return true 通过；false 已记录告警
     */
    private boolean authorize(@NotNull final PluginId owner,
                              @NotNull final AbiCapability required) {
        try {
            requireCaller(owner); // ADMIN 等级校验（ctx 不存在会抛 SecurityException）
        } catch (final Throwable t) {
            LOGGER.warn("[lmili-abi] {} denied for plugin {}: {}", required, owner.value(), t.getMessage());
            return false;
        }
        final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(owner);
        final AbiDeclaration abi = ctx != null ? ctx.identity().abi() : null;
        if (abi == null || !abi.grants(required)) {
            LOGGER.warn("[lmili-abi] plugin {} lacks capability {} (abi={})",
                    owner.value(), required, abi == null ? "none" : abi.version());
            return false;
        }
        return true;
    }

    // ---- 预测性调度 -------------------------------------------------------

    private static ServerPlayer playerOf(final UUID playerId) {
        final org.bukkit.entity.Player p = Bukkit.getPlayer(playerId);
        return p instanceof CraftPlayer cp ? cp.getHandle() : null;
    }

    @Override
    public @NotNull OptionalLong predictedRegionId(@NotNull final UUID playerId, final int lookaheadChunks) {
        final ServerPlayer player = playerOf(playerId);
        if (player == null) return OptionalLong.empty();
        final int lookahead = Math.max(1, lookaheadChunks);

        final var motion = player.getDeltaMovement();
        final double lenSq = motion.x * motion.x + motion.z * motion.z;
        if (lenSq < 0.0001) return OptionalLong.empty(); // 静止 → 无法预测方向

        final double len = Math.sqrt(lenSq);
        final double dirX = motion.x / len;
        final double dirZ = motion.z / len;
        final BlockPos pos = player.blockPosition();
        final int predictedChunkX = (pos.getX() >> 4) + (int) Math.round(dirX * lookahead);
        final int predictedChunkZ = (pos.getZ() >> 4) + (int) Math.round(dirZ * lookahead);

        return regionIdAt(player.level(), predictedChunkX, predictedChunkZ);
    }

    @Override
    public boolean scheduleForPlayer(@NotNull final PluginId owner, @NotNull final UUID playerId,
                                     @NotNull final Consumer<ClientPresence> task) {
        if (!authorize(owner, AbiCapability.PREDICTIVE_SCHEDULE)) return false;
        final ClientPresence presence = presences.get(playerId);
        final ServerPlayer player = playerOf(playerId);
        if (player == null && presence == null) {
            LOGGER.debug("[lmili-abi] scheduleForPlayer: player {} offline and no presence", playerId);
            return false;
        }
        final int chunkX = presence != null ? presence.chunkX() : (player.blockPosition().getX() >> 4);
        final int chunkZ = presence != null ? presence.chunkZ() : (player.blockPosition().getZ() >> 4);
        final OptionalLong regionId = regionIdAt(player != null ? player.level() : null, chunkX, chunkZ);
        if (regionId.isEmpty()) {
            LOGGER.debug("[lmili-abi] scheduleForPlayer: no region at [{}, {}]", chunkX, chunkZ);
            return false;
        }

        try {
            PluginSchedulerBridge.submit(owner, RegionTask.builder(regionId.getAsLong())
                    .name("lmili-abi-schedule-for-" + playerId)
                    .task((Runnable) () -> {
                        try {
                            task.accept(presences.get(playerId));
                        } catch (final Throwable t) {
                            LOGGER.warn("[lmili-abi] task for player {} failed: {}",
                                    playerId, t.toString());
                        }
                    })
                    .build());
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[lmili-abi] scheduleForPlayer submit failed: {}", t.toString());
            return false;
        }
    }

    // ---- 预测性区块加载 ---------------------------------------------------

    @Override
    public boolean preloadChunks(@NotNull final PluginId owner, @NotNull final UUID playerId,
                                 final int centerChunkX, final int centerChunkZ, final int radiusChunks) {
        if (!authorize(owner, AbiCapability.CHUNK_PRELOAD)) return false;
        final ServerPlayer player = playerOf(playerId);
        if (player == null) {
            LOGGER.debug("[lmili-abi] preloadChunks: player {} offline", playerId);
            return false;
        }
        final ServerLevel level = player.level();
        final int radiusBlocks = Math.max(0, radiusChunks) * 16;
        final BlockPos center = new BlockPos((centerChunkX << 4) + 8,
                player.blockPosition().getY(), (centerChunkZ << 4) + 8);

        final OptionalLong regionId = regionIdAt(level, centerChunkX, centerChunkZ);
        if (regionId.isEmpty()) {
            LOGGER.debug("[lmili-abi] preloadChunks: no region at [{}, {}]", centerChunkX, centerChunkZ);
            return false;
        }

        try {
            PluginSchedulerBridge.submit(owner, RegionTask.builder(regionId.getAsLong())
                    .name("lmili-abi-preload[" + centerChunkX + "," + centerChunkZ + "]")
                    .blocking(true)
                    .task((Runnable) () -> {
                        try {
                            ((ChunkSystemServerLevel) level)
                                    .moonrise$loadChunksAsync(center, radiusBlocks, Priority.NORMAL,
                                            chunks -> {
                                                if (LOGGER.isDebugEnabled()) {
                                                    LOGGER.debug("[lmili-abi] preloaded {} chunk(s) around [{}, {}]",
                                                            chunks == null ? 0 : chunks.size(),
                                                            centerChunkX, centerChunkZ);
                                                }
                                            });
                        } catch (final Throwable t) {
                            LOGGER.warn("[lmili-abi] loadChunksAsync failed: {}", t.toString());
                        }
                    })
                    .build());
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[lmili-abi] preloadChunks submit failed: {}", t.toString());
            return false;
        }
    }

    @Override
    public boolean preloadChunkTicket(@NotNull final PluginId owner, @NotNull final UUID playerId,
                                      final int chunkX, final int chunkZ, final long ttlTicks) {
        if (!authorize(owner, AbiCapability.PLUGIN_TICKET)) return false;
        final ServerPlayer player = playerOf(playerId);
        if (player == null) {
            LOGGER.debug("[lmili-abi] preloadChunkTicket: player {} offline", playerId);
            return false;
        }
        final org.bukkit.World world = player.getBukkitEntity().getWorld();
        if (!(world instanceof CraftWorld craftWorld)) {
            return false;
        }
        final org.bukkit.plugin.Plugin bukkit = resolveBukkitPlugin(owner);
        if (bukkit == null) {
            LOGGER.warn("[lmili-abi] preloadChunkTicket: no bukkit plugin bound to {}", owner.value());
            return false;
        }
        try {
            final boolean added = craftWorld.addPluginChunkTicket(chunkX, chunkZ, bukkit);
            if (!added) {
                LOGGER.debug("[lmili-abi] ticket already held at [{}, {}] by {}",
                        chunkX, chunkZ, bukkit.getName());
            }
            if (ttlTicks > 0) {
                final long releaseTick = currentTick() + Math.max(1L, ttlTicks);
                tickets.put(chunkKey(chunkX, chunkZ), new TicketEntry(releaseTick,
                        craftWorld, chunkX, chunkZ, bukkit));
            }
            return true;
        } catch (final Throwable t) {
            LOGGER.warn("[lmili-abi] preloadChunkTicket failed: {}", t.toString());
            return false;
        }
    }

    // ---- helpers ----------------------------------------------------------

    /** 解析插件 id → Bukkit 插件（用于 addPluginChunkTicket 的归属）。 */
    private org.bukkit.plugin.Plugin resolveBukkitPlugin(@NotNull final PluginId owner) {
        final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(owner);
        if (ctx != null && ctx.identity().bukkitPluginName() != null) {
            return Bukkit.getPluginManager().getPlugin(ctx.identity().bukkitPluginName());
        }
        return null;
    }

    private static long currentTick() {
        return serverTick();
    }

    private static long serverTick() {
        try {
            return net.minecraft.server.MinecraftServer.getServer().getTickCount();
        } catch (final Throwable t) {
            return System.currentTimeMillis() / 50L; // 兜底：近似 tick
        }
    }

    private static long chunkKey(final int chunkX, final int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    private static OptionalLong regionIdAt(final ServerLevel level, final int chunkX, final int chunkZ) {
        if (level == null) return OptionalLong.empty();
        try {
            final var region = level.regioniser.getRegionAtUnsynchronised(chunkX, chunkZ);
            if (region == null) return OptionalLong.empty();
            final long id = region.getData().id;
            if (id == 0L) return OptionalLong.empty(); // global region — 无对应调度域
            return OptionalLong.of(id);
        } catch (final Throwable t) {
            LOGGER.debug("[lmili-abi] region lookup failed at [{}, {}]: {}", chunkX, chunkZ, t.toString());
            return OptionalLong.empty();
        }
    }

    /** ticket 到期信息（惰性释放）。 */
    private record TicketEntry(long releaseTick,
                               CraftWorld world, int chunkX, int chunkZ,
                               org.bukkit.plugin.Plugin plugin) {
        void release() {
            try {
                world.removePluginChunkTicket(chunkX, chunkZ, plugin);
            } catch (final Throwable ignored) { }
        }
    }

    /** 启动装配入口（由 RuntimeBootstrap 调用）。 */
    public static void install() {
        LmiliAbi.installHighPrivilege(new HighPrivilegeAbiImpl());
    }
}
