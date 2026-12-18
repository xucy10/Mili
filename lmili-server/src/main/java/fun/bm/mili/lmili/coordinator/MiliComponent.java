package fun.bm.mili.lmili.coordinator;

import java.util.Collections;
import java.util.Set;

/**
 * 协调器组件契约 —— 任何希望纳入 LMili 统一生命周期的子系统都实现本接口。
 *
 * <p>相比旧的 {@code RuntimeModule}，本契约新增了：
 * <ul>
 *   <li><b>依赖声明</b>（{@link #dependencies()}）—— 协调器按拓扑序启动，逆序停止；</li>
 *   <li><b>能力声明</b>（{@link #provides()} / {@link #requires()}）—— 组件可向其它组件
 *       暴露能力，也可声明启动前置能力，由协调器做<b>强交互</b>装配：</li>
 *   <li><b>失败隔离</b>—— 组件 {@link #onStart} 抛异常时，仅该组件标记 FAILED，
 *       其它组件继续运行（不拖垮整个 server）。</li>
 * </ul>
 *
 * <p><b>线程模型</b>：{@link #onStart} / {@link #onStop} 由协调器在<b>单个</b>控制线程上
 * 串行调用（一次只调一个组件），因此实现内部无需再为"启动顺序"做同步；
 * 但组件若要启动后台线程/任务，<b>必须</b>自行保证线程安全。
 *
 * @since 26.2-R0.2
 */
public interface MiliComponent {

    /**
     * 组件唯一标识（全局唯一）。
     *
     * <p>约定用小写短横线，如 {@code "scheduler"}、{@code "olinear-io"}。
     */
    String id();

    /**
     * 本组件依赖的其它组件 id 集合。
     *
     * <p>协调器按依赖拓扑序启动；停止时按<b>逆序</b>（被依赖者先停）。
     * 依赖了不存在的组件 id 时，该组件启动失败（记入 FAILED）并记录原因。
     */
    default Set<String> dependencies() {
        return Collections.emptySet();
    }

    /**
     * 本组件在启动前<b>必须</b>已就绪的能力标识集合。
     *
     * <p>能力由 {@link #provides()} 声明。协调器在启动本组件前检查这些能力是否已注册，
     * 缺失则启动失败（fail-fast，避免组件在缺依赖的半初始化状态下运行）。
     */
    default Set<String> requires() {
        return Collections.emptySet();
    }

    /**
     * 本组件向其它组件<b>提供</b>的能力标识集合。
     *
     * <p>能力实例通过 {@link CoordinatorContext#provide(String, Object)} 注册。
     */
    default Set<String> provides() {
        return Collections.emptySet();
    }

    /**
     * 启动回调。此处抛异常 ⇒ 该组件标记 FAILED，其余组件不受影响。
     *
     * @param ctx 协调器上下文（用于提供能力、发布事件）
     * @throws Exception 启动失败
     */
    void onStart(CoordinatorContext ctx) throws Exception;

    /**
     * 启动失败回滚回调（默认空实现，Mili start - fix：S-18）。
     *
     * <p>{@link #onStart} 一旦抛异常，可能已经创建了部分资源（线程池、句柄、注册项等）。
     * 协调器在把组件标记为 FAILED 之前会调用本方法，给实现一个明确的清理机会。</p>
     *
     * <p>实现必须<b>幂等</b>；本方法抛出的异常会被协调器捕获并记录，不会影响其它组件。
     * 若 {@link #onStart} 自己已保证「失败即回滚」，可以不实现本方法。</p>
     */
    default void onRollback(CoordinatorContext ctx) {
    }

    /**
     * 停止回调（默认空实现）。
     *
     * <p>实现必须<b>幂等</b>且<b>不抛异常</b>（异常由协调器捕获并记录）。
     */
    default void onStop(CoordinatorContext ctx) {
    }

    /**
     * 组件健康描述（可选，用于面板与 API 展示）。
     *
     * @return 健康描述字符串；无则返回 {@code null}
     */
    default String healthDetail() {
        return null;
    }
}
