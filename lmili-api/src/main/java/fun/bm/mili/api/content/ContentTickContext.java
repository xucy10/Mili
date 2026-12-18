package fun.bm.mili.api.content;

import org.bukkit.World;
import org.jetbrains.annotations.NotNull;

/**
 * 内容 tick 的执行上下文（Mili start - fix）。
 *
 * <p>只读：描述本次到期的内容位置与内容 id。任务体内不要缓存位置引用，
 * 位置的有效性由处理器通过 {@link ContentOrphanedException} 表达。</p>
 */
public final class ContentTickContext {

    private final World world;
    private final int x;
    private final int y;
    private final int z;
    private final String contentId;

    public ContentTickContext(@NotNull final World world, final int x, final int y, final int z,
                              @NotNull final String contentId) {
        this.world = world;
        this.x = x;
        this.y = y;
        this.z = z;
        this.contentId = contentId;
    }

    @NotNull
    public World world() {
        return this.world;
    }

    public int x() {
        return this.x;
    }

    public int y() {
        return this.y;
    }

    public int z() {
        return this.z;
    }

    @NotNull
    public String contentId() {
        return this.contentId;
    }

    @Override
    public String toString() {
        return "ContentTickContext{contentId=" + this.contentId
                + ", world=" + this.world.getName()
                + ", pos=(" + this.x + ',' + this.y + ',' + this.z + ")}";
    }
}
