package fun.bm.mili.lmili.api.nexus;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Nexus 服务端—客户端协同服务的插件契约。
 *
 * <p>插件只依赖本包（随 {@code io.github.xucy10:lmili-api} 发布），不需要引用
 * 任何 Minecraft/Folia 类型，也不需要自带客户端 Mod：计算、媒体、通知、事件、
 * 资源包状态与透传都可由服务端插件直接调用，实际下行由已连接的 Nexus 客户端完成。
 *
 * <p><b>可用性</b>：服务未装配（Nexus 关闭或未启用）时 {@link Nexus#get()} 返回
 * {@code null}，各子门面也可能抛出/返回失败。插件必须先做空值检查。
 */
public interface NexusApi {

    /** 服务是否可用（已装配且运行中）。 */
    boolean isAvailable();

    /** 共享计算。 */
    NexusCompute compute();

    /** 媒体播放控制。 */
    NexusMedia media();

    /** 区块智能（只读状态）。 */
    NexusChunks chunks();

    /** 客户端事件订阅。 */
    NexusEvents events();

    /** 结构化通知下发。 */
    NexusNotify notifications();

    /** 资源包协同。 */
    NexusResourcePacks resourcePacks();

    /** 通用透传通道。 */
    NexusPassthrough passthrough();

    // ═══════════════════════════════════════════════════════════════
    // 共享类型
    // ═══════════════════════════════════════════════════════════════

    /** 可关闭的注册句柄。 */
    interface NexusSubscription extends AutoCloseable {
        @Override
        void close();
    }

    // ═══════════════════════════════════════════════════════════════
    // 共享计算
    // ═══════════════════════════════════════════════════════════════

    /** 共享计算门面。 */
    interface NexusCompute {

        /**
         * 提交一个全局可见的计算任务。
         *
         * @return 结果 Future；服务不可用时立即以 {@code STATUS_UNAVAILABLE} 完成
         */
        @NotNull
        CompletableFuture<NexusComputeResult> submit(@NotNull String taskId, byte @Nullable [] input);

        /** 提交一个个人的（按 {@code ownerId} 隔离可见域）计算任务。 */
        @NotNull
        CompletableFuture<NexusComputeResult> submitPersonal(@NotNull UUID ownerId,
                                                             @NotNull String taskId,
                                                             byte @Nullable [] input);
    }

    /** 计算结果。 */
    record NexusComputeResult(int status, int implVersion, boolean cached,
                              byte @Nullable [] result, @NotNull String message) {

        public static final int STATUS_OK = 0;
        public static final int STATUS_ERROR = 1;
        public static final int STATUS_BUSY = 2;
        public static final int STATUS_TIMEOUT = 3;
        public static final int STATUS_CANCELLED = 4;
        public static final int STATUS_UNKNOWN_TASK = 5;
        public static final int STATUS_INVALID_REQUEST = 6;
        public static final int STATUS_FORBIDDEN = 7;
        public static final int STATUS_UNAVAILABLE = 8;

        public boolean ok() {
            return this.status == STATUS_OK;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 媒体
    // ═══════════════════════════════════════════════════════════════

    /** 媒体播放门面（向指定玩家下发控制命令）。 */
    interface NexusMedia {
        boolean play(@NotNull UUID playerId, @NotNull String trackId, @NotNull String resourceId,
                     @NotNull String scope, float volume, boolean loop, int startMs,
                     int regionRadiusChunks);

        boolean stop(@NotNull UUID playerId, @NotNull String trackId);

        boolean pause(@NotNull UUID playerId, @NotNull String trackId);

        boolean resume(@NotNull UUID playerId, @NotNull String trackId);

        boolean volume(@NotNull UUID playerId, @NotNull String trackId, float volume);

        boolean loop(@NotNull UUID playerId, @NotNull String trackId, boolean loop);

        boolean seek(@NotNull UUID playerId, @NotNull String trackId, int positionMs);
    }

    /** 媒体作用域常量。 */
    final class MediaScope {
        public static final String SELF = "SELF";
        public static final String WORLD = "WORLD";
        public static final String REGION = "REGION";

        private MediaScope() {
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 区块智能
    // ═══════════════════════════════════════════════════════════════

    /** 区块智能只读门面。 */
    interface NexusChunks {
        /** 该玩家的三态追踪快照；未订阅或无会话时返回 {@code null}。 */
        @Nullable
        NexusChunkStatus statusOf(@NotNull UUID playerId);
    }

    /** 区块追踪快照。 */
    record NexusChunkStatus(int requested, int generated, int acked, int pending,
                            double hitRate, boolean subscribed) {
    }

    // ═══════════════════════════════════════════════════════════════
    // 事件
    // ═══════════════════════════════════════════════════════════════

    /** 客户端事件订阅门面。 */
    interface NexusEvents {

        /**
         * 订阅某类客户端事件。
         *
         * <p>回调在入站网络线程同步执行：必须线程安全、不得阻塞；需要访问
         * Bukkit/世界状态时请自行通过 {@code Mili.scheduler()} 转移线程。
         *
         * @param token 宿主标识，用于批量注销
         */
        @NotNull
        NexusSubscription subscribe(@NotNull String type, @Nullable Object token,
                                    @NotNull Consumer<NexusClientEvent> handler);

        /** 注销某宿主的全部订阅。 */
        void unsubscribeAll(@NotNull Object token);
    }

    /** 客户端事件。 */
    record NexusClientEvent(@NotNull UUID playerId, @NotNull String playerName,
                            @NotNull String type, int flags, byte @Nullable [] data) {

        public static final int FLAG_REPLY_REQUESTED = 0x01;

        public boolean replyRequested() {
            return (this.flags & FLAG_REPLY_REQUESTED) != 0;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 通知
    // ═══════════════════════════════════════════════════════════════

    /** 通知下发门面。 */
    interface NexusNotify {

        /** 投递结果。 */
        enum Outcome {
            /** 已交给客户端。 */
            SENT,
            /** 会话不存在。 */
            NO_SESSION,
            /** 未协商通知能力。 */
            CAPABILITY_MISSING,
            /** 服务未启用。 */
            DISABLED,
            /** 出站丢弃。 */
            DROPPED
        }

        @NotNull
        Outcome send(@NotNull UUID playerId, @NotNull NexusNotification notification);

        /** 广播给所有已握手且具备通知能力的玩家，返回成功投递数。 */
        int broadcast(@NotNull NexusNotification notification);
    }

    /** 通知内容。 */
    record NexusNotification(@NotNull String kind, @NotNull String title, @NotNull String body,
                             @NotNull String icon, int durationMs, @NotNull String requestId) {

        public static NexusNotification actionbar(final String body, final int durationMs) {
            return new NexusNotification(NotificationKind.ACTIONBAR, "", body, "", durationMs, "");
        }

        public static NexusNotification title(final String title, final String subtitle,
                                              final int durationMs) {
            return new NexusNotification(NotificationKind.TITLE, title, subtitle, "", durationMs, "");
        }

        public static NexusNotification toast(final String title, final String body) {
            return new NexusNotification(NotificationKind.TOAST, title, body, "", 0, "");
        }
    }

    /** 通知呈现方式常量。 */
    final class NotificationKind {
        public static final String CHAT = "CHAT";
        public static final String TITLE = "TITLE";
        public static final String SUBTITLE = "SUBTITLE";
        public static final String ACTIONBAR = "ACTIONBAR";
        public static final String TOAST = "TOAST";

        private NotificationKind() {
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 资源包协同
    // ═══════════════════════════════════════════════════════════════

    /** 资源包协同门面。 */
    interface NexusResourcePacks {

        /** 投递结果。 */
        enum Outcome {
            PUSHED,
            NO_SESSION,
            CAPABILITY_MISSING,
            DISABLED,
            LIMIT_REACHED,
            DROPPED
        }

        @NotNull
        Outcome push(@NotNull UUID playerId, @NotNull NexusPackPush push);

        @NotNull
        NexusSubscription onResult(@NotNull String packId, @Nullable Object token,
                                   @NotNull Consumer<NexusPackResult> callback);

        @Nullable
        NexusPackState stateOf(@NotNull UUID playerId, @NotNull String packId);
    }

    /** 资源包描述符。 */
    record NexusPackPush(@NotNull String id, @NotNull String url, @NotNull String sha1,
                         long sizeBytes, boolean required, @NotNull String prompt) {
    }

    /** 资源包最终结果。 */
    record NexusPackResult(@NotNull String id, int result, @NotNull String message) {

        public static final int SUCCESS = 0;
        public static final int FAILED = 1;
        public static final int DECLINED = 2;
        public static final int DISCARDED = 3;
    }

    /** 资源包权威状态。 */
    record NexusPackState(@NotNull String id, @NotNull String url, @NotNull String sha1,
                          long sizeBytes, boolean required, int stage, long bytesDownloaded,
                          int result, @NotNull String message,
                          long pushedAtMillis, long finishedAtMillis) {
    }

    // ═══════════════════════════════════════════════════════════════
    // 通用透传
    // ═══════════════════════════════════════════════════════════════

    /** 通用透传门面。 */
    interface NexusPassthrough {

        @NotNull
        NexusSubscription register(@NotNull String channel, @Nullable Object token,
                                   @NotNull Consumer<NexusPassthroughMessage> handler);

        void unregisterAll(@NotNull Object token);

        boolean send(@NotNull UUID playerId, @NotNull String channel, byte @Nullable [] payload);
    }

    /** 入站透传消息。 */
    record NexusPassthroughMessage(@NotNull UUID playerId, @NotNull String playerName,
                                   @NotNull String channel, byte @Nullable [] payload) {
    }
}
