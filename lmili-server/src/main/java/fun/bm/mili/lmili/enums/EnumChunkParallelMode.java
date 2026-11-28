package fun.bm.mili.lmili.enums;

/**
 * Region 内 chunk tick 的并行模式 —— LMili 两种产品身份的切换点。
 *
 * <ul>
 *   <li>{@link #PARALLEL}：region 内 chunk 切 slice 并行，吞吐优先。
 *       跨 chunk 的 tick 时序不再与 Folia 原版严格一致，红石/时序敏感的服务器
 *       应改用 {@link #SERIAL}。</li>
 *   <li>{@link #SERIAL}：region 内所有 chunk 严格串行，与 Folia 原版 tick 语义一致。
 *       仍保留共享 worker 池、工作窃取与虚拟线程的调度收益
 *       （即"更省线程的 Folia"）。</li>
 * </ul>
 *
 * <p>两种模式都不改变"region 之间并行"的 Folia 语义；差异只在 region 内部。
 * 配置项：{@code lmili_config.toml → experiment.region_tick_pool.chunk-parallel-mode}，
 * 运行时热重载生效（每次 dispatch 都会读取当前值）。</p>
 */
public enum EnumChunkParallelMode {
    PARALLEL,
    SERIAL
}
