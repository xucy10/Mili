package fun.bm.mili.identity.scope;

import fun.bm.mili.lmili.api.identity.LmiliJsonLoader;
import fun.bm.mili.lmili.api.identity.exception.InvalidPluginMetadataException;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Mili start - fix：按 lmili.json 的 {@code mainClass} 声明计算「加载期检查闭包」。
 *
 * <p>背景（契约文档「主类声明与按范围检查」）：一份插件要能同时面向 paper / bukkit /
 * LMili，jar 里会包含只适配其中一个平台的类。加载时不应该把这些类全部链接一遍，否则
 * 在未提供的平台类上直接失败。因此：</p>
 * <ul>
 *   <li>{@code mainClass} 声明了一个或若干个根类时，只递归检查从这些根类出发、
 *       且<b>属于本插件 jar</b> 的类（签名引用 + 内部类）；外部平台类被跳过。</li>
 *   <li>{@code mainClass} 为字面量 {@code all} 时，检查插件 jar 内的<b>全部</b>类。</li>
 *   <li>未声明时回退到 {@code plugin.yml} 的 {@code main-class}。</li>
 * </ul>
 *
 * <p>校验只做「链接/解析」级别的 {@code Class.forName(name, false, loader)}，
 * 不执行任何静态初始化器，避免在加载期产生副作用。任一环节出现
 * {@link ClassNotFoundException} / {@link LinkageError} 都会以可读的
 * {@link InvalidPluginMetadataException} 拒绝该插件。</p>
 */
public final class DeclaredScopeResolver {

    /** 单次解析的访问上限，防止病态 jar 让启动卡死。 */
    private static final int MAX_VISITED = 20_000;

    private DeclaredScopeResolver() {}

    /**
     * 解析结果。
     *
     * @param checkAll      是否全量语义
     * @param ownedClasses  本插件 jar/目录内的全部类名
     * @param allowedClasses 允许发起调用的类闭包；{@code checkAll} 时为 {@code null}
     *                       （语义为「ownedClasses 全部允许」）
     */
    public record Scope(boolean checkAll,
                        @NotNull Set<String> ownedClasses,
                        @Nullable Set<String> allowedClasses) {
    }

    /**
     * 计算并校验声明的类作用域。
     *
     * @throws InvalidPluginMetadataException 声明的类不存在 / 链接失败 / 超出访问上限
     */
    @NotNull
    public static Scope resolve(@NotNull final Plugin plugin,
                                @NotNull final LmiliJsonLoader.Loaded loaded) {
        final String source = "lmili.json";
        final ClassLoader loader = plugin.getClass().getClassLoader();
        if (loader == null) {
            throw new InvalidPluginMetadataException(source, "plugin class loader unavailable");
        }

        final Set<String> owned = enumerateOwnedClasses(plugin);
        final boolean declared = !loaded.mainClasses().isEmpty();
        final List<String> roots = rootsOf(plugin, loaded);

        if (loaded.checkAll()) {
            // 全量语义：逐个链接 jar 内全部类（initialize=false，无副作用）。
            for (final String name : owned) {
                link(name, loader, source);
            }
            return new Scope(true, owned, null);
        }

        // 未显式声明 mainClass（仅 plugin.yml 回退）：只校验根类可链接，
        // 不设运行期限制 —— 「未检查类」的执法对象是显式声明范围的插件。
        if (!declared) {
            for (final String root : roots) {
                if (!owned.contains(root)) {
                    throw new InvalidPluginMetadataException(source,
                            "main class '" + root + "' from plugin.yml was not found in plugin "
                                    + plugin.getName());
                }
                link(root, loader, source);
            }
            return new Scope(false, owned, null);
        }

        if (roots.isEmpty()) {
            // 既没有 mainClass 也没有 plugin.yml main-class：无法确定检查范围，
            // 保守起见不做闭包限制（allowed = 全部 owned），但不视为错误。
            return new Scope(false, owned, null);
        }

        final Set<String> allowed = new HashSet<>();
        final Deque<String> queue = new ArrayDeque<>(roots);
        int visited = 0;
        while (!queue.isEmpty()) {
            if (++visited > MAX_VISITED) {
                throw new InvalidPluginMetadataException(source,
                        "declared main-class closure exceeded " + MAX_VISITED
                                + " classes; refusing to guess the checked scope of "
                                + plugin.getName());
            }
            final String name = queue.poll();
            if (!allowed.add(name)) {
                continue;
            }
            if (!owned.contains(name)) {
                throw new InvalidPluginMetadataException(source,
                        "declared main class '" + name + "' was not found in plugin "
                                + plugin.getName());
            }
            link(name, loader, source);
            for (final String ref : referencesOf(name, loader, source)) {
                if (owned.contains(ref) && !allowed.contains(ref)) {
                    queue.add(ref);
                }
            }
        }
        return new Scope(false, owned, Collections.unmodifiableSet(allowed));
    }

    /** 声明的根类集合：lmili.json 优先，其次 plugin.yml 的 main-class。 */
    @NotNull
    private static List<String> rootsOf(@NotNull final Plugin plugin,
                                        @NotNull final LmiliJsonLoader.Loaded loaded) {
        final List<String> roots = new ArrayList<>();
        for (final String declared : loaded.mainClasses()) {
            final String trimmed = declared == null ? "" : declared.trim();
            if (!trimmed.isEmpty()) roots.add(trimmed.replace('/', '.'));
        }
        if (roots.isEmpty() && plugin instanceof JavaPlugin javaPlugin) {
            try {
                final String main = javaPlugin.getDescription().getMain();
                if (main != null && !main.isBlank()) {
                    roots.add(main.trim().replace('/', '.'));
                }
            } catch (final Throwable ignored) {
                // plugin.yml 不可读时保持空
            }
        }
        return roots;
    }

