package fun.bm.mili.lmili.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.logging.Logger;
import java.util.zip.CRC32;

/**
 * 内置插件安装器 —— 让 LMili「打开即用」本地 fork 的 spark，服主无需任何手动操作。
 *
 * <p><b>背景</b>：上游/Maven 的 spark 无法在 LMili 上运行（Folia 强制禁用了服务端内置
 * spark），因此 LMili 随包携带本地 fork 的 {@code spark-lmili}。Folia 的插件目录扫描发生
 * 在 {@code CraftServer} 构造期（早于 LMili 的所有钩子），且 Riceear/paperclip 启动器硬编码
 * 调用 {@code org.bukkit.craftbukkit.Main} —— 因此由该入口（paper-server 补丁）在插件
 * 扫描之前回调本安装器，把内置 jar 释放进插件目录，走标准插件管线加载。</p>
 *
 * <p><b>幂等与冲突</b>：目标 jar 同名且 CRC32 一致时跳过释放；若插件目录已存在其它
 * spark 插件（含服主自备）则整体让位，不产生重名冲突。</p>
 *
 * <p><b>线程</b>：仅在进程入口单线程调用一次。</p>
 */
public final class BundledPluginInstaller {

    /** 服务端 jar 内放置内置插件的目录。 */
    private static final String BUNDLED_RESOURCE_DIR = "builtin-plugins";
    /** 释放文件名（固定，便于 CRC 比对与覆盖升级）。 */
    private static final String TARGET_FILE_NAME = "spark-lmili.jar";
    /** spark 内置插件的标记类 —— 用于确认资源确实可用。 */
    private static final String MARKER_CLASS = "me.lucko.spark.lmili.LMiliSparkPlugin";
    /**
     * 无原生采样库平台（spark 回退到内置 Java 采样引擎）的默认后台采样间隔（毫秒）。
     *
     * <p>spark 自身默认是 10ms，即每秒约 100 次 {@code ThreadMXBean.dumpAllThreads}；实测在该引擎下
     * 会把空闲/轻载进程的 CPU 从 ~30ms/s 抬到 ~300ms/s。100ms（每秒 10 次）足以得到可用的
     * 调用树与 TPS 曲线，同时把开销压回十分之一。</p>
     */
    private static final int SPARK_FALLBACK_INTERVAL_MS = 100;

    private static final Logger LOGGER = Logger.getLogger(BundledPluginInstaller.class.getName());

    /** 包级可见 —— 供同包单测直接实例化（安装流程本身仍是静态入口）。 */
    BundledPluginInstaller() {
    }

    /**
     * 释放内置 spark 插件到插件目录（由 CraftBukkit Main 入口在插件扫描之前回调）。
     *
     * <p>全流程失败均被吞掉并记录 —— 内置插件不可用不得阻断服务端启动。</p>
     *
     * @param args 原始启动参数 —— 用于解析 {@code -P/--plugins} 自定义插件目录
     *             （与 CraftBukkit 自身语义一致；缺省为 {@code <server>/plugins}）
     */
    public static void installToPlugins(final String[] args) {
        try {
            doInstall(resolvePluginsDir(args));
        } catch (Throwable t) {
            LOGGER.warning("[LMili][BundledPlugin] failed to install bundled spark: " + t);
        }
    }

