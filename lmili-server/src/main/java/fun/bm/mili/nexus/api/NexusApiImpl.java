package fun.bm.mili.nexus.api;

import fun.bm.mili.lmili.api.nexus.NexusApi;
import fun.bm.mili.nexus.chunk.ChunkStateTracker;
import fun.bm.mili.nexus.compute.ComputeEngine;
import fun.bm.mili.nexus.compute.ComputeMessages;
import fun.bm.mili.nexus.event.EventService;
import fun.bm.mili.nexus.media.MediaMessages;
import fun.bm.mili.nexus.media.MediaScope;
import fun.bm.mili.nexus.media.MediaService;
import fun.bm.mili.nexus.notify.NotifyMessages;
import fun.bm.mili.nexus.notify.NotifyService;
import fun.bm.mili.nexus.passthrough.PassthroughService;
import fun.bm.mili.nexus.protocol.WireType;
import fun.bm.mili.nexus.resourcepack.ResourcePackMessages;
import fun.bm.mili.nexus.resourcepack.ResourcePackService;
import fun.bm.mili.nexus.server.NexusManager;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * {@link NexusApi} 的服务端实现 —— 把 Nexus 各服务适配为插件可调用的 Java API。
 *
 * <p>只做参数映射与结果转换，不含任何调度/线程切换：调用方在哪个线程，回调就在
 * 哪个线程。需要触碰世界/Bukkit 的插件应自行通过 {@code Mili.scheduler()} 转移。
 */
public final class NexusApiImpl implements NexusApi {

    /** 全局可见域使用的固定属主（仅用于缓存键隔离，不代表真实玩家）。 */
    private static final UUID GLOBAL_OWNER =
            UUID.nameUUIDFromBytes("lmili.nexus.global-domain".getBytes(StandardCharsets.UTF_8));

    private final NexusManager manager;

    public NexusApiImpl(final NexusManager manager) {
        this.manager = manager;
    }

    @Override
    public boolean isAvailable() {
        return this.manager != null && this.manager.isEnabled();
    }

    @Override
    public NexusCompute compute() {
        return new ComputeFacade();
    }

    @Override
    public NexusMedia media() {
        return new MediaFacade();
    }

    @Override
    public NexusChunks chunks() {
        return new ChunkFacade();
    }

    @Override
    public NexusEvents events() {
        return new EventFacade();
    }

    @Override
    public NexusNotify notifications() {
        return new NotifyFacade();
    }

    @Override
    public NexusResourcePacks resourcePacks() {
        return new ResourcePackFacade();
    }

    @Override
    public NexusPassthrough passthrough() {
        return new PassthroughFacade();
    }

    // ═══════════════════════════════════════════════════════════════

    private static NexusComputeResult unavailable(final String what) {
        return new NexusComputeResult(NexusComputeResult.STATUS_UNAVAILABLE, 0, false, null,
                what + " unavailable");
    }

    private long worldVersion() {
        try {
            return net.minecraft.server.MinecraftServer.getServer().getWorldData().getVersion();
        } catch (final Throwable t) {
            return 0L;
        }
    }

    private static NexusComputeResult map(final ComputeMessages.ComputeResult result) {
        if (result == null) {
            return unavailable("compute");
        }
        return new NexusComputeResult(result.status(), result.implVersion(), result.cached(),
                result.result(), result.message());
    }

    private final class ComputeFacade implements NexusCompute {

        @Override
        public CompletableFuture<NexusComputeResult> submit(final String taskId, final byte[] input) {
            return submitInternal(GLOBAL_OWNER, taskId, input, false);
        }

        @Override
        public CompletableFuture<NexusComputeResult> submitPersonal(final UUID ownerId,
                                                                    final String taskId,
                                                                    final byte[] input) {
            return submitInternal(ownerId == null ? GLOBAL_OWNER : ownerId, taskId, input, true);
        }

        private CompletableFuture<NexusComputeResult> submitInternal(final UUID owner,
                                                                     final String taskId,
                                                                     final byte[] input,
                                                                     final boolean personal) {
            final ComputeEngine engine = NexusApiImpl.this.manager.computeEngine();
            final CompletableFuture<NexusComputeResult> future = new CompletableFuture<>();
            if (engine == null) {
                future.complete(unavailable("compute"));
                return future;
            }
            try {
                final long version = worldVersion();
                final ComputeMessages.ComputeSubmit submit =
                        new ComputeMessages.ComputeSubmit(taskId, version, personal, input);
                engine.submit(owner, version, submit, result -> future.complete(map(result)));
            } catch (final Throwable t) {
                future.complete(new NexusComputeResult(NexusComputeResult.STATUS_ERROR, 0, false,
                        null, String.valueOf(t.getMessage())));
            }
            return future;
        }
    }

