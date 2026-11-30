package fun.bm.mili.nexus.server;

import java.util.concurrent.atomic.LongAdder;

/**
 * Nexus 全局指标 —— 全部使用 {@link LongAdder}，可在网络线程与区域线程间无锁累加。
 *
 * <p>只统计事实（帧数、字节数、拒绝原因），不采样玩家身份以外的敏感数据。
 */
public final class NexusMetrics {

    /** 不可变快照。 */
    public record Snapshot(long framesIn, long framesOut, long bytesIn, long bytesOut,
                           long framesDropped, long handshakes, long handshakeRejections,
                           long protocolErrors, long rateLimited, long sessionsCreated,
                           long sessionsClosed, long incompleteHighWater,
                           long computeSubmits, long computeCacheHits, long computeBusy,
                           long computeTimeouts, long chunkPrefetches, long chunkGenerated,
                           long chunkAcks, long mediaCommands, long mediaBroadcasts,
                           long mediaMissingResources) {
    }

    private final LongAdder framesIn = new LongAdder();
    private final LongAdder framesOut = new LongAdder();
    private final LongAdder bytesIn = new LongAdder();
    private final LongAdder bytesOut = new LongAdder();
    private final LongAdder framesDropped = new LongAdder();
    private final LongAdder handshakes = new LongAdder();
    private final LongAdder handshakeRejections = new LongAdder();
    private final LongAdder protocolErrors = new LongAdder();
    private final LongAdder rateLimited = new LongAdder();
    private final LongAdder sessionsCreated = new LongAdder();
    private final LongAdder sessionsClosed = new LongAdder();
    private final LongAdder incompleteHighWater = new LongAdder();

    private final LongAdder computeSubmits = new LongAdder();
    private final LongAdder computeCacheHits = new LongAdder();
    private final LongAdder computeBusy = new LongAdder();
    private final LongAdder computeTimeouts = new LongAdder();

    private final LongAdder chunkPrefetches = new LongAdder();
    private final LongAdder chunkGenerated = new LongAdder();
    private final LongAdder chunkAcks = new LongAdder();

    private final LongAdder mediaCommands = new LongAdder();
    private final LongAdder mediaBroadcasts = new LongAdder();
    private final LongAdder mediaMissingResources = new LongAdder();

    public void recordFrameIn(final int bytes) {
        this.framesIn.increment();
        this.bytesIn.add(Math.max(0, bytes));
    }

    public void recordFrameOut(final int bytes) {
        this.framesOut.increment();
        this.bytesOut.add(Math.max(0, bytes));
    }

    public void recordFrameDropped() {
        this.framesDropped.increment();
    }

    public void recordHandshake() {
        this.handshakes.increment();
    }

    public void recordHandshakeRejected() {
        this.handshakeRejections.increment();
    }

    public void recordProtocolError() {
        this.protocolErrors.increment();
    }

    public void recordRateLimited() {
        this.rateLimited.increment();
    }

    public void recordSessionCreated() {
        this.sessionsCreated.increment();
    }

    public void recordSessionClosed() {
        this.sessionsClosed.increment();
    }

    public void recordIncompleteHighWater(final long value) {
        if (value > this.incompleteHighWater.sum()) {
            this.incompleteHighWater.reset();
            this.incompleteHighWater.add(value);
        }
    }

    public void recordComputeSubmit() {
        this.computeSubmits.increment();
    }

    public void recordComputeCacheHit() {
        this.computeCacheHits.increment();
    }

    public void recordComputeBusy() {
        this.computeBusy.increment();
    }

    public void recordComputeTimeout() {
        this.computeTimeouts.increment();
    }

    public void recordChunkPrefetch() {
        this.chunkPrefetches.increment();
    }

    public void recordChunkGenerated() {
        this.chunkGenerated.increment();
    }

    public void recordChunkAck() {
        this.chunkAcks.increment();
    }

    public void recordMediaCommand() {
        this.mediaCommands.increment();
    }

    public void recordMediaBroadcast() {
        this.mediaBroadcasts.increment();
    }

    public void recordMediaMissingResource() {
        this.mediaMissingResources.increment();
    }

    public Snapshot snapshot() {
        return new Snapshot(this.framesIn.sum(), this.framesOut.sum(), this.bytesIn.sum(),
                this.bytesOut.sum(), this.framesDropped.sum(), this.handshakes.sum(),
                this.handshakeRejections.sum(), this.protocolErrors.sum(), this.rateLimited.sum(),
                this.sessionsCreated.sum(), this.sessionsClosed.sum(), this.incompleteHighWater.sum(),
                this.computeSubmits.sum(), this.computeCacheHits.sum(), this.computeBusy.sum(),
                this.computeTimeouts.sum(), this.chunkPrefetches.sum(), this.chunkGenerated.sum(),
                this.chunkAcks.sum(), this.mediaCommands.sum(), this.mediaBroadcasts.sum(),
                this.mediaMissingResources.sum());
    }

    /** 单行紧凑摘要，供诊断命令与周期日志使用。 */
    public String summary() {
        final Snapshot s = snapshot();
        return String.format(
                "framesIn=%d framesOut=%d bytesIn=%d bytesOut=%d dropped=%d handshakes=%d rejected=%d "
                        + "protoErrors=%d rateLimited=%d sessions=%d/%d incompletePeak=%d "
                        + "compute[submits=%d hits=%d busy=%d timeouts=%d] "
                        + "chunk[prefetches=%d generated=%d acks=%d] "
                        + "media[commands=%d broadcasts=%d missing=%d]",
                s.framesIn(), s.framesOut(), s.bytesIn(), s.bytesOut(), s.framesDropped(),
                s.handshakes(), s.handshakeRejections(), s.protocolErrors(), s.rateLimited(),
                s.sessionsCreated(), s.sessionsClosed(), s.incompleteHighWater(),
                s.computeSubmits(), s.computeCacheHits(), s.computeBusy(), s.computeTimeouts(),
                s.chunkPrefetches(), s.chunkGenerated(), s.chunkAcks(),
                s.mediaCommands(), s.mediaBroadcasts(), s.mediaMissingResources());
    }
}
