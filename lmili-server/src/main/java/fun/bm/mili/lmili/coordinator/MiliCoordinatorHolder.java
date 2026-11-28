package fun.bm.mili.lmili.coordinator;

/**
 * 中心协调器单例持有者（double-checked volatile；幂等）。
 *
 * <p>与 {@link fun.bm.mili.lmili.runtime.MiliRuntimeHolder} 同款模式，
 * 保证全 server 只有一个协调器实例。
 */
public final class MiliCoordinatorHolder {

    private static volatile MiliCoordinator INSTANCE;

    private MiliCoordinatorHolder() {
    }

    /** 获取当前实例（未创建返回 null；不创建） */
    public static MiliCoordinator get() {
        return INSTANCE;
    }

    /**
     * 幂等获取或创建（double-checked volatile）。
     *
     * <p>创建后<b>不</b>自动 start —— 组件注册完成后由调用方显式
     * {@link MiliCoordinator#start()}，以便在注册阶段就绪全部依赖。
     */
    public static MiliCoordinator getOrCreate() {
        MiliCoordinator existing = INSTANCE;
        if (existing != null) {
            return existing;
        }
        synchronized (MiliCoordinatorHolder.class) {
            if (INSTANCE == null) {
                INSTANCE = new MiliCoordinator();
            }
            return INSTANCE;
        }
    }

    /** 显式替换（测试隔离用；仅测试调用） */
    public static void setForTest(MiliCoordinator coordinator) {
        INSTANCE = coordinator;
    }

    /** 清空（测试隔离用；仅测试调用） */
    public static void resetForTest() {
        INSTANCE = null;
    }
}
