package fun.bm.mili.lmili.api.abi;

import fun.bm.mili.lmili.api.identity.PermissionLevel;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginRuntimeContext;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 高权限 ABI —— 服务端与客户端强互通的<b>唯一特权通道</b>。
 *
 * <p><b>为什么存在</b>：普通插件只能使用 {@code SCHEDULER} 级别的公开调度；而
 * "客户端位置感知 → 预测性调度 → 提前加载区块/方块"这类能力需要跨越 region 边界、
 * 直接驱动 chunk 系统，属于会显著影响服务端稳定性的高权限操作。本接口把这些能力
 * 收敛到一个显式的、按插件授权的通道，任何调用都会：</p>
 * <ol>
 *   <li>校验调用方插件的 {@link PermissionLevel} ≥ {@link #requiredLevel()}（默认 {@code ADMIN}）；</li>
 *   <li>经 LMili 统一调度器投递（不允许调用方自建线程）；</li>
 *   <li>在 {@code PluginRuntimeContext} 上记账（quota / observability）。</li>
 * </ol>
 *
 * <p><b>典型用法</b>（客户端装了实现 lmili-abi/1 的 mod 后）：</p>
 * <pre>{@code
 * HighPrivilegeAbi abi = LmiliAbi.highPrivilege();
 * Optional<ClientPresence> p = abi.presenceOf(player.getUniqueId());
 * // 预测玩家 lookaheadChunks 个 chunk 之后的位置，并把任务调度到目标 region
 * p.ifPresent(pres -> {
 *     abi.preloadChunks(OWNER, pres.playerId(), pres.chunkX() + 2, pres.chunkZ() + 2, 1);
 *     abi.scheduleForPlayer(OWNER, pres.playerId(), latest ->
 *             latest.grants(AbiCapability.PREDICTIVE_SCHEDULE));
 * });
 * }</pre>
 *
 * <p>未安装服务端实现时，{@link LmiliAbi#highPrivilege()} 返回安全空实现（所有方法
 * 返回失败/空），插件侧代码无需分支判断。</p>
 */
public interface HighPrivilegeAbi {

    /** 调用本 ABI 所需的最小权限等级；实现应拒绝低于该等级的调用方。 */
    @NotNull
    default PermissionLevel requiredLevel() {
        return PermissionLevel.ADMIN;
    }

    /** @return 实现是否可用（已安装且服务运行中）。 */
    boolean isAvailable();

    // ---- 客户端 presence -------------------------------------------------

    /** @return 指定玩家的最新客户端快照；离线/未上报时 empty。 */
    @NotNull
    Optional<ClientPresence> presenceOf(@NotNull UUID playerId);

    /** @return 所有在线客户端快照（防御性拷贝）。 */
    @NotNull
    List<ClientPresence> presences();

    /**
     * 由协议层（TISCM）调用：写入/更新客户端 presence。
     * <p>这是给传输层预留的入口；插件不应直接调用。</p>
     */
    void updatePresence(@NotNull ClientPresence presence);

    /** 移除 presence（玩家退出时由协议层调用）。@return 被移除的快照数（0 或 1）。 */
    int removePresence(@NotNull UUID playerId);

    // ---- 预测性调度 ------------------------------------------------------

    /**
     * 按玩家当前速度向量预测 {@code lookaheadChunks} 个 chunk 之后的目标 region。
     *
     * @return 目标 regionId；无法预测（玩家静止/离线）时 empty
     */
    @NotNull
    OptionalLong predictedRegionId(@NotNull UUID playerId, int lookaheadChunks);

    /**
     * 把一个任务投递到该玩家当前所在的 region 执行（一次）。
     * 任务体在目标 region 线程运行，因此可以安全访问该 region 的方块/实体。
     *
     * @param owner  调用方插件 id（用于权限校验与配额记账）
     * @param task   在目标 region 执行的任务，参数为该玩家最新的 presence（可能为空）
     * @return 是否成功投递
     */
    boolean scheduleForPlayer(@NotNull PluginId owner, @NotNull UUID playerId,
                              @NotNull Consumer<ClientPresence> task);

    // ---- 预测性区块加载 --------------------------------------------------

    /**
     * 异步预加载以 {@code (centerChunkX, centerChunkZ)} 为中心、半径 {@code radiusChunks} 的区块。
     * 跨 region 时自动投递到目标 region 线程并行加载（不阻塞调用方）。
     *
     * @param ttlTicks 保留时间（tick）；超时后由实现决定是否释放（0 = 立即失效策略）
     * @return 是否成功提交
     */
    boolean preloadChunks(@NotNull PluginId owner, @NotNull UUID playerId,
                          int centerChunkX, int centerChunkZ, int radiusChunks);

    /**
     * 以插件名义持有 chunk ticket（长期保留该区块为 loaded，直到 TTL 到期或主动释放）。
     * 依赖 {@link AbiCapability#PLUGIN_TICKET} 能力。
     *
     * @return 是否成功持有
     */
    boolean preloadChunkTicket(@NotNull PluginId owner, @NotNull UUID playerId,
                               int chunkX, int chunkZ, long ttlTicks);

    /**
     * 权限门槛辅助：校验调用方插件是否达到 {@link #requiredLevel()}。
     * 实现应在每个高权限方法入口调用（或抛出 SecurityException 由实现自行处理）。
     *
     * @throws SecurityException 权限不足
     */
    default void requireCaller(@NotNull final PluginId owner) {
        final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(owner);
        if (ctx == null) {
            throw new SecurityException("lmili-abi: unknown plugin id '" + owner.value() + "'");
        }
        ctx.requirePermission(requiredLevel());
    }
}
