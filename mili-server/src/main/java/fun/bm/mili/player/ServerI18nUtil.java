package fun.bm.mili.player;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.function.LanguageConfig;
import io.papermc.paper.ServerBuildInfo;
import fun.bm.mili.config.ConfigManager;
import fun.bm.mili.config.ConfigsInstance;
import fun.bm.mili.executor.MiliExecutor;
import net.minecraft.locale.DeprecatedTranslationsInfo;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.StringDecomposer;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import fun.bm.mili.player.ServerI18nUtil;

/*
 * authored by: Helvetica Volubi <suisuroru@blue-millennium.fun>
 * modified by: Lumine1909 <133463833+Lumine1909@users.noreply.github.com>
 * Some of diff form Leaves
 */
public class ServerI18nUtil {
    private static final Logger logger = LogUtils.getClassLogger();
    private static final String VERSION = ServerBuildInfo.buildInfo().minecraftVersionId();
    private static final String BASE_PATH = "cache/mili/" + VERSION + "/";
    private static final String defaultmiliLangPath = "/assets/mili/lang/en_us.json";
    private static final String manifestUrl = "https://launchermeta.mojang.com/mc/game/version_manifest.json";
    private static final String resourceBaseUrl = "https://resources.download.minecraft.net/";
    // pre-load
    private static CompletableFuture<Void> preloadTask;
    // paths
    private static String langPath;
    private static String assetsPath;
    private static String versionPath;
    private static String manifestPath;
    private static String langJsonPath;
    private static String miliLangPath;

    public static void init() {
        if (Objects.equals(LanguageConfig.lang, "en_us")) {
            return;
        }
        langPath = BASE_PATH + "lang/" + LanguageConfig.lang + ".json";
        langJsonPath = "minecraft/lang/" + LanguageConfig.lang + ".json";
        miliLangPath = "/assets/mili/lang/" + LanguageConfig.lang + ".json";
        logger.info("Starting load language: {}", LanguageConfig.lang);
        if (LanguageConfig.full_blocking_load) {
            loadI18n(LanguageConfig.lang, 2);
        } else if (preloadTask != null) {
            preloadTask.thenAcceptAsync(v -> loadI18n(LanguageConfig.lang, 2));
        } else {
            CompletableFuture.runAsync(() -> loadI18n(LanguageConfig.lang, 2), MiliExecutor.io());
        }
    }

    public static void preInit() {
        assetsPath = BASE_PATH + "assets.json";
        versionPath = BASE_PATH + VERSION + ".json";
        manifestPath = BASE_PATH + "manifest.json";
        preloadTask = CompletableFuture.runAsync(() -> preLoadI18n(2), MiliExecutor.io());
    }

    private static void preLoadI18n(int retryTime) {
        try {
            if (!Files.exists(Path.of(assetsPath))) {
                downloadAssets(true);
            }
        } catch (UnsupportedLanguageException e) {
            logger.warn("Unsupported language: {}", LanguageConfig.lang);
            // Fallback to English
            final ConfigsInstance configsInstance = ConfigManager.getConfigs("mili");
            configsInstance.setConfig(new String[]{"function", "language", "lang"}, "en_us");
            configsInstance.reloadAsync(true);
        // Mili start - fix: catch Throwable instead of Exception to handle Errors in async preload
        } catch (Throwable e) {
            if (e instanceof MalformedJsonException malformedJson) {
                malformedJson.clean();
            }
            logger.warn("Failed to download language list file: ", e);
            if (retryTime > 0) {
                preLoadI18n(retryTime - 1);
            } else {
                logger.error("Failed to download language list file for many times, skip pre-load language.");
            }
        }
        // Mili end
    }

    private static void loadI18n(String lang, int retryTime) {
        try {
            if (!Files.exists(Path.of(langPath))) {
                downloadLang(true);
            }
            Language.inject(createLangInstance());
            logger.info("Successfully loaded language: {}", lang);
        // Mili start - fix: catch Throwable instead of Exception to handle Errors in async load
        } catch (Throwable e) {
            if (e instanceof MalformedJsonException malformedJson) {
                malformedJson.clean();
            }
            logger.warn("Failed to load language file for {}", lang, e);
            if (retryTime > 0) {
                loadI18n(lang, retryTime - 1);
            } else {
                logger.error("Failed to load for many times, use default lang \"en_us\" instead");
            }
        }
        // Mili end
    }

    private static void downloadLang(boolean fetchFromAssets) throws Exception {
        JsonObject json;
        if (!Files.exists(Path.of(assetsPath)) || (json = loadJson(assetsPath)) == null) {
            if (fetchFromAssets) {
                downloadAssets(true);
                downloadLang(false);
            }
            return;
        }

        // Mili start - fix: null check for getAsJsonObject("objects") to prevent NPE
        JsonObject objects = json.getAsJsonObject("objects");
        if (objects == null) {
            throw new IllegalStateException("Assets JSON does not contain 'objects' field");
        }

        JsonObject langEntry = objects.getAsJsonObject(langJsonPath);
        // Mili end

        if (langEntry == null) {
            throw new UnsupportedLanguageException();
        }

        String hash = langEntry.get("hash").getAsString();
        if (hash == null || hash.length() < 2) {
            throw new IllegalArgumentException("Invalid hash value");
        }

        String langUrl = resourceBaseUrl + hash.substring(0, 2) + "/" + hash;
        fetchAndSave(langUrl, langPath);
    }

