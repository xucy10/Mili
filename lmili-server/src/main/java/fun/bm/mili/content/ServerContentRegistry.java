package fun.bm.mili.content;

import com.mojang.logging.LogUtils;
import fun.bm.mili.api.content.ContentDescriptor;
import fun.bm.mili.api.content.ContentRegistry;
import fun.bm.mili.identity.scope.PluginScopeRegistry;
import fun.bm.mili.lmili.api.LMili;
import fun.bm.mili.lmili.api.identity.PluginId;
import fun.bm.mili.lmili.api.identity.PluginRuntimeContext;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Mili start - fix：服务端内容登记权威注册表。
 *
 * <p>新增内容（自定义方块、植物、CraftEngine 物品等）必须先在 {@code Mili.contentRegistry()}
 * 登记，才会被 LMili 的内容时间刻引擎接受，并可能经由 Nexus 注册表下发同步给客户端
 * （从而避免 jera 一类的客户端 mod 把自定义物品误判为绊线钩）。</p>
 *
 * <h2>属主记账</h2>
 * <p>每条登记都记录提交时的插件属主（{@code LMili.currentOwner()} 优先，其次调用栈
 * 类名索引）。归属不到已注册插件身份的提交抛 {@link SecurityException}；插件卸载时其
 * 全部条目被自动清理。</p>
 */
public final class ServerContentRegistry implements ContentRegistry {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final ServerContentRegistry INSTANCE = new ServerContentRegistry();

    public static @NotNull ServerContentRegistry getInstance() {
        return INSTANCE;
    }

    private record Entry(@NotNull ContentDescriptor descriptor, @NotNull PluginId owner) {
    }

    private final ConcurrentMap<String, Entry> entries = new ConcurrentHashMap<>();

    private ServerContentRegistry() {
    }

    @Override
    public void register(@NotNull final ContentDescriptor descriptor) {
        Objects.requireNonNull(descriptor, "descriptor");
        final PluginId owner = requireOwner("content register");
        this.entries.put(descriptor.id(), new Entry(descriptor, owner));
        LOGGER.info("[ContentRegistry] {} registered content '{}' ({})",
                owner.value(), descriptor.id(), descriptor.kind());
    }

    @Override
    public boolean unregister(@NotNull final String id) {
        Objects.requireNonNull(id, "id");
        return this.entries.remove(id) != null;
    }

    @Override
    public @NotNull Collection<ContentDescriptor> entries() {
        return List.copyOf(this.entries.values().stream().map(Entry::descriptor).toList());
    }

    @Override
    public @Nullable ContentDescriptor findById(@NotNull final String id) {
        final Entry entry = this.entries.get(id);
        return entry == null ? null : entry.descriptor();
    }

    /** 该 id 当前是否已由指定属主登记。 */
    public boolean isOwnedBy(@NotNull final String id, @NotNull final PluginId owner) {
        final Entry entry = this.entries.get(id);
        return entry != null && entry.owner().equals(owner);
    }

    /**
     * 插件卸载/禁用时清理其全部登记条目，返回被清理的条目数。
     */
    public int onPluginUnloaded(@NotNull final PluginId owner) {
        final int before = this.entries.size();
        this.entries.entrySet().removeIf(e -> e.getValue().owner().equals(owner));
        final int removed = before - this.entries.size();
        if (removed > 0) {
            LOGGER.info("[ContentRegistry] dropped {} content entr(ies) of {}", removed, owner.value());
        }
        return removed;
    }

    /**
     * 解析并校验提交属主：必须是已注册且当前允许调度的插件身份。
     *
     * @throws SecurityException 归属不到合法属主
     */
    private static @NotNull PluginId requireOwner(@NotNull final String action) {
        PluginId owner = LMili.currentOwner();
        if (owner == null) {
            owner = PluginScopeRegistry.getInstance().resolveCallerPlugin().orElse(null);
        }
        if (owner == null || owner.equals(LMili.SYSTEM_OWNER_ID)) {
            throw new SecurityException("content " + action + " must be attributed to a "
                    + "registered plugin identity (call from plugin code or bind the owner)");
        }
        final PluginRuntimeContext ctx = PluginRuntimeContext.forPluginId(owner);
        if (ctx == null || !ctx.identity().status().canSchedule()) {
            throw new SecurityException("plugin '" + owner.value() + "' cannot " + action
                    + ": status=" + (ctx == null ? "unregistered" : ctx.identity().status()));
        }
        return owner;
    }
}
