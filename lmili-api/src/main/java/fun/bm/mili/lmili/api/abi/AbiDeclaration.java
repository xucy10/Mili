package fun.bm.mili.lmili.api.abi;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * {@code lmili.json} 中 {@code "abi"} 段的解析结果。
 *
 * @param version      契约版本；仅当等于 {@link LmiliAbi#VERSION} 时才参与权限提升判定
 * @param capabilities 声明的能力集合（不可变）
 */
public record AbiDeclaration(@NotNull String version, @NotNull Set<AbiCapability> capabilities) {

    public AbiDeclaration {
        version = Objects.requireNonNull(version, "version").trim();
        capabilities = capabilities == null || capabilities.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(EnumSet.copyOf(capabilities));
    }

    /** @return 是否声明了指定能力。 */
    public boolean grants(@NotNull final AbiCapability capability) {
        return capabilities.contains(Objects.requireNonNull(capability, "capability"));
    }

    /**
     * @return 是否包含任一高权限能力（决定注册后是否将插件权限提升为 ADMIN）。
     */
    public boolean grantsAnyHighPrivilege() {
        for (final AbiCapability c : capabilities) {
            switch (c) {
                case PREDICTIVE_SCHEDULE, CHUNK_PRELOAD, PLUGIN_TICKET, ADMIN_HOOKS -> { return true; }
                default -> { }
            }
        }
        return false;
    }

    /** @return 版本是否与服务端契约一致。 */
    public boolean isCurrentVersion() {
        return LmiliAbi.VERSION.equals(version);
    }

    @Override
    public String toString() {
        return "AbiDeclaration{version='" + version + "', capabilities=" + capabilities + '}';
    }

    /** 便捷构造。 */
    @NotNull
    public static AbiDeclaration of(@NotNull final String version,
                                    @NotNull final Set<AbiCapability> capabilities) {
        return new AbiDeclaration(version, capabilities);
    }

    /** 单能力便捷构造。 */
    @NotNull
    public static AbiDeclaration of(@NotNull final String version,
                                    @NotNull final AbiCapability... capabilities) {
        return new AbiDeclaration(version, EnumSet.copyOf(java.util.List.of(capabilities)));
    }

    /** @return 解析失败返回 null（不抛异常，供宽松路径使用）。 */
    @Nullable
    public static AbiDeclaration parseLenient(@Nullable final String version,
                                              @Nullable final java.util.List<String> rawCapabilities) {
        if (version == null || version.isBlank()) return null;
        return new AbiDeclaration(version, AbiCapability.parseAll(rawCapabilities));
    }
}
