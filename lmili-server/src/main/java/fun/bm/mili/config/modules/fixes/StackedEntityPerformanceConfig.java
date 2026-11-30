package fun.bm.mili.config.modules.fixes;

import fun.bm.mili.config.TomlConfigData;
import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * 堆叠实体性能修复配置 —— 消除大量实体（典型如 TNT 矿车）堆叠在同一位置时的 O(n^2) 查询开销。
 *
 * <p><b>问题机理</b>：矿车属于「硬碰撞」实体（{@code ChunkSystemEntity.moonrise$isHardCollidingUncached}
 * 对 {@code AbstractMinecart} 返回 true）。每个矿车每 tick 移动时：
 * <ul>
 *   <li>{@code Entity.move -> collide -> CollisionUtil.getEntityHardCollisions} 会因为
 *       「查询者本身是硬碰撞实体」而走 {@code Level.getEntities(except, box, predicate)}，
 *       即扫描 Box 覆盖 section 的<b>全部</b>实体；</li>
 *   <li>{@code MinecartBehavior.pushAndPickupEntities / pushEntities} 又会再查一次邻居。</li>
 * </ul>
 * 当 N 个矿车堆叠在同一方块时，每次查询返回约 N 个候选，整体退化为 O(n^2)，
 * 同时每对候选还会触发一次 {@code VehicleEntityCollisionEvent}，造成 TPS/MSPT 急剧下降与卡顿。
 *
 * <p><b>修法</b>：复用 Moonrise 已有的 {@code getEntitiesLimited} 能力，给这两类查询加上
 * 「命中数上限」——查询在收满上限后提前停止扫描。上限只在极端堆叠（远超正常玩家密度）时生效，
 * 正常游戏不受影响。0 表示不限制（原版行为）。
 *
 * @since 2.0.0
 */
@ConfigClassInfo(category = EnumConfigCategory.FIXES, name = "stacked-entity-performance")
public final class StackedEntityPerformanceConfig implements IConfigModule {

    /**
     * 总开关。关闭后完全走原版无界查询。
     */
    @ConfigInfo(name = "enabled", comments = "是否启用堆叠实体碰撞查询有界化（修复大量矿车/实体堆叠导致的 TPS 暴跌）")
    public static volatile boolean enabled = true;

    /**
     * 单个实体硬碰撞查询的最大候选实体数。
     *
     * <p>仅在 {@link #enabled} 启用时生效；&lt;=0 表示不限制（原版行为）。
     * <p>默认 64：足够覆盖任何正常玩家/生物聚集场景，只在极端堆叠时截断。
     */
    @ConfigInfo(name = "max-hard-collision-candidates",
            comments = "单个实体硬碰撞查询的最大候选实体数，<=0 不限制（原版行为）。默认 64")
    public static volatile int maxHardCollisionCandidates = 64;

    /**
     * 矿车推挤/拾取查询的最大候选实体数。
     *
     * <p>仅在 {@link #enabled} 启用时生效；&lt;=0 表示不限制（原版行为）。
     * <p>默认 32：矿车互相推挤无需感知全部同类，收满即停。
     */
    @ConfigInfo(name = "max-vehicle-neighbors",
            comments = "矿车推挤/拾取查询的最大候选实体数，<=0 不限制（原版行为）。默认 32")
    public static volatile int maxVehicleNeighbors = 32;

    /**
     * 配置路径。
     */
    public static final String CONFIG_PATH = "fixes.stacked-entity-performance";

    // Mili start - fix: ConfigsInstance 反射实例化模块要求 public 无参构造
    public StackedEntityPerformanceConfig() {}
    // Mili end

    /**
     * 硬碰撞查询上限，已处理总开关与非法值；返回 {@code Integer.MAX_VALUE} 表示不限制。
     */
    public static int hardCollisionLimit() {
        if (!enabled || maxHardCollisionCandidates <= 0) {
            return Integer.MAX_VALUE;
        }
        return maxHardCollisionCandidates;
    }

    /**
     * 矿车邻居查询上限，已处理总开关与非法值；返回 {@code Integer.MAX_VALUE} 表示不限制。
     */
    public static int vehicleNeighborLimit() {
        if (!enabled || maxVehicleNeighbors <= 0) {
            return Integer.MAX_VALUE;
        }
        return maxVehicleNeighbors;
    }

    @Override
    public void onLoaded(final TomlConfigData configInstance, @Nullable final Set<Exception> e) {
        final String p = CONFIG_PATH + ".";
        enabled = get(p + "enabled", enabled, configInstance);
        maxHardCollisionCandidates = get(p + "max-hard-collision-candidates", maxHardCollisionCandidates, configInstance);
        maxVehicleNeighbors = get(p + "max-vehicle-neighbors", maxVehicleNeighbors, configInstance);
    }
}
