package fun.bm.mili.lmili.thread.runtime.conflict;

/**
 * ParallelConflictDetector 单例 holder —— P2 冲突检测的装配点。
 *
 * <p><b>填补的缺口</b>：{@link ParallelConflictDetector} 此前从未被构造
 * （唯一入口 {@link #fromSystemProperty()} 无调用点）。现在由本 holder 在类加载时
 * 创建并供真实信号源喂入：</p>
 * <ul>
 *   <li>{@code RegionTickContext.arriveSlice/failSlice} 的迟到完成（LATE_GENERATION）；</li>
 *   <li>{@code ChunkTickDispatcher} 的 tick 超时（LATE_GENERATION —— 超时意味着
 *       下一 generation 可能与当前工作重叠）；</li>
 *   <li>{@code RegionTickWorker} 的 slice 丢弃（SHARED_OBJECT_ACCESS —— 队列争用）。</li>
 * </ul>
 *
 * <p><b>语义</b>：检测是<b>被动记录</b>（LongAdder + 有界事件环），不改变任何 tick 行为；
 * 报告经 {@link #generateReport()} 供 {@code /lmili debug} 与基准测试消费。</p>
 */
public final class ConflictDetectorHolder {

    private static final ParallelConflictDetector INSTANCE = new ParallelConflictDetector(true);

    private ConflictDetectorHolder() {}

    public static ParallelConflictDetector get() {
        return INSTANCE;
    }
}
