package fun.bm.mili.api.content;

import org.jetbrains.annotations.NotNull;

import java.util.Objects;

/**
 * 一条对外发布的内容登记条目（Mili start - fix）。
 *
 * <p>插件通过 {@link ContentRegistry} 注册自定义内容后，LMili 会把该条目纳入权威
 * 注册表，并在登录期通过 Nexus 下发给支持渲染协作的客户端 mod。条目一旦对外发布，
 * {@link #id()} 即为稳定契约：不允许在同一版本系列内变更命名空间或含义。</p>
 *
 * @param kind        内容种类
 * @param id          权威命名空间 id，形如 {@code namespace:name}，全局唯一
 * @param displayName 展示名（可为空串，仅用于调试与列表展示）
 */
public record ContentDescriptor(@NotNull ContentKind kind, @NotNull String id, @NotNull String displayName) {

    public ContentDescriptor {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(id, "id");
        if (id.isBlank()) throw new IllegalArgumentException("content id must not be blank");
        displayName = displayName == null ? "" : displayName;
    }

    @Override
    public String toString() {
        return kind.name().toLowerCase() + ":" + this.id;
    }
}
