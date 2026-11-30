package fun.bm.mili.nexus.compute;

import java.util.Objects;

/**
 * 计算缓存键 —— 任务身份、实现版本、输入哈希、世界版本与可见域五元组。
 *
 * <p>任何一项变化都会产生新键，因此：
 * <ul>
 *   <li>任务重命名/换实现 → implVersion 变化 → 旧结果立即失效；</li>
 *   <li>世界数据版本升级（如数据包变更）→ worldVersion 变化；</li>
 *   <li>可见域为 SELF 的结果绝不会命中他人会话（domain 含玩家 UUID）。</li>
 * </ul>
 */
public record CacheKey(String taskId, int implVersion, String inputHash,
                       long worldVersion, String domain) {

    public CacheKey {
        Objects.requireNonNull(taskId, "taskId");
        Objects.requireNonNull(inputHash, "inputHash");
        Objects.requireNonNull(domain, "domain");
        if (implVersion <= 0) {
            throw new IllegalArgumentException("implVersion must be positive");
        }
        if (worldVersion < 0L) {
            throw new IllegalArgumentException("worldVersion must be >= 0");
        }
    }

    /** 全局可见域的固定标记。 */
    public static String globalDomain() {
        return "global";
    }

    /** 个人可见域（按玩家 UUID 隔离）。 */
    public static String personalDomain(final java.util.UUID playerId) {
        return "player:" + playerId;
    }
}