    private final class MediaFacade implements NexusMedia {

        @Override
        public boolean play(final UUID playerId, final String trackId, final String resourceId,
                            final String scope, final float volume, final boolean loop,
                            final int startMs, final int regionRadiusChunks) {
            final fun.bm.mili.nexus.media.MediaScope parsed = parseScope(scope);
            final MediaMessages.MediaPlay play = new MediaMessages.MediaPlay(trackId, resourceId,
                    parsed, clampVolume(volume), loop, Math.max(0, startMs),
                    Math.max(0, regionRadiusChunks));
            return mediaService().sendTo(playerId, WireType.MEDIA_PLAY, play.encode());
        }

        @Override
        public boolean stop(final UUID playerId, final String trackId) {
            return control(playerId, WireType.MEDIA_STOP, trackId);
        }

        @Override
        public boolean pause(final UUID playerId, final String trackId) {
            return control(playerId, WireType.MEDIA_PAUSE, trackId);
        }

        @Override
        public boolean resume(final UUID playerId, final String trackId) {
            return control(playerId, WireType.MEDIA_RESUME, trackId);
        }

        @Override
        public boolean volume(final UUID playerId, final String trackId, final float volume) {
            return mediaService().sendTo(playerId, WireType.MEDIA_VOLUME,
                    new MediaMessages.MediaVolume(trackId, clampVolume(volume)).encode());
        }

        @Override
        public boolean loop(final UUID playerId, final String trackId, final boolean loop) {
            return mediaService().sendTo(playerId, WireType.MEDIA_LOOP,
                    new MediaMessages.MediaLoop(trackId, loop).encode());
        }

        @Override
        public boolean seek(final UUID playerId, final String trackId, final int positionMs) {
            return mediaService().sendTo(playerId, WireType.MEDIA_SEEK,
                    new MediaMessages.MediaSeek(trackId, Math.max(0, positionMs)).encode());
        }

        private boolean control(final UUID playerId, final WireType type, final String trackId) {
            return mediaService().sendTo(playerId, type,
                    new MediaMessages.MediaTrackControl(trackId).encode());
        }

        private MediaService mediaService() {
            return NexusApiImpl.this.manager.mediaService();
        }
    }

    private final class ChunkFacade implements NexusChunks {

        @Override
        public NexusChunkStatus statusOf(final UUID playerId) {
            if (NexusApiImpl.this.manager.chunkIntelligence() == null) {
                return null;
            }
            final ChunkStateTracker.Snapshot snapshot =
                    NexusApiImpl.this.manager.chunkIntelligence().trackerSnapshot(playerId);
            if (snapshot == null) {
                return null;
            }
            final NexusChunkIntelligenceHolder holder = new NexusChunkIntelligenceHolder();
            final boolean subscribed = holder.subscribed(playerId);
            return new NexusChunkStatus(snapshot.requested(), snapshot.generated(), snapshot.acked(),
                    snapshot.pending(), snapshot.hitRate(), subscribed);
        }
    }

    /** 小间接层：避免在 facade 内直接依赖具体实现细节。 */
    private final class NexusChunkIntelligenceHolder {
        boolean subscribed(final UUID playerId) {
            final var intelligence = NexusApiImpl.this.manager.chunkIntelligence();
            if (intelligence == null) {
                return false;
            }
            final var subscription = intelligence.subscriptionOf(playerId);
            return subscription != null && subscription.enabled();
        }
    }

    private final class EventFacade implements NexusEvents {

        @Override
        public NexusSubscription subscribe(final String type, final Object token,
                                           final Consumer<NexusClientEvent> handler) {
            final EventService.Registration registration = eventService().register(type, token,
                    event -> handler.accept(new NexusClientEvent(event.playerId(), event.playerName(),
                            event.type(), event.flags(), event.data())));
            return new SubscriptionAdapter(registration);
        }

        @Override
        public void unsubscribeAll(final Object token) {
            eventService().unregisterAll(token);
        }

