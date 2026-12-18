package fun.bm.mili.config.modules.function;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.HotReloadUnsupported;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import net.objecthunter.exp4j.Expression;
import net.objecthunter.exp4j.ExpressionBuilder;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

@ConfigClassInfo(name = "portal_rate_limit", category = EnumConfigCategory.FUNCTION)
public class PortalRateLimiterConfig implements IConfigModule {
    @ConfigInfo(name = "enable", comments = "实体进入传送门时是否限制传送速率")
    @HotReloadUnsupported
    public static boolean enabled = false;

    @ConfigInfo(name = "maximum_portal_teleports_per_tick", comments = """
            决定单个 tick region 在一个 tick 内处理多少次传送门传送；超出部分将推迟到下一个 tick。

            注：设为 -1 可使用自定义表达式""")
    @HotReloadUnsupported
    public static int maxPortalTeleportsPerTick = 200;

    @ConfigInfo(name = "maximum_portal_teleports_per_tick_expression", comments = """
            如果固定上限不够用，可以自定义表达式来动态限制传送速率。

            可用变量（均取自当前 tickregion）：e (ticking_entity_count)
                                 c (ticking_chunk_count)
                                 p (player_count)
            示例：50 * (1 + sqrt(x/1000) + c/200 + p/5)
            """)
    @HotReloadUnsupported
    public static String maxPortalTeleportsExpression = "50 * (1 + sqrt(e/1000) + c/200 + p/5)";

    // use this to prevent reallocation
    private static final String VARIABLE_TICKING_ENTITY_CONT = "e";
    private static final String VARIABLE_TICKING_CHUNK_CONT = "c";
    private static final String VARIABLE_PLAYER_CONT = "p";

    @Nullable
    public static Expression getExpressionIfConfigured() {
        if (maxPortalTeleportsPerTick != -1) {
            return null;
        }

        return new ExpressionBuilder(maxPortalTeleportsExpression)
                .variables(
                        VARIABLE_PLAYER_CONT,
                        VARIABLE_TICKING_CHUNK_CONT,
                        VARIABLE_TICKING_ENTITY_CONT
                )
                .build();
    }

    public static int computeExpression(@NotNull Expression expression, int entityCount, int chunkCount, int playerCount) {
        expression.setVariable(VARIABLE_TICKING_ENTITY_CONT, entityCount);
        expression.setVariable(VARIABLE_TICKING_CHUNK_CONT, chunkCount);
        expression.setVariable(VARIABLE_PLAYER_CONT, playerCount);

        return (int) expression.evaluate();
    }
}
