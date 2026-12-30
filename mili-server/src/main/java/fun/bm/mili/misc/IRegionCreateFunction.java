package fun.bm.mili.misc;

import abomination.IRegionFile;

import java.io.IOException;
import fun.bm.mili.misc.IRegionCreateFunction;
import fun.bm.mili.misc.RegionCreatorInfo;

public interface IRegionCreateFunction {
    IRegionFile create(RegionCreatorInfo info) throws IOException;
}