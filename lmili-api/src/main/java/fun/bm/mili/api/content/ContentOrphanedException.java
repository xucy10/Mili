package fun.bm.mili.api.content;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 内容条目失去有效载体时抛出（Mili start - fix：内容 tick 的孤儿语义，对齐实体侧约定）。
 *
 * <p>典型场景：内容所在区块被卸载、世界被卸载，或内容方块已被移除。异常是受检的，
 * 处理器必须在回调内先取用上下文、再捕获本异常；{@link ContentTickHandler#tick} 声明了
 * 本异常，因此可以直接 catch。</p>
 */
public final class ContentOrphanedException extends Exception {

    private static final long serialVersionUID = 1L;

    public enum Reason {
        /** 区块已卸载。 */
        CHUNK_UNLOADED,
        /** 世界已卸载。 */
        WORLD_UNLOADED,
        /** 内容本身已被移除。 */
        REMOVED,
        /** 其它原因。 */
        OTHER
    }

    private final String contentId;
    private final Reason reason;

    public ContentOrphanedException(@NotNull final String contentId, @NotNull final Reason reason) {
        super("content '" + contentId + "' orphaned: " + reason.name());
        this.contentId = contentId;
        this.reason = reason;
    }

    public ContentOrphanedException(@NotNull final String contentId, @NotNull final Reason reason,
                                    @Nullable final Throwable cause) {
        super("content '" + contentId + "' orphaned: " + reason.name(), cause);
        this.contentId = contentId;
        this.reason = reason;
    }

    @NotNull
    public String getContentId() {
        return this.contentId;
    }

    @NotNull
    public Reason getReason() {
        return this.reason;
    }
}
