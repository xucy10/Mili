package fun.bm.mili.lmili.thread.regiontick;

/**
 * 实体 tick 跨 tick 轮转窗口（rolling rollout window）。
 *
 * <p><b>要解决的问题</b>：单个 region 内实体高度集中时，一 tick 之内串行 tick 完所有实体
 * 会让该 region 的 tick 耗时（进而全服 mspt 峰值）随实体数线性飙升；而旧的
 * 「硬预算 + 直接跳出」做法会丢掉本 tick 剩余实体且没有续跑位置，下一 tick 又从队首开始，
 * 队尾实体被反复跳过 —— 峰值被压平了，但行为不稳定、不公平。</p>
 *
 * <p><b>本窗口的做法</b>：只记录「上一轮 tick 到的最后一个实体 id」（锚点），下一 tick 从
 * 锚点之后继续推进。走完一整圈后清空锚点回到普通路径。因为锚点按实体身份定位而非数组下标，
 * 实体被移除 / 新增导致列表漂移时不会错位：锚点失效即从头开始。</p>
 *
 * <p><b>线程</b>：与 {@link EntityPriorityScheduler} 一样，实例归属于单个 region，
 * 只在该 region 的 tick 线程上访问，不做同步。</p>
 *
 * <p><b>无 MC 依赖</b>：只操作实体 id 数组，便于单测（见 {@code RolloutWindowTest}）。</p>
 */
public final class RolloutWindow {

    /** 是否处于轮转状态（上一 tick 因预算耗尽而暂停）。 */
    private boolean active;

    /** 上一 tick 最后成功 tick 的实体 id；{@code 0} 表示无锚点。 */
    private long anchorId;

    public boolean isActive() {
        return this.active;
    }

    public long anchorId() {
        return this.anchorId;
    }

    /**
     * 记录一次「因预算暂停」——下一 tick 从锚点之后继续。
     *
     * @param anchorId 本轮最后成功 tick 的实体 id
     */
    public void pause(final long anchorId) {
        this.active = true;
        this.anchorId = anchorId;
    }

    /**
     * 标记走完一整圈 —— 回到普通（非轮转）路径。
     *
     * <p>同时清空锚点：新一轮从队首开始，新加入的实体立即参与调度。</p>
     */
    public void complete() {
        this.active = false;
        this.anchorId = 0L;
    }

    /**
     * 在快照中定位本轮起始下标 —— 锚点之后的第一个实体。
     *
     * <ul>
     *   <li>未激活（非轮转）：返回 {@code 0}</li>
     *   <li>锚点命中且不是最后一个：返回命中下标 + 1</li>
     *   <li>锚点是最后一个 / 未命中（实体已移除或顺序变化）：返回 {@code 0}（回卷到队首）</li>
     * </ul>
     *
     * @param ids  与快照同序的实体 id 数组
     * @param size 有效长度（≤ {@code ids.length}）
     * @return 本轮起始下标，范围 {@code [0, size)}（{@code size == 0} 时返回 0）
     */
    public int locateStart(final long[] ids, final int size) {
        if (!this.active || size <= 0) {
            return 0;
        }
        final long anchor = this.anchorId;
        for (int i = 0; i < size; i++) {
            if (ids[i] == anchor) {
                return i + 1 < size ? i + 1 : 0;
            }
        }
        // 锚点失效（实体已销毁 / 顺序漂移）—— 从头开始，避免卡死
        return 0;
    }
}
