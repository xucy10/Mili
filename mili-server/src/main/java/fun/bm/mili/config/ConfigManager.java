package fun.bm.mili.config;

import fun.bm.mili.rust.TomlConfigData;
import fun.bm.mili.commands.CommandRegister;
import fun.bm.mili.config.flags.TransformedConfig;
import fun.bm.mili.executor.MiliExecutor;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

public class ConfigManager {
    private static boolean initialized = false;
    private static final Map<String, ConfigsInstance> configfiles = new HashMap<>();
    private static final Collection<Runnable> runnableBeforeFinalLoad = new ConcurrentLinkedQueue<>();
    private static final Map<TransformedConfig, String[]> needTransformedConfigs = new ConcurrentHashMap<>();
    // String[]:
    // 0 -> origin key
    // 1 -> target key
    // 2 -> origin full path
    // 3 -> target full path

    public static void initConfigs() {
        // Mili start - unified config namespace: the former luminol domain was merged into
        // fun.bm.mili.config.modules, so there is now a single scan for both. Legacy
        // deployments keep their settings: the first start copies
        // luminol_config/luminol_global_config.toml to mili_config/mili_global_config.toml.
        migrateLegacyLuminolConfig();
        configfiles.put("mili", ConfigsInstance.of("mili", "fun.bm.mili.config.modules"));
        configfiles.put("carpet", ConfigsInstance.of("carpet", "fun.bm.mili.carpet.config.modules"));
        // Mili end
        preLoad();
    }

    // Mili start - one-time migration of the pre-merge luminol config directory.
    private static void migrateLegacyLuminolConfig() {
        final File newFile = new File("mili_config", "mili_global_config.toml");
        if (newFile.exists()) return;
        final File legacyFile = new File("luminol_config", "luminol_global_config.toml");
        if (!legacyFile.exists()) return;
        try {
            final File newDir = newFile.getParentFile();
            if (newDir != null && !newDir.exists() && !newDir.mkdirs()) {
                throw new IOException("cannot create " + newDir);
            }
            java.nio.file.Files.copy(legacyFile.toPath(), newFile.toPath());
            java.util.logging.Logger.getLogger("Mili").info(
                    "[Mili] Migrated legacy luminol_config/luminol_global_config.toml to "
                            + "mili_config/mili_global_config.toml (the old file is kept as a backup).");
        } catch (IOException e) {
            java.util.logging.Logger.getLogger("Mili").warning(
                    "[Mili] Failed to migrate legacy luminol config: " + e.getMessage());
        }
    }
    // Mili end

    public static void preLoad() {
        CompletableFuture<?>[] futures = configfiles.values().stream()
                .map(config -> CompletableFuture.runAsync(() -> {
                    try {
                        config.preLoadConfig();
                    } catch (IOException e) {
                        throw new RuntimeException("Failed to preload config", e);
                    }
                }, MiliExecutor.io()))
                .toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(futures).join();
        acceptTransformedConfigs();
    }

    public static void loadConfigFiles() {
        runTaskBeforeFinalLoad();
        CompletableFuture<?>[] futures = configfiles.values().stream()
                .map(config -> CompletableFuture.runAsync(config::finalizeLoadConfig, MiliExecutor.io()))
                .toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(futures).join();
        CommandRegister.register(); // register command after config loaded to enable some command didn't depend on config files
        initialized = true;
    }

    public static void registerRunnableBeforeFinalLoad(Runnable runnable) {
        if (initialized) return;
        runnableBeforeFinalLoad.add(runnable);
    }

    public static void registerTransformedConfig(@NotNull String origin, @NotNull String target, @NotNull String originKey, @NotNull String targetKey, TransformedConfig transformedConfig) {
        if (initialized) return;
        needTransformedConfigs.put(transformedConfig, new String[]{origin, target, originKey, targetKey});
    }

    public static ConfigsInstance getConfigs(String name) {
        return configfiles.get(name);
    }

    private static void runTaskBeforeFinalLoad() {
        runnableBeforeFinalLoad.forEach(Runnable::run);
        runnableBeforeFinalLoad.clear();
    }

    private static void acceptTransformedConfigs() {
        Set<ConfigsInstance> toReload = new HashSet<>();
        for (Map.Entry<TransformedConfig, String[]> entry : needTransformedConfigs.entrySet()) {
            String[] config = entry.getValue();
            TransformedConfig transformedConfig = entry.getKey();
            ConfigsInstance origin = getConfigs(config[0]);
            ConfigsInstance target = getConfigs(config[1]);
            if (origin == null || target == null) continue;
            TomlConfigData originConfig = origin.getFileInstance();
            TomlConfigData targetConfig = target.getFileInstance();

            final String oldConfigKeyName = config[2];
            final String newConfigKeyName = config[3];
            Object oldValue = originConfig.get(oldConfigKeyName);
            if (oldValue != null) {
                boolean success = true;
                if (transformedConfig.transform()) {
                    try {
                        for (Class<? extends DefaultTransformLogic> logic : transformedConfig.transformLogic()) {
                            oldValue = logic.getDeclaredConstructor().newInstance().transform(oldValue);
                        }
                        oldValue = new DefaultTransformLogic().transform(oldValue);
                        targetConfig.set(newConfigKeyName, oldValue);
                        if (transformedConfig.transformComments()) {
                            targetConfig.setComment(newConfigKeyName, originConfig.getComment(oldConfigKeyName));
                        }
                    } catch (Exception e) {
                        success = false;
                        target.logger.error("Failed to transform removed config {}!", transformedConfig.name());
                    }
                }

                if (success) origin.removeConfig(oldConfigKeyName, transformedConfig.directory());
            }
            toReload.add(target);
            toReload.add(origin);
        }
        toReload.forEach(ConfigsInstance::saveConfigs);
        needTransformedConfigs.clear(); // free space when all done
    }
}