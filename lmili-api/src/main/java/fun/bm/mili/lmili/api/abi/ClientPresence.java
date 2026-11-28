package fun.bm.mili.lmili.api.abi;

import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 客户端在线会话快照（presence）—— 高权限 ABI 中"服务端识别客户端位置"的载体。
 *
 * <p>由客户端经 TISCM 协议上报（{@code client_announce} / {@code client_position}），
 * 或由服务端从 {@code ServerPlayer} 直接合成。高权限插件可据此做预测性调度与预加载：</p>
 * <ul>
 *   <li>{@link #chunkX()} / {@link #chunkZ()} —— 客户端当前所在 chunk。</li>
 *   <li>{@link #updatedTick()} —— 上报时的服务端 tick，用于丢弃过期数据。</li>
 *   <li>{@link #capabilities()} —— 客户端声明支持的能力（是否可做位置上报/预热请求）。</li>
 * </ul>
 *
 * @param playerId        玩家 UUID
 * @param clientAbiVersion 客户端实现的 ABI 版本（如 {@code "lmili-abi/1"}）
 * @param capabilities    客户端能力集合
 * @param dimension       维度 key（如 {@code minecraft:overworld}）
 * @param x, y, z         客户端报告的位置（方块坐标）
 * @param updatedTick     最后更新时的服务端 tick
 */
public record ClientPresence(@NotNull UUID playerId,
                             @NotNull String clientAbiVersion,
                             @NotNull Set<AbiCapability> capabilities,
                             @NotNull String dimension,
                             double x, double y, double z,
                             long updatedTick) {

    public ClientPresence {
        playerId = Objects.requireNonNull(playerId, "playerId");
        clientAbiVersion = Objects.requireNonNull(clientAbiVersion, "clientAbiVersion").trim();
        capabilities = capabilities == null || capabilities.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(Set.copyOf(capabilities));
        dimension = Objects.requireNonNull(dimension, "dimension").trim();
    }

    /** 便捷构造（无能力声明）。 */
    @NotNull
    public static ClientPresence of(@NotNull final UUID playerId,
                                    @NotNull final String clientAbiVersion,
                                    @NotNull final String dimension,
                                    final double x, final double y, final double z,
                                    final long updatedTick) {
        return new ClientPresence(playerId, clientAbiVersion, Collections.emptySet(), dimension, x, y, z, updatedTick);
    }

    /** @return 返回仅位置/时间变化的新快照（不可变更新）。 */
    @NotNull
    public ClientPresence withPosition(final double nx, final double ny, final double nz,
                                       final long tick) {
        return new ClientPresence(playerId, clientAbiVersion, capabilities, dimension, nx, ny, nz, tick);
    }

    /** @return 返回仅能力/版本变化的新快照。 */
    @NotNull
    public ClientPresence withCapabilities(@NotNull final String clientAbiVersion,
                                           @NotNull final Set<AbiCapability> capabilities) {
        return new ClientPresence(playerId, clientAbiVersion, capabilities, dimension, x, y, z, updatedTick);
    }

    /** 客户端当前 chunk X。 */
    public int chunkX() { return floorDiv16(x); }

    /** 客户端当前 chunk Z。 */
    public int chunkZ() { return floorDiv16(z); }

    /** @return 客户端是否声明了指定能力。 */
    public boolean grants(@NotNull final AbiCapability capability) {
        return capabilities.contains(Objects.requireNonNull(capability, "capability"));
    }

    /** @return 该快照是否已过期（超过 {@code maxAgeTicks}）。 */
    public boolean isStale(final long currentTick, final long maxAgeTicks) {
        return currentTick - updatedTick > maxAgeTicks;
    }

    private static int floorDiv16(final double coord) {
        return (int) Math.floor(coord / 16.0);
    }
}