    private static void downloadAssets(boolean fetchFromVersion) throws Exception {
        JsonObject json;
        if (!Files.exists(Path.of(versionPath)) || (json = loadJson(versionPath)) == null) {
            if (fetchFromVersion) {
                downloadVersion(true);
                downloadAssets(false);
            }
            return;
        }

        // Mili start - fix: null check for getAsJsonObject("assetIndex") to prevent NPE
        JsonObject assetIndex = json.getAsJsonObject("assetIndex");
        if (assetIndex == null) {
            throw new IllegalStateException("Version JSON does not contain 'assetIndex' field");
        }
        // Mili end
        String assetUrl = assetIndex.get("url").getAsString();
        fetchAndSave(assetUrl, assetsPath);
    }

    private static void downloadVersion(boolean fetchFromManifest) throws Exception {
        JsonObject json;
        if (!Files.exists(Path.of(manifestPath)) || (json = loadJson(manifestPath)) == null) {
            if (fetchFromManifest) {
                fetchAndSave(manifestUrl, manifestPath);
                downloadVersion(false);
            }
            return;
        }

        // Mili start - fix: null check for getAsJsonArray("versions") to prevent NPE
        var versionsArray = json.getAsJsonArray("versions");
        if (versionsArray == null) {
            throw new IllegalStateException("Manifest JSON does not contain 'versions' array");
        }

        String versionUrl = null;
        for (JsonElement element : versionsArray) {
            // Mili end
            String id = element.getAsJsonObject().get("id").getAsString();
            String url = element.getAsJsonObject().get("url").getAsString();
            if (VERSION.equals(id)) {
                versionUrl = url;
                break;
            }
        }

        if (versionUrl == null) {
            throw new RuntimeException("Could not find version URL");
        }

        fetchAndSave(versionUrl, versionPath);
    }

    // Mili start - fix: use static shared HttpClient instance instead of creating new one each call
    private static final HttpClient httpClient = HttpClient.newHttpClient();
    // Mili end

    private static byte[] fetch(String urlString) throws IOException, InterruptedException {
        HttpResponse<String> response;
        // Mili start - fix: use static shared HttpClient
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(urlString))
                .timeout(Duration.ofSeconds(10))
                .build();
        response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        // Mili end

        int responseCode = response.statusCode();
        if (responseCode != 200) {
            logger.info("Unexpected response code: {}", responseCode);
            logger.info("Response body: {}", response.body());
            throw new UnsupportedEncodingException("Unexpected response code");
        }
        return response.body().getBytes();
    }

    private static void fetchAndSave(String url, String savePath) throws IOException, InterruptedException {
        byte[] data = fetch(url);
        Path outputPath = Path.of(savePath);
        Files.createDirectories(outputPath.getParent());
        // Mili start - fix: add TRUNCATE_EXISTING to prevent residual old content
        Files.write(outputPath, data, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
        // Mili end
    }

    private static JsonObject loadJson(String path) {
        try {
            byte[] data = Files.readAllBytes(Paths.get(path));
            return JsonParser.parseString(new String(data)).getAsJsonObject();
        } catch (JsonSyntaxException e) {
            logger.warn("Corrupt json file!");
            throw new MalformedJsonException(e, path);
        // Mili start - fix: catch Throwable instead of Exception to handle Errors
        } catch (Throwable e) {
            logger.warn("Failed to load local JSON!");
            return null;
        }
        // Mili end
    }

    private static Language createLangInstance() throws IOException {
        DeprecatedTranslationsInfo deprecatedTranslationsInfo = DeprecatedTranslationsInfo.loadFromDefaultResource();
        Map<String, String> map = new HashMap<>();
        parseTranslations(map::put);
        loadMiliI18n(map::put);
        deprecatedTranslationsInfo.applyToMap(map);
        final Map<String, String> map1 = Map.copyOf(map);
        return new Language() {
            @Override
            public @NotNull String getOrDefault(@NotNull String key, @NotNull String defaultValue) {
                return map1.getOrDefault(key, defaultValue);
            }

            @Override
            public boolean has(@NotNull String id) {
                return map1.containsKey(id);
            }

            @Override
            public boolean isDefaultRightToLeft() {
                return false;
            }

            @Override
            public @NotNull FormattedCharSequence getVisualOrder(@NotNull FormattedText text) {
                return sink -> text.visit(
                                (style, content) -> StringDecomposer.iterateFormatted(content, style, sink) ? Optional.empty() : FormattedText.STOP_ITERATION,
                                Style.EMPTY
                        )
                        .isPresent();
            }
        };
    }

    private static void loadMiliI18n(BiConsumer<String, String> bi) {
        if (Language.class.getResource(miliLangPath) != null) {
            Language.parseTranslations(bi, miliLangPath);
        } else {
            loadMiliI18nDefault(bi);
        }
    }

    public static void loadMiliI18nDefault(BiConsumer<String, String> bi) {
        if (Language.class.getResource(defaultmiliLangPath) != null) {
            Language.parseTranslations(bi, defaultmiliLangPath);
        }
    }

    private static void parseTranslations(BiConsumer<String, String> output) throws IOException {
        Path filePath = Path.of(langPath);
        try (InputStream fileStream = Files.newInputStream(filePath)) {
            Language.loadFromJson(fileStream, output);
        } catch (JsonSyntaxException e) {
            throw new MalformedJsonException(e, langPath);
        }
    }

    private static class UnsupportedLanguageException extends Exception {
    }

    private static class MalformedJsonException extends RuntimeException {
        private final Path path;

        protected MalformedJsonException(Throwable root, String path) {
            super(root);
            this.path = Path.of(path);
        }

        public void clean() {
            try {
                Files.delete(path);
            } catch (IOException e) {
                logger.info("Failed to delete malformed JSON file: {}", path);
            }
        }
    }
}