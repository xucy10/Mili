package fun.bm.mili.lmili.config;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.TomlConfigData;
import fun.bm.mili.lmili.i18n.I18nManager;
import io.papermc.paper.threadedregions.RegionizedServer;
import fun.bm.mili.lmili.commands.config.ConfigCommand;
import fun.bm.mili.lmili.config.flags.*;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import fun.bm.mili.lmili.utils.ClassLoadUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * Configuration instance manager that handles loading, reloading and managing configuration modules.
 */
public class ConfigsInstance {
    public final Logger logger = LogUtils.getClassLogger();

    // Basic configuration properties
    private final File baseConfigFolder;
    private final File baseConfigFile;
    private final String name;          // Used to transform config to another config system
    private final String commandName;   // Used to register command
    private final String pack;          // Used to find all classes

    // Storage collections
    // Mili start - fix: 配置集合的线程安全
    //
    // 此前这些集合是裸 HashMap/ArrayList：配置 reload 在 reload 线程写，
    // 而 region tick 线程 / 命令线程可能同时读（读配置静态字段、getAllConfigPaths 等），
    // HashMap 并发读写可能死循环（CPU 100% 挂死）或读到撕裂状态。
    //
    // 注意：不能用 ConcurrentHashMap —— stagedConfigMap 与 allInstanced
    // 都<b>会存 null 值</b>（见 stagedConfigMap.put(key, null) 与
    // allInstanced.put(module, null)），而 ConcurrentHashMap 不允许 null value。
    // 因此使用 synchronizedMap（保留 null 语义）+ 集合视图的同步快照读取。
    private final Map<IConfigModule, Set<Exception>> allInstanced =
            java.util.Collections.synchronizedMap(new HashMap<>()); // add exception to map to store exceptions
    private final Map<String, Object> stagedConfigMap =
            java.util.Collections.synchronizedMap(new HashMap<>());
    private final Map<String, Object> defaultvalueMap =
            java.util.Collections.synchronizedMap(new HashMap<>());
    private final Map<String, String[]> suggestionsMap =
            java.util.Collections.synchronizedMap(new HashMap<>());
    /**
     * Mili start - fix: 配置键 -> 中文说明（来自 {@code @ConfigInfo(comments)}），
     * 供生成“全量配置模板”使用（降低上手难度：新用户不必猜有哪些键、怎么填）。
     */
    private final Map<String, String> commentMap =
            java.util.Collections.synchronizedMap(new HashMap<>());
    /** Mili start - fix: 本次加载中被自动修正的非法配置项诊断（限长保留，供面板/日志查看） */
    private final List<String> validationIssues =
            java.util.Collections.synchronizedList(new ArrayList<>());
    private static final int MAX_VALIDATION_ISSUES = 50;
    private final java.util.concurrent.atomic.AtomicLong validationResets =
            new java.util.concurrent.atomic.AtomicLong();
    // Mili end
    private final List<Runnable> pendingBeforeFinalLoad =
            java.util.Collections.synchronizedList(new ArrayList<>());
    // Mili end

    // Constants and state flags
    public boolean alreadyInit = false;
    private TomlConfigData configFileInstance;

    /**
     * Mili start - fix: 配置注释本地化。
     *
     * <p>{@code function.language.lang} 切换语言时，配置项注释也要跟着换语言：
     * 记录上一次写入注释时使用的 locale，本次加载若发现语言变了，就强制刷新注释
     * （否则 night-config 的 keepComments 语义会让旧语言的注释永远留在文件里）。</p>
     */
    private volatile String lastAppliedLocale = null;
    private volatile boolean commentLanguageRefresh = false;
    // Mili end

    /**
     * Private constructor to create a configuration instance
     */
    private ConfigsInstance(@NotNull File base, @NotNull String name, @NotNull String file_name,
                            @NotNull String command_name, @NotNull String pack) {
        this.baseConfigFolder = base;
        this.name = name;
        this.pack = pack;
        this.commandName = command_name;
        this.baseConfigFile = new File(base, file_name);
    }

    // Factory methods for creating ConfigsInstance objects
    // ========================================================================

    public static ConfigsInstance of(@NotNull String name, @NotNull String pack) {
        return ConfigsInstance.of(new File(name + "_config"), name, pack);
    }

    public static ConfigsInstance of(@NotNull File base, @NotNull String name, @NotNull String pack) {
        return ConfigsInstance.of(base, name, name + "_global_config.toml", pack);
    }

    public static ConfigsInstance of(@NotNull File base, @NotNull String name, @NotNull String file_name, @NotNull String pack) {
        return ConfigsInstance.of(base, name, file_name, name + "config", pack);
    }

    public static ConfigsInstance of(@NotNull File base, @NotNull String name, @NotNull String file_name,
                                     @NotNull String command_name, @NotNull String pack) {
        return new ConfigsInstance(base, name, file_name, command_name, pack);
    }

    // Lifecycle management methods
    // ========================================================================

    /**
     * Setup the configuration latch by registering the command.
     * Only registers on first load; subsequent reloads reuse the existing command.
     */
    public void setupLatch() {
        if (!alreadyInit) {
            ConfigCommand command = new ConfigCommand(name, commandName, this);
            command.register();
            alreadyInit = true;
        }
    }

    /**
     * Reload configuration with default settings (keeping comments)
     */
    public void reload() {
        reload(true);
    }

    /**
     * Reload configuration with option to keep comments
     */
    public void reload(boolean keepComments) {
        RegionizedServer.ensureGlobalTickThread("Reload " + baseConfigFile.getName() + " off global region thread!");
        runUnloadTasks();
        dropAllInstanced();
        pendingBeforeFinalLoad.clear();
        try {
            preLoadConfig(keepComments);
            // Mili start - fix: snapshot iteration — synchronizedList 的迭代器不是线程安全的，
            // 用不可变快照遍历后再 clear，避免与其它线程的 add 并发修改
            for (Runnable r : java.util.List.copyOf(pendingBeforeFinalLoad)) {
                try {
                    r.run();
                } catch (Exception e) {
                    logger.error("Failed to run beforeFinalLoad callback in {}", name, e);
                }
            }
            // Mili end
            pendingBeforeFinalLoad.clear();
            finalizeLoadConfig();
        } catch (Exception e) {
            logger.error("Fail to load config file of {}.", name, e);
        }
    }

    /**
     * Reload configuration asynchronously
     */
    public @NotNull CompletableFuture<Void> reloadAsync(boolean keepComments) {
        return CompletableFuture.runAsync(() -> {
            RegionizedServer.ensureGlobalTickThread("Reload " + baseConfigFile.getName() + " off global region thread!");
            runUnloadTasks();
            dropAllInstanced();
            pendingBeforeFinalLoad.clear();
            try {
                preLoadConfig(keepComments);
                // Mili start - fix: snapshot iteration（同 reload）
                for (Runnable r : java.util.List.copyOf(pendingBeforeFinalLoad)) {
                    try {
                        r.run();
                    } catch (Exception e) {
                        logger.error("Failed to run beforeFinalLoad callback in {}", name, e);
                    }
                }
                // Mili end
                pendingBeforeFinalLoad.clear();
                finalizeLoadConfig();
            } catch (Exception e) {
                logger.error("Fail to load config file of {}.", name, e);
            }
        }, task -> RegionizedServer.getInstance().addTask(task));
    }

    /**
     * Clear all instantiated modules
     */
    public void dropAllInstanced() {
        allInstanced.clear();
    }

    /**
     * Run unload tasks for all modules
     */
    public void runUnloadTasks() {
        // Mili start - fix: 快照迭代 —— 迭代期间可能有并发 reload 修改集合
        final java.util.Set<IConfigModule> modules;
        synchronized (allInstanced) {
            modules = new java.util.HashSet<>(allInstanced.keySet());
        }
        for (IConfigModule module : modules) {
            try {
                module.onUnloaded(configFileInstance);
            } catch (Exception e) {
                logger.error("Failed to call onUnloaded for module in {}", name, e);
            }
        }
    }

    /**
     * Finalize configuration loading by calling onLoaded for all modules
     */
    public void finalizeLoadConfig() {
        try {
            // Mili start - fix: 快照迭代 —— 迭代期间可能有并发 reload 修改集合
            final java.util.List<Map.Entry<IConfigModule, Set<Exception>>> entries;
            synchronized (allInstanced) {
                entries = new java.util.ArrayList<>(allInstanced.entrySet());
            }
            for (Map.Entry<IConfigModule, Set<Exception>> entry : entries) {
                try {
                    entry.getKey().onLoaded(configFileInstance, entry.getValue());
                } catch (Exception e) {
                    logger.error("Failed to call onLoaded for module in {}", name, e);
                }
            }
            setupLatch();
        } finally {
            // 修复：启动路径不经过 reload()，本地 pendingBeforeFinalLoad 会一直持有
            // 全部模块引用直到首次重载；这里在钩子执行完后统一释放。
            pendingBeforeFinalLoad.clear();
        }
    }

    // Configuration loading methods
    // ========================================================================

    /**
     * Preload configuration with default settings (keeping comments)
     */
    public void preLoadConfig() throws IOException {
        preLoadConfig(true);
    }

    /**
     * Preload configuration with option to keep comments
     */
    public void preLoadConfig(boolean keepComments) throws IOException {
        baseConfigFolder.mkdirs();

        if (!baseConfigFile.exists()) {
            baseConfigFile.createNewFile();
        }

        configFileInstance = new TomlConfigData(baseConfigFile);
        configFileInstance.load();

        // Mili start - fix: 先把配置里选择的语言应用起来，再写入配置注释。
        // 注释在 loadAllModules 中就已写进 TOML，而 LanguageConfig.onLoaded 要到
        // finalizeLoadConfig 才跑；不提前初始化就会一直用上一个 locale（默认 en_us）
        // 写注释，用户把语言改成 zh_cn 也不生效。
        applyConfiguredLocale();
        // Mili end

        try {
            instanceAllModule();
            loadAllModules(keepComments);
        } catch (Exception e) {
            logger.error("Failed to load config modules!", e);
            throw new RuntimeException(e);
        }

        saveConfigs();

        // Mili start - fix: 配置自检（约束校验汇总 + 首次启动导出全量模板）
        logValidationSummary();
        if (!alreadyInit) {
            writeExampleConfigIfMissing();
        }
        // Mili end
    }

    /**
     * Mili start - fix: 读取并应用配置文件中选择的语言（{@code function.language.lang}）。
     *
     * <p>必须在写注释之前调用；同时对比上次写入注释时的 locale，若发生了变化则本次加载
     * 强制刷新注释（覆盖 keepComments），确保切换语言后配置文件里的注释跟着换。</p>
     */
    private void applyConfiguredLocale() {
        String configured = null;
        try {
            final Object value = configFileInstance.get("function.language.lang");
            if (value instanceof String text && !text.isBlank()) {
                configured = text.trim();
            }
        } catch (Throwable ignored) {
            // 读不到就沿用当前 locale
        }
        try {
            I18nManager.init(configured == null ? I18nManager.getCurrentLocale() : configured);
        } catch (Throwable ignored) {
            // i18n 装配失败时保留现有 locale
        }
        final String applied = I18nManager.getCurrentLocale();
        commentLanguageRefresh = !applied.equals(lastAppliedLocale);
        lastAppliedLocale = applied;
    }

    /**
     * 把 {@code @ConfigInfo} / {@code @ConfigClassInfo} 中的说明文字本地化为当前语言。
     *
     * <p>键约定：字段注释为 {@code config.<完整配置键>}，模块（类级）注释为
     * {@code config.class.<分类>.<模块名>}。仅当当前语言<b>确实收录了该词条</b>时才替换
     * （{@link I18nManager#getExact}，不走默认英语回退），否则保留注解原文 ——
     * 这样 zh_cn 等未收录 config 词条的语言仍然是中文说明，不会被英语顶替。</p>
     *
     * @param key        配置键（或 {@code config.class.} 前缀的模块注释键）
     * @param rawComment 注解中的原始说明文字
     * @return 当前语言下的说明文字
     */
    private static String localizeComment(final String key, final String rawComment) {
        if (rawComment == null || rawComment.isBlank()) {
            return rawComment;
        }
        final String i18nKey = key.startsWith("config.") ? key : "config." + key;
        try {
            final String translated = I18nManager.getExact(I18nManager.getCurrentLocale(), i18nKey);
            if (translated != null && !translated.isBlank()) {
                return translated;
            }
        } catch (Throwable ignored) {
            // i18n 不可用时保持原文
        }
        return rawComment;
    }

    /**
     * Load all configuration modules
     */
    private void loadAllModules(boolean keepComments) {
        Map<IConfigModule, Set<Exception>> stagedMap = new HashMap<>();
        // Mili start - fix: 快照迭代 —— 迭代期间可能有并发 reload 修改集合
        final java.util.Set<IConfigModule> instancedSnapshot;
        synchronized (allInstanced) {
            instancedSnapshot = new java.util.HashSet<>(allInstanced.keySet());
        }
        for (IConfigModule instanced : instancedSnapshot) {
            Set<Exception> exceptions = loadForSingle(instanced, keepComments);
            if (exceptions != null) {
                stagedMap.put(instanced, exceptions);
            }
        }

        loadCategoryComments(); // load base key comment

        allInstanced.putAll(stagedMap);
    }

    /**
     * Load config category comments
     */
    private void loadCategoryComments() {
        for (EnumConfigCategory category : EnumConfigCategory.values()) {
            String mainKey = category.getBaseKeyName();
            if (mainKey == null) continue;
            // Mili start - fix: snapshot iteration — keySet 视图迭代需外部同步，
            // 用 toArray 快照（SynchronizedMap.keySet().toArray() 自带同步）
            for (String key : defaultvalueMap.keySet().toArray(new String[0])) {
                if (key.startsWith(mainKey)) {
                    String comment = configFileInstance.getComment(key);
                    if (comment != null && !comment.isEmpty()) {
                        configFileInstance.setComment(key, comment);
                    }
                }
            }
            // Mili end
        }
    }

    /**
     * Instantiate all configuration modules
     */
    private void instanceAllModule() throws NoSuchMethodException, InvocationTargetException,
            InstantiationException, IllegalAccessException {
        for (Class<?> clazz : ClassLoadUtil.getClasses(pack)) {
            if (IConfigModule.class.isAssignableFrom(clazz)) {
                allInstanced.put((IConfigModule) clazz.getConstructor().newInstance(), null);
            }
        }
    }

    /**
     * Load configuration for a single module
     */
    private @Nullable Set<Exception> loadForSingle(@NotNull IConfigModule singleConfigModule, boolean keepComments) {
        ConfigClassInfo configClassInfo = getConfigClassInfo(singleConfigModule);
        if (configClassInfo == null) {
            return null;
        }

        // Build configuration path and handle class comments
        final List<String> category = buildConfigCategoryPath(configClassInfo);
        final String fullConfigBasePath = String.join(".", category);
        handleClassLevelComments(configClassInfo, fullConfigBasePath);

        // Process each field in the module
        Field[] fields = singleConfigModule.getClass().getDeclaredFields();
        Set<Exception> exception = new HashSet<>();
        for (Field field : fields) {
            try {
                processConfigField(field, singleConfigModule, category, keepComments);
            } catch (Exception e) {
                exception.add(e);
            }
        }

        // handle tasks need processed before config finalized
        // 修复：注册动作此前放在 processConfigField 内（每字段一次），一个模块有 N 个
        // @ConfigInfo 字段就会把同一个 beforeFinalLoad 注册 N 次 —— 一旦某模块实现该钩子，
        // 启动/重载时会被执行 N 次。改为模块级注册一次。
        ConfigManager.registerRunnableBeforeFinalLoad(singleConfigModule::beforeFinalLoad);
        pendingBeforeFinalLoad.add(singleConfigModule::beforeFinalLoad);

        return exception.isEmpty() ? null : exception;
    }

    /**
     * Get ConfigClassInfo annotation from a config module
     */
    private ConfigClassInfo getConfigClassInfo(IConfigModule singleConfigModule) {
        return singleConfigModule.getClass().getAnnotation(ConfigClassInfo.class);
    }

    /**
     * Build configuration category path from ConfigClassInfo annotation
     */
    private List<String> buildConfigCategoryPath(ConfigClassInfo configClassInfo) {
        final List<String> category = new ArrayList<>();
        String name = configClassInfo.category().getBaseKeyName();
        if (name != null) category.add(name);
        category.addAll(List.of(configClassInfo.directory()));
        category.add(configClassInfo.name());
        return category;
    }

    /**
     * Handle class-level comments for configuration
     */
    private void handleClassLevelComments(ConfigClassInfo configClassInfo, String fullConfigBasePath) {
        final String comment = configFileInstance.getComment(fullConfigBasePath);
        if (comment == null || comment.isBlank()) {
            String comments0 = configClassInfo.comments();
            if (!comments0.isBlank()) {
                // Mili start - fix: 模块（类级）注释同样按配置语言本地化
                configFileInstance.setComment(fullConfigBasePath,
                        localizeComment("config.class." + fullConfigBasePath, comments0));
                // Mili end
            }
        }
    }

    /**
     * Process a single configuration field
     */
    private void processConfigField(Field field, @NotNull IConfigModule singleConfigModule,
                                    List<String> category, boolean keepComments) throws IllegalAccessException {
        int modifiers = field.getModifiers();
        if (!(Modifier.isStatic(modifiers) && !Modifier.isFinal(modifiers))) {
            return;
        }

        // Check for special annotations
        boolean skipLoad = field.getAnnotation(DoNotLoad.class) != null;
        boolean doNotReload = alreadyInit && field.getAnnotation(HotReloadUnsupported.class) != null;
        ConfigInfo configInfo = field.getAnnotation(ConfigInfo.class);

        if (skipLoad || configInfo == null) {
            return;
        }

        // Build full configuration key
        final List<String> keys = new ArrayList<>(category);
        keys.addAll(List.of(configInfo.directory()));
        keys.add(configInfo.name());
        final String fullConfigKeyName = String.join(".", keys);

        field.setAccessible(true);
        Object currentValue = field.get(null);
        if (currentValue instanceof Enum) {
            currentValue = ((Enum<?>) currentValue).name();
        }
        boolean removed = getConfigClassInfo(singleConfigModule).category() == EnumConfigCategory.REMOVED;

        // Store default value if not initialized
        if (!alreadyInit && !removed) {
            defaultvalueMap.put(fullConfigKeyName, currentValue);
        }
        // Mili start - fix: 收集该键的说明文字，用于生成全量模板
        final String fieldComment = configInfo.comments();
        if (fieldComment != null && !fieldComment.isBlank()) {
            // Mili start - fix: 模板里写入的注释也按配置语言本地化
            commentMap.put(fullConfigKeyName, localizeComment(fullConfigKeyName, fieldComment));
            // Mili end
        }
        // Mili end

        // Handle missing or removed configurations
        if (!configFileInstance.contains(fullConfigKeyName) || removed) {
            handleMissingOrRemovedConfig(field, fullConfigKeyName, configInfo, removed);
        } else {
            // Handle existing configurations
            handleExistingConfig(field, fullConfigKeyName, configInfo, doNotReload, keepComments);
        }
    }

    /**
     * Handle missing or removed configuration entries
     */
    private void handleMissingOrRemovedConfig(Field field, String fullConfigKeyName,
                                              ConfigInfo configInfo, boolean removed) throws IllegalAccessException {
        // Process transformed configurations
        processTransformedConfigs(field, fullConfigKeyName, configInfo, removed);

        // Handle removed configurations
        if (removed) {
            configFileInstance.remove(fullConfigKeyName);
            return;
        }

        // Skip if value already exists
        if (configFileInstance.get(fullConfigKeyName) != null) {
            return;
        }

        // Validate default value
        Object currentValue = field.get(null);
        if (currentValue instanceof Enum) {
            currentValue = ((Enum<?>) currentValue).name();
        } else if (currentValue instanceof List<?> list) {
            if (!list.isEmpty() && list.getFirst() instanceof Enum) {
                List<String> stringList = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof Enum e) {
                        stringList.add(e.name());
                    } else {
                        stringList.add(item.toString());
                    }
                }
                currentValue = stringList;
            }
        }
        if (currentValue == null) {
            throw new UnsupportedOperationException("Config " + configInfo.name() + "tried to add an null default value!");
        }

        // Add default value with comments
        final String comments = configInfo.comments();
        if (!comments.isBlank()) {
            // Mili start - fix: 注释按配置语言本地化
            configFileInstance.setComment(fullConfigKeyName,
                    localizeComment(fullConfigKeyName, comments));
            // Mili end
        }

        configFileInstance.add(fullConfigKeyName, currentValue);
    }

    /**
     * Process transformed configurations
     */
    private void processTransformedConfigs(Field field, String fullConfigKeyName,
                                           ConfigInfo configInfo, boolean removed) {
        for (TransformedConfig transformedConfig : field.getAnnotationsByType(TransformedConfig.class)) {
            final String oldConfigKeyName = String.join(".", transformedConfig.directory()) + "." + transformedConfig.name();

            if (!Objects.equals(transformedConfig.originInstance(), "")) {
                ConfigManager.registerTransformedConfig(transformedConfig.originInstance(), name,
                        oldConfigKeyName, fullConfigKeyName, transformedConfig);
            } else {
                Object oldValue = configFileInstance.get(oldConfigKeyName);
                if (oldValue != null) {
                    boolean success = true;

                    if (transformedConfig.transform() && !removed) {
                        try {
                            for (Class<? extends DefaultTransformLogic> logic : transformedConfig.transformLogic()) {
                                oldValue = logic.getDeclaredConstructor().newInstance().transform(oldValue);
                            }
                            configFileInstance.set(fullConfigKeyName, oldValue);
                        } catch (Exception e) {
                            success = false;
                            logger.error("Failed to transform removed config {}!", transformedConfig.name());
                        }

                        if (transformedConfig.transformComments()) {
                            configFileInstance.setComment(fullConfigKeyName,
                                    configFileInstance.getComment(oldConfigKeyName));
                        }
                    }

                    if (success) {
                        removeConfig(oldConfigKeyName, transformedConfig.directory());
                    }

                    final String comments = configInfo.comments();
                    if (!comments.isBlank()) {
                        // Mili start - fix: 注释按配置语言本地化
                        configFileInstance.setComment(fullConfigKeyName,
                                localizeComment(fullConfigKeyName, comments));
                        // Mili end
                    }

                    if (!removed && configFileInstance.get(fullConfigKeyName) != null) {
                        break;
                    }
                }
            }
        }
    }

    /**
     * Handle existing configuration entries
     */
    private void handleExistingConfig(Field field, String fullConfigKeyName,
                                      ConfigInfo configInfo, boolean doNotReload,
                                      boolean keepComments) throws IllegalAccessException, IllegalFormatConversionException {
        // Handle existing configurations
        Object actuallyValue = getActualConfigValue(fullConfigKeyName, field);

        IllegalFormatConversionException e0 = null;

        // Transform value if needed
        try {
            actuallyValue = tryTransform(field, actuallyValue);
            configFileInstance.set(fullConfigKeyName, actuallyValue);
        } catch (IllegalFormatConversionException e) {
            if (configInfo.allowAutoReset()) {
                resetConfig(fullConfigKeyName);
                actuallyValue = defaultvalueMap.get(fullConfigKeyName);
            }
            e0 = e;
            logger.error("Failed to transform config {}, reset to default!", fullConfigKeyName);
        }

        // Update field value if hot reload is supported
        if (!doNotReload) {
            field.set(null, actuallyValue);
        }

        // Mili start - fix: 取值约束校验（range/choices）——非法值自动改回默认值，
        // 并留下可读诊断，避免“配置写错但无人察觉”。
        if (actuallyValue != null && !isValidConfigValue(configInfo, actuallyValue)) {
            final Object defaultValue = defaultvalueMap.get(fullConfigKeyName);
            final String issue = "配置项 " + fullConfigKeyName + " 的取值 '" + actuallyValue
                    + "' 不合法（" + describeConstraint(configInfo) + "），已自动改回默认值 "
                    + defaultValue;
            logger.warn("[MiliConfig] {}", issue);
            validationResets.incrementAndGet();
            recordValidationIssue(issue);
            if (!doNotReload && defaultValue != null) {
                try {
                    field.set(null, defaultValue);
                } catch (final IllegalAccessException ignored) {
                    // 静态字段已由 setAccessible(true) 开放；失败则保留运行时值，仅配置文件被修正
                }
                actuallyValue = defaultValue;
            }
            if (defaultValue != null) {
                configFileInstance.set(fullConfigKeyName, defaultValue);
            }
            stagedConfigMap.put(fullConfigKeyName, null);
        }
        // Mili end

        // Handle comments
        // Mili start - fix: 语言变化时强制刷新注释，否则旧语言的注释会一直留在文件里
        if (!keepComments || commentLanguageRefresh) {
            final String comments = configInfo.comments();
            configFileInstance.setComment(fullConfigKeyName,
                    localizeComment(fullConfigKeyName, comments));
        }
        // Mili end

        // Store suggestions for command completion
        if (!alreadyInit) {
            CommandSuggestions commandSuggestions = field.getAnnotation(CommandSuggestions.class);
            if (commandSuggestions != null) {
                suggestionsMap.put(fullConfigKeyName, commandSuggestions.suggest());
            }
        }
        if (e0 != null) throw e0;
    }

    /**
     * Get the actual configuration value, handling staged values
     */
    private Object getActualConfigValue(String fullConfigKeyName) {
        Object actuallyValue;
        if (stagedConfigMap.containsKey(fullConfigKeyName)) {
            actuallyValue = stagedConfigMap.get(fullConfigKeyName);
            if (actuallyValue == null) {
                actuallyValue = defaultvalueMap.get(fullConfigKeyName);
            }
            if (actuallyValue instanceof String v) {
                actuallyValue = parseListFromString(v);
            }
            stagedConfigMap.remove(fullConfigKeyName);
        } else {
            actuallyValue = configFileInstance.get(fullConfigKeyName);
        }
        return actuallyValue;
    }

    private Object getActualConfigValue(String fullConfigKeyName, Field field) {
        Object value = getActualConfigValue(fullConfigKeyName);
        if (field != null && value instanceof List<?> list && !list.isEmpty() && list.getFirst() instanceof String) {
            Class<?> elementType = getListElementType(field);
            if (elementType != null && elementType.isEnum()) {
                List<Object> transformedList = new ArrayList<>();
                for (Object item : list) {
                    String enumValue = item.toString();
                    Object enumConstant = Arrays.stream(elementType.getEnumConstants())
                            .filter(e -> ((Enum<?>) e).name().equalsIgnoreCase(enumValue))
                            .findFirst()
                            .orElseThrow(() -> new IllegalArgumentException("No enum constant " + elementType.getSimpleName() + "." + enumValue));
                    transformedList.add(enumConstant);
                }
                return Collections.unmodifiableList(transformedList);
            }
        }
        return value;
    }

    // Configuration manipulation methods
    // ========================================================================

    /**
     * Remove a configuration entry
     */
    public void removeConfig(String name, String[] keys) {
        configFileInstance.remove(name);
        Object configAtPath = configFileInstance.getConfigSection(String.join(".", keys));
        if (configAtPath == null) {
            removeConfig(keys);
        }
    }

    /**
     * Recursively remove configuration entries
     */
    public void removeConfig(String[] keys) {
        configFileInstance.remove(String.join(".", keys));
        Object configAtPath = configFileInstance.getConfigSection(String.join(".", Arrays.copyOfRange(keys, 1, keys.length)));
        if (configAtPath == null) {
            removeConfig(Arrays.copyOfRange(keys, 1, keys.length));
        }
    }

    /**
     * Set configuration value by keys array
     */
    public boolean setConfig(String[] keys, Object value) {
        return setConfig(String.join(".", keys), value);
    }

    /**
     * Parse a list from string representation
     */
    public Object parseListFromString(String input) {
        if (input.startsWith("[") && input.endsWith("]")) {
            String content = input.substring(1, input.length() - 1).trim();

            if (content.isEmpty()) {
                return new ArrayList<>();
            }

            List<String> result = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            boolean inQuotes = false;
            boolean escapeNext = false;

            for (int i = 0; i < content.length(); i++) {
                char c = content.charAt(i);

                if (escapeNext) {
                    current.append(c);
                    escapeNext = false;
                } else if (c == '\\') {
                    escapeNext = true;
                } else if (c == '"') {
                    inQuotes = !inQuotes;
                } else if (c == ',' && !inQuotes) {
                    result.add(current.toString().trim());
                    current = new StringBuilder();
                } else {
                    current.append(c);
                }
            }

            if (!current.isEmpty()) {
                result.add(current.toString().trim());
            }

            return result.stream().map(s -> {
                if (s.startsWith("\"") && s.endsWith("\"") && s.length() >= 2) {
                    return s.substring(1, s.length() - 1);
                }
                return s;
            }).collect(Collectors.toList());
        }
        return input;
    }

    /**
     * Convert a list to its string representation
     */
    public String parseStringFromList(List<?> list) {
        String ret;
        if (list.isEmpty()) {
            return "[]";
        }
        if (list.getFirst() instanceof String) {
            ret = list.stream()
                    .map(obj -> {
                        String str = obj.toString();
                        if (str.contains(",") || str.contains("\"") || str.contains(" ") || str.contains("[")) {
                            str = str.replace("\"", "\\\"");
                            return "\"" + str + "\"";
                        }
                        return str;
                    })
                    .collect(Collectors.joining(", ", "[", "]"));
        } else if (list.getFirst() instanceof Number) {
            ret = list.stream()
                    .map(Object::toString)
                    .collect(Collectors.joining(", ", "[", "]"));
        } else if (list.getFirst() instanceof Enum<?>) {
            ret = list.stream()
                    .map(obj -> {
                        String str = ((Enum<?>) obj).name();
                        return "\"" + str + "\"";
                    })
                    .collect(Collectors.joining(", ", "[", "]"));
        } else {
            ret = list.stream()
                    .map(obj -> {
                        String str;
                        try {
                            str = (String) list.getFirst().getClass().getMethod("transformInList").invoke(obj);
                        } catch (Exception e) {
                            str = null;
                        }
                        return "\"" + str + "\"";
                    })
                    .collect(Collectors.joining(", ", "[", "]"));
        }
        return ret;
    }

    /**
     * Set configuration value by key
     */
    public boolean setConfig(String key, Object value) {
        if (configFileInstance.contains(key) && configFileInstance.get(key) != null) {
            Object oldValue = configFileInstance.get(key);
            configFileInstance.set(key, value);
            try {
                configFileInstance.save();
            } catch (RuntimeException e) {
                configFileInstance.set(key, oldValue);
                throw e;
            }
            stagedConfigMap.put(key, value);
            return true;
        }
        return false;
    }

    /**
     * Attempt to transform a value to target type
     */
    private Object tryTransform(Field field, Object value) throws IllegalAccessException {
        Class<?> targetType = field.get(null).getClass();
        if (!targetType.isAssignableFrom(value.getClass())) {
            try {
                if (targetType == Integer.class) {
                    value = Integer.parseInt(value.toString());
                } else if (targetType == Double.class) {
                    value = Double.parseDouble(value.toString());
                } else if (targetType == Boolean.class) {
                    value = Boolean.parseBoolean(value.toString());
                } else if (targetType == Long.class) {
                    value = Long.parseLong(value.toString());
                } else if (targetType == Float.class) {
                    value = Float.parseFloat(value.toString());
                } else if (targetType == String.class) {
                    value = value.toString();
                } else if (targetType.isEnum()) {
                    String enumValue = value.toString();
                    // ignore case to match enum
                    value = Arrays.stream(targetType.getEnumConstants())
                            .filter(e -> ((Enum<?>) e).name().equalsIgnoreCase(enumValue))
                            .findFirst()
                            .orElseThrow(() -> new IllegalArgumentException("No enum constant " + targetType.getSimpleName() + "." + enumValue));
                } else if (List.class.isAssignableFrom(targetType) && value instanceof List<?> valueList) {
                    if (!valueList.isEmpty() && valueList.getFirst() instanceof String) {
                        Class<?> elementType = getListElementType(field);

                        if (elementType != null && elementType.isEnum()) {
                            List<Object> transformedList = new ArrayList<>();
                            for (Object item : valueList) {
                                String enumValue = item.toString();
                                Object enumConstant = Arrays.stream(elementType.getEnumConstants())
                                        .filter(e -> ((Enum<?>) e).name().equalsIgnoreCase(enumValue))
                                        .findFirst()
                                        .orElseThrow(() -> new IllegalArgumentException("No enum constant " + elementType.getSimpleName() + "." + enumValue));
                                transformedList.add(enumConstant);
                            }
                            value = Collections.unmodifiableList(transformedList);
                        }
                    }
                }
            } catch (Exception e) {
                logger.error("Failed to transform value {}!", value);
                throw new IllegalFormatConversionExceptionWithOrigin((char) 0, targetType, value);
            }
        }
        return value;
    }

    private Class<?> getListElementType(Field field) {
        java.lang.reflect.Type genericType = field.getGenericType();
        if (genericType instanceof java.lang.reflect.ParameterizedType parameterizedType) {
            java.lang.reflect.Type[] typeArguments = parameterizedType.getActualTypeArguments();
            if (typeArguments.length > 0 && typeArguments[0] instanceof Class) {
                return (Class<?>) typeArguments[0];
            }
        }
        return null;
    }

    /**
     * Save configuration to file
     */
    public void saveConfigs() {
        configFileInstance.save();
    }

    // Mili start - fix: 取值约束校验（range/choices）+ 诊断 + 全量模板导出。
    // 目标：把"配置写错"从"运行期神秘行为/堆栈"变成"一行可读提示 + 自动修正"。

    /** 判断当前值是否满足 {@code @ConfigInfo} 声明的取值约束。 */
    private boolean isValidConfigValue(@NotNull ConfigInfo configInfo, @NotNull Object value) {
        final double[] range = configInfo.range();
        if (range.length == 2 && value instanceof Number number) {
            final double d = number.doubleValue();
            return d >= range[0] && d <= range[1];
        }
        final String[] choices = configInfo.choices();
        if (choices.length > 0 && value instanceof String s) {
            for (final String choice : choices) {
                if (choice.equalsIgnoreCase(s)) {
                    return true;
                }
            }
            return false;
        }
        return true;
    }

    /** 生成人类可读的约束描述，用于诊断信息。 */
    private String describeConstraint(@NotNull ConfigInfo configInfo) {
        final double[] range = configInfo.range();
        if (range.length == 2) {
            return "允许范围 " + trim(range[0]) + " ~ " + trim(range[1]);
        }
        final String[] choices = configInfo.choices();
        if (choices.length > 0) {
            return "允许取值 " + String.join(" / ", choices);
        }
        return "取值受限制";
    }

    private static String trim(final double v) {
        return (v == Math.rint(v)) ? Long.toString((long) v) : Double.toString(v);
    }

    private void recordValidationIssue(@NotNull String issue) {
        if (validationIssues.size() < MAX_VALIDATION_ISSUES) {
            validationIssues.add(issue);
        } else if (validationIssues.size() == MAX_VALIDATION_ISSUES) {
            validationIssues.add("（其余问题已省略，最多记录 " + MAX_VALIDATION_ISSUES + " 条）");
        }
    }

    /**
     * Mili start - fix: 输出本次加载的配置自检汇总。没有发现问题时保持安静（不打扰正常启动日志）。
     */
    private void logValidationSummary() {
        final long resets = validationResets.get();
        if (resets > 0) {
            logger.warn("[MiliConfig] {} 个配置项因超出允许范围被自动改回默认值；"
                    + "请检查上方提示并修正配置文件（{}）", resets, baseConfigFile.getName());
        }
    }

    /** 本次加载中被自动修正的问题清单（供诊断/面板使用）。 */
    @NotNull
    public List<String> getValidationIssues() {
        synchronized (validationIssues) {
            return new ArrayList<>(validationIssues);
        }
    }

    /** 被自动修正的配置项数量（供诊断/面板使用）。 */
    public long getValidationResetCount() {
        return validationResets.get();
    }

    /**
     * Mili start - fix: 首次启动导出一份<b>全量</b>配置模板 {@code <name>_global_config.example.toml}。
     *
     * <p>默认配置文件只会写入"当前缺失"的键；老用户的文件缺少新模块的键时无从发现。
     * 模板按分类列出全部键、默认值与中文说明，用户照着改即可，不必先读源码——
     * 这是"降低配置难度"最直接的一环。模板只在文件不存在时生成，不会覆盖任何用户内容。</p>
     */
    private void writeExampleConfigIfMissing() {
        final File exampleFile = new File(baseConfigFolder, name + "_global_config.example.toml");
        if (exampleFile.exists()) {
            return;
        }
        try (TomlConfigData example = new TomlConfigData(exampleFile)) {
            example.load();
            synchronized (defaultvalueMap) {
                for (final Map.Entry<String, Object> entry : defaultvalueMap.entrySet()) {
                    if (entry.getValue() == null) {
                        continue;
                    }
                    example.add(entry.getKey(), entry.getValue());
                    final String comment = commentMap.get(entry.getKey());
                    if (comment != null && !comment.isBlank()) {
                        example.setComment(entry.getKey(), comment);
                    }
                }
            }
            example.save();
            logger.info("[MiliConfig] 已生成配置模板 {}（含全部默认值与说明，仅供参考，可整体复制后修改）",
                    exampleFile.getName());
        } catch (Exception e) {
            logger.warn("[MiliConfig] 生成配置模板失败：{}", e.toString());
        }
    }
    // Mili end

    /**
     * Reset configuration by keys array
     */
    public void resetConfig(String[] keys) {
        resetConfig(String.join(".", keys));
    }

    /**
     * Reset configuration by key
     */
    public void resetConfig(String key) {
        Object defaultValue = defaultvalueMap.get(key);
        if (defaultValue == null) {
            logger.warn("No default value found for config key: {}, reset skipped", key);
            stagedConfigMap.put(key, null);
            return;
        }
        Object oldValue = configFileInstance.get(key);
        configFileInstance.set(key, defaultValue);
        try {
            configFileInstance.save();
        } catch (RuntimeException e) {
            configFileInstance.set(key, oldValue);
            throw e;
        }
        stagedConfigMap.put(key, null);
    }

    // Configuration retrieval methods
    // ========================================================================

    /**
     * Get default configuration value as string
     */
    public String getDefaultConfig(String key) {
        Object val = defaultvalueMap.get(key);
        return val == null ? null : val.toString();
    }

    /**
     * Get configuration value as string by keys array
     */
    public String getConfig(String[] keys) {
        return getConfig(String.join(".", keys));
    }

    /**
     * Get configuration value as string by key
     */
    public String getConfig(String key) {
        return getConfigOrigin(key).toString();
    }

    /**
     * Get original configuration value by keys array
     */
    public <T> T getConfigOrigin(String[] keys) {
        return getConfigOrigin(String.join(".", keys));
    }

    /**
     * Get original configuration value by key
     */
    public <T> T getConfigOrigin(String key) {
        return configFileInstance.get(key);
    }

    /**
     * Get configuration suggestions by keys array
     */
    public String[] getConfigSuggestions(String[] keys) {
        return getConfigSuggestions(String.join(".", keys));
    }

    /**
     * Get configuration suggestions by key
     */
    public String[] getConfigSuggestions(String key) {
        return suggestionsMap.get(key);
    }

    /**
     * Get the underlying configuration file instance
     */
    public TomlConfigData getFileInstance() {
        return configFileInstance;
    }

    // Configuration path completion methods
    // ========================================================================

    /**
     * Complete configuration path based on partial path
     */
    public List<String> completeConfigPath(String partialPath) {
        List<String> allPaths = getAllConfigPaths(partialPath);
        List<String> result = new ArrayList<>();

        for (String path : allPaths) {
            String remaining = path.substring(partialPath.length());
            if (remaining.isEmpty()) continue;

            int dotIndex = remaining.indexOf('.');
            String suggestion = (dotIndex == -1)
                    ? path
                    : partialPath + remaining.substring(0, dotIndex);

            if (!result.contains(suggestion)) {
                result.add(suggestion);
            }
        }
        return result;
    }

    /**
     * Get single configuration entries under a key
     */
    public List<String> getSingleConfig(String key) {
        List<String> list = new ArrayList<>();
        if (!key.endsWith(".")) {
            key += ".";
        }
        List<String> checkList = completeConfigPath(key);
        for (String check : checkList) {
            if (completeConfigPath(check + ".").isEmpty()) {
                list.add(check);
            }
        }
        return list;
    }

    /**
     * Complete configuration path with specific dot index
     */
    public List<String> completeConfigPath(String partialPath, int dotIndex) {
        List<String> allPaths = getAllConfigPaths(partialPath);
        Set<String> resultSet = new HashSet<>();

        for (String path : allPaths) {
            String remaining = path.substring(partialPath.length());
            if (remaining.isEmpty()) continue;

            String fullPath = partialPath + remaining;
            String[] parts = fullPath.split("\\.");

            if (dotIndex == -1 || dotIndex < parts.length) {
                StringBuilder suggestionBuilder = new StringBuilder();
                for (int i = 0; i <= dotIndex; i++) {
                    if (i > 0) {
                        suggestionBuilder.append(".");
                    }
                    suggestionBuilder.append(parts[i]);
                }
                String suggestion = suggestionBuilder.toString();
                resultSet.add(suggestion);
            }
        }

        return new ArrayList<>(resultSet);
    }

    /**
     * Get all configuration paths starting with current path
     */
    public List<String> getAllConfigPaths(String currentPath) {
        // Mili start - fix: 快照迭代 —— 迭代期间可能有并发 reload 修改集合
        final java.util.Set<String> keys;
        synchronized (defaultvalueMap) {
            keys = new java.util.HashSet<>(defaultvalueMap.keySet());
        }
        return keys.stream()
                .filter(k -> k.startsWith(currentPath))
                .toList();
    }

    // Data retrieval methods
    // ========================================================================

    /**
     * Get all configuration data
     */
    public Set<ConfigPair> getAllData() {
        return getData("", false, false);
    }

    /**
     * Get configuration data with specified prefix
     */
    public Set<ConfigPair> getData(String prefix) {
        return getData(prefix, false, false);
    }

    /**
     * Get all configuration data with comments
     */
    public Set<ConfigPair> getAllDataFull() {
        return getData("", true, true);
    }

    /**
     * Get configuration data with comments and specified prefix
     */
    public Set<ConfigPair> getDataFull(String prefix) {
        return getData(prefix, true, true);
    }

    /**
     * Get configuration data with specified prefix
     */
    public Set<ConfigPair> getData(String prefix, boolean _comment, boolean _withSuggestions) {
        List<String> keys = getAllConfigPaths(prefix);
        return getData(keys, _comment, _withSuggestions);
    }

    /**
     * Get configuration data for specified keys
     */
    public Set<ConfigPair> getData(List<String> list) {
        return getData(list, false, false);
    }

    /**
     * Get configuration data with comments for specified keys
     */
    public Set<ConfigPair> getDataWithComment(List<String> list) {
        return getData(list, true, false);
    }

    public Set<ConfigPair> getFullData(List<String> list) {
        return getData(list, true, true);
    }

    /**
     * Get configuration data for specified keys
     */
    private Set<ConfigPair> getData(List<String> list, boolean _comment, boolean _withSuggestions) {
        Set<ConfigPair> result = new HashSet<>();
        for (String key : list) {
            Object valueOrigin = configFileInstance.get(key);
            Object value = valueOrigin;
            if (value instanceof List list1) {
                value = parseStringFromList(list1);
            } else if (value instanceof Enum) {
                value = ((Enum<?>) value).name();
            }
            String comment = null;
            if (_comment) {
                comment = configFileInstance.getComment(key);
                if (comment == null || comment.isEmpty()) {
                    comment = null;
                }
            }
            String[] suggestions = null;
            if (_withSuggestions) {
                suggestions = getConfigSuggestions(key);
            }

            if (suggestions == null) {
                if (valueOrigin instanceof Enum<?> enumValue) {
                    Enum<?>[] values = enumValue.getClass().getEnumConstants();
                    suggestions = new String[values.length];
                    for (Enum<?> enumValue1 : values) {
                        suggestions[enumValue1.ordinal()] = enumValue1.name();
                    }
                }
            }
            result.add(new ConfigPair(key, value, comment, suggestions));
        }
        return result;
    }

    /**
     * Clean up unused configuration entries
     */
    public void clean() {
        Map<String, Object> validValues = new HashMap<>();
        Map<String, String> validComments = new HashMap<>();
        // Mili start - fix: 快照迭代 —— 迭代期间可能有并发 reload 修改集合
        final java.util.Set<String> keys;
        synchronized (defaultvalueMap) {
            keys = new java.util.HashSet<>(defaultvalueMap.keySet());
        }
        for (String key : keys) {
            validValues.put(key, configFileInstance.get(key));
            validComments.put(key, configFileInstance.getComment(key));
        }
        configFileInstance.clear();
        validValues.forEach(configFileInstance::set);
        validComments.forEach(configFileInstance::setComment);
        saveConfigs();
    }

    public record ConfigPair(String key, Object value, String comment, String[] suggestions) {
    }
}
