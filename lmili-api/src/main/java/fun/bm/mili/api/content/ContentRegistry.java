package fun.bm.mili.api.content;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;

/**
 * 内容登记入口（Mili start - fix：新增内容获得 LMili 专有调度、派发与注册表下发的前提）。
 *
 * <p>未登记的自定义内容不参与 LMili 的内容时间刻，也不会出现在权威注册表中。
 * 登记与注销必须以插件身份记账：登记条目会随插件禁用而被自动清理。</p>
 */
public interface ContentRegistry {

    /** 静默丢弃的占位实现（功能关闭或未装配时返回）。 */
    ContentRegistry NOOP = new ContentRegistry() {
        @Override
        public void register(@NotNull final ContentDescriptor descriptor) {
        }

        @Override
        public boolean unregister(@NotNull final String id) {
            return false;
        }

        @Override
        public @NotNull Collection<ContentDescriptor> entries() {
            return java.util.List.of();
        }

        @Override
        public @Nullable ContentDescriptor findById(@NotNull final String id) {
            return null;
        }
    };

    /**
     * 登记一条内容。同一 id 重复登记视为覆盖并计审计，不抛异常。
     *
     * @throws org.bukkit.SecurityException 当前调用者无法归属到可调度的插件身份
     */
    void register(@NotNull ContentDescriptor descriptor);

    /**
     * 注销指定 id 的内容条目。
     *
     * @return 是否确实移除了一条既有条目
     */
    boolean unregister(@NotNull String id);

    /** 当前全部已登记条目（只读视图）。 */
    @NotNull
    Collection<ContentDescriptor> entries();

    /** 按权威 id 精确查找。 */
    @Nullable
    ContentDescriptor findById(@NotNull String id);
}
