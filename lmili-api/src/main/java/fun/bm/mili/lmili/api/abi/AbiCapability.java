package fun.bm.mili.lmili.api.abi;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.EnumSet;
import java.util.Locale;

/**
 * LMili ABI 能力位。插件在 {@code lmili.json} 的 {@code "abi".capabilities} 中声明，
 * 服务端据此开通对应的高权限通道（{@link HighPrivilegeAbi}）。
 *
 * <p>声明是<b>自述式</b>的：当前阶段不做签名防伪（信任分级见
 * {@code PluginTrustLevel}）。声明的作用是能力申请：包含高权能力的声明会让插件在启用时
 * 提升到 {@code ADMIN}，具体方法调用时再逐项校验；未声明的插件不受影响，仍可正常注册。</p>
 */
public enum AbiCapability {

    /** 客户端会话链路：允许通过 TISCM 上报客户端位置/能力，服务端可查询客户端 presence。 */
    CLIENT_LINK,

    /** 预测性调度：允许按玩家移动方向预测目标 region 并提前调度任务到该 region。 */
    PREDICTIVE_SCHEDULE,

    /** 预测性区块预加载：允许异步预加载目标区域的 chunks（含跨 region）。 */
    CHUNK_PRELOAD,

    /** 插件区块 ticket：允许以插件名义持有 chunk ticket，长期保留指定区块为 loaded。 */
    PLUGIN_TICKET,

    /** 管理级钩子：与任一高权限能力共同出现时，将插件权限等级提升为 ADMIN。 */
    ADMIN_HOOKS;

    /** 大小写不敏感解析未知值忽略。 */
    @Nullable
    public static AbiCapability parse(@Nullable final String raw) {
        if (raw == null) return null;
        final String s = raw.trim();
        if (s.isEmpty()) return null;
        for (final AbiCapability c : values()) {
            if (c.name().equalsIgnoreCase(s)) return c;
        }
        // 兼容常见别名
        return switch (s.toUpperCase(Locale.ROOT)) {
            case "CLIENT" -> CLIENT_LINK;
            case "PREDICT" -> PREDICTIVE_SCHEDULE;
            case "PRELOAD" -> CHUNK_PRELOAD;
            case "TICKET" -> PLUGIN_TICKET;
            case "ADMIN" -> ADMIN_HOOKS;
            default -> null;
        };
    }

    /** 解析列表；null 输入返回空集合。 */
    @NotNull
    public static EnumSet<AbiCapability> parseAll(@Nullable final Collection<String> raws) {
        final EnumSet<AbiCapability> out = EnumSet.noneOf(AbiCapability.class);
        if (raws == null) return out;
        for (final String raw : raws) {
            final AbiCapability c = parse(raw);
            if (c != null) out.add(c);
        }
        return out;
    }
}
