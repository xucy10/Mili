package fun.bm.mili.nexus.event;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.modules.nexus.NexusConfig;
import fun.bm.mili.nexus.protocol.CapabilitySet;
import fun.bm.mili.nexus.protocol.HandshakeMessages;
import fun.bm.mili.nexus.server.NexusManager;
import fun.bm.mili.nexus.server.NexusSession;
import org.slf4j.Logger;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.LongAdder;

/**
 * 客户端事件通道服务 —— 把客户端上报的结构化事件按 {@code type} 派发给插件处理器。
 *
 * <p><b>线程模型</b>：入站事件在网络线程被解析并<b>同步</b>派发，处理器必须自身
 * 线程安全、不得阻塞；需要触碰 Bukkit/世界状态的处理器应自行通过
 * {@code Mili.scheduler()} 转移到合适线程。单个处理器抛异常只记 debug 并隔离，
 * 不影响其他处理器与网络线程。
 *
 * <p><b>生命周期</b>：{@link Registration} 是 {@link AutoCloseable}，插件卸载时应
 * 关闭；{@link #unregisterAll(Object)} 便于按宿主 token 批量清理。
 */
public final class EventService {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 客户端上报的原始事件（含来源玩家）。 */
    public record NexusClientEvent(UUID playerId, String playerName,
                                   String type, int flags, byte[] data) {

        /** 是否请求服务端回执。 */
        public boolean replyRequested() {
            return (this.flags & EventMessages.FLAG_REPLY_REQUESTED) != 0;
        }
    }

    /** 事件处理器。 */
    @FunctionalInterface
    public interface Handler {
        void handle(NexusClientEvent event);
    }

    /** 注册句柄：关闭即注销。 */
    public static final class Registration implements AutoCloseable {
        private final EventService service;
        private final String type;
        private final Object token;
        private final Handler handler;
        private volatile boolean closed;

        private Registration(final EventService service, final String type,
                             final Object token, final Handler handler) {
            this.service = service;
            this.type = type;
            this.token = token;
            this.handler = handler;
        }

        public String type() {
            return this.type;
        }

        @Override
        public void close() {
            this.closed = true;
            this.service.remove(this.type, this);
        }
    }

    private final NexusManager manager;
    private final ConcurrentHashMap<String, List<Registration>> handlers = new ConcurrentHashMap<>();
    private final LongAdder received = new LongAdder();
    private final LongAdder dispatched = new LongAdder();
    private final LongAdder failures = new LongAdder();
    // Mili start - fix（S-31）：处理器在网络线程同步执行，慢处理器会直接拖慢网络处理；
    // 记录耗时与慢处理器告警（不改变同步语义）。
    private final LongAdder handlerNanos = new LongAdder();
    private final LongAdder slowHandlers = new LongAdder();
    /** 单次处理器调用超过该时长记一次慢处理器告警。 */
    private static final long SLOW_HANDLER_NANOS = 16_000_000L;

    public EventService(final NexusManager manager) {
        this.manager = manager;
    }

    public boolean isRunning() {
        return this.manager != null && this.manager.isEnabled();
    }

    /**
     * 注册一个事件处理器。
     *
     * @param type  事件类型名（大小写敏感）
     * @param token 宿主标识，用于批量注销；可为 {@code null}
     */
    public Registration register(final String type, final Object token, final Handler handler) {
        if (type == null || type.isEmpty() || handler == null) {
            throw new IllegalArgumentException("type and handler must not be empty/null");
        }
        final Registration registration = new Registration(this, type, token, handler);
        this.handlers.computeIfAbsent(type, key -> new CopyOnWriteArrayList<>()).add(registration);
        return registration;
    }

    /** 便捷重载：无宿主 token。 */
    public Registration register(final String type, final Handler handler) {
        return register(type, null, handler);
    }

    /** 按宿主 token 注销其全部处理器。 */
    public void unregisterAll(final Object token) {
        if (token == null) {
            return;
        }
        for (final List<Registration> registrations : this.handlers.values()) {
            // Mili start - fix（S-30）：批量注销同时标记 closed，避免派发快照仍调用已注销 handler
            registrations.removeIf(registration -> {
                if (registration.token == token) {
                    registration.closed = true;
                    return true;
                }
                return false;
            });
        }
    }

    private void remove(final String type, final Registration registration) {
        final List<Registration> registrations = this.handlers.get(type);
        if (registrations != null) {
            registrations.remove(registration);
        }
    }

    /** 处理一条入站事件（由管理器调用）。 */
    public void handleInbound(final NexusSession sender, final byte[] payload) {
        if (!isRunning()) {
            sender.sendError(HandshakeMessages.ErrorCode.FORBIDDEN, "event service disabled");
            return;
        }
        // Mili start - fix: 兑现 SECURITY.md「模块级开关关闭即拒绝」；改造前 eventEnabled 无消费方
        if (!NexusConfig.eventEnabled) {
            sender.sendError(HandshakeMessages.ErrorCode.FORBIDDEN,
                    "event service disabled by configuration");
            return;
        }
        if (!sender.hasCapability(CapabilitySet.EVENT)) {
            sender.sendError(HandshakeMessages.ErrorCode.FORBIDDEN,
                    "event capability not negotiated");
            return;
        }
        final EventMessages.ClientEvent event;
        try {
            event = EventMessages.ClientEvent.decode(payload);
        } catch (final Throwable t) {
            sender.sendError(HandshakeMessages.ErrorCode.INVALID_REQUEST, "bad client event");
            return;
        }
        this.received.increment();
        final List<Registration> registrations = this.handlers.get(event.type());
        if (registrations != null) {
            for (final Registration registration : registrations) {
                if (registration.closed) {
                    continue;
                }
                // Mili start - fix：每个 handler 独立 data 副本，避免处理器间共享可变数组
                final byte[] isolated = event.data() == null ? null : event.data().clone();
                final NexusClientEvent view = new NexusClientEvent(sender.playerId(), sender.playerName(),
                        event.type(), event.flags(), isolated);
                final long start = System.nanoTime();
                try {
                    registration.handler.handle(view);
                    this.dispatched.increment();
                } catch (final Throwable t) {
                    this.failures.increment();
                    LOGGER.debug("[Nexus][Event] handler for '{}' failed: {}", event.type(), t.toString());
                } finally {
                    final long elapsed = System.nanoTime() - start;
                    this.handlerNanos.add(elapsed);
                    if (elapsed >= SLOW_HANDLER_NANOS) {
                        this.slowHandlers.increment();
                        LOGGER.warn("[Nexus][Event] slow handler for '{}' took {} ms on network thread",
                                event.type(), elapsed / 1_000_000L);
                    }
                }
            }
        }
        if ((event.flags() & EventMessages.FLAG_REPLY_REQUESTED) != 0) {
            sender.send(fun.bm.mili.nexus.protocol.WireType.EVENT_RECEIPT,
                    new EventMessages.EventReceipt(event.type(), 0, "received").encode());
        }
    }

    public int handlerCount() {
        int total = 0;
        for (final List<Registration> registrations : this.handlers.values()) {
            total += registrations.size();
        }
        return total;
    }

    public String diagnostics() {
        return String.format("handlers=%d received=%d dispatched=%d failures=%d slow=%d avgHandlerNanos=%d",
                handlerCount(), this.received.sum(), this.dispatched.sum(), this.failures.sum(),
                this.slowHandlers.sum(),
                this.dispatched.sum() == 0 ? 0 : this.handlerNanos.sum() / Math.max(1, this.dispatched.sum()));
    }

    public void shutdown() {
        this.handlers.clear();
    }
}
