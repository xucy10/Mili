package fun.bm.mili.api.content;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 进程内的基础内容登记表（Mili start - fix）。
 *
 * <p>这是 {@link Mili#contentRegistry()} 在未装配服务端实现时的默认后端，只做去重
 * 与只读快照，不做归属记账。LMili 启动后会用带属主归因与禁用清理的实现替换它。</p>
 */
public final class SimpleContentRegistry implements ContentRegistry {

    private final ConcurrentMap<String, ContentDescriptor> entries = new ConcurrentHashMap<>();

    @Override
    public void register(@NotNull final ContentDescriptor descriptor) {
        this.entries.put(descriptor.id(), descriptor);
    }

    @Override
    public boolean unregister(@NotNull final String id) {
        return this.entries.remove(id) != null;
    }

    @Override
    public @NotNull Collection<ContentDescriptor> entries() {
        return List.copyOf(this.entries.values());
    }

    @Override
    public @Nullable ContentDescriptor findById(@NotNull final String id) {
        return this.entries.get(id);
    }
}
