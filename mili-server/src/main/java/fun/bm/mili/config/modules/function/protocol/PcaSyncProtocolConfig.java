package fun.bm.mili.config.modules.function.protocol;

import fun.bm.mili.config.IConfigModule;
import fun.bm.mili.config.flags.ConfigClassInfo;
import fun.bm.mili.config.flags.ConfigInfo;
import fun.bm.mili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "pca", directory = {"protocol"})
public class PcaSyncProtocolConfig implements IConfigModule {
    @ConfigInfo(name = "pca-sync-protocol", comments = """
            启用 PCA 同步协议""")
    public static boolean enable = false;

    @ConfigInfo(name = "pca-sync-player-entity", comments = """
            谁可以通过 PCA 同步玩家实体数据""")
    public static PcaPlayerEntityType syncPlayerEntity = PcaPlayerEntityType.OPS;

    public enum PcaPlayerEntityType {
        NOBODY, BOT, OPS, OPS_AND_SELF, EVERYONE
    }
}
