package fun.bm.mili.nexus.media;

import fun.bm.mili.nexus.protocol.ProtocolException;

/**
 * 媒体作用域。
 *
 * <p>{@link #SELF} 只发给发起者；{@link #WORLD} 发给同维度全部 Nexus 会话；
 * {@link #REGION} 发给以发起者为圆心、给定 chunk 半径内的会话。
 */
public enum MediaScope {

    SELF(0),
    WORLD(1),
    REGION(2);

    private final int id;

    MediaScope(final int id) {
        this.id = id;
    }

    public int id() {
        return this.id;
    }

    public static MediaScope fromId(final int id) {
        for (final MediaScope scope : values()) {
            if (scope.id == id) {
                return scope;
            }
        }
        throw new ProtocolException("unknown media scope: " + id);
    }
}
