package fun.bm.mili.api.content;

import fun.bm.mili.api.CancellableTask;
import org.bukkit.World;
import org.jetbrains.annotations.NotNull;

/**
 * 内容 tick 注册句柄（Mili start - fix）。
 *
 * <p>除取消能力外，句柄同时是内容实例的生命周期入口：插件在放置内容时调用
 * {@link #track}，在移除内容时调用 {@link #untrack}。只有被 track 的位置才会收到
 * 到期 tick；未被 track 的注册只是一个待命模板。</p>
 */
public interface ContentTickHandle extends CancellableTask {

    /**
     * 空句柄：用于 {@link ContentTickRegistry#NOOP} —— track/untrack/cancel 均静默无效，
     * 计数恒为 0，保持"未装配即静默丢弃"的语义。
     */
    @NotNull
    ContentTickHandle NOOP = new ContentTickHandle() {
        @Override
        public @NotNull String contentId() { return ""; }

        @Override
        public void track(@NotNull final World world, final int x, final int y, final int z) {}

        @Override
        public void untrack(@NotNull final World world, final int x, final int y, final int z) {}

        @Override
        public int trackedCount() { return 0; }

        @Override
        public boolean cancel() { return false; }

        @Override
        public boolean isCancelled() { return true; }

        @Override
        public boolean isDone() { return true; }
    };

    /** 注册内容 id（与注册参数一致）。 */
    @NotNull
    String contentId();

    /** 登记一个内容实例位置，使其参与到期 tick。 */
    void track(@NotNull World world, int x, int y, int z);

    /** 注销一个内容实例位置。 */
    void untrack(@NotNull World world, int x, int y, int z);

    /** 当前被追踪的实例数量（诊断用）。 */
    int trackedCount();
}
