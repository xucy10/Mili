package fun.bm.mili.api.content;

import org.jetbrains.annotations.NotNull;

/**
 * 内容时间刻登记入口（Mili start - fix）。
 *
 * <p>通过 {@code Mili.scheduler().contentTicking()} 获取；未装配时返回静默丢弃的
 * {@link #NOOP}。注册必须能归因到已注册且可调度的插件身份，登记句柄与内容实例都会
 * 随插件禁用而自动清理。</p>
 */
public interface ContentTickRegistry {

    /** 静默丢弃的占位实现。 */
    ContentTickRegistry NOOP = new ContentTickRegistry() {
        @Override
        public @NotNull ContentTickHandle register(@NotNull final ContentTickRegistration registration) {
            return ContentTickHandle.NOOP;
        }

        @Override
        public int registrationCount() {
            return 0;
        }
    };

    /**
     * 注册一个内容 tick 模板。
         *
     * @throws org.bukkit.SecurityException 身份不可调度或功能未启用
     */
    @NotNull
    ContentTickHandle register(@NotNull ContentTickRegistration registration);

    /** 当前已注册的模板数量（含未 track 实例者）。 */
    int registrationCount();
}
