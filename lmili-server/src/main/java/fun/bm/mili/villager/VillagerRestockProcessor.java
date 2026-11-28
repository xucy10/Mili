package fun.bm.mili.villager;

import fun.bm.mili.config.modules.optimizations.VillagerOptimizerConfig;
import org.bukkit.NamespacedKey;
import org.bukkit.Sound;
import org.bukkit.entity.Villager;
import org.bukkit.inventory.MerchantRecipe;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

/**
 * 村民补货处理器 —— 管理村民交易补货逻辑。
 */
public final class VillagerRestockProcessor {

    private final NamespacedKey lastRestockCheckDayTimeKey;
    private final NamespacedKey lastRestockTickKey;
    private final NamespacedKey restocksTodayKey;

    public VillagerRestockProcessor(Plugin plugin,
                                     NamespacedKey lastRestockCheckDayTimeKey,
                                     NamespacedKey lastRestockTickKey,
                                     NamespacedKey restocksTodayKey) {
        this.lastRestockCheckDayTimeKey = lastRestockCheckDayTimeKey;
        this.lastRestockTickKey = lastRestockTickKey;
        this.restocksTodayKey = restocksTodayKey;
    }

    /**
     * 处理补货逻辑。
     */
    public void tryRestock(Villager villager) {
        if (!needsToRestock(villager)) return;
        if (!allowedToRestock(villager)) return;

        PersistentDataContainer pdc = villager.getPersistentDataContainer();
        // 两个计时基准故意分开：
        //  - 世界时钟（getFullTime）只用于"跨天重置"，它带日历语义，允许跳变；
        //  - 游戏刻（getGameTime）单调递增，用于间隔计时。
        // 此前两者都用 getFullTime：服务端 advance_time=false 时时钟不推进 → 村民永不补货；
        // /time set 或玩家睡眠跳时会让 elapsed 变成负数 → 长时间不补货或立刻补货。
        long dayClock = villager.getWorld().getFullTime();
        long gameTick = villager.getWorld().getGameTime();

        long lastDayClock = pdc.getOrDefault(lastRestockCheckDayTimeKey, PersistentDataType.LONG, 0L);

        // Check for new day
        if (lastDayClock > 0L) {
            long lastDay = lastDayClock / 24000L;
            long currentDay = dayClock / 24000L;
            if (currentDay > lastDay) {
                pdc.set(restocksTodayKey, PersistentDataType.INTEGER, 0);
            }
        }

        if (!allowedToRestock(villager)) return;

        // Random restock check using game time consistently
        // 修复：配置注释为"毫秒"，但此前直接与游戏刻比较（1 刻 = 50ms），
        // 默认 540000 被当作 540000 刻 ≈ 7.5 小时，村民几乎永不补货 —— 这里换算为刻。
        // 下限 1 刻：配置小于 50ms 时不能退化成 0，否则每次检查都判定到期。
        long interval = Math.max(1L, VillagerOptimizerConfig.restockInterval / 50L);
        long randomRange = Math.max(0L, VillagerOptimizerConfig.restockRandomRange / 50L);
        long lastRestockTick = pdc.getOrDefault(lastRestockTickKey, PersistentDataType.LONG, 0L);

        long elapsedGameTime;
        if (lastRestockTick <= 0L) {
            // 从未补过货（新村民 / 旧版本存档迁移）：按原行为立即补一次
            elapsedGameTime = Long.MAX_VALUE;
        } else {
            elapsedGameTime = gameTick - lastRestockTick;
            if (elapsedGameTime < 0L) {
                // 时钟回退（换档、调试 setTime）时不要永久卡死，按已到期处理
                elapsedGameTime = interval;
            }
        }

        long adjustedInterval = interval;
        if (randomRange > 0 && randomRange < interval) {
            adjustedInterval = Math.max(1L, interval - (long) (Math.random() * randomRange));
        }

        if (elapsedGameTime >= adjustedInterval) {
            doRestock(villager, dayClock, gameTick);
        }
    }

    private void doRestock(Villager villager, long dayClock, long gameTick) {
        villager.restock();
        PersistentDataContainer pdc = villager.getPersistentDataContainer();
        pdc.set(lastRestockCheckDayTimeKey, PersistentDataType.LONG, dayClock);
        pdc.set(lastRestockTickKey, PersistentDataType.LONG, gameTick);
        int restocksToday = pdc.getOrDefault(restocksTodayKey, PersistentDataType.INTEGER, 0);
        pdc.set(restocksTodayKey, PersistentDataType.INTEGER, restocksToday + 1);

        // Play sound
        Sound sound = getProfessionSound(villager.getProfession());
        if (sound != null) {
            villager.getWorld().playSound(villager.getLocation(), sound, org.bukkit.SoundCategory.NEUTRAL, 1.0f, 1.0f);
        }
    }

    private boolean needsToRestock(Villager villager) {
        for (MerchantRecipe recipe : villager.getRecipes()) {
            if (recipe.getUses() > 0) {
                return true;
            }
        }
        return false;
    }

    private boolean allowedToRestock(Villager villager) {
        PersistentDataContainer pdc = villager.getPersistentDataContainer();
        int restocksToday = pdc.getOrDefault(restocksTodayKey, PersistentDataType.INTEGER, 0);
        return restocksToday < 2;
    }

    private Sound getProfessionSound(Villager.Profession profession) {
        if (profession == null) return null;
        String name = profession.name();
        return switch (name) {
            case "ARMORER" -> Sound.ENTITY_VILLAGER_WORK_ARMORER;
            case "BUTCHER" -> Sound.ENTITY_VILLAGER_WORK_BUTCHER;
            case "CARTOGRAPHER" -> Sound.ENTITY_VILLAGER_WORK_CARTOGRAPHER;
            case "CLERIC" -> Sound.ENTITY_VILLAGER_WORK_CLERIC;
            case "FARMER" -> Sound.ENTITY_VILLAGER_WORK_FARMER;
            case "FISHERMAN" -> Sound.ENTITY_VILLAGER_WORK_FISHERMAN;
            case "FLETCHER" -> Sound.ENTITY_VILLAGER_WORK_FLETCHER;
            case "LEATHERWORKER" -> Sound.ENTITY_VILLAGER_WORK_LEATHERWORKER;
            case "LIBRARIAN" -> Sound.ENTITY_VILLAGER_WORK_LIBRARIAN;
            case "MASON" -> Sound.ENTITY_VILLAGER_WORK_MASON;
            case "SHEPHERD" -> Sound.ENTITY_VILLAGER_WORK_SHEPHERD;
            case "TOOLSMITH" -> Sound.ENTITY_VILLAGER_WORK_TOOLSMITH;
            case "WEAPONSMITH" -> Sound.ENTITY_VILLAGER_WORK_WEAPONSMITH;
            default -> null;
        };
    }
}
