package me.cortex.voxy.common.world.other;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Zero is unknown; otherwise code - 1 is a bottom-contiguous, full-width water height. */
public final class FlatWaterSummary {
    public static int code(long voxel) { return (int) (voxel >>> 7) & 31; }
    public static long withCode(long voxel, int code) { return (voxel & ~(31L << 7)) | (((long) code & 31L) << 7); }
    public static int fromState(BlockState state) {
        return state.isAir() ? 1 : (state.is(Blocks.WATER) && state.getValue(LiquidBlock.LEVEL) == 0
                || state.is(Blocks.KELP) || state.is(Blocks.KELP_PLANT) || state.is(Blocks.SEAGRASS) || state.is(Blocks.TALL_SEAGRASS)) ? 2 : 0;
    }
    public static int merge(int size, long a, long b, long c, long d, long e, long f, long g, long h) {
        if (size > 15) return 0;
        int first = column(size, code(a), code(e));
        return first >= 0 && first == column(size, code(b), code(f))
                && first == column(size, code(c), code(g)) && first == column(size, code(d), code(h)) ? first + 1 : 0;
    }
    private static int column(int size, int bottom, int top) {
        if (bottom == 0 || top == 0) return -1;
        return bottom == size + 1 ? size + top - 1 : top == 1 ? bottom - 1 : -1;
    }
    private FlatWaterSummary() {}
}