    /**
     * 解析 {@code -P/--plugins <dir>}（含 {@code --plugins=<dir>} 形式），缺省 {@code <server>/plugins}。
     */
    private static Path resolvePluginsDir(final String[] args) {
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                final String arg = args[i];
                if ("-P".equals(arg) || "--plugins".equals(arg)) {
                    if (i + 1 < args.length) {
                        return Path.of(args[++i]);
                    }
                } else if (arg.startsWith("--plugins=")) {
                    return Path.of(arg.substring("--plugins=".length()));
                }
            }
        }
        return Path.of(System.getProperty("user.dir", "."), "plugins");
    }

    private static void doInstall(final Path pluginsDir) throws IOException {
        // 1. 内置插件字节
        final byte[] bytes = readBundledPluginBytes();
        if (bytes == null || bytes.length == 0L) {
            LOGGER.warning("[LMili][BundledPlugin] bundled spark not found in this server build "
                    + "(resource '" + BUNDLED_RESOURCE_DIR + "' unavailable) - skipped");
            return;
        }

        // 2. 让位检测：服主自备的 spark 插件（plugins/spark*.jar，排除本次要释放的目标名）
        if (Files.isDirectory(pluginsDir)) {
            try (var stream = Files.list(pluginsDir)) {
                final boolean foreignSparkExists = stream
                        .filter(Files::isRegularFile)
                        .map(path -> path.getFileName().toString().toLowerCase(Locale.ROOT))
                        .anyMatch(name -> name.startsWith("spark") && name.endsWith(".jar")
                                && !name.equals(TARGET_FILE_NAME.toLowerCase(Locale.ROOT)));
                if (foreignSparkExists) {
                    LOGGER.info("[LMili][BundledPlugin] a spark plugin file was found in the plugin directory - "
                            + "bundled spark will not be installed.");
                    return;
                }
            }
        }

        // 3. 释放到插件目录（同内容跳过，内容变化则覆盖升级）
        Files.createDirectories(pluginsDir);
        final Path target = pluginsDir.resolve(TARGET_FILE_NAME);
        if (Files.exists(target) && crc32(target) == crc32(bytes)) {
            LOGGER.fine("[LMili][BundledPlugin] bundled spark already up to date at " + target);
        } else {
            Files.write(target, bytes);
            LOGGER.info("[LMili][BundledPlugin] released bundled spark -> " + target.toAbsolutePath()
                    + " (" + bytes.length + " bytes)");
        }

        // 4. 首次安装时写入 spark 配置默认值（仅在服主尚未创建配置时，绝不覆盖用户配置）。
        final String osName = System.getProperty("os.name", "");
        final String osArch = System.getProperty("os.arch", "");
        writeSparkSamplerDefaults(pluginsDir, isAsyncProfilerPlatformSupported(osName, osArch));
    }

    /**
     * spark 原生异步采样库（libasyncProfiler）的打包平台 —— 与仓库内 {@code lmili-spark/spark-native/} 的目录一致。
     *
     * <p>只有这些平台能用 async-profiler 引擎做低频开销采样；其余平台（Windows 等）spark 会回退到
     * 内置 Java 采样引擎，而该引擎默认采样间隔仅 10ms（每秒约 100 次全线程栈转储），实测会把
     * 进程 CPU 从 ~30ms/s 抬到 ~300ms/s（LMili 实机测量），直接表现为周期性 tick 抖动与低 TPS。
     * 因此对这些平台把首次安装的默认采样间隔放大到 {@value #SPARK_FALLBACK_INTERVAL_MS}ms，
     * 同时保留 {@code backgroundProfiler: true} —— 采样功能可用，只是不再以牺牲 tick 稳定为代价。</p>
     */
    static void writeSparkSamplerDefaults(final Path pluginsDir, final boolean nativeSupported) {
        try {
            final Path configDir = pluginsDir.resolve("spark");
            final Path configFile = configDir.resolve("config.json");
            if (Files.exists(configFile)) {
                return; // 服主已配置 —— 永远不覆盖
            }

            Files.createDirectories(configDir);
            final String json;
            if (nativeSupported) {
                // 有原生采样库：保留 spark 自身默认（不写 interval，避免降低 profile 精度）
                json = "{\n" +
                        "  \"_header\": \"spark configuration file - https://spark.lucko.me/docs/Configuration\",\n" +
                        "  \"backgroundProfiler\": true\n" +
                        "}\n";
            } else {
                json = "{\n" +
                        "  \"_header\": \"spark configuration file - https://spark.lucko.me/docs/Configuration\",\n" +
                        "  \"backgroundProfiler\": true,\n" +
                        "  \"backgroundProfilerInterval\": " + SPARK_FALLBACK_INTERVAL_MS + "\n" +
                        "}\n";
            }
            Files.writeString(configFile, json);
            LOGGER.info("[LMili][BundledPlugin] wrote spark defaults -> " + configFile.toAbsolutePath()
                    + " (nativeSampler=" + nativeSupported
                    + ", backgroundProfilerInterval="
                    + (nativeSupported ? "default(10)" : SPARK_FALLBACK_INTERVAL_MS) + ")");
        } catch (Throwable t) {
            // 配置写入失败不影响插件本身可用
            LOGGER.warning("[LMili][BundledPlugin] failed to write spark config defaults: " + t);
        }
    }

    /**
     * 判断当前平台是否带 spark 原生异步采样库。
     *
     * <p>抽成纯函数以便单测。口径与随包 {@code spark-lmili.jar} 的实际内容一致：
     * shadowJar 只保留 {@code spark-native/linux/}（amd64 / aarch64），macOS 与
     * Windows 一样没有原生库可用。</p>
     */
    static boolean isAsyncProfilerPlatformSupported(final String osName, final String osArch) {
        if (osName == null || osArch == null) {
            return false;
        }
        final String name = osName.toLowerCase(Locale.ROOT);
        final String arch = osArch.toLowerCase(Locale.ROOT);
        if (name.contains("linux")) {
            return arch.equals("amd64") || arch.equals("x86_64") || arch.equals("aarch64") || arch.equals("arm64");
        }
        // 注意：随包 spark-lmili 的 shadowJar 明确排除了 spark-native/macos/**，
        // 因此 macOS 同样会回退到 Java 采样引擎，必须走放宽间隔的分支。
        return false;
    }

    /**
     * 读取内置插件 jar 的字节。
     *
     * <p>三条路径互为兜底：① jar 内 {@code builtin-plugins/} 资源枚举（clip 内嵌
     * server jar 场景）；② Riceear 解压到 {@code versions/<ver>/} 的 server jar 副本
     * （磁盘上必然存在的同内容来源）；③ 标记类的代码源直接定位（开发运行场景）。</p>
     */
    private static byte[] readBundledPluginBytes() {
        byte[] bytes = readFromResourceDir();
        if (bytes != null) {
            return bytes;
        }
        bytes = readFromVersionsDir();
        if (bytes != null) {
            return bytes;
        }
        return readFromCodeSource();
    }

    private static byte[] readFromResourceDir() {
        final ClassLoader classLoader = BundledPluginInstaller.class.getClassLoader();
        try {
            final Enumeration<URL> roots = classLoader.getResources(BUNDLED_RESOURCE_DIR);
            while (roots.hasMoreElements()) {
                final byte[] bytes = readJarEntryFromRoot(roots.nextElement());
                if (bytes != null) {
                    return bytes;
                }
            }
        } catch (Throwable ignored) {
            // 交给下一条路径
        }
        return null;
    }

    private static byte[] readJarEntryFromRoot(final URL root) throws IOException {
        final String protocol = root.getProtocol();
        if ("jar".equals(protocol)) {
            final URLConnection connection = root.openConnection();
            if (!(connection instanceof JarURLConnection jarConnection)) {
                return null;
            }
            try (JarFile jar = jarConnection.getJarFile()) {
                return findBundledEntry(jar);
            }
        }
        if ("file".equals(protocol)) {
            final Path dir;
            try {
                dir = Path.of(root.toURI());
            } catch (java.net.URISyntaxException e) {
                return null;
            }
            if (!Files.isDirectory(dir)) {
                return null;
            }
            try (var stream = Files.list(dir)) {
                return stream
                        .filter(Files::isRegularFile)
                        .filter(path -> path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                        .findFirst()
                        .map(path -> {
                            try {
                                return Files.readAllBytes(path);
                            } catch (IOException e) {
                                return null;
                            }
                        })
                        .orElse(null);
            }
        }
        return null;
    }

    /**
     * 从 Riceear 解压到 {@code versions/<version>/<name>.jar} 的 server jar 副本中提取内置插件。
     */
    private static byte[] readFromVersionsDir() {
        try {
            final Path versionsDir = Path.of(System.getProperty("user.dir", ".")).resolve("versions");
            if (!Files.isDirectory(versionsDir)) {
                return null;
            }
            try (var versionDirs = Files.list(versionsDir)) {
                final Optional<Path> serverJar = versionDirs
                        .filter(Files::isDirectory)
                        .flatMap(versionDir -> {
                            try (var files = Files.list(versionDir)) {
                                return files.filter(Files::isRegularFile)
                                        .filter(path -> path.getFileName().toString().endsWith(".jar"));
                            } catch (IOException e) {
                                return java.util.stream.Stream.<Path>empty();
                            }
                        })
                        .filter(path -> path.getFileName().toString().contains("lmili")
                                || path.getFileName().toString().startsWith("server-"))
                        .findFirst();
                if (serverJar.isEmpty()) {
                    return null;
                }
                try (JarFile jar = new JarFile(serverJar.get().toFile())) {
                    return findBundledEntry(jar);
                }
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static byte[] readFromCodeSource() {
        try {
            final Class<?> marker = Class.forName(MARKER_CLASS, false, BundledPluginInstaller.class.getClassLoader());
            final URL location = marker.getProtectionDomain().getCodeSource().getLocation();
            if (location == null || !"file".equals(location.getProtocol())) {
                return null;
            }
            final Path jarPath = Path.of(location.toURI());
            if (!Files.isRegularFile(jarPath)) {
                return null;
            }
            try (JarFile jar = new JarFile(jarPath.toFile())) {
                if (jar.getEntry("plugin.yml") == null || jar.getEntry("lmili.json") == null) {
                    return null;
                }
                return Files.readAllBytes(jarPath);
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] findBundledEntry(final JarFile jar) throws IOException {
        final Enumeration<JarEntry> entries = jar.entries();
        while (entries.hasMoreElements()) {
            final JarEntry entry = entries.nextElement();
            if (entry.isDirectory() || !entry.getName().endsWith(".jar")) {
                continue;
            }
            if (!entry.getName().startsWith(BUNDLED_RESOURCE_DIR + "/")) {
                continue;
            }
            try (InputStream in = jar.getInputStream(entry)) {
                return in.readAllBytes();
            }
        }
        return null;
    }

    private static long crc32(final Path path) {
        try {
            return crc32(Files.readAllBytes(path));
        } catch (IOException e) {
            return -1L;
        }
    }

    private static long crc32(final byte[] data) {
        final CRC32 crc = new CRC32();
        crc.update(data, 0, data.length);
        return crc.getValue();
    }
}
