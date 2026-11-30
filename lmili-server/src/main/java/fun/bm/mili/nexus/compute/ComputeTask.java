package fun.bm.mili.nexus.compute;

/**
 * 白名单计算任务契约。
 *
 * <p>任务只有在 {@link ComputeTaskRegistry} 注册后才能被请求；未注册的 id
 * 一律返回 {@code UNKNOWN_TASK}，不做反射加载、不接受类名，杜绝任意代码执行面。
 */
public interface ComputeTask {

    /** 稳定任务 id（协议可见）。 */
    String id();

    /**
     * 实现版本。算法/语义变更必须 +1 —— 它会进入缓存键，
     * 保证旧结果不会在新实现下被复用。
     */
    int implVersion();

    /** 默认可见域。 */
    Visibility visibility();

    /** 允许的最大输入字节数。 */
    default int maxInputBytes() {
        return 64 * 1024;
    }

    /** 纯函数执行体；抛出异常由引擎转换为 ERROR 结果。 */
    byte[] execute(byte[] input) throws Exception;

    /** 结果可见域。 */
    enum Visibility {
        /** 仅请求者本人可命中。 */
        SELF,
        /** 同一服务端内所有会话共享。 */
        GLOBAL
    }
}
