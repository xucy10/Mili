package fun.bm.mili.nexus.compute;

import com.github.luben.zstd.Zstd;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 计算任务白名单注册表 —— 唯一允许被远程请求的任务集合。
 *
 * <p>内置任务都是确定性的纯函数，适合作为共享计算服务：
 * <ul>
 *   <li>{@code nexus.compute.sha256-hex}：SHA-256 十六进制摘要；</li>
 *   <li>{@code nexus.compute.fnv1a-64-hex}：FNV-1a 64 位哈希；</li>
 *   <li>{@code nexus.compute.zstd-compress}：Zstd 压缩（真实 CPU 开销任务）。</li>
 * </ul>
 */
public final class ComputeTaskRegistry {

    private final Map<String, ComputeTask> tasks;

    private ComputeTaskRegistry(final Map<String, ComputeTask> tasks) {
        this.tasks = Collections.unmodifiableMap(tasks);
    }

    /** 建立只含内置任务的白名单。 */
    public static ComputeTaskRegistry withBuiltins() {
        final Map<String, ComputeTask> map = new LinkedHashMap<>();
        register(map, new Sha256HexTask());
        register(map, new Fnv1aTask());
        register(map, new ZstdCompressTask());
        return new ComputeTaskRegistry(map);
    }

    private static void register(final Map<String, ComputeTask> map, final ComputeTask task) {
        map.put(task.id(), task);
    }

    public Optional<ComputeTask> find(final String id) {
        return Optional.ofNullable(this.tasks.get(id));
    }

    public Collection<ComputeTask> all() {
        return this.tasks.values();
    }

    public int size() {
        return this.tasks.size();
    }

    // ── 内置任务 ─────────────────────────────────────────────

    /** SHA-256 摘要（十六进制小写）。 */
    public static final class Sha256HexTask implements ComputeTask {
        @Override
        public String id() {
            return "nexus.compute.sha256-hex";
        }

        @Override
        public int implVersion() {
            return 1;
        }

        @Override
        public Visibility visibility() {
            return Visibility.GLOBAL;
        }

        @Override
        public byte[] execute(final byte[] input) throws NoSuchAlgorithmException {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            final byte[] hash = digest.digest(input);
            final StringBuilder hex = new StringBuilder(hash.length * 2);
            for (final byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString().getBytes(StandardCharsets.US_ASCII);
        }
    }

    /** FNV-1a 64 位哈希（十六进制小写）。 */
    public static final class Fnv1aTask implements ComputeTask {
        private static final long OFFSET_BASIS = 0xcbf29ce484222325L;
        private static final long PRIME = 0x100000001b3L;

        @Override
        public String id() {
            return "nexus.compute.fnv1a-64-hex";
        }

        @Override
        public int implVersion() {
            return 1;
        }

        @Override
        public Visibility visibility() {
            return Visibility.GLOBAL;
        }

        @Override
        public byte[] execute(final byte[] input) {
            long hash = OFFSET_BASIS;
            for (final byte b : input) {
                hash ^= (b & 0xFFL);
                hash *= PRIME;
            }
            return Long.toHexString(hash).getBytes(StandardCharsets.US_ASCII);
        }
    }

    /** Zstd 压缩（level 3）。 */
    public static final class ZstdCompressTask implements ComputeTask {
        @Override
        public String id() {
            return "nexus.compute.zstd-compress";
        }

        @Override
        public int implVersion() {
            return 1;
        }

        @Override
        public Visibility visibility() {
            return Visibility.GLOBAL;
        }

        @Override
        public int maxInputBytes() {
            return 64 * 1024;
        }

        @Override
        public byte[] execute(final byte[] input) {
            return Zstd.compress(input, 3);
        }
    }
}
