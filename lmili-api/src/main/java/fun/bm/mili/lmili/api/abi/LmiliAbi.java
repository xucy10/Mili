package fun.bm.mili.lmili.api.abi;

import org.jetbrains.annotations.NotNull;

/**
 * LMili ABI —— 服务端与客户端（以及高权限插件）之间的强互通契约。
 *
 * <p><b>版本</b>：{@link #VERSION} = {@code "lmili-abi/1"}。插件在 {@code lmili.json}
 * 的 {@code "abi"} 段声明该版本与能力集合，服务端据此授予对应的高权限通道
 * （声明与授权点见 {@code fun.bm.mili.identity.PluginIdentityBootstrap}）。
 * 声明是<b>能力申请</b>而非注册门禁：未声明的插件仍可注册，只是保持普通权限上下文，
 * 无法使用本接口的任何高权方法。</p>
 *
 * <p><b>能力</b>：声明 {@link AbiCapability} 集合，服务端据此授予对应的高权限通道
 * （详见 {@link HighPrivilegeAbi}）。高权限通道包含：</p>
 * <ul>
 *   <li>{@link AbiCapability#CLIENT_LINK} —— 客户端会话链路（TISCM 协议握手上报）。</li>
 *   <li>{@link AbiCapability#PREDICTIVE_SCHEDULE} —— 按客户端/玩家位置预测目标 region 并调度任务。</li>
 *   <li>{@link AbiCapability#CHUNK_PRELOAD} —— 预测性异步预加载方块区块。</li>
 *   <li>{@link AbiCapability#PLUGIN_TICKET} —— 以插件名义持有区块 ticket（持久保留加载）。</li>
 *   <li>{@link AbiCapability#ADMIN_HOOKS} —— 管理级钩子（与上述任一高权限能力同时出现时生效）。</li>
 * </ul>
 *
 * <h2>lmili.json 示例</h2>
 * <pre>{@code
 * {
 *   "id": "example.mod",
 *   "name": "Example",
 *   "version": "1.0.0",
 *   "publisher": "example",
 *   "abi": {
 *     "version": "lmili-abi/1",
 *     "capabilities": ["CLIENT_LINK", "PREDICTIVE_SCHEDULE", "CHUNK_PRELOAD"]
 *   }
 * }
 * }</pre>
 */
public final class LmiliAbi {

    /** 当前 ABI 契约版本。 */
    public static final String VERSION = "lmili-abi/1";

    /** 高权限通道使用的协议命名空间（复用 TISCM 传输层时的默认值）。 */
    public static final String NAMESPACE = "lmili_abi";

    private static volatile HighPrivilegeAbi highPrivilege = NoOp.INSTANCE;

    private LmiliAbi() {}

    /**
     * 安装服务端高权限 ABI 实现（由服务端启动流程调用一次；后安装的实现覆盖先前的）。
     */
    public static void installHighPrivilege(@NotNull final HighPrivilegeAbi abi) {
        highPrivilege = (abi != null && abi.isAvailable()) ? abi : NoOp.INSTANCE;
    }

    /** 卸载实现（测试/关闭时使用）。 */
    public static void uninstallHighPrivilege() {
        highPrivilege = NoOp.INSTANCE;
    }

    /**
     * @return 当前安装的高权限 ABI；未安装时返回 {@link NoOp}（所有方法安全地返回失败/空），
     *         永不返回 {@code null}。
     */
    @NotNull
    public static HighPrivilegeAbi highPrivilege() {
        return highPrivilege;
    }

    /** @return 是否已安装可用的高权限实现。 */
    public static boolean isAvailable() {
        return highPrivilege != NoOp.INSTANCE && highPrivilege.isAvailable();
    }

    /** 未安装实现时的安全空实现。 */
    private static final class NoOp implements HighPrivilegeAbi {
        static final NoOp INSTANCE = new NoOp();

        @Override public boolean isAvailable() { return false; }
        @Override public java.util.Optional<ClientPresence> presenceOf(final java.util.UUID playerId) { return java.util.Optional.empty(); }
        @Override public java.util.List<ClientPresence> presences() { return java.util.List.of(); }
        @Override public void updatePresence(@NotNull final ClientPresence presence) { }
        @Override public int removePresence(final java.util.UUID playerId) { return 0; }
        @Override public java.util.OptionalLong predictedRegionId(final java.util.UUID playerId, final int lookaheadChunks) { return java.util.OptionalLong.empty(); }
        @Override public boolean preloadChunks(final fun.bm.mili.lmili.api.identity.PluginId owner,
                                              final java.util.UUID playerId,
                                              final int centerChunkX, final int centerChunkZ, final int radiusChunks) { return false; }
        @Override public boolean preloadChunkTicket(final fun.bm.mili.lmili.api.identity.PluginId owner,
                                                    final java.util.UUID playerId,
                                                    final int chunkX, final int chunkZ, final long ttlTicks) { return false; }
        @Override public boolean scheduleForPlayer(final fun.bm.mili.lmili.api.identity.PluginId owner,
                                                   final java.util.UUID playerId,
                                                   final java.util.function.Consumer<ClientPresence> task) { return false; }
    }
}
