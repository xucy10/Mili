package fun.bm.mili.config.modules.optimizations;

import fun.bm.mili.config.TomlConfigData;
import com.mojang.logging.LogUtils;
import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.*;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import net.openhft.affinity.Affinity;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.BitSet;
import java.util.List;
import java.util.Set;

@ConfigClassInfo(category = EnumConfigCategory.OPTIMIZATIONS, name = "cpu_affinity")
public class CpuAffinityConfig implements IConfigModule {
    @TransformedConfig(name = "enabled", directory = {"misc", "cpu_affinity"})
    @HotReloadUnsupported
    @ConfigInfo(name = "enabled", comments = "启用后可将 tick region 调度器的线程绑定到下方 'tickregion_affinity' 配置列出的 CPU 核心，\n" +
            "对带 P 核与 E 核的 CPU（如第 12/13/14 代 Intel Core 等）尤其有用")
    public static boolean cpuAffinityEnabled = false;
    @HotReloadUnsupported
    @TransformedConfig(name = "enabled", directory = {"misc", "tickregion_affinity"})
    @ConfigInfo(name = "tickregion_affinity", comments = "希望 tick region 线程绑定到的核心编号")
    public static List<String> tickRegionAffinity = Affinity.getAffinity()
            .stream()
            .mapToObj(String::valueOf)
            .toList();

    @DoNotLoad
    private static boolean inited = false;
    @DoNotLoad
    private static final Logger LOGGER = LogUtils.getLogger();
    @DoNotLoad
    public static BitSet tickRegionAffinityBitSet;

    @Override
    public void onLoaded(TomlConfigData configInstance, @Nullable Set<Exception> e) {
        if (!cpuAffinityEnabled) return;

        tickRegionAffinityBitSet = parseAffinity(tickRegionAffinity);
        LOGGER.info("Tick region thread now bound to: {}", tickRegionAffinityBitSet);

        if (!inited) {
            inited = true;
        }
    }

    private BitSet parseAffinity(List<String> affinity) {
        int maxAvailable = Runtime.getRuntime().availableProcessors();
        BitSet affinitySet = new BitSet(affinity.size());
        affinity.stream()
                .mapToInt(str -> {
                    try {
                        return Integer.parseInt(str);
                    } catch (NumberFormatException ignored) {
                        LOGGER.warn("Unable to parse cpu id {} to a valid number, falling back to 0.", str);
                        return 0;
                    }
                })
                .distinct()
                .filter(cpuId -> {
                    if (cpuId >= 0 && cpuId < maxAvailable) {
                        return true;
                    } else {
                        LOGGER.warn("Invalid cpu id {}, ignoring.", cpuId);
                        return false;
                    }
                })
                .forEach(affinitySet::set);
        return affinitySet;
    }
}
