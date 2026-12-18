package fun.bm.mili.chunk;

/**
 * 区块键打包 —— <b>全服唯一的区块键事实源</b>（Mili start - fix）。
 *
 * <p>约定：{@code x} 占高 32 位、{@code z} 占低 32 位（无符号），即
 * {@code key = ((long) x << 32) | (z & 0xFFFFFFFFL)}。这与 Mojang 的
 * {@code ChunkPos.pack()}（x 低 z 高）<b>顺序相反</b>，跨实现传递时必须显式换算，
 * 不能直接混用。</p>
 *
 * <p>改造前区块键存在两份重复实现（本类与 {@code nexus.chunk.ChunkMessages.ChunkKey}），
 * 语义虽一致，但维护上极易漂移；Nexus 预取链曾出现「位序相反导致 generated 恒为 0」
 * 的记录。现统一到本类，Nexus 侧不再持有独立打包逻辑。</p>
 */
public final class ChunkKey {

    private ChunkKey() {}

    /** 打包 (x, z) 为唯一 long 键。 */
    public static long pack(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    /** 解包出 x（有符号）。 */
    public static int unpackX(long key) {
        return (int) (key >> 32);
    }

    /** 解包出 z（有符号）。 */
    public static int unpackZ(long key) {
        return (int) key;
    }
}
