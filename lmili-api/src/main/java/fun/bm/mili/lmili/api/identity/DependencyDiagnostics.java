package fun.bm.mili.lmili.api.identity;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 插件依赖声明的诊断索引（Mili start - fix）。
 *
 * <p>{@code lmili.json} 的 {@code dependencies} 此前被解析进 {@code LmiliJsonLoader.Loaded}
 * 后<b>无任何消费方</b>——声明形同虚设。本类提供独立的轻量索引（不改动 {@link PluginIdentity}
 * 结构）：bootstrap 注册插件时写入其声明，调用方（启动日志、{@code /pld info/status}）
 * 可查询「当前未满足的依赖」，从而让依赖声明可被观测与排障。</p>
 *
 * <p>刻意不做「缺失即拒绝加载」：插件启用顺序并不保证父/依赖先加载，硬性拒绝会误伤；
 * 诊断优先，策略留给后续语义评审。</p>
 */
public final class DependencyDiagnostics {

    private static final ConcurrentMap<PluginId, List<String>> DECLARED = new ConcurrentHashMap<>();

    private DependencyDiagnostics() {}

    /**
     * 记录某插件声明的依赖 id 字符串列表（原样保存，解析延迟到查询时进行）。
     *
     * @param owner 声明方
     * @param deps  原始依赖字符串（可为 null/空）
     */
    public static void declare(@NotNull final PluginId owner,
                               @Nullable final List<String> deps) {
        Objects.requireNonNull(owner, "owner");
        if (deps == null || deps.isEmpty()) {
            DECLARED.put(owner, Collections.emptyList());
        } else {
            DECLARED.put(owner, List.copyOf(deps));
        }
    }

    /** 注销（插件卸载/热重载时调用）。 */
    public static void unregister(@NotNull final PluginId owner) {
        DECLARED.remove(owner);
    }

    /** @return 该插件声明的原始依赖列表（未声明为空表）。 */
    @NotNull
    public static List<String> declared(@NotNull final PluginId owner) {
        return DECLARED.getOrDefault(owner, Collections.emptyList());
    }

    /**
     * 计算当前<b>未满足</b>的依赖。
     *
     * <p>判定：字符串无法解析为合法 PluginId、或解析出的 id 尚未在 {@code mgr} 中注册，
     * 均计为未满足（返回原始字符串，便于排障）。</p>
     *
     * @param owner 声明方
     * @param mgr   身份管理器（提供注册状态）
     * @return 未满足依赖的原始字符串列表（全部满足时为空表）
     */
    @NotNull
    public static List<String> unresolvedOf(@NotNull final PluginId owner,
                                            @NotNull final PluginIdentityManager mgr) {
        final List<String> declared = DECLARED.get(owner);
        if (declared == null || declared.isEmpty()) {
            return Collections.emptyList();
        }
        final List<String> missing = new ArrayList<>(declared.size());
        for (final String raw : declared) {
            try {
                final PluginId dep = PluginId.parse(raw.trim());
                if (!mgr.contains(dep)) {
                    missing.add(raw);
                }
            } catch (final RuntimeException malformed) {
                missing.add(raw);
            }
        }
        return List.copyOf(missing);
    }

    /** 全量快照（诊断用）：属主 → 未满足依赖。 */
    @NotNull
    public static ConcurrentMap<PluginId, List<String>> unresolvedSnapshot(
            @NotNull final PluginIdentityManager mgr) {
        final ConcurrentMap<PluginId, List<String>> out = new ConcurrentHashMap<>();
        for (final PluginId owner : DECLARED.keySet()) {
            out.put(owner, unresolvedOf(owner, mgr));
        }
        return out;
    }

    /** 仅测试使用：清空索引。 */
    public static void resetForTests() {
        DECLARED.clear();
    }
}
