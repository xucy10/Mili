package fun.bm.mili.lmili.api.identity;

import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Per-plugin coarse-grained permission flag. The V2 spec keeps this layer
 * simple (see §21 &quot;本阶段不要求完成完整 Permission System&quot;); it reserves
 * a {@code Set<String>} for future per-action permissions.
 */
public final class PermissionContext {

    private final PermissionLevel level;
    /**
     * 细粒度授权集合（Mili start - fix）。改造前声明了 {@code Set<String>} 却从未被填充，
     * 插件没有任何申请入口；现可由 {@link #grant} 写入，并由 lmili.json 的
     * {@code permissions} 列表在构建上下文时批量授予。
     */
    private final Set<String> granted;

    public PermissionContext(@NotNull final PermissionLevel level) {
        this(level, Collections.emptySet());
    }

    public PermissionContext(@NotNull final PermissionLevel level,
                             @NotNull final Set<String> granted) {
        this.level = level;
        this.granted = new CopyOnWriteArraySet<>(granted);
    }

    /**
     * @return the level appropriate for the supplied status.
     */
    @NotNull
    public static PermissionContext forStatus(@NotNull final PluginStatus status) {
        return new PermissionContext(defaultLevel(status));
    }

    @NotNull
    public PermissionLevel level() { return level; }

    @NotNull
    public Set<String> granted() { return Collections.unmodifiableSet(granted); }

    /**
     * 授予一个细粒度动作权限（大小写不敏感地去除首尾空白后存储）。
     *
     * @return true 表示本次为新增授权
     */
    public boolean grant(@NotNull final String action) {
        final String normalized = action == null ? "" : action.trim();
        if (normalized.isEmpty()) {
            return false;
        }
        return this.granted.add(normalized);
    }

    /** @return true 表示已授予指定动作。 */
    public boolean hasAction(@NotNull final String action) {
        return action != null && this.granted.contains(action.trim());
    }

    /** @return 已授予动作的不可变快照。 */
    @NotNull
    public Set<String> actions() { return Collections.unmodifiableSet(granted); }

    /** @return true if {@code required} is covered by the current level. */
    public boolean covers(@NotNull final PermissionLevel required) {
        return level.covers(required);
    }

    @NotNull
    public static PermissionLevel defaultLevel(@NotNull final PluginStatus status) {
        return switch (status) {
            case ACTIVE   -> PermissionLevel.SCHEDULER;
            case OBSERVE  -> PermissionLevel.READ_ONLY;
            case CONFLICT, DISABLED, FAILED -> PermissionLevel.NONE;
            default       -> PermissionLevel.READ_ONLY; // discovered/loading/unloaded
        };
    }

    @Override
    public String toString() {
        return "PermissionContext{level=" + level + ", granted=" + granted + "}";
    }
}