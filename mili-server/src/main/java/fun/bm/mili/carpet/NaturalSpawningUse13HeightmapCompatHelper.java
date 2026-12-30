package fun.bm.mili.carpet;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.HoneyBlock;
import net.minecraft.world.level.block.SlimeBlock;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.piston.PistonHeadBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.Shapes;

/**
 * Carpet TIS Addition compat: {@code naturalSpawningUse13Heightmap} (+ {@code ...Extra}).
 *
 * <p>Modern {@code WORLD_SURFACE} treats any non-air block as the surface, while the pre-1.14
 * behaviour used the highest <em>light-blocking</em> block. When the rule is on, the natural
 * spawner's Y upper bound is recomputed with that legacy definition, so classic mob farms keep
 * working on modern versions. The Extra flag additionally ignores pistons, slime and honey
 * blocks while scanning.
 */
public final class NaturalSpawningUse13HeightmapCompatHelper {

    private NaturalSpawningUse13HeightmapCompatHelper() {
    }

    /**
     * @param level            the world (for vertical bounds)
     * @param chunk            the chunk being sampled
     * @param x                block X inside the chunk
     * @param z                block Z inside the chunk
     * @param modernSurfaceY   the vanilla {@code WORLD_SURFACE} height, used as the scan start
     * @param ignoreSpecialBlocks whether to skip piston/slime/honey blocks (Extra)
     * @return the Y of the highest light-blocking block at this column, or {@code level.getMinY()}
     */
    public static int sampleHeightmap(final Level level, final LevelChunk chunk, final int x, final int z,
                                      final int modernSurfaceY, final boolean ignoreSpecialBlocks) {
        final int minY = level.getMinY();
        final int startY = Math.min(modernSurfaceY, level.getMaxY());
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos(x, startY, z);

        for (int y = startY; y >= minY; y--) {
            pos.setY(y);
            final BlockState state = chunk.getBlockState(pos);
            if (state.isAir()) {
                continue;
            }
            if (ignoreSpecialBlocks && isIgnoredForHeightmap(state.getBlock())) {
                continue;
            }
            if (blocksLight(state)) {
                return y;
            }
        }
        return minY;
    }

    private static boolean isIgnoredForHeightmap(final Block block) {
        return block instanceof PistonBaseBlock
            || block instanceof PistonHeadBlock
            || block instanceof SlimeBlock
            || block instanceof HoneyBlock;
    }

    /** Mirrors the legacy {@code LayerLightEngine#getStateAndOpacity} occlusion test. */
    private static boolean blocksLight(final BlockState state) {
        if (state.canOcclude() && state.useShapeForLightOcclusion()) {
            return Shapes.faceShapeOccludes(
                state.getFaceOcclusionShape(Direction.UP),
                state.getFaceOcclusionShape(Direction.DOWN)
            );
        }
        return state.getLightDampening() != 0;
    }
}
