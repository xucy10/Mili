package fun.bm.mili.api;

import org.bukkit.World;
import org.jetbrains.annotations.NotNull;

/**
 * 区块调度任务的执行上下文。
 *
 * <p>与 {@link EntityTaskContext} 不同，本上下文只描述「任务被投到哪个区块所属区域」，
 * 不提供实体句柄，也不提供挂起等待能力。任务体应当把这里的世界与区块坐标当作只读信息，
 * 并只在当前区域线程内访问世界状态；异步路径上不会收到本上下文。</p>
 *
 * <p>Mili start - fix（统一管理与区块调度开放）：新增类型。</p>
 */
public final class BlockTaskContext {

    private final World world;
    private final int chunkX;
    private final int chunkZ;

    public BlockTaskContext(@NotNull final World world, final int chunkX, final int chunkZ) {
        this.world = world;
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
    }

    /** 任务所属世界（由调度器在投递时解析，保证已加载）。 */
    @NotNull
    public World world() {
        return this.world;
    }

    /** 区块 X 坐标（区块格，非方块坐标）。 */
    public int chunkX() {
        return this.chunkX;
    }

    /** 区块 Z 坐标（区块格，非方块坐标）。 */
    public int chunkZ() {
        return this.chunkZ;
    }

    @Override
    public String toString() {
        return "BlockTaskContext{world=" + this.world.getName()
                + ", chunkX=" + this.chunkX + ", chunkZ=" + this.chunkZ + '}';
    }
}