    private static void link(@NotNull final String name,
                             @NotNull final ClassLoader loader,
                             @NotNull final String source) {
        try {
            Class.forName(name, false, loader);
        } catch (final ClassNotFoundException e) {
            throw new InvalidPluginMetadataException(source,
                    "class '" + name + "' declared by the plugin could not be found", e);
        } catch (final LinkageError e) {
            throw new InvalidPluginMetadataException(source,
                    "class '" + name + "' failed linkage: " + e, e);
        }
    }

    /**
     * 反射展开一个类的「同插件引用」：父类、接口、字段类型、方法/构造器签名里的
     * 参数/返回/异常类型，以及内部类。泛型实参也会被展开（例如 {@code List<Foo>}）。
     */
    @NotNull
    private static Set<String> referencesOf(@NotNull final String name,
                                            @NotNull final ClassLoader loader,
                                            @NotNull final String source) {
        final Set<String> refs = new HashSet<>();
        final Class<?> type;
        try {
            type = Class.forName(name, false, loader);
        } catch (final ClassNotFoundException e) {
            throw new InvalidPluginMetadataException(source,
                    "class '" + name + "' disappeared during scope resolution", e);
        } catch (final LinkageError e) {
            throw new InvalidPluginMetadataException(source,
                    "class '" + name + "' failed linkage during scope resolution: " + e, e);
        }

        addType(refs, type.getSuperclass());
        for (final Class<?> itf : type.getInterfaces()) addType(refs, itf);
        for (final Class<?> nested : type.getDeclaredClasses()) addType(refs, nested);

        for (final Field field : type.getDeclaredFields()) {
            addGenericType(refs, field.getGenericType());
        }
        for (final Method method : type.getDeclaredMethods()) {
            addGenericType(refs, method.getGenericReturnType());
            for (final Type p : method.getGenericParameterTypes()) addGenericType(refs, p);
            for (final Type e : method.getGenericExceptionTypes()) addGenericType(refs, e);
        }
        for (final Constructor<?> ctor : type.getDeclaredConstructors()) {
            for (final Type p : ctor.getGenericParameterTypes()) addGenericType(refs, p);
            for (final Type e : ctor.getGenericExceptionTypes()) addGenericType(refs, e);
        }
        return refs;
    }

    private static void addGenericType(@NotNull final Set<String> out, @Nullable final Type type) {
        if (type instanceof Class<?> clazz) {
            addType(out, clazz);
        } else if (type instanceof ParameterizedType parameterized) {
            addGenericType(out, parameterized.getRawType());
            for (final Type arg : parameterized.getActualTypeArguments()) {
                addGenericType(out, arg);
            }
        }
    }

    private static void addType(@NotNull final Set<String> out, @Nullable final Class<?> type) {
        if (type == null) return;
        Class<?> cursor = type;
        while (cursor.isArray()) cursor = cursor.getComponentType();
        final String name = cursor.getName();
        if (cursor.isPrimitive() || name.startsWith("java.") || name.startsWith("javax.")) {
            return;
        }
        out.add(name);
    }

    /**
     * 枚举插件自身的全部类名。代码来源是 jar 时遍历条目；是目录时递归 walk。
     */
    @NotNull
    private static Set<String> enumerateOwnedClasses(@NotNull final Plugin plugin) {
        final Set<String> out = new HashSet<>();
        try {
            final CodeSource codeSource = plugin.getClass().getProtectionDomain().getCodeSource();
            if (codeSource == null || codeSource.getLocation() == null) {
                return out;
            }
            final URI uri = codeSource.getLocation().toURI();
            final Path path = Path.of(uri);
            if (Files.isRegularFile(path)) {
                final String fileName = path.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                if (!fileName.endsWith(".jar") && !fileName.endsWith(".zip")) {
                    return out;
                }
                try (JarFile jar = new JarFile(path.toFile())) {
                    final var entries = jar.entries();
                    while (entries.hasMoreElements()) {
                        final JarEntry entry = entries.nextElement();
                        final String entryName = entry.getName();
                        if (entryName.endsWith(".class") && !entryName.equals("module-info.class")) {
                            out.add(entryName.substring(0, entryName.length() - ".class".length())
                                    .replace('/', '.'));
                        }
                    }
                }
            } else if (Files.isDirectory(path)) {
                try (var stream = Files.walk(path)) {
                    stream.filter(Files::isRegularFile)
                            .filter(p -> p.toString().endsWith(".class"))
                            .forEach(p -> {
                                final String relative = path.relativize(p).toString();
                                out.add(relative.substring(0, relative.length() - ".class".length())
                                        .replace(File.separatorChar, '.'));
                            });
                }
            }
        } catch (final Throwable t) {
            // 枚举失败不阻断加载；运行期执法仍可用类名索引兜底
            java.util.logging.Logger.getLogger(DeclaredScopeResolver.class.getName())
                    .warning("[LMili] failed to enumerate classes of plugin "
                            + plugin.getName() + ": " + t);
        }
        return out;
    }

    /** 供诊断使用：把作用域规模暴露给 {@code /pluginid info}。 */
    @NotNull
    public static Map<String, Object> describe(@NotNull final Scope scope) {
        final Map<String, Object> map = new HashMap<>();
        map.put("checkAll", scope.checkAll());
        map.put("ownedClasses", scope.ownedClasses().size());
        map.put("allowedClasses", scope.allowedClasses() == null
                ? -1 : scope.allowedClasses().size());
        return map;
    }
}
