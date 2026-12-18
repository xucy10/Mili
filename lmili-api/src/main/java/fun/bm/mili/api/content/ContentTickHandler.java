package fun.bm.mili.api.content;

import org.jetbrains.annotations.NotNull;

/**
 * 内容时间刻处理器（Mili start - fix：新增内容享有 LMili 专有调度与派发的回调面）。
 *
 * <p>处理器在内容所在区域的 tick 上下文执行，可以安全读取该区域的世界状态。
 * 单轮执行受注册时声明的预算约束；插件应把每次 tick 设计成幂等的状态推进，
 * 因为超预算条目会被顺延，不能假设「每周期必然执行」。</p>
 */
@FunctionalInterface
public interface ContentTickHandler {

    /**
     * 执行一次内容 tick。
     *
     * @param context 本次 tick 的位置与内容上下文
     * @throws ContentOrphanedException 内容失去有效载体（区块/世界卸载或已被移除）
     */
    void tick(@NotNull ContentTickContext context) throws ContentOrphanedException;
}
