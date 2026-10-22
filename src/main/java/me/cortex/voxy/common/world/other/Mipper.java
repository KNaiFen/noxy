package me.cortex.voxy.common.world.other;

import static me.cortex.voxy.common.world.other.Mapper.withLight;

//Mipper for data
public class Mipper {
    // The voxel mapping leaves its low 27 bits unused. Preserve which outer faces
    // are covered by the representative's block state, even when it fills a hole.
    // The mesher still checks that state's model can actually occlude the face.
    private static final long FACE_MASK = 63;
    private static final long FACE_MASK_VALID = 64;

    public static boolean canOccludeFace(long voxel, int face) {
        return (voxel & (FACE_MASK_VALID | (1L << face))) == (FACE_MASK_VALID | (1L << face));
    }

    public static long withFullFaceMask(long voxel) {
        return (voxel & ~127L) | FACE_MASK_VALID | (Mapper.isAir(voxel) ? 0 : FACE_MASK);
    }

    private static int faceMask(long voxel, long representative) {
        if (((voxel ^ representative) & (((1L << 20) - 1) << 27)) != 0) return 0;
        return (int)((voxel & FACE_MASK_VALID) != 0 ? voxel & FACE_MASK : FACE_MASK);
    }

    private static long withFaceMask(long representative, long I000, long I100, long I001, long I101,
                                     long I010, long I110, long I011, long I111) {
        int f000 = faceMask(I000, representative), f100 = faceMask(I100, representative);
        int f001 = faceMask(I001, representative), f101 = faceMask(I101, representative);
        int f010 = faceMask(I010, representative), f110 = faceMask(I110, representative);
        int f011 = faceMask(I011, representative), f111 = faceMask(I111, representative);
        int faces = ((f000 & f001 & f010 & f011) & 1) | ((f100 & f101 & f110 & f111) & 2)
                | ((f000 & f100 & f001 & f101) & 4) | ((f010 & f110 & f011 & f111) & 8)
                | ((f000 & f100 & f010 & f110) & 16) | ((f001 & f101 & f011 & f111) & 32);
        return (representative & ~127L) | FACE_MASK_VALID | faces;
    }

    //TODO: compute the opacity of the block then mip w.r.t those blocks
    // as distant horizons done


    //TODO: also pass in the level its mipping from, cause at lower levels you want to preserve block details
    // but at higher details you want more air



    //TODO: instead of opacity only, add a level to see if the visual bounding box allows for seeing through top down etc
    public static long mip(long I000, long I100, long I001, long I101,
                           long I010, long I110, long I011, long I111,
                           Mapper mapper, int childSize) {
        return FlatWaterSummary.withCode(mipRepresentative(I000, I100, I001, I101, I010, I110, I011, I111, mapper),
                FlatWaterSummary.merge(childSize, I000, I100, I001, I101, I010, I110, I011, I111));
    }

    private static long mipRepresentative(long I000, long I100, long I001, long I101,
                                         long I010, long I110, long I011, long I111, Mapper mapper) {
        // Uniform blocks dominate underground; preserve the existing mask directly.
        long difference = (I000 ^ I111) | (I100 ^ I111) | (I001 ^ I111) | (I101 ^ I111)
                | (I010 ^ I111) | (I110 ^ I111) | (I011 ^ I111);
        if ((difference & ((((1L << 20) - 1) << 27) | 127L)) == 0) {
            if (!Mapper.isAir(I111)) return (I111 & FACE_MASK_VALID) != 0 ? I111 : withFullFaceMask(I111);
        }
        //TODO: do a stable sort on all the entires, w.r.t the opacity and maybe light as a secondary???
        // then select the highest value
        // UPDATE, dumbass, the highest value _is_ the max/min



        int max = -1;

        //TODO: mip with respect to all the variables, what that means is take whatever has the highest count and return that
        //TODO: also average out the light level and set that as the new light level
        //For now just take the most top corner

        //TODO: i think it needs to compute the _max_ light level, since e.g. if a point is bright irl
        // you can see it from really really damn far away.
        // it could be a heavily weighted average with a huge preference to the top most lighting value
        if (!Mapper.isAir(I111)) {
            max = (mapper.getBlockStateOpacity(I111)<<4)|0b111;
            // Highest tie-break index and maximum opacity: no other voxel can win.
            if (max == 0xF7) return withFaceMask(I111, I000, I100, I001, I101, I010, I110, I011, I111);
        }
        if (!Mapper.isAir(I110)) {
            max = Math.max((mapper.getBlockStateOpacity(I110)<<4)|0b110, max);
        }
        if (!Mapper.isAir(I011)) {
            max = Math.max((mapper.getBlockStateOpacity(I011)<<4)|0b011, max);
        }
        if (!Mapper.isAir(I010)) {
            max = Math.max((mapper.getBlockStateOpacity(I010)<<4)|0b010, max);
        }
        if (!Mapper.isAir(I101)) {
            max = Math.max((mapper.getBlockStateOpacity(I101)<<4)|0b101, max);
        }
        if (!Mapper.isAir(I100)) {
            max = Math.max((mapper.getBlockStateOpacity(I100)<<4)|0b100, max);
        }
        if (!Mapper.isAir(I001)) {
            max = Math.max((mapper.getBlockStateOpacity(I001)<<4)|0b001, max);
        }
        if (!Mapper.isAir(I000)) {
            max = Math.max((mapper.getBlockStateOpacity(I000)<<4), max);
        }

        if (max != -1) {
            long representative = switch (max&0b111) {
                case 0 -> I000;
                case 1 -> I001;
                case 2 -> I010;
                case 3 -> I011;
                case 4 -> I100;
                case 5 -> I101;
                case 6 -> I110;
                case 7 -> I111;
                default -> throw new IllegalStateException("Unexpected value: " + (max&0b111));
            };
            return withFaceMask(representative, I000, I100, I001, I101, I010, I110, I011, I111);
        } else {
            int blockLight = (Mapper.getLightId(I000) & 0xF0) + (Mapper.getLightId(I001) & 0xF0) + (Mapper.getLightId(I010) & 0xF0) + (Mapper.getLightId(I011) & 0xF0) +
                    (Mapper.getLightId(I100) & 0xF0) + (Mapper.getLightId(I101) & 0xF0) + (Mapper.getLightId(I110) & 0xF0) + (Mapper.getLightId(I111) & 0xF0);
            int skyLight = (Mapper.getLightId(I000) & 0x0F) + (Mapper.getLightId(I001) & 0x0F) + (Mapper.getLightId(I010) & 0x0F) + (Mapper.getLightId(I011) & 0x0F) +
                    (Mapper.getLightId(I100) & 0x0F) + (Mapper.getLightId(I101) & 0x0F) + (Mapper.getLightId(I110) & 0x0F) + (Mapper.getLightId(I111) & 0x0F);
            blockLight = (blockLight / 8) & 0xF0;
            skyLight = (int) Math.ceil((double) skyLight / 8);

            return withLight(I111 & ~127L, blockLight | skyLight) | FACE_MASK_VALID;
        }
    }
}