        private EventService eventService() {
            return NexusApiImpl.this.manager.eventService();
        }
    }

    private final class NotifyFacade implements NexusNotify {

        @Override
        public Outcome send(final UUID playerId, final NexusNotification notification) {
            final NotifyService.Outcome outcome = notifyService().send(playerId,
                    new NotifyMessages.ServerNotify(notification.kind(), notification.title(),
                            notification.body(), notification.icon(), notification.durationMs(),
                            notification.requestId()));
            return Outcome.valueOf(outcome.name());
        }

        @Override
        public int broadcast(final NexusNotification notification) {
            return notifyService().broadcast(new NotifyMessages.ServerNotify(notification.kind(),
                    notification.title(), notification.body(), notification.icon(),
                    notification.durationMs(), notification.requestId()));
        }

        private NotifyService notifyService() {
            return NexusApiImpl.this.manager.notifyService();
        }
    }

    private final class ResourcePackFacade implements NexusResourcePacks {

        @Override
        public Outcome push(final UUID playerId, final NexusPackPush push) {
            final ResourcePackService service = resourcePackService();
            final ResourcePackService.Outcome outcome = service.push(playerId,
                    new ResourcePackMessages.ResourcePackPush(push.id(), push.url(), push.sha1(),
                            push.sizeBytes(), push.required(), push.prompt()));
            return Outcome.valueOf(outcome.name());
        }

        @Override
        public NexusSubscription onResult(final String packId, final Object token,
                                          final Consumer<NexusPackResult> callback) {
            final ResourcePackService.Listener listener = resourcePackService().onResult(packId, token,
                    result -> callback.accept(new NexusPackResult(result.id(), result.result(),
                            result.message())));
            return new SubscriptionAdapter(listener);
        }

        @Override
        public NexusPackState stateOf(final UUID playerId, final String packId) {
            final ResourcePackService.PackState state = resourcePackService().stateOf(playerId, packId);
            if (state == null) {
                return null;
            }
            return new NexusPackState(state.id(), state.url(), state.sha1(), state.sizeBytes(),
                    state.required(), state.stage(), state.bytesDownloaded(), state.result(),
                    state.message(), state.pushedAtMillis(), state.finishedAtMillis());
        }

        private ResourcePackService resourcePackService() {
            return NexusApiImpl.this.manager.resourcePackService();
        }
    }

    private final class PassthroughFacade implements NexusPassthrough {

        @Override
        public NexusSubscription register(final String channel, final Object token,
                                          final Consumer<NexusPassthroughMessage> handler) {
            final PassthroughService.Registration registration =
                    passthroughService().register(channel, token,
                            message -> handler.accept(new NexusPassthroughMessage(message.playerId(),
                                    message.playerName(), message.channel(), message.payload())));
            return new SubscriptionAdapter(registration);
        }

        @Override
        public void unregisterAll(final Object token) {
            passthroughService().unregisterAll(token);
        }

        @Override
        public boolean send(final UUID playerId, final String channel, final byte[] payload) {
            return passthroughService().send(playerId, channel, payload);
        }

        private PassthroughService passthroughService() {
            return NexusApiImpl.this.manager.passthroughService();
        }
    }

    // ═══════════════════════════════════════════════════════════════

    private static fun.bm.mili.nexus.media.MediaScope parseScope(final String scope) {
        if (scope == null || scope.isEmpty()) {
            return fun.bm.mili.nexus.media.MediaScope.SELF;
        }
        return switch (scope.toUpperCase(java.util.Locale.ROOT)) {
            case "WORLD" -> fun.bm.mili.nexus.media.MediaScope.WORLD;
            case "REGION" -> fun.bm.mili.nexus.media.MediaScope.REGION;
            default -> fun.bm.mili.nexus.media.MediaScope.SELF;
        };
    }

    private static float clampVolume(final float volume) {
        if (!Float.isFinite(volume)) {
            return 1.0f;
        }
        return Math.max(0.0f, Math.min(4.0f, volume));
    }

    private static final class SubscriptionAdapter implements NexusSubscription {
        private final AutoCloseable delegate;

        private SubscriptionAdapter(final AutoCloseable delegate) {
            this.delegate = delegate;
        }

        @Override
        public void close() {
            try {
                this.delegate.close();
            } catch (final Throwable ignored) {
                // 注销失败不应影响插件卸载
            }
        }
    }
}
