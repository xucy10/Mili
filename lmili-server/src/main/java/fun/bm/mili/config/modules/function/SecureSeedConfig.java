package fun.bm.mili.config.modules.function;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.HotReloadUnsupported;
import fun.bm.mili.lmili.config.flags.TransformedConfig;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

import java.security.SecureRandom;
import java.util.Base64;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "secure_seed")
public class SecureSeedConfig implements IConfigModule {
    @TransformedConfig(name = "enabled", directory = {"misc", "secure_seed"})
    @ConfigInfo(name = "enabled", comments = """
                     启用安全种子后，所有矿石与结构将使用 1024 位种子生成，而非原版的 64 位种子，使传统种子破解失效。
            注意：若使用 V1，将面临地形高程攻击的风险。
                     ***** 警告：如果你的旧存档也在使用安全种子，必须保持开启！否则会损坏存档 *****""")
    @HotReloadUnsupported
    public static boolean enabled = false;

    @ConfigInfo(name = "version", comments = """
            版本 1：Blake2b（不安全，在熵足够时 GPU/ASIC 集群可在数分钟内逆向）
            版本 2：Blake3 加盐密钥派生（推荐，不可逆）
            ***** 警告：切换版本会导致区块错误！*****""")
    @HotReloadUnsupported
    public static int version = 1;

    @ConfigInfo(name = "salt", comments = """
            为 V2 加密操作自动生成 256 位盐值。
            首次启动时生成一次 —— 请勿分享或修改（修改会导致区块错误）！
            与 Blake3 带密钥哈希一起使用，使种子不可逆。""")
    @HotReloadUnsupported
    public static String salt = generateSalt();

    private static String generateSalt() {
        byte[] saltBytes = new byte[32];
        new SecureRandom().nextBytes(saltBytes);
        return Base64.getEncoder().encodeToString(saltBytes);
    }
}
