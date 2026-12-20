package fun.bm.mili.api.impl;

import io.papermc.paper.threadedregions.TickRegions;
import fun.bm.mili.api.RegionStats;
import fun.bm.mili.api.TickRegionData;
import org.bukkit.World;

public class TickRegionDataImpl implements TickRegionData {
    private final TickRegions.TickRegionData internal;

    public TickRegionDataImpl(TickRegions.TickRegionData internal) {
        this.internal = internal;
    }

    @Override
    public World getWorld() {
        return this.internal.world.getWorld();
    }

    @Override
    public long getCurrentTickCount() {
        return this.internal.getCurrentTick();
    }

    @Override
    public RegionStats getRegionStats() {
        return this.internal.getRegionStats().regionStatsAPI;
    }

}