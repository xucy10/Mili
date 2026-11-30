package fun.bm.mili.lmili.config.flags;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;

/**
 * Mili start - fix: 增加取值约束声明，让配置错误能被"自动识别 + 友好提示 + 自愈"，
 * 而不是把压力全推给用户去读堆栈。
 *
 * <p>约束是<b>可选</b>的：不声明 range/choices 时行为与旧版本完全一致（向后兼容）。
 */
@Retention(RetentionPolicy.RUNTIME)
public @interface ConfigInfo {
    String name();

    String[] directory() default {};

    String comments() default "";

    boolean allowAutoReset() default true;

    /**
     * Mili start - fix: 数值取值范围 {@code {min, max}}（含端点）。
     *
     * <p>长度 0 表示不限制；长度 2 表示 {@code [min, max]}。适用于 {@code int} /
     * {@code long} / {@code double} / {@code float</code> 字段。超界值会被自动改回
     * 默认值并记录一条可读的诊断（而不是让它在运行期表现为"神秘变慢/失效"）。</p>
     */
    double[] range() default {};

    /**
     * Mili start - fix: 允许的字符串取值（大小写不敏感比较）。
     *
     * <p>长度 0 表示不限制。用于开关式/模式式字符串字段，避免用户手写
     * {@code "ture"} 这类拼写错误后无人察觉。</p>
     */
    String[] choices() default {};
}
