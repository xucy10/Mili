package fun.bm.mili.nexus.compute;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 输入哈希工具 —— 缓存键的输入摘要分量。
 *
 * <p>使用 SHA-256 并编码为小写十六进制；摘要只用于键比较，不用于安全场景。
 */
public final class InputHasher {

    private InputHasher() {
    }

    public static String sha256Hex(final byte[] input) {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            final byte[] hash = digest.digest(input == null ? new byte[0] : input);
            final StringBuilder hex = new StringBuilder(hash.length * 2);
            for (final byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 测试辅助：字符串输入的 SHA-256 十六进制。 */
    public static String sha256Hex(final String value) {
        return sha256Hex(value.getBytes(StandardCharsets.UTF_8));
    }
}
