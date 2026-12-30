package fun.bm.mili.misc;

import net.minecraft.world.level.chunk.storage.RegionStorageInfo;

import java.nio.file.Path;
import fun.bm.mili.misc.RegionCreatorInfo;

public record RegionCreatorInfo(RegionStorageInfo info, Path filePath, Path folder, boolean sync) {
}