package fun.bm.mili.api.content;

import org.jetbrains.annotations.NotNull;

import java.util.Objects;
import java.util.function.Predicate;

/**
 * 内容 tick 的注册参数（Mili start - fix）。
 *
 * @param contentId     内容 id，须与 {@link ContentRegistry} 中发布的权威 id 一致
 * @param periodTicks   tick 周期（以游戏刻为单位，最小 1）；超预算顺延不改变周期语义
 * @param budgetMillis  单轮单条目执行预算（毫秒，0 表示使用服务端默认值）
 * @param handler        tick 处理器
 * @param matcher       位置匹配谓词：只有返回 {@code true} 的已追踪位置才会真正调用
 *                      处理器。用于「植物一类」内容被替换/破坏后自动停止 tick，
 *                      而无需插件自己先 untrack。默认恒真（对所有追踪位置执行）。
 */
public record ContentTickRegistration(@NotNull String contentId,
                                      long periodTicks,
                                      long budgetMillis,
                                      @NotNull ContentTickHandler handler,
                                      @NotNull Predicate<ContentTickContext> matcher) {

    /** 默认单条目预算（毫秒），注册声明为 0 时使用。 */
    public static final long DEFAULT_BUDGET_MILLIS = 2L;

    /**
     * 兼容重载：不声明匹配谓词时对所有已追踪位置执行。
     */
    public ContentTickRegistration(@NotNull final String contentId,
                                   final long periodTicks,
                                   final long budgetMillis,
                                   @NotNull final ContentTickHandler handler) {
        this(contentId, periodTicks, budgetMillis, handler, ctx -> true);
    }

    public ContentTickRegistration {
        Objects.requireNonNull(contentId, "contentId");
        if (contentId.isBlank()) throw new IllegalArgumentException("contentId must not be blank");
        if (periodTicks < 1) throw new IllegalArgumentException("periodTicks must be >= 1");
        if (budgetMillis < 0) throw new IllegalArgumentException("budgetMillis must be >= 0");
        Objects.requireNonNull(handler, "handler");
        Objects.requireNonNull(matcher, "matcher");
    }

    /** 实际生效的单条目预算。 */
    public long effectiveBudgetMillis() {
        return this.budgetMillis == 0 ? DEFAULT_BUDGET_MILLIS : this.budgetMillis;
    }

    /**
     * 判断某个已追踪位置当前是否仍属于本内容。
     *
     * <p>谓词抛出的异常按「不匹配」处理，避免单个病态谓词让区域 tick 线程反复失败；
     * 引擎在调用前已确认区块加载。</p>
     */
    public boolean matches(@NotNull final ContentTickContext context) {
        Objects.requireNonNull(context, "context");
        try {
            return this.matcher.test(context);
        } catch (final Throwable t) {
            return false;
        }
    }
}
