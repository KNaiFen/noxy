package me.cortex.voxy.client.core.rendering.building;

import me.cortex.voxy.client.core.model.IdNotYetComputedException;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.model.ModelQueries;
import me.cortex.voxy.client.core.util.ScanMesher2D;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.UnsafeUtil;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.other.Mipper;
import me.cortex.voxy.common.world.other.FlatWaterSummary;
import me.cortex.voxy.commonImpl.VoxyCommon;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;


public class RenderDataFactory {
    private static final boolean BUILD_OCCUPANCY_SET = false;

    private static final boolean CHECK_NEIGHBOR_FACE_OCCLUSION = true;
    private static final boolean DISABLE_CULL_SAME_OCCLUDES = false;//TODO: FIX TRANSLUCENTS (e.g. stained glass) breaking on chunk boarders with this set to false (it might be something else????)

    private static final boolean VERIFY_MESHING = VoxyCommon.isVerificationFlagOn("verifyMeshing");

    //TODO: MAKE a render cache that caches each WorldSection directional face generation, cause then can just pull that directly
    // instead of needing to regen the entire thing

    //Ok so the idea for fluid rendering is to make it use a seperate mesher and use a different code path for it
    // since fluid states are explicitly overlays over the base block
    // can do funny stuff like double rendering


    private final WorldEngine world;
    private final ModelFactory modelMan;

    //private final long[] sectionData = new long[32*32*32*2];
    private final long[] sectionData = new long[32*32*32*2];
    private final long[] neighboringFaces = new long[32*32*6];
    //private final int[] neighboringOpaqueMasks = new int[32*6];

    private final int[] opaqueMasks = new int[32*32];
    private final int[] nonOpaqueMasks = new int[32*32];
    private final int[] fluidMasks = new int[32*32];//Used to separately mesh fluids, allowing for fluid + blockstate
    private final int[] flatWaterXRows = new int[32*32];
    private final int[] flatWaterOpaqueXRows = new int[32*32];
    private final byte[] flatWaterCodes = new byte[32*32*32];
    private final int[] flatWaterSurfaceMasks = new int[32*32];
    private final int[] flatWaterSurfaceXRows = new int[32*32];
    private final byte[] flatWaterSurfaceRowCodes = new byte[32*32];
    private final byte[] flatWaterSurfaceXRowCodes = new byte[32*32];


    //TODO: emit directly to memory buffer instead of long arrays

    //Each axis gets a max quad count of 2^16 (65536 quads) since that is the max the basic geometry manager can handle
    private final MemoryBuffer quadBuffer = new MemoryBuffer(8*(8*(1<<16)));//6 faces + dual direction + translucents
    private final long quadBufferPtr = this.quadBuffer.address;
    private final int[] quadCounters = new int[8];
    private static final AtomicLong LAST_QUAD_DROP_WARNING = new AtomicLong(System.nanoTime() - 5_000_000_000L);
    private int droppedQuads;
    private final int[] layerExtraQuads = new int[6];


    private int minX;
    private int minY;
    private int minZ;
    private int maxX;
    private int maxY;
    private int maxZ;

    private int quadCount = 0;
    private boolean isCoarse;
    private WorldSection waterSection;
    private boolean hasFlatWater;
    private boolean hasFlatWaterSurface;
    private int waterCode(long voxel) {
        int code = FlatWaterSummary.code(voxel);
        if (code == 0 && this.waterSection.lvl == 0 && !Mapper.isAir(voxel)
                && this.modelMan.isSourceWaterBlock(Mapper.getBlockId(voxel))) return 2;
        return code;
    }
    private WorldSection snowSection;
    private me.cortex.voxy.client.compat.SeasonalSnow seasonalSnow;

    public void setSeasonalSnow(me.cortex.voxy.client.compat.SeasonalSnow snapshot) {
        this.seasonalSnow = snapshot;
    }
    private final net.minecraft.core.BlockPos.MutableBlockPos snowPosition = new net.minecraft.core.BlockPos.MutableBlockPos();

    /** Called only for an already visible upward face, before greedy merging. */
    private long snowTop(long quad, int index) {
        if (this.snowSection == null) return quad;
        long[] raw = this.snowSection._unsafeGetRawDataArray();
        long voxel = raw[index];
        int block = Mapper.getBlockId(voxel);
        if (!this.modelMan.canReceiveSnow(block) || ModelQueries.isTranslucent(this.sectionData[index * 2 + 1])) return quad;
        int y = index >>> 10;
        long above = y == 31 ? this.neighboringFaces[3 * 1024 + (index & 1023)] : raw[index + 1024];
        // Unknown AIR is zero-lit. Never treat it as open sky. Inspect the column as
        // well: light alone does not certify exposure under a transparent roof.
        int light = Mapper.getLightId(above);
        if (!Mapper.isAir(above) || (light & 15) != 15 || (light >>> 4) >= 10) return quad;
        var climate = this.seasonalSnow.climate(Mapper.getBiomeId(voxel));
        if (climate == null || !climate.snow()) return quad;
        for (int upper = index + 2048; upper < 32768; upper += 1024) {
            if (!Mapper.isAir(raw[upper])) return quad;
        }
        int level = this.snowSection.lvl;
        int half = (1 << level) >>> 1;
        this.snowPosition.set(((this.snowSection.x * 32 + (index & 31)) << level) + half,
                (this.snowSection.y * 32 + y + 1) << level,
                ((this.snowSection.z * 32 + ((index >>> 5) & 31)) << level) + half);
        if (!climate.coldAt(this.snowPosition)) return quad;
        int snowModel = this.modelMan.snowModel(block);
        return (quad & ~(0xFFFFL << 26)) | ((long) snowModel << 26);
    }

    private final OccupancySet occupancy;

    //Wont work for double sided quads
    private final class Mesher extends ScanMesher2D {
        public int auxiliaryPosition = 0;
        public boolean doAuxiliaryFaceOffset = true;
        public int axis = 0;//Y,Z,X

        //Note x, z are in top right
        @Override
        protected void emitQuad(int x, int z, int length, int width, long data) {
            if (VERIFY_MESHING) {
                if (length<1||length>16) {
                    throw new IllegalStateException("length out of bounds: " + length);
                }
                if (width<1||width>16) {
                    throw new IllegalStateException("width out of bounds: " + width);
                }
                if (x<0||x>31) {
                    throw new IllegalStateException("x out of bounds: " + x);
                }
                if (z<0||z>31) {
                    throw new IllegalStateException("z out of bounds: " + z);
                }
                if (x-(length-1)<0 || z-(width-1)<0) {
                    throw new IllegalStateException("dim out of bounds: " + (x-(length-1))+", " + (z-(width-1)));
                }
            }

            x -= length-1;
            z -= width-1;

            if (this.axis == 2) {
                //Need to swizzle the data if on x axis
                int tmp = x;
                x = z;
                z = tmp;

                tmp = length;
                length = width;
                width = tmp;
            }

            //Lower 26 bits can be auxiliary data since that is where quad position information goes;
            int auxData = (int) (data&((1<<26)-1));
            data &= ~((1L<<26)-1);

            int axisSide = auxData&1;
            int type = (auxData>>1)&3;//Translucent, double side, directional

            if (VERIFY_MESHING) {
                if (type == 3) {
                    throw new IllegalStateException();
                }
            }

            //Shift up if is negative axis
            int auxPos = this.auxiliaryPosition;
            auxPos += 1-(this.doAuxiliaryFaceOffset?axisSide:1);//Shift

            if (VERIFY_MESHING) {
                if (auxPos > 31) {
                    throw new IllegalStateException("OOB face: " + auxPos + ", " + axisSide);
                }
            }

            final int axis = this.axis;
            int face = (axis<<1)|axisSide;

            int encodedPosition = face;
            encodedPosition |= ((width - 1) << 7) | ((length - 1) << 3);
            encodedPosition |= x << (axis==2?16:21);
            encodedPosition |= z << (axis==1?16:11);
            int shiftAmount = axis==0?16:(axis==1?11:21);
            //shiftAmount += ;
            encodedPosition |= auxPos << (shiftAmount);

            long quad = data | Integer.toUnsignedLong(encodedPosition);


            int bufferIdx = type+(type==2?face:0);//Translucent, double side, directional
            long[] layers = (data & (1L << 42)) == 0 || type != 2 ? null
                    : RenderDataFactory.this.modelMan.getFaceLayers((int) (quad >>> 26) & 65535, face);
            if (layers != null) {
                int extra = -1;
                for (long piece : layers) {
                    int bounds = (int) piece;
                    extra += ((bounds & 255) == 240 ? 1 : length)
                            * (((bounds >>> 8) & 255) == 240 ? 1 : width);
                }
                // At most 32^3 ordinary faces per direction. Reserve their slots before
                // spending the remaining 16-bit draw capacity on additional pieces.
                if (RenderDataFactory.this.layerExtraQuads[face] + extra > 32767) layers = null;
                else RenderDataFactory.this.layerExtraQuads[face] += extra;
            }
            if (layers == null) {
                RenderDataFactory.this.emitQuad(bufferIdx, quad);
            } else {
                for (long piece : layers) {
                    int bounds = (int) piece;
                    boolean mergeX = (bounds & 255) == 240;
                    boolean mergeY = ((bounds >>> 8) & 255) == 240;
                    int stepX = mergeX ? length : 1, stepY = mergeY ? width : 1;
                    long base = (quad & ~((0xFFFFL << 26) | (255L << 3) | (15L << 42)))
                            | ((piece >>> 32) << 26) | ((long) (stepX - 1) << 3) | ((long) (stepY - 1) << 7);
                    for (int yy = 0; yy < width; yy += stepY) {
                        for (int xx = 0; xx < length; xx += stepX) {
                            RenderDataFactory.this.emitQuad(bufferIdx, base
                                    + ((long) xx << (axis == 2 ? 16 : 21))
                                    + ((long) yy << (axis == 1 ? 16 : 11)));
                        }
                    }
                }
            }


            //Update AABB bounds
            if (axis == 0) {//Y
                RenderDataFactory.this.minY = Math.min(RenderDataFactory.this.minY, auxPos);
                RenderDataFactory.this.maxY = Math.max(RenderDataFactory.this.maxY, auxPos);

                RenderDataFactory.this.minX = Math.min(RenderDataFactory.this.minX, x);
                RenderDataFactory.this.maxX = Math.max(RenderDataFactory.this.maxX, x + length);

                RenderDataFactory.this.minZ = Math.min(RenderDataFactory.this.minZ, z);
                RenderDataFactory.this.maxZ = Math.max(RenderDataFactory.this.maxZ, z + width);
            } else if (axis == 1) {//Z
                RenderDataFactory.this.minZ = Math.min(RenderDataFactory.this.minZ, auxPos);
                RenderDataFactory.this.maxZ = Math.max(RenderDataFactory.this.maxZ, auxPos);

                RenderDataFactory.this.minX = Math.min(RenderDataFactory.this.minX, x);
                RenderDataFactory.this.maxX = Math.max(RenderDataFactory.this.maxX, x + length);

                RenderDataFactory.this.minY = Math.min(RenderDataFactory.this.minY, z);
                RenderDataFactory.this.maxY = Math.max(RenderDataFactory.this.maxY, z + width);
            } else {//X
                RenderDataFactory.this.minX = Math.min(RenderDataFactory.this.minX, auxPos);
                RenderDataFactory.this.maxX = Math.max(RenderDataFactory.this.maxX, auxPos);

                RenderDataFactory.this.minY = Math.min(RenderDataFactory.this.minY, x);
                RenderDataFactory.this.maxY = Math.max(RenderDataFactory.this.maxY, x + length);

                RenderDataFactory.this.minZ = Math.min(RenderDataFactory.this.minZ, z);
                RenderDataFactory.this.maxZ = Math.max(RenderDataFactory.this.maxZ, z + width);
            }
        }
    }

    private void emitQuad(int buffer, long quad) {
        if (this.quadCounters[buffer] >= 65535) {
            this.droppedQuads++;
            return;
        }
        int index = this.quadCounters[buffer]++;
        MemoryUtil.memPutLong(this.quadBufferPtr + ((long) buffer * 65536 + index) * 8, quad);
        this.quadCount++;
    }

    private final Mesher blockMesher = new Mesher();
    private final Mesher seondaryblockMesher = new Mesher();//Used for dual non-opaque geometry

    public RenderDataFactory(WorldEngine world, ModelFactory modelManager, boolean emitMeshlets) {
        this(world, modelManager, emitMeshlets, false);
    }
    public RenderDataFactory(WorldEngine world, ModelFactory modelManager, boolean emitMeshlets, boolean generateOccupancy) {
        this.world = world;
        this.modelMan = modelManager;
        this.seasonalSnow = modelManager.seasonalSnow;
        if (generateOccupancy && BUILD_OCCUPANCY_SET) {
            this.occupancy = new OccupancySet();
        } else {
            this.occupancy = null;
        }
    }

    private static long getQuadTyping(long metadata) {//2 bits
        return 0b111L&(0b000_000_010_100L>>(ModelQueries._isTranslucent(metadata)*6+ModelQueries._isDoubleSided(metadata)*3));
    }

    private static long packPartialQuadData(int modelId, long state, long metadata) {
        //This uses hardcoded data to shuffle things
        long lightAndBiome =  (state&((0x1FFL<<47)|(0xFFL<<56)))>>>1;
        lightAndBiome &= ~(ModelQueries._notIsBiomeColoured(metadata) * (0x1FFL << 46));//46 not 47 because is already shifted by 1 THIS WASTED 4 HOURS ;-; aaaaaAAAAAA
        lightAndBiome &= ~(ModelQueries._isFullyOpaque(metadata)*(0xFFL << 55));//If its fully opaque it always uses neighbor light?

        long quadData = lightAndBiome;
        quadData |= Integer.toUnsignedLong(modelId)<<26;
        quadData |= getQuadTyping(metadata);//Returns the typing already shifted by 1
        return quadData;
    }

    private int prepareSectionData(final long[] rawSectionData) {
        final var sectionData = this.sectionData;
        final var rawModelIds = this.modelMan._unsafeRawAccess();
        long opaque = 0;
        long notEmpty = 0;
        long pureFluid = 0;
        long partialFluid = 0;

        int neighborAcquireMskAndFlags = 0;//-+x, -+z, -+y
        int waterScale = 1 << this.waterSection.lvl;
        int i = 0;
        for (int q = 0; q < 512; q++) {
            for (int j = 0; j < 64; i++, j++) {
                long block = rawSectionData[i];//Get the block mapping
                int flatWaterCode = FlatWaterSummary.code(block);
                if (Mapper.isAir(block)) {//If it is air, just emit lighting
                    sectionData[i * 2] = (block & (0xFFL << 56)) >>> 1;
                    sectionData[i * 2 + 1] = 0;
                } else {
                    int modelId = rawModelIds[Mapper.getBlockId(block)];
                    if (modelId == -1) {//Failed, so just return error
                        return Mapper.getBlockId(block) | (1 << 31);
                    }
                    if (modelId == 0) {//modelId == 0, its basicly air so set it as air
                        sectionData[i * 2] = (block & (0xFFL << 56)) >>> 1;
                        sectionData[i * 2 + 1] = 0;
                    } else {
                        //TODO: cache the results of this, then link it to `block` do same optimization as SaveLoadSystem3

                        long modelMetadata = this.modelMan.getModelMetadataFromClientId(modelId);
                        boolean layered = !this.isCoarse && ModelQueries.hasLayeredGeometry(modelMetadata);
                        if (layered) {
                            // Inset pieces remain visible even beside a full neighbouring cube.
                            for (int face = 0; face < 6; face++) {
                                if (ModelQueries.faceHasLayers(modelMetadata, face)) {
                                    modelMetadata &= ~(4L << (face * 8));
                                }
                            }
                        }
                        if ((ModelQueries._isFluid(modelMetadata) | ModelQueries._containsFluid(modelMetadata)) != 0) {
                            if (flatWaterCode == 0 && this.waterSection.lvl == 0
                                    && this.modelMan.isSourceWaterBlock(Mapper.getBlockId(block))) flatWaterCode = 2;
                            if (flatWaterCode > 1) {
                                this.hasFlatWater = true;
                                if (!this.hasFlatWaterSurface) this.hasFlatWaterSurface = flatWaterCode <= waterScale
                                        || i < 31 * 1024 && FlatWaterSummary.code(rawSectionData[i + 1024]) == 1;
                            }
                        }

                        sectionData[i * 2] = packPartialQuadData(modelId, block, modelMetadata);
                        if (layered) sectionData[i * 2] |= 1L << 42;
                        sectionData[i * 2 + 1] = modelMetadata;

                        notEmpty |= 1L << j;
                        opaque |= ModelQueries._isFullyOpaque(modelMetadata)<<j;
                        pureFluid |= ModelQueries._isFluid(modelMetadata)<<j;
                        partialFluid |= ModelQueries._containsFluid(modelMetadata)<<j;
                    }
                }
                this.flatWaterCodes[i] = (byte) flatWaterCode;
            }
            if (notEmpty != 0) {
                long nonOpaque = (notEmpty^opaque)&~pureFluid;
                long fluid = pureFluid|partialFluid;
                this.opaqueMasks[(i >> 5) - 2] = (int) opaque;
                this.opaqueMasks[(i >> 5) - 1] = (int) (opaque>>>32);
                this.nonOpaqueMasks[(i >> 5) - 2] = (int) nonOpaque;
                this.nonOpaqueMasks[(i >> 5) - 1] = (int) (nonOpaque>>>32);
                this.fluidMasks[(i >> 5) - 2] = (int) fluid;
                this.fluidMasks[(i >> 5) - 1] = (int) (fluid>>>32);

                neighborAcquireMskAndFlags |= getNeighborMsk(notEmpty, i);
                neighborAcquireMskAndFlags |= opaque!=0?(1<<6):0;
                neighborAcquireMskAndFlags |= fluid!=0?(1<<7):0;
                neighborAcquireMskAndFlags |= nonOpaque!=0?(1<<8):0;

                opaque = 0;
                notEmpty = 0;
                pureFluid = 0;
                partialFluid = 0;
            }
        }
        return neighborAcquireMskAndFlags;
    }

    private static int getNeighborMsk(long notEmpty, int i) {
        int packedEmpty = (int) ((notEmpty >>>32)| notEmpty);

        int neighborMsk = 0;
        //-+x
        neighborMsk += packedEmpty&1;//-x
        neighborMsk += (packedEmpty>>>30)&0b10;//+x

        //notEmpty = (notEmpty != 0)?1:0;
        neighborMsk += ((((i - 1) >> 10) == 0) ? 0b100 : 0)*(packedEmpty!=0?1:0);//-y
        neighborMsk += ((((i - 1) >> 10) == 31) ? 0b1000 : 0)*(packedEmpty!=0?1:0);//+y
        neighborMsk += (((((i - 33) >> 5) & 0x1F) == 0) ? 0b10000 : 0)*(((int) notEmpty)!=0?1:0);//-z
        neighborMsk += (((((i - 1) >> 5) & 0x1F) == 31) ? 0b100000 : 0)*((notEmpty >>>32)!=0?1:0);//+z
        return neighborMsk;
    }

    private void acquireNeighborData(WorldSection section, int msk) {
        //TODO: fixme!!! its probably more efficent to just access the raw section array on demand instead of copying it
        if ((msk&1)!=0) {//-x
            var sec = this.world.acquire(section.lvl, section.x - 1, section.y, section.z);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i] = raw[(i<<5)+31];//pull the +x faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }
        if ((msk&2)!=0) {//+x
            var sec = this.world.acquire(section.lvl, section.x + 1, section.y, section.z);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i+32*32] = raw[(i<<5)];//pull the -x faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }

        if ((msk&4)!=0) {//-y
            var sec = this.world.acquire(section.lvl, section.x, section.y - 1, section.z);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i+32*32*2] = raw[i|(0x1F<<10)];//pull the +y faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }
        if ((msk&8)!=0) {//+y
            var sec = this.world.acquire(section.lvl, section.x, section.y + 1, section.z);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i+32*32*3] = raw[i];//pull the -y faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }

        if ((msk&16)!=0) {//-z
            var sec = this.world.acquire(section.lvl, section.x, section.y, section.z - 1);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i+32*32*4] = raw[Integer.expand(i,0b11111_00000_11111)|(0x1F<<5)];//pull the +z faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }
        if ((msk&32)!=0) {//+z
            var sec = this.world.acquire(section.lvl, section.x, section.y, section.z + 1);
            //Note this is not thread safe! (but eh, fk it)
            var raw = sec._unsafeGetRawDataArray();
            for (int i = 0; i < 32*32; i++) {
                this.neighboringFaces[i+32*32*5] = raw[Integer.expand(i,0b11111_00000_11111)];//pull the -z faces from the section
            }
            sec.release(WorldSection.RELEASE_HINT_POSSIBLE_REUSE);
        }
    }

    private static final long LM = (0xFFL<<55);

    private boolean canCullNeighborFace(long neighbor, int face) {
        // Quad axes are Y/Z/X; the source coverage mask uses X/Y/Z.
        return !this.isCoarse || Mipper.canOccludeFace(neighbor, ((face >> 1) + 1) % 3 * 2 + ((face & 1) ^ 1));
    }

    private static boolean shouldMeshNonOpaqueBlockFace(int face, long quad, long meta, long neighborQuad, long neighborMeta) {
        if (((quad^neighborQuad)&(0xFFFFL<<26))==0 && (DISABLE_CULL_SAME_OCCLUDES || ModelQueries.cullsSame(meta))) return false;//This is a hack, if the neigbor and this are the same, dont mesh the face// TODO: FIXME
        if (!ModelQueries.faceExists(meta, face)) return false;//Dont mesh if no face
        if (ModelQueries.faceCanBeOccluded(meta, face)) //TODO: maybe enable this
          if (ModelQueries.faceOccludes(neighborMeta, face^1)) return false;
        return true;
    }

    private static void meshNonOpaqueFace(int face, long quad, long meta, long neighborQuad, long neighborMeta, Mesher mesher) {
        if (shouldMeshNonOpaqueBlockFace(face, quad, meta, neighborQuad, neighborMeta)) {
            mesher.putNext(applyQuadLight(
                    (long) (face&1) |
                    (quad&~LM) |
                    ((ModelQueries.faceUsesSelfLighting(meta, face)?quad:neighborQuad) & LM),
                    meta));
        } else {
            mesher.skip(1);
        }
    }

    private static long applyQuadLight(long quad, long selfmeta) {
        final long BLMSK = 0xFL<<(55+4);//block light mask
        long bl = quad&BLMSK;
        bl = Math.max(bl, ModelQueries.lightEmission(selfmeta)<<(55+4));
        quad &= ~(BLMSK);
        quad |= bl;
        return quad;
    }

    private void generateYZOpaqueInnerGeometry(int axis) {
        for (int layer = 0; layer < 31; layer++) {
            this.blockMesher.auxiliaryPosition = layer;
            int cSkip = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis==0 ?(layer*32+other):(other*32+layer);
                int skipAmount = axis==0?32:1;

                int current = this.opaqueMasks[pidx];
                int next = this.opaqueMasks[pidx + skipAmount];

                int msk = current ^ next;
                if (msk == 0) {
                    cSkip += 32;
                    continue;
                }

                this.blockMesher.skip(cSkip);
                cSkip = 0;

                int faceForwardMsk = msk & current;
                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) this.blockMesher.skip(delta);
                    msk &= ~Integer.lowestOneBit(msk);

                    int facingForward = ((faceForwardMsk >> index) & 1);

                    {
                        int idx = index + (pidx*32);
                        int shift = skipAmount * 32 * 2;

                        //Flip data with respect to facing direction
                        int iA = idx * 2 + (facingForward == 1 ? 0 : shift);
                        int iB = idx * 2 + (facingForward == 1 ? shift : 0);

                        long selfModel = this.sectionData[iA];
                        long selfMeta  = this.sectionData[iA+1];
                        long nextModel = this.sectionData[iB];

                        //Check if next culls this face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            long neighbor = this.sectionData[iB + 1];
                            boolean culls = false;
                            culls |= ((selfModel^nextModel)&(0xFFFFL<<26))==0&&ModelQueries.cullsSame(neighbor);
                            culls |= ModelQueries.faceOccludes(neighbor, (axis << 1) | (1 - facingForward));
                            if (culls) {
                                this.blockMesher.skip(1);
                                continue;
                            }
                        }

                        if (axis == 0 && facingForward == 1) selfModel = this.snowTop(selfModel, iA >> 1);
                        this.blockMesher.putNext(
                            applyQuadLight(
                                ((long) facingForward) |//Facing
                                (selfModel&~LM) |
                                (nextModel&LM),//Apply lighting
                                selfMeta
                            ));
                    }
                }

                this.blockMesher.endRow();
            }
            this.blockMesher.finish();
        }
    }

    private void generateYZOpaqueOuterGeometry(int axis) {
        this.blockMesher.doAuxiliaryFaceOffset = false;
        //Hacky generate section side faces (without check neighbor section)
        for (int side = 0; side < 2; side++) {//-, +
            int layer = side == 0 ? 0 : 31;
            this.blockMesher.auxiliaryPosition = layer;
            int cSkips = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis == 0 ? (layer * 32 + other) : (other * 32 + layer);
                int msk = this.opaqueMasks[pidx];
                if (msk == 0) {
                    cSkips += 32;
                    continue;
                }

                this.blockMesher.skip(cSkips);
                cSkips = 0;

                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) this.blockMesher.skip(delta);
                    msk &= ~Integer.lowestOneBit(msk);

                    {
                        int idx = index + (pidx * 32);


                        int neighborIdx = ((axis+1)*32*32 * 2)+(side)*32*32;
                        long neighborId = this.neighboringFaces[neighborIdx + (other*32) + index];
                        long A = this.sectionData[idx * 2];
                        long selfMeta = this.sectionData[idx * 2 +1];

                        int nib = Mapper.getBlockId(neighborId);
                        if (nib != 0 && this.canCullNeighborFace(neighborId, (axis << 1) | side)) {//Not air
                            //FIXME need to use selfMeta to check for if it can be culled against this block

                            int cid = this.modelMan.getModelId(nib);
                            long meta = this.modelMan.getModelMetadataFromClientId(cid);
                            if (ModelQueries.isFullyOpaque(meta)) {//Dont mesh this face
                                this.blockMesher.skip(1);
                                continue;
                            }

                            //This very funnily causes issues when not combined with meshing non full opaque geometry
                            //TODO:FIXME, when non opaque geometry is added
                            if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                                boolean culls = false;
                                culls |= cid==((A>>26)&0xFFFF)&&ModelQueries.cullsSame(meta);
                                culls |= ModelQueries.faceOccludes(meta, (axis << 1) | (1 - side));
                                if (culls) {
                                    this.blockMesher.skip(1);
                                    continue;
                                }
                            }
                        }



                        if (axis == 0 && side == 1) A = this.snowTop(A, idx);
                        this.blockMesher.putNext(applyQuadLight(
                                ((side == 0) ? 0L : 1L) |
                                (A&~LM) |
                                ((neighborId & (0xFFL << 56)) >>> 1),
                                selfMeta
                                )
                        );
                    }
                }
                this.blockMesher.endRow();
            }

            this.blockMesher.finish();
        }
        this.blockMesher.doAuxiliaryFaceOffset = true;
    }

    private long fluidNeighbor(int index, int face) {
        int x = index & 31, y = index >>> 10, z = (index >>> 5) & 31;
        return switch (face) {
            case 0 -> y == 0 ? this.neighboringFaces[2048 + z * 32 + x] : this.waterSection._unsafeGetRawDataArray()[index - 1024];
            case 1 -> y == 31 ? this.neighboringFaces[3072 + z * 32 + x] : this.waterSection._unsafeGetRawDataArray()[index + 1024];
            case 2 -> z == 0 ? this.neighboringFaces[4096 + y * 32 + x] : this.waterSection._unsafeGetRawDataArray()[index - 32];
            case 3 -> z == 31 ? this.neighboringFaces[5120 + y * 32 + x] : this.waterSection._unsafeGetRawDataArray()[index + 32];
            case 4 -> x == 0 ? this.neighboringFaces[y * 32 + z] : this.waterSection._unsafeGetRawDataArray()[index - 1];
            case 5 -> x == 31 ? this.neighboringFaces[1024 + y * 32 + z] : this.waterSection._unsafeGetRawDataArray()[index + 1];
            default -> throw new IllegalArgumentException();
        };
    }

    /** The proof-aware path also owns unknown fluids in this section, keeping both sides of mixed boundaries. */
    private void generateFlatWaterFluidGeometry() {
        long[] raw = this.waterSection._unsafeGetRawDataArray();
        int scale = 1 << this.waterSection.lvl;
        int[] xRows = this.flatWaterXRows;
        Arrays.fill(xRows,0);
        Arrays.fill(this.flatWaterSurfaceMasks,0);
        if (!this.hasFlatWaterSurface) {
            for (int z = 0; z < 32 && !this.hasFlatWaterSurface; z++) {
                int mask = this.fluidMasks[31 * 32 + z];
                while (mask != 0) {
                    int x = Integer.numberOfTrailingZeros(mask);mask &= mask - 1;
                    if (this.flatWaterCodes[31 * 1024 + z * 32 + x] > 1
                            && this.waterCode(this.neighboringFaces[3072 + z * 32 + x]) == 1) {
                        this.hasFlatWaterSurface = true;break;
                    }
                }
            }
        }
        if (!this.hasFlatWaterSurface) {
            for (int axis = 0; axis < 2; axis++) {
                this.blockMesher.axis = axis;
                this.generateYZFluidInnerGeometry(axis);
            }
            this.generateXInnerFluidGeometry();
            for (var mesher : this.xAxisMeshers) mesher.finish();
            for (int y = 0; y < 32; y++) for (int z = 0; z < 32; z++) {
                int mask = this.fluidMasks[y * 32 + z];
                xRows[y] |= (mask & 1) << z;
                xRows[31 * 32 + y] |= (mask >>> 31) << z;
            }
        } else {
        Arrays.fill(this.flatWaterSurfaceXRows,0);
        Arrays.fill(this.flatWaterOpaqueXRows,0);
        Arrays.fill(this.flatWaterSurfaceRowCodes,(byte)0);
        Arrays.fill(this.flatWaterSurfaceXRowCodes,(byte)0);
        for (int y = 0; y < 32; y++) for (int z = 0; z < 32; z++) {
            int opaque = this.opaqueMasks[y * 32 + z];
            while (opaque != 0) {
                int x = Integer.numberOfTrailingZeros(opaque);opaque &= opaque - 1;
                this.flatWaterOpaqueXRows[x * 32 + y] |= 1 << z;
            }
            int mask = this.fluidMasks[y * 32 + z];
            while (mask != 0) {
                int x = Integer.numberOfTrailingZeros(mask);mask &= mask - 1;xRows[x * 32 + y] |= 1 << z;
                int index = y * 1024 + z * 32 + x, code = this.flatWaterCodes[index];
                if (code > 1 && (code - 1 < scale || this.waterCode(this.fluidNeighbor(index,1)) == 1)) {
                    this.flatWaterSurfaceMasks[y * 32 + z] |= 1 << x;
                    this.flatWaterSurfaceXRows[x * 32 + y] |= 1 << z;
                    int rowCode = this.flatWaterSurfaceRowCodes[y * 32 + z];
                    this.flatWaterSurfaceRowCodes[y * 32 + z] = (byte) (rowCode == 0 || rowCode == code ? code : -1);
                    int xRowCode = this.flatWaterSurfaceXRowCodes[x * 32 + y];
                    this.flatWaterSurfaceXRowCodes[x * 32 + y] = (byte) (xRowCode == 0 || xRowCode == code ? code : -1);
                }
            }
        }
        this.generateFlatWaterFluidInnerGeometry(scale);
        }
        for (int face = 0; face < 6; face++) {
            int axis = face >>> 1;
            this.blockMesher.axis = axis;
            this.blockMesher.doAuxiliaryFaceOffset = false;
            int layer = (face & 1) == 0 ? 0 : 31;
                this.blockMesher.auxiliaryPosition = layer;
                for (int row = 0; row < 32; row++) {
                    int rowMask = axis == 0 ? this.fluidMasks[layer * 32 + row]
                            : axis == 1 ? this.fluidMasks[row * 32 + layer] : xRows[layer * 32 + row];
                    int previous = -1;
                    while (rowMask != 0) {
                        int column = Integer.numberOfTrailingZeros(rowMask);
                        rowMask &= rowMask - 1;
                        this.blockMesher.skip(column - previous - 1);previous = column;
                        // X meshers swizzle the scan's vertical and horizontal dimensions on emission.
                        int index = axis == 0 ? (layer * 1024 + row * 32 + column)
                                : axis == 1 ? (row * 1024 + layer * 32 + column)
                                : (row * 1024 + column * 32 + layer);
                        long voxel = raw[index], neighbor = this.fluidNeighbor(index, face);
                        int code = this.flatWaterCodes[index], other = this.waterCode(neighbor);
                        boolean certified = code > 1, partialTop = certified && code - 1 < scale;
                        if (axis == 0 && certified && other > 1 && (face == 1 && !partialTop || face == 0 && other - 1 == scale)) {
                            this.blockMesher.skip(1);continue;
                        }
                        boolean surface = (this.flatWaterSurfaceMasks[index >>> 5] & (1 << (index & 31))) != 0;
                        boolean otherSurfaceKnown = other > 1 && (other - 1 < scale || (index >>> 10) < 31);
                        boolean otherSurface = other > 1 && other - 1 < scale;
                        if (axis != 0 && other > 1) {
                            if (!otherSurface && otherSurfaceKnown) {
                                int base = axis == 1 ? 4096 + (face & 1) * 1024 : (face & 1) * 1024;
                                long aboveOther = this.neighboringFaces[base + (index >>> 10) * 32 + 32 + (axis == 1 ? index & 31 : (index >>> 5) & 31)];
                                otherSurface = this.waterCode(aboveOther) == 1;
                            }
                            if (certified && other == code && otherSurfaceKnown && surface == otherSurface) {this.blockMesher.skip(1);continue;}
                        }
                        int model = (int) (this.sectionData[index * 2] >>> 26) & 65535;
                        long metadata = this.sectionData[index * 2 + 1];
                        if (ModelQueries.containsFluid(metadata)) {
                            model = this.modelMan.getFluidClientStateId(model);
                            metadata = this.modelMan.getModelMetadataFromClientId(model);
                        }
                        int neighborModel = Mapper.isAir(neighbor) ? 0 : this.modelMan.getModelId(Mapper.getBlockId(neighbor));
                        long neighborMetadata = neighborModel == 0 ? 0 : this.modelMan.getModelMetadataFromClientId(neighborModel);
                        boolean neighborFluid = ModelQueries.isFluid(neighborMetadata) || ModelQueries.containsFluid(neighborMetadata);
                        boolean visible;
                        if (face == 1 && partialTop) visible = true;
                        else if (face == 0 && other > 1 && other - 1 < scale) visible = true;
                        else if (axis != 0 && (certified || other > 1)) {
                            visible = true;
                            if (!neighborFluid && this.canCullNeighborFace(neighbor,face)
                                    && ModelQueries.faceOccludes(neighborMetadata, face ^ 1)) visible = false;
                        } else if (axis == 0 && certified && other > 1) {
                            visible = face == 0 ? other - 1 != scale : false;
                        } else {
                            visible = true;
                            if (!Mapper.isAir(neighbor) && this.canCullNeighborFace(neighbor,face)) {
                                if (ModelQueries.containsFluid(neighborMetadata)) neighborModel = this.modelMan.getFluidClientStateId(neighborModel);
                                visible = !((axis == 0 || !this.modelMan.isWaterModel(model)) && ModelQueries.cullsSame(metadata) && neighborModel == model)
                                        && !ModelQueries.faceOccludes(neighborMetadata, face ^ 1);
                            }
                        }
                        if (!visible) { this.blockMesher.skip(1);continue; }
                        long quad = packPartialQuadData(model,voxel,metadata);
                        quad = (quad & ~LM) | ((neighbor & (255L << 56)) >>> 1) | (face & 1);
                        if (surface && (face == 1 || axis != 0)) {
                            quad |= Long.MIN_VALUE | ((long) (scale - (code - 1)) << 42);
                            // Auxiliary bits are stripped by emitQuad; distinguish vertical cells while merging horizontally.
                            if (axis != 0) quad |= (long) (index >>> 10) << 3;
                        }
                        this.blockMesher.putNext(applyQuadLight(quad,metadata));
                    }
                    this.blockMesher.skip(31 - previous);
                    this.blockMesher.endRow();
                }
                this.blockMesher.finish();
        }
        this.blockMesher.doAuxiliaryFaceOffset = true;
    }

    private void generateFlatWaterFluidInnerGeometry(int scale) {
        long[] raw = this.waterSection._unsafeGetRawDataArray();
        var positive = this.blockMesher;
        var negative = this.seondaryblockMesher;
        positive.doAuxiliaryFaceOffset = negative.doAuxiliaryFaceOffset = false;
        for (int axis = 0; axis < 3; axis++) {
            positive.axis = negative.axis = axis;
            int step = axis == 0 ? 1024 : axis == 1 ? 32 : 1;
            for (int layer = 0; layer < 31; layer++) {
                positive.auxiliaryPosition = layer;
                negative.auxiliaryPosition = layer + 1;
                int cSkip = 0;
                for (int row = 0; row < 32; row++) {
                    int rowA = axis == 0 ? layer * 32 + row : axis == 1 ? row * 32 + layer : layer * 32 + row;
                    int rowB = rowA + (axis == 0 ? 32 : axis == 1 ? 1 : 32);
                    int fluidA = axis == 2 ? this.flatWaterXRows[rowA] : this.fluidMasks[rowA];
                    int fluidB = axis == 2 ? this.flatWaterXRows[rowB] : this.fluidMasks[rowB];
                    int opaqueA = axis == 2 ? this.flatWaterOpaqueXRows[rowA] : this.opaqueMasks[rowA];
                    int opaqueB = axis == 2 ? this.flatWaterOpaqueXRows[rowB] : this.opaqueMasks[rowB];
                    int surfaceA = axis == 2 ? this.flatWaterSurfaceXRows[rowA] : this.flatWaterSurfaceMasks[rowA];
                    int surfaceB = axis == 2 ? this.flatWaterSurfaceXRows[rowB] : this.flatWaterSurfaceMasks[rowB];
                    int candidates = ((fluidA | opaqueA) ^ (fluidB | opaqueB)) & (fluidA | fluidB);
                    if (axis == 0) candidates |= surfaceA & fluidA;
                    else {
                        int extra = (surfaceA | surfaceB) & fluidA & fluidB;
                        byte[] codes = axis == 2 ? this.flatWaterSurfaceXRowCodes : this.flatWaterSurfaceRowCodes;
                        if (codes[rowA] > 1 && codes[rowA] == codes[rowB]) extra &= ~(surfaceA & surfaceB);
                        candidates |= extra;
                    }
                    if (candidates == 0) {cSkip += 32;continue;}
                    positive.skip(cSkip);negative.skip(cSkip);cSkip = 0;
                    int previous = -1;
                    while (candidates != 0) {
                        int column = Integer.numberOfTrailingZeros(candidates);candidates &= candidates - 1;
                        positive.skip(column - previous - 1);negative.skip(column - previous - 1);previous = column;
                        int a = axis == 0 ? layer * 1024 + row * 32 + column
                                : axis == 1 ? row * 1024 + layer * 32 + column : row * 1024 + column * 32 + layer;
                        int b = a + step;
                        int codeA = this.flatWaterCodes[a], codeB = this.flatWaterCodes[b];
                        boolean surfA = (surfaceA & (1 << column)) != 0, surfB = (surfaceB & (1 << column)) != 0;
                        boolean isFluidA = (fluidA & (1 << column)) != 0, isFluidB = (fluidB & (1 << column)) != 0;
                        int modelA = (int) (this.sectionData[a * 2] >>> 26) & 65535;
                        int modelB = (int) (this.sectionData[b * 2] >>> 26) & 65535;
                        long metadataA = this.sectionData[a * 2 + 1], metadataB = this.sectionData[b * 2 + 1];
                        if (ModelQueries.containsFluid(metadataA)) {modelA = this.modelMan.getFluidClientStateId(modelA);metadataA = this.modelMan.getModelMetadataFromClientId(modelA);}
                        if (ModelQueries.containsFluid(metadataB)) {modelB = this.modelMan.getFluidClientStateId(modelB);metadataB = this.modelMan.getModelMetadataFromClientId(modelB);}
                        for (int side = 0; side < 2; side++) {
                            var mesher = side == 0 ? positive : negative;
                            boolean selfFluid = side == 0 ? isFluidA : isFluidB, otherFluid = side == 0 ? isFluidB : isFluidA;
                            int code = side == 0 ? codeA : codeB, other = side == 0 ? codeB : codeA;
                            boolean surface = side == 0 ? surfA : surfB, otherSurface = side == 0 ? surfB : surfA;
                            int face = axis * 2 + (side == 0 ? 1 : 0);
                            long metadata = side == 0 ? metadataA : metadataB, neighborMetadata = side == 0 ? metadataB : metadataA;
                            boolean visible = selfFluid;
                            if (visible && axis == 0 && code > 1 && other > 1
                                    && (side == 0 && code - 1 == scale || side == 1 && other - 1 == scale)) visible = false;
                            else if (visible && axis != 0 && otherFluid && (code > 1 && other == code && surface == otherSurface || !surface && !otherSurface)) visible = false;
                            else if (visible && (face == 1 && code > 1 && code - 1 < scale || face == 0 && other > 1 && other - 1 < scale)) visible = true;
                            else if (visible) visible = !otherFluid && !ModelQueries.isFullyOpaque(neighborMetadata)
                                    && !ModelQueries.faceOccludes(neighborMetadata,face ^ 1) || axis != 0 && otherFluid && (code > 1 || other > 1);
                            if (!visible) {mesher.skip(1);continue;}
                            int index = side == 0 ? a : b;
                            long quad = packPartialQuadData(side == 0 ? modelA : modelB,raw[index],metadata);
                            quad = (quad & ~LM) | ((raw[side == 0 ? b : a] & (255L << 56)) >>> 1) | (face & 1);
                            if (surface && (face == 1 || axis != 0)) {
                                quad |= Long.MIN_VALUE | ((long) (scale - (code - 1)) << 42);
                                if (axis != 0) quad |= (long) (index >>> 10) << 3;
                            }
                            mesher.putNext(applyQuadLight(quad,metadata));
                        }
                    }
                    positive.skip(31 - previous);negative.skip(31 - previous);
                    positive.endRow();negative.endRow();
                }
                positive.finish();negative.finish();
            }
        }
        positive.doAuxiliaryFaceOffset = negative.doAuxiliaryFaceOffset = true;
    }

    private void generateYZFluidInnerGeometry(int axis) {
        for (int layer = 0; layer < 31; layer++) {
            this.blockMesher.auxiliaryPosition = layer;
            int cSkip = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis==0 ?(layer*32+other):(other*32+layer);
                int skipAmount = axis==0?32:1;

                //TODO: this needs to take into account opaqueMasks to not mesh any faces with it set
                int current = this.fluidMasks[pidx];
                int next = this.fluidMasks[pidx + skipAmount];

                int msk = (current | this.opaqueMasks[pidx]) ^ (next | this.opaqueMasks[pidx + skipAmount]);
                msk &= current|next;
                if (msk == 0) {
                    cSkip += 32;
                    continue;
                }

                this.blockMesher.skip(cSkip);
                cSkip = 0;

                int faceForwardMsk = msk & current;
                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) this.blockMesher.skip(delta);
                    msk &= ~Integer.lowestOneBit(msk);

                    int facingForward = ((faceForwardMsk >> index) & 1);

                    {
                        int idx = index + (pidx*32);

                        int a = idx*2;
                        int b = (idx + skipAmount * 32) * 2;

                        //Flip data with respect to facing direction
                        int ai = facingForward == 1 ? a : b;
                        int bi = facingForward == 1 ? b : a;

                        //TODO: check if must cull against next entries face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {//TODO:SELF OCCLUSION
                            if (ModelQueries.faceOccludes(this.sectionData[bi + 1], (axis << 1) | (1 - facingForward))) {
                                this.blockMesher.skip(1);
                                continue;
                            }
                        }

                        long A = this.sectionData[ai];
                        long Am = this.sectionData[ai+1];
                        //If it isnt a fluid but contains one,
                        if (ModelQueries.containsFluid(Am)) {
                            int modelId = (int) ((A>>26)&0xFFFF);
                            A &= ~(0xFFFFL<<26);
                            int fluidId = this.modelMan.getFluidClientStateId(modelId);
                            A |= Integer.toUnsignedLong(fluidId)<<26;
                            Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                            //Update quad typing info
                            A &= ~0b110L; A |= getQuadTyping(Am);
                        }

                        long lighter = this.sectionData[bi];
                        //if (!ModelQueries.faceUsesSelfLighting(Am, facingForward|(axis*2))) {//TODO: check this is right
                        //    lighter = this.sectionData[bi];
                        //}

                        this.blockMesher.putNext(applyQuadLight(
                                ((long) facingForward) |//Facing
                                (A&~LM) |
                                (lighter&LM),//Apply lighting
                                Am)
                        );
                    }
                }

                this.blockMesher.endRow();
            }
            this.blockMesher.finish();
        }
    }

    private void generateYZFluidOuterGeometry(int axis) {
        this.blockMesher.doAuxiliaryFaceOffset = false;
        //Hacky generate section side faces (without check neighbor section)
        for (int side = 0; side < 2; side++) {//-, +
            int layer = side == 0 ? 0 : 31;
            this.blockMesher.auxiliaryPosition = layer;
            int cSkips = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis == 0 ? (layer * 32 + other) : (other * 32 + layer);
                int msk = this.fluidMasks[pidx];
                if (msk == 0) {
                    cSkips += 32;
                    continue;
                }

                this.blockMesher.skip(cSkips);
                cSkips = 0;

                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) this.blockMesher.skip(delta);
                    msk &= ~Integer.lowestOneBit(msk);

                    {
                        int idx = index + (pidx * 32);


                        int neighborIdx = ((axis+1)*32*32 * 2)+(side)*32*32;
                        long neighborId = this.neighboringFaces[neighborIdx + (other*32) + index];

                        long A = this.sectionData[idx * 2];
                        long Am = this.sectionData[idx * 2 + 1];

                        if (ModelQueries.containsFluid(Am)) {
                            int modelId = (int) ((A>>26)&0xFFFF);
                            A &= ~(0xFFFFL<<26);
                            int fluidId = this.modelMan.getFluidClientStateId(modelId);
                            A |= Integer.toUnsignedLong(fluidId)<<26;
                            Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                            //We need to update the typing info for A
                            A &= ~0b110L; A |= getQuadTyping(Am);
                        }

                        //Check and test if can cull W.R.T neighbor
                        if (Mapper.getBlockId(neighborId) != 0 && this.canCullNeighborFace(neighborId, (axis << 1) | side)) {//Not air
                            int modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                            long meta = this.modelMan.getModelMetadataFromClientId(modelId);
                            if (ModelQueries.containsFluid(meta)) {
                                modelId = this.modelMan.getFluidClientStateId(modelId);
                            }
                            if ((axis == 0 || !this.modelMan.isWaterModel((int)(A >>> 26) & 65535)) && ModelQueries.cullsSame(Am)) {
                                if (modelId == ((A>>26)&0xFFFF)) {
                                    this.blockMesher.skip(1);
                                    continue;
                                }
                            }

                            if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                                if (ModelQueries.faceOccludes(meta, (axis << 1) | (1 - side))) {
                                    this.blockMesher.skip(1);
                                    continue;
                                }
                            }
                        }

                        this.blockMesher.putNext(applyQuadLight(
                                (side == 0 ? 0L : 1L) |
                                (A&~LM) |
                                ((neighborId&(0xFFL<<56))>>>1),
                                Am)
                        );
                    }
                }
                this.blockMesher.endRow();
            }
            this.blockMesher.finish();
        }
        this.blockMesher.doAuxiliaryFaceOffset = true;
    }

    private void generateYZNonOpaqueInnerGeometry(int axis) {
        //Note: think is ok to just reuse.. blockMesher
        this.seondaryblockMesher.doAuxiliaryFaceOffset = false;
        this.blockMesher.axis = axis;
        this.seondaryblockMesher.axis = axis;
        for (int layer = 1; layer < 31; layer++) {//(should be 1->31, then have outer face mesher)
            this.blockMesher.auxiliaryPosition = layer;
            this.seondaryblockMesher.auxiliaryPosition = layer;
            int cSkip = 0;
            for (int other = 0; other < 32; other++) {//TODO: need to do the faces that border sections
                int pidx = axis == 0 ? (layer * 32 + other) : (other * 32 + layer);
                int skipAmount = axis==0?32*32:32;

                int msk = this.nonOpaqueMasks[pidx];

                if (msk == 0) {
                    cSkip += 32;
                    continue;
                }

                this.blockMesher.skip(cSkip);
                this.seondaryblockMesher.skip(cSkip);
                cSkip = 0;

                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) {
                        this.blockMesher.skip(delta);
                        this.seondaryblockMesher.skip(delta);
                    }
                    msk &= ~Integer.lowestOneBit(msk);

                    {
                        int idx = index + (pidx * 32);

                        long A = this.sectionData[idx * 2];
                        long B = this.sectionData[idx * 2+1];

                        meshNonOpaqueFace((axis<<1)|0, A, B, this.sectionData[(idx-skipAmount)*2], this.sectionData[(idx-skipAmount)*2+1], this.seondaryblockMesher);//-
                        long next = this.sectionData[(idx+skipAmount)*2], nextMeta = this.sectionData[(idx+skipAmount)*2+1];
                        if (this.snowSection != null && axis == 0) {
                            if (shouldMeshNonOpaqueBlockFace(1, A, B, next, nextMeta)) {
                                long top = this.snowTop(A, idx);
                                this.blockMesher.putNext(applyQuadLight(1L | (top & ~LM)
                                        | ((ModelQueries.faceUsesSelfLighting(B, 1) ? A : next) & LM), B));
                            } else this.blockMesher.skip(1);
                        } else meshNonOpaqueFace((axis<<1)|1, A, B, next, nextMeta, this.blockMesher);//+
                    }
                }
                this.blockMesher.endRow();
                this.seondaryblockMesher.endRow();
            }
            this.blockMesher.finish();
            this.seondaryblockMesher.finish();
        }
    }

    private void generateYZNonOpaqueOuterGeometry(int axis) {
        //Note: think is ok to just reuse.. blockMesher
        this.seondaryblockMesher.doAuxiliaryFaceOffset = false;
        this.blockMesher.axis = axis;
        this.seondaryblockMesher.axis = axis;
        for (int side = 0; side < 2; side++) {//-, +
            int layer = side == 0 ? 0 : 31;
            int skipAmount = (axis==0?32*32:32) * (1-(side*2));
            this.blockMesher.auxiliaryPosition = layer;
            this.seondaryblockMesher.auxiliaryPosition = layer;
            int cSkips = 0;
            for (int other = 0; other < 32; other++) {
                int pidx = axis == 0 ? (layer * 32 + other) : (other * 32 + layer);
                int msk = this.nonOpaqueMasks[pidx];
                if (msk == 0) {
                    cSkips += 32;
                    continue;
                }

                this.blockMesher.skip(cSkips);
                this.seondaryblockMesher.skip(cSkips);
                cSkips = 0;

                int cIdx = -1;
                while (msk != 0) {
                    int index = Integer.numberOfTrailingZeros(msk);//Is also the x-axis index
                    int delta = index - cIdx - 1;
                    cIdx = index; //index--;
                    if (delta != 0) {
                        this.blockMesher.skip(delta);
                        this.seondaryblockMesher.skip(delta);
                    }
                    msk &= ~Integer.lowestOneBit(msk);

                    {
                        int idx = index + (pidx * 32);


                        int neighborIdx = ((axis+1)*32*32 * 2)+(side)*32*32;
                        long neighborId = this.neighboringFaces[neighborIdx + (other*32) + index];

                        long A = this.sectionData[idx * 2];
                        long Am = this.sectionData[idx * 2 + 1];

                        boolean fail = false;
                        //Check and test if can cull W.R.T neighbor
                        if (Mapper.getBlockId(neighborId) != 0 && this.canCullNeighborFace(neighborId, (axis << 1) | side)) {//Not air
                            int modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));


                            if (ModelQueries.cullsSame(Am) && modelId == ((A>>26)&0xFFFF)) {//TODO: FIXME, this technically isnt correct as need to check self occulsion, thinks?
                                //TODO: check self occlsuion in the if statment
                                fail = true;
                            } else {
                                long meta = this.modelMan.getModelMetadataFromClientId(modelId);

                                if ((this.isCoarse || !ModelQueries.faceHasLayers(Am, (axis << 1) | side))
                                        && ModelQueries.faceOccludes(meta, (axis << 1) | (1 - side))) {
                                    fail = true;
                                }
                            }
                        }

                        long nA = this.sectionData[(idx+skipAmount) * 2];
                        long nB = this.sectionData[(idx+skipAmount) * 2 + 1];
                        boolean failB = false;
                        //TODO: check self occlusion

                        if (ModelQueries.cullsSame(nB) && (nA&(0xFFFFL<<26)) == (A&(0xFFFFL<<26))) {//TODO: FIXME, this technically isnt correct as need to check self occulsion, thinks?
                            //TODO: check self occlsuion in the if statment
                            failB = true;
                        } else {
                            if ((this.isCoarse || !ModelQueries.faceHasLayers(Am, (axis << 1) | (1 - side)))
                                    && ModelQueries.faceOccludes(nB, (axis << 1) | (side))) {
                                failB = true;
                            }
                        }


                        //TODO: LIGHTING
                        if (ModelQueries.faceExists(Am, (axis<<1)|1) && ((side==1&&!fail) || (side==0&&!failB))) {
                            long top = axis == 0 ? this.snowTop(A, idx) : A;
                            this.blockMesher.putNext(applyQuadLight(
                                    (long) (false ? 0L : 1L) |
                                    top |
                                    0,//((ModelQueries.faceUsesSelfLighting(B, (axis<<1)|1)?A:) & (0xFFL << 55))//TODO:THIS
                                    Am)
                            );
                        } else {
                            this.blockMesher.skip(1);
                        }

                        if (ModelQueries.faceExists(Am, (axis<<1)|0) && ((side==0&&!fail) || (side==1&&!failB))) {
                            this.seondaryblockMesher.putNext(applyQuadLight(
                                    (long) (true ? 0L : 1L) |
                                    A |
                                    0,//(((0xFFL) & 0xFF) << 55)//TODO:THIS
                                    Am)
                            );
                        } else {
                            this.seondaryblockMesher.skip(1);
                        }
                    }
                }
                this.blockMesher.endRow();
                this.seondaryblockMesher.endRow();
            }
            this.blockMesher.finish();
            this.seondaryblockMesher.finish();
        }
    }

    private void generateYZFaces(int flags) {
        for (int axis = 0; axis < 2; axis++) {//Y then Z
            this.blockMesher.axis = axis;

            if ((flags & 1) != 0) {
                this.generateYZOpaqueInnerGeometry(axis);
                this.generateYZOpaqueOuterGeometry(axis);
            }

            if ((flags & 2) != 0 && !this.hasFlatWater) {
                this.generateYZFluidInnerGeometry(axis);
                this.generateYZFluidOuterGeometry(axis);
            }
            if (CHECK_NEIGHBOR_FACE_OCCLUSION && (flags & 4) != 0) {
                this.generateYZNonOpaqueInnerGeometry(axis);
                this.generateYZNonOpaqueOuterGeometry(axis);
            }
        }
    }


    private final Mesher[] xAxisMeshers = new Mesher[32];
    private final Mesher[] secondaryXAxisMeshers = new Mesher[32];
    {
        for (int i = 0; i < 32; i++) {
            var mesher = new Mesher();
            mesher.auxiliaryPosition = i;
            mesher.axis = 2;//X axis
            this.xAxisMeshers[i] = mesher;
        }
        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
            for (int i = 0; i < 32; i++) {
                var mesher = new Mesher();
                mesher.auxiliaryPosition = i;
                mesher.axis = 2;//X axis
                mesher.doAuxiliaryFaceOffset = false;
                this.secondaryXAxisMeshers[i] = mesher;
            }
        }
    }

    private static final long X_I_MSK = 0x4210842108421L;

    private void generateXOpaqueInnerGeometry() {
        for (int y = 0; y < 32; y++) {
            long sumA = 0;
            long sumB = 0;
            long sumC = 0;
            int partialHasCount = -1;
            int msk = 0;
            for (int z = 0; z < 32; z++) {
                int lMsk = this.opaqueMasks[y*32+z];
                msk = (lMsk^(lMsk>>>1));
                //TODO: fixme? doesnt this generate extra geometry??
                msk &= -1>>>1;//Remove top bit as we dont actually know/have the data for that slice

                //Always increment cause can do funny trick (i.e. -1 on skip amount)
                sumA += X_I_MSK;
                sumB += X_I_MSK;
                sumC += X_I_MSK;

                partialHasCount &= ~msk;

                if (z == 30 && partialHasCount != 0) {//Hackfix for incremental count overflow issue
                    int cmsk = partialHasCount;
                    while (cmsk!=0) {
                        int index = Integer.numberOfTrailingZeros(cmsk);
                        cmsk &= ~Integer.lowestOneBit(cmsk);
                        //TODO: fixme! check this is correct or if should be 30
                        this.xAxisMeshers[index].skip(31);
                    }
                    //Clear the sum
                    sumA &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount), X_I_MSK)*0x1F);
                    sumB &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount)>>11, X_I_MSK)*0x1F);
                    sumC &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount)>>22, X_I_MSK)*0x1F);
                }

                if (msk == 0) {
                    continue;
                }

                /*
                {//Dont need this as can just increment everything then -1 in mask
                    //Compute and increment skips for indexes
                    long imsk = Integer.toUnsignedLong(~msk);// we only want to increment where there isnt a face
                    sumA += Long.expand(imsk, X_I_MSK);
                    sumB += Long.expand(imsk>>11, X_I_MSK);
                    sumC += Long.expand(imsk>>22, X_I_MSK);
                }*/

                int faceForwardMsk = msk&lMsk;
                int iter = msk;
                while (iter!=0) {
                    int index = Integer.numberOfTrailingZeros(iter);
                    iter &= ~Integer.lowestOneBit(iter);

                    var mesher = this.xAxisMeshers[index];

                    int skipCount;//Compute the skip count
                    {//TODO: Branch-less
                        //Compute skip and clear
                        if (index<11) {
                            skipCount = (int) (sumA>>(index*5));
                            sumA &= ~(0x1FL<<(index*5));
                        } else if (index<22) {
                            skipCount = (int) (sumB>>((index-11)*5));
                            sumB &= ~(0x1FL<<((index-11)*5));
                        } else {
                            skipCount = (int) (sumC>>((index-22)*5));
                            sumC &= ~(0x1FL<<((index-22)*5));
                        }
                        skipCount &= 0x1F;
                        skipCount--;
                    }

                    if (skipCount != 0) {
                        mesher.skip(skipCount);
                    }

                    int facingForward = ((faceForwardMsk>>index)&1);
                    {
                        int idx = index + (z * 32) + (y * 32 * 32);
                        //TODO: swap this out for something not getting the next entry

                        //Flip data with respect to facing direction
                        int iA = idx * 2 + (facingForward == 1 ? 0 : 2);
                        int iB = idx * 2 + (facingForward == 1 ? 2 : 0);

                        //Check if next culls this face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            //TODO: check self occlsuion
                            if (ModelQueries.faceOccludes(this.sectionData[iB + 1], (2 << 1) | (1 - facingForward))) {
                                mesher.skip(1);
                                continue;
                            }
                        }

                        long selfModel = this.sectionData[iA];
                        long selfMeta  = this.sectionData[iA+1];
                        long nextModel = this.sectionData[iB];

                        //Example thing thats just wrong but as example
                        mesher.putNext(applyQuadLight(
                                ((long) facingForward) |//Facing
                                (selfModel&~LM) |
                                (nextModel&LM),//TODO FIX THIS (self lighting)
                                selfMeta
                                )
                        );
                    }
                }
            }

            //Need to skip the remaining entries in the skip array
            {
                msk = ~msk;//Invert the mask as we only need to set stuff that isnt 0
                while (msk!=0) {
                    int index = Integer.numberOfTrailingZeros(msk);
                    msk &= ~Integer.lowestOneBit(msk);
                    int skipCount;
                    if (index < 11) {
                        skipCount = (int) (sumA>>(index*5));
                    } else if (index<22) {
                        skipCount = (int) (sumB>>((index-11)*5));
                    } else {
                        skipCount = (int) (sumC>>((index-22)*5));
                    }
                    skipCount &= 0x1F;

                    if (skipCount != 0) {
                        this.xAxisMeshers[index].skip(skipCount);
                    }
                }
            }
        }
    }

    private void generateXOuterOpaqueGeometry() {
        //Generate the side faces, hackily, using 0 and 31 mesher

        var ma = this.xAxisMeshers[0];
        var mb = this.xAxisMeshers[31];
        ma.finish();
        mb.finish();
        ma.doAuxiliaryFaceOffset = false;
        mb.doAuxiliaryFaceOffset = false;

        for (int y = 0; y < 32; y++) {
            int skipA = 0;
            int skipB = 0;
            for (int z = 0; z < 32; z++) {
                int i = y*32+z;
                int msk = this.opaqueMasks[i];
                if ((msk & 1) != 0) {//-x
                    long neighborId = this.neighboringFaces[i];
                    boolean oki = true;
                    if (Mapper.getBlockId(neighborId) != 0 && this.canCullNeighborFace(neighborId, 4)) {//Not air
                        long meta = this.modelMan.getModelMetadataFromClientId(this.modelMan.getModelId(Mapper.getBlockId(neighborId)));
                        if (ModelQueries.isFullyOpaque(meta)) {
                            oki = false;
                        } else if (CHECK_NEIGHBOR_FACE_OCCLUSION && ModelQueries.faceOccludes(meta, (2 << 1) | (1 - 0))) {
                            //TODO check self occlsion
                            oki = false;
                        }
                    }
                    if (oki) {
                        ma.skip(skipA); skipA = 0;
                        long A = this.sectionData[(i<<5) * 2];
                        long Am = this.sectionData[(i<<5) * 2+1];
                        ma.putNext(applyQuadLight(
                                0L |
                                (A&~LM) |
                                ((neighborId&(0xFFL<<56))>>>1),
                                Am
                                )
                        );
                    } else {skipA++;}
                } else {skipA++;}

                if ((msk & (1<<31)) != 0) {//+x
                    long neighborId = this.neighboringFaces[i+32*32];
                    boolean oki = true;
                    if (Mapper.getBlockId(neighborId) != 0 && this.canCullNeighborFace(neighborId, 5)) {//Not air
                        long meta = this.modelMan.getModelMetadataFromClientId(this.modelMan.getModelId(Mapper.getBlockId(neighborId)));
                        if (ModelQueries.isFullyOpaque(meta)) {
                            oki = false;
                        } else if (CHECK_NEIGHBOR_FACE_OCCLUSION && ModelQueries.faceOccludes(meta, (2 << 1) | (1 - 1))) {
                            //TODO check self occlsion
                            oki = false;
                        }
                    }
                    if (oki) {
                        mb.skip(skipB); skipB = 0;
                        long A = this.sectionData[(i*32+31) * 2];
                        long Am = this.sectionData[(i*32+31) * 2+1];
                        mb.putNext(applyQuadLight(
                                1L |
                                (A&~LM) |
                                ((neighborId&(0xFFL<<56))>>>1),
                                Am
                                )
                        );
                    } else {skipB++;}
                } else {skipB++;}
            }
            ma.skip(skipA);
            mb.skip(skipB);
        }

        ma.finish();
        mb.finish();
        ma.doAuxiliaryFaceOffset = true;
        mb.doAuxiliaryFaceOffset = true;
    }

    private void generateXInnerFluidGeometry() {
        for (int y = 0; y < 32; y++) {
            long sumA = 0;
            long sumB = 0;
            long sumC = 0;
            int partialHasCount = -1;
            int msk = 0;
            for (int z = 0; z < 32; z++) {
                int oMsk = this.opaqueMasks[y*32+z];
                int fMsk = this.fluidMasks[y*32+z];
                int lMsk = oMsk|fMsk;
                msk = (lMsk^(lMsk>>>1));
                //TODO: fixme? doesnt this generate extra geometry??
                msk &= -1>>>1;//Remove top bit as we dont actually know/have the data for that slice

                //Dont generate geometry for opaque faces
                msk &= fMsk|(fMsk>>1);

                //Always increment cause can do funny trick (i.e. -1 on skip amount)
                sumA += X_I_MSK;
                sumB += X_I_MSK;
                sumC += X_I_MSK;

                partialHasCount &= ~msk;

                if (z == 30 && partialHasCount != 0) {//Hackfix for incremental count overflow issue
                    int cmsk = partialHasCount;
                    while (cmsk!=0) {
                        int index = Integer.numberOfTrailingZeros(cmsk);
                        cmsk &= ~Integer.lowestOneBit(cmsk);
                        //TODO: fixme! check this is correct or if should be 30
                        this.xAxisMeshers[index].skip(31);
                    }
                    //Clear the sum
                    sumA &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount), X_I_MSK)*0x1F);
                    sumB &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount)>>11, X_I_MSK)*0x1F);
                    sumC &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount)>>22, X_I_MSK)*0x1F);
                }

                if (msk == 0) {
                    continue;
                }

                int faceForwardMsk = msk&lMsk;
                int iter = msk;
                while (iter!=0) {
                    int index = Integer.numberOfTrailingZeros(iter);
                    iter &= ~Integer.lowestOneBit(iter);

                    var mesher = this.xAxisMeshers[index];

                    int skipCount;//Compute the skip count
                    {//TODO: Branch-less
                        //Compute skip and clear
                        if (index<11) {
                            skipCount = (int) (sumA>>(index*5));
                            sumA &= ~(0x1FL<<(index*5));
                        } else if (index<22) {
                            skipCount = (int) (sumB>>((index-11)*5));
                            sumB &= ~(0x1FL<<((index-11)*5));
                        } else {
                            skipCount = (int) (sumC>>((index-22)*5));
                            sumC &= ~(0x1FL<<((index-22)*5));
                        }
                        skipCount &= 0x1F;
                        skipCount--;
                    }

                    if (skipCount != 0) {
                        mesher.skip(skipCount);
                    }

                    int facingForward = ((faceForwardMsk>>index)&1);
                    {
                        int idx = index + (z * 32) + (y * 32 * 32);

                        //The facingForward thing is to get next entry automajicly
                        int ai = (idx+(1-facingForward))*2;
                        int bi = (idx+facingForward)*2;

                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            if (ModelQueries.faceOccludes(this.sectionData[bi + 1], (2 << 1) | (1 - facingForward))) {
                                //TODO check self occlsion
                                mesher.skip(1);
                                continue;
                            }
                        }

                        long A = this.sectionData[ai];
                        long Am = this.sectionData[ai+1];

                        //TODO: check if must cull against next entries face
                        if (ModelQueries.containsFluid(Am)) {
                            int modelId = (int) ((A>>26)&0xFFFF);
                            A &= ~(0xFFFFL<<26);
                            int fluidId = this.modelMan.getFluidClientStateId(modelId);
                            A |= Integer.toUnsignedLong(fluidId)<<26;
                            Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                            //Update quad typing info to be the fluid type
                            A &= ~0b110L; A |= getQuadTyping(Am);
                        }

                        long lighter = this.sectionData[bi];
                        //if (!ModelQueries.faceUsesSelfLighting(Am, facingForward|(axis*2))) {//TODO: check this is right
                        //    lighter = this.sectionData[bi];
                        //}

                        //Example thing thats just wrong but as example
                        mesher.putNext(applyQuadLight(
                                ((long) facingForward) |//Facing
                                (A&~LM) |
                                (lighter&LM),//Lighting
                                Am
                                )
                        );
                    }
                }
            }

            //Need to skip the remaining entries in the skip array
            {
                msk = ~msk;//Invert the mask as we only need to set stuff that isnt 0
                while (msk!=0) {
                    int index = Integer.numberOfTrailingZeros(msk);
                    msk &= ~Integer.lowestOneBit(msk);
                    int skipCount;
                    if (index < 11) {
                        skipCount = (int) (sumA>>(index*5));
                    } else if (index<22) {
                        skipCount = (int) (sumB>>((index-11)*5));
                    } else {
                        skipCount = (int) (sumC>>((index-22)*5));
                    }
                    skipCount &= 0x1F;

                    if (skipCount != 0) {
                        this.xAxisMeshers[index].skip(skipCount);
                    }
                }
            }
        }
    }

    private void generateXOuterFluidGeometry() {
        //Generate the side faces, hackily, using 0 and 31 mesher

        var ma = this.xAxisMeshers[0];
        var mb = this.xAxisMeshers[31];
        ma.finish();
        mb.finish();
        ma.doAuxiliaryFaceOffset = false;
        mb.doAuxiliaryFaceOffset = false;

        for (int y = 0; y < 32; y++) {
            int skipA = 0;
            int skipB = 0;
            for (int z = 0; z < 32; z++) {
                int i = y*32+z;
                int msk = this.fluidMasks[i];
                if ((msk & 1) != 0) {//-x
                    long neighborId = this.neighboringFaces[i];
                    boolean oki = true;

                    int sidx = (i<<5) * 2;
                    long A = this.sectionData[sidx];
                    long Am = this.sectionData[sidx + 1];

                    if (ModelQueries.containsFluid(Am)) {
                        int modelId = (int) ((A>>26)&0xFFFF);
                        A &= ~(0xFFFFL<<26);
                        int fluidId = this.modelMan.getFluidClientStateId(modelId);
                        A |= Integer.toUnsignedLong(fluidId)<<26;
                        Am = this.modelMan.getModelMetadataFromClientId(fluidId);

                        //Update quad typing info to be the fluid type
                        A &= ~0b110L; A |= getQuadTyping(Am);
                    }


                    if (Mapper.getBlockId(neighborId) != 0 && this.canCullNeighborFace(neighborId, 4)) {//Not air

                        int modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                        long meta = this.modelMan.getModelMetadataFromClientId(modelId);
                        if (ModelQueries.isFullyOpaque(meta)) {
                            oki = false;
                        }

                        //Check neighbor face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            if (ModelQueries.faceOccludes(meta, (2 << 1) | (1-0))) {
                                oki = false;
                            }
                        }

                        if (ModelQueries.containsFluid(meta)) {
                            modelId = this.modelMan.getFluidClientStateId(modelId);
                        }

                        if (!this.modelMan.isWaterModel((int)(A >>> 26) & 65535) && ModelQueries.cullsSame(Am)
                                && modelId == ((A >>> 26) & 65535)) oki = false;
                    }

                    if (oki) {
                        ma.skip(skipA); skipA = 0;

                        //TODO: LIGHTING
                        long lightData = ((neighborId&(0xFFL<<56))>>>1);//A;
                        //if (!ModelQueries.faceUsesSelfLighting(Am, facingForward|(axis*2))) {//TODO: check this is right
                        //    lighter = this.sectionData[bi];
                        //}

                        ma.putNext(applyQuadLight(
                                0L |
                                (A&~LM) |
                                lightData,
                                Am
                                )
                        );
                    } else {skipA++;}
                } else {skipA++;}

                if ((msk & (1<<31)) != 0) {//+x
                    long neighborId = this.neighboringFaces[i+32*32];
                    boolean oki = true;


                    int sidx = (i*32+31) * 2;
                    long A = this.sectionData[sidx];
                    long Am = this.sectionData[sidx + 1];

                    //TODO: check if must cull against next entries face
                    if (ModelQueries.containsFluid(Am)) {
                        int modelId = (int) ((A>>26)&0xFFFF);
                        A &= ~(0xFFFFL<<26);
                        int fluidId = this.modelMan.getFluidClientStateId(modelId);
                        A |= Integer.toUnsignedLong(fluidId)<<26;
                        Am = this.modelMan.getModelMetadataFromClientId(fluidId);
                    }



                    if (Mapper.getBlockId(neighborId) != 0 && this.canCullNeighborFace(neighborId, 5)) {//Not air
                        int modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                        long meta = this.modelMan.getModelMetadataFromClientId(modelId);
                        if (ModelQueries.isFullyOpaque(meta)) {
                            oki = false;
                        }

                        //Check neighbor face
                        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                            if (ModelQueries.faceOccludes(meta, (2 << 1) | (1-1))) {
                                oki = false;
                            }
                        }

                        if (ModelQueries.containsFluid(meta)) {
                            modelId = this.modelMan.getFluidClientStateId(modelId);
                        }

                        if (!this.modelMan.isWaterModel((int)(A >>> 26) & 65535) && ModelQueries.cullsSame(Am)
                                && modelId == ((A >>> 26) & 65535)) oki = false;
                    }

                    if (oki) {
                        mb.skip(skipB); skipB = 0;

                        //TODO: LIGHTING
                        long lightData = ((neighborId&(0xFFL<<56))>>>1);//A;
                        //if (!ModelQueries.faceUsesSelfLighting(Am, facingForward|(axis*2))) {//TODO: check this is right
                        //    lighter = this.sectionData[bi];
                        //}

                        mb.putNext(applyQuadLight(
                                1L |
                                (A&~LM) |
                                lightData,
                                Am
                                )
                        );
                    } else {skipB++;}
                } else {skipB++;}
            }
            ma.skip(skipA);
            mb.skip(skipB);
        }

        ma.finish();
        mb.finish();
        ma.doAuxiliaryFaceOffset = true;
        mb.doAuxiliaryFaceOffset = true;
    }

    private void generateXNonOpaqueInnerGeometry() {
        for (int y = 0; y < 32; y++) {
            long sumA = 0;
            long sumB = 0;
            long sumC = 0;
            int partialHasCount = -1;
            int msk = 0;
            for (int z = 0; z < 32; z++) {
                msk = this.nonOpaqueMasks[y*32+z]&(~0x80000001);//Dont mesh the outer layer

                //Always increment cause can do funny trick (i.e. -1 on skip amount)
                sumA += X_I_MSK;
                sumB += X_I_MSK;
                sumC += X_I_MSK;

                partialHasCount &= ~msk;

                if (z == 30 && partialHasCount != 0) {//Hackfix for incremental count overflow issue
                    int cmsk = partialHasCount;
                    while (cmsk!=0) {
                        int index = Integer.numberOfTrailingZeros(cmsk);
                        cmsk &= ~Integer.lowestOneBit(cmsk);

                        this.xAxisMeshers[index].skip(31);
                        this.secondaryXAxisMeshers[index].skip(31);
                    }
                    //Clear the sum
                    sumA &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount), X_I_MSK)*0x1F);
                    sumB &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount)>>11, X_I_MSK)*0x1F);
                    sumC &= ~(Long.expand(Integer.toUnsignedLong(partialHasCount)>>22, X_I_MSK)*0x1F);
                }

                if (msk == 0) {
                    continue;
                }

                int iter = msk;
                while (iter!=0) {
                    int index = Integer.numberOfTrailingZeros(iter);
                    iter &= ~Integer.lowestOneBit(iter);


                    int skipCount;//Compute the skip count
                    {//TODO: Branch-less
                        //Compute skip and clear
                        if (index<11) {
                            skipCount = (int) (sumA>>(index*5));
                            sumA &= ~(0x1FL<<(index*5));
                        } else if (index<22) {
                            skipCount = (int) (sumB>>((index-11)*5));
                            sumB &= ~(0x1FL<<((index-11)*5));
                        } else {
                            skipCount = (int) (sumC>>((index-22)*5));
                            sumC &= ~(0x1FL<<((index-22)*5));
                        }
                        skipCount &= 0x1F;
                        skipCount--;
                    }

                    var mesherA = this.xAxisMeshers[index];
                    var mesherB = this.secondaryXAxisMeshers[index];
                    if (skipCount != 0) {
                        mesherA.skip(skipCount);
                        mesherB.skip(skipCount);
                    }

                    {
                        int idx = index + (z * 32) + (y * 32 * 32);

                        long A = this.sectionData[idx*2];
                        long Am = this.sectionData[idx*2+1];

                        //Check and generate the mesh for both + and - faces
                        meshNonOpaqueFace(2<<1, A, Am, this.sectionData[(idx-1)*2], this.sectionData[(idx-1)*2+1], mesherB);//-
                        meshNonOpaqueFace((2<<1)|1, A, Am, this.sectionData[(idx+1)*2], this.sectionData[(idx+1)*2+1], mesherA);//+
                    }
                }
            }

            //Need to skip the remaining entries in the skip array
            {
                msk = ~msk;//Invert the mask as we only need to set stuff that isnt 0
                while (msk!=0) {
                    int index = Integer.numberOfTrailingZeros(msk);
                    msk &= ~Integer.lowestOneBit(msk);
                    int skipCount;
                    if (index < 11) {
                        skipCount = (int) (sumA>>(index*5));
                    } else if (index<22) {
                        skipCount = (int) (sumB>>((index-11)*5));
                    } else {
                        skipCount = (int) (sumC>>((index-22)*5));
                    }
                    skipCount &= 0x1F;

                    if (skipCount != 0) {
                        this.xAxisMeshers[index].skip(skipCount);
                        this.secondaryXAxisMeshers[index].skip(skipCount);
                    }
                }
            }
        }
    }



    private static void dualMeshNonOpaqueOuterX(int side, long quad, long meta, int neighborAId, int neighborLight, long neighborAMeta, long neighborBQuad, long neighborBMeta, Mesher ma, Mesher mb) {
        //side == 0 if is on 0 side and 1 if on 31 side

        //TODO: Check (neighborAId!=0) && works oki
        if ((neighborAId==0 && ModelQueries.faceExists(meta, ((2<<1)|0)^side))||(neighborAId!=0&&shouldMeshNonOpaqueBlockFace(((2<<1)|0)^side, quad, meta, ((long)neighborAId)<<26, neighborAMeta))) {
            ma.putNext(applyQuadLight(
                    ((long)side)|
                    (quad&~LM) |
                    (ModelQueries.faceUsesSelfLighting(meta, ((2<<1)|0)^side)?quad:(((long)neighborLight)<<55)),
                    meta
                    )
            );
        } else {
            ma.skip(1);
        }

        if (shouldMeshNonOpaqueBlockFace(((2<<1)|1)^side, quad, meta, neighborBQuad, neighborBMeta)) {
            mb.putNext(applyQuadLight(
                    ((long)(side^1))|
                    (quad&~LM) |
                    ((ModelQueries.faceUsesSelfLighting(meta, ((2<<1)|1)^side)?quad:neighborBQuad)&(0xFFL<<55)),
                    meta
                    )
            );
        } else {
            mb.skip(1);
        }
    }

    private void generateXNonOpaqueOuterGeometry() {
        var npx = this.xAxisMeshers[0]; npx.finish();
        var nnx = this.secondaryXAxisMeshers[0]; nnx.finish();
        var ppx = this.xAxisMeshers[31]; ppx.finish();
        var pnx = this.secondaryXAxisMeshers[31]; pnx.finish();

        for (int y = 0; y < 32; y++) {
            int skipA = 0;
            int skipB = 0;
            for (int z = 0; z < 32; z++) {
                int i = y*32+z;
                int msk = this.nonOpaqueMasks[i];
                if ((msk & 1) != 0) {//-x
                    long neighborId = this.neighboringFaces[i];
                    //TODO also check self occlusion

                    int sidx = (i<<5) * 2;
                    long A = this.sectionData[sidx];
                    long Am = this.sectionData[sidx + 1];

                    int modelId = 0;
                    long nM = 0;
                    if (Mapper.getBlockId(neighborId) != 0 && this.canCullNeighborFace(neighborId, 4)) {//Not air
                        modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                        nM = this.modelMan.getModelMetadataFromClientId(modelId);
                    }

                    nnx.skip(skipA);
                    npx.skip(skipA); skipA = 0;

                    dualMeshNonOpaqueOuterX(0, A, Am, modelId, Mapper.getLightId(neighborId), nM, this.sectionData[sidx+2], this.sectionData[sidx+3], nnx, npx);
                } else {skipA++;}

                if ((msk & (1<<31)) != 0) {//+x
                    long neighborId = this.neighboringFaces[i+32*32];
                    //TODO also check self occlusion


                    int sidx = (i*32+31) * 2;
                    long A = this.sectionData[sidx];
                    long Am = this.sectionData[sidx + 1];

                    int modelId = 0;
                    long nM = 0;
                    if (Mapper.getBlockId(neighborId) != 0 && this.canCullNeighborFace(neighborId, 5)) {//Not air
                        modelId = this.modelMan.getModelId(Mapper.getBlockId(neighborId));
                        nM = this.modelMan.getModelMetadataFromClientId(modelId);
                    }

                    pnx.skip(skipB);
                    ppx.skip(skipB); skipB = 0;

                    dualMeshNonOpaqueOuterX(1, A, Am, modelId, Mapper.getLightId(neighborId), nM, this.sectionData[sidx-2], this.sectionData[sidx-1], ppx, pnx);
                } else {skipB++;}
            }
            nnx.skip(skipA);
            npx.skip(skipA);
            pnx.skip(skipB);
            ppx.skip(skipB);
        }
    }

    private void generateXFaces(int flags) {
        if ((flags & 1) != 0) {
            this.generateXOpaqueInnerGeometry();
            this.generateXOuterOpaqueGeometry();

            for (var mesher : this.xAxisMeshers) {
                mesher.finish();
            }
        }
        if ((flags & 2) != 0 && !this.hasFlatWater) {
            this.generateXInnerFluidGeometry();
            this.generateXOuterFluidGeometry();

            for (var mesher : this.xAxisMeshers) {
                mesher.finish();
            }
        }
        if (CHECK_NEIGHBOR_FACE_OCCLUSION && (flags & 4) != 0) {
            this.generateXNonOpaqueInnerGeometry();
            this.generateXNonOpaqueOuterGeometry();

            for (var mesher : this.xAxisMeshers) {
                mesher.finish();
            }
            for (var mesher : this.secondaryXAxisMeshers) {
                mesher.finish();
            }
        }
    }

    private final int occupancyBarrier(int index) {
        int occ = 0;
        int msk = this.opaqueMasks[index];
        //x
        occ |= msk^(msk>>1);
        occ |= msk^(msk<<1);
        //y
        occ |= index<32*31?msk^this.opaqueMasks[index+32]:0;
        occ |= 31<index   ?msk^this.opaqueMasks[index-32]:0;
        //z
        occ |= (index&31)<31?msk^this.opaqueMasks[index+1]:0;
        occ |= 0< (index&31)?msk^this.opaqueMasks[index-1]:0;
        return occ;
    }

    //Build the occupancy set (used for AO) from the set of fully opaque blocks (atm, this can change in the future if needed to a special occupancy bitset)
    private final void buildOccupancy() {
        //We basicly want to record all the points where we go from air to solid or solid to air (this is to just get better compression)
        for (int i = 0; i < 32*32; i++) {
            int occ = this.occupancyBarrier(i);
            //We now have our occlusion mask, fill in our occupancy set
            for (;occ!=0;occ&=~Integer.lowestOneBit(occ)) {
                this.occupancy.set(i*32+Integer.numberOfTrailingZeros(occ));
            }
        }
    }

    private final void buildOccupancy16() {
        //We basicly want to record all the points where we go from air to solid or solid to air (this is to just get better compression)
        for (int i = 0; i < 16*16; i++) {
            int x = (i&15)*2;
            int y = (i>>4)*2;
            int A = this.occupancyBarrier(y*32+x); A = (A|(A>>16))&0xFFFF;
            int B = this.occupancyBarrier(y*32+x+1); B = (B|(B>>16))&0xFFFF;
            int C = this.occupancyBarrier((y+1)*32+x); C = (C|(C>>16))&0xFFFF;
            int D = this.occupancyBarrier((y+1)*32+x+1); D = (D|(D>>16))&0xFFFF;
            int occ = A|B|C|D;

            //Shink to 16 bit
            //We now have our occlusion mask, fill in our occupancy set
            for (;occ!=0;occ&=~Integer.lowestOneBit(occ)) {
                this.occupancy.set(i*16+Integer.numberOfTrailingZeros(occ));
            }
        }
    }

    //section is already acquired and gets released by the parent
    public BuiltSection generateMesh(WorldSection section) {
        this.droppedQuads = 0;
        var world=section.getWorldEngine();var coverage=world==null?null:world.getCoverage();
        if(coverage!=null)coverage.prepareMesh(section.key);
        long generation=coverage==null?0:coverage.meshGeneration(section.key);
        var mesh = this.generateMesh0(section, coverage);
        mesh.stamp(coverage, generation);
        if (this.droppedQuads > 0) {
            long now = System.nanoTime();
            long last = LAST_QUAD_DROP_WARNING.get();
            if (now - last >= 5_000_000_000L && LAST_QUAD_DROP_WARNING.compareAndSet(last, now)) {
                Logger.warn("Dropped " + this.droppedQuads + " quads in section " + WorldEngine.pprintPos(section.key));
            }
        }
        return mesh;
    }
    private BuiltSection generateMesh0(WorldSection section, me.cortex.voxy.common.world.remote.CoverageStore coverage) {
        this.waterSection = section;
        this.hasFlatWater = false;
        this.hasFlatWaterSurface = false;
        this.snowSection = this.seasonalSnow != null && this.seasonalSnow.snowEnabled ? section : null;
        // Coarse representatives alone cannot certify coverage of finer neighbours.
        this.isCoarse = section.lvl != 0;
        // Lighting-only sections have no geometry. Keep their data and child/snapshot
        // semantics, but avoid preparing 32K models and running every face mesher.
        boolean air = true;
        for (long voxel : section._unsafeGetRawDataArray()) {
            if (!Mapper.isAir(voxel)) { air = false;break; }
        }
        if (air) return BuiltSection.emptyWithChildren(section.key,
                me.cortex.voxy.common.world.remote.RemoteLodWorld.renderChildren(section, true));
        //TODO: FIXME: because of the exceptions that are thrown when aquiring modelId
        // this can result in the state of all block meshes and well _everything_ from being incorrect
        //THE EXCEPTION THAT THIS THROWS CAUSES MAJOR ISSUES

        //Copy section data to end of array so that can mutate array while reading safely
        //section.copyDataTo(this.sectionData, 32*32*32);

        //We must reset _everything_ that could have changed as we dont exactly know the state due to how the model id exception
        // throwing system works
        this.quadCount = 0;

        {//Reset all the block meshes
            this.blockMesher.reset();
            this.blockMesher.doAuxiliaryFaceOffset = true;
            this.seondaryblockMesher.reset();
            this.seondaryblockMesher.doAuxiliaryFaceOffset = true;
            for (var mesher : this.xAxisMeshers) {
                mesher.reset();
                mesher.doAuxiliaryFaceOffset = true;
            }
            if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
                for (var mesher : this.secondaryXAxisMeshers) {
                    mesher.reset();
                    mesher.doAuxiliaryFaceOffset = false;
                }
            }
        }
        if (this.occupancy != null) {
            this.occupancy.reset();
        }

        this.minX = Integer.MAX_VALUE;
        this.minY = Integer.MAX_VALUE;
        this.minZ = Integer.MAX_VALUE;
        this.maxX = Integer.MIN_VALUE;
        this.maxY = Integer.MIN_VALUE;
        this.maxZ = Integer.MIN_VALUE;

        Arrays.fill(this.quadCounters,0);
        Arrays.fill(this.layerExtraQuads,0);
        Arrays.fill(this.opaqueMasks, 0);
        Arrays.fill(this.nonOpaqueMasks, 0);
        Arrays.fill(this.fluidMasks, 0);

        //Prepare everything
        int neighborMskAndFlags = this.prepareSectionData(section._unsafeGetRawDataArray());
        if ((neighborMskAndFlags&(1<<31))!=0) {//We failed to get everything so throw exception
            throw new IdNotYetComputedException(neighborMskAndFlags&((1<<20)-1), true);
        }
        int neighborMsk = neighborMskAndFlags&0b11_11_11;
        int flags = neighborMskAndFlags>>>6;
        long[] neighbors = null;
        if (coverage != null && CHECK_NEIGHBOR_FACE_OCCLUSION && neighborMsk != 0) {
            neighbors = new long[6];
            // Capture each dependency before its boundary data is read. Unread faces cannot affect this mesh.
            for (int face = 0; face < 6; face++) if ((neighborMsk & (1 << face)) != 0)
                neighbors[face] = coverage.neighborMeshGeneration(section.key, face);
        }
        if (CHECK_NEIGHBOR_FACE_OCCLUSION) {
            this.acquireNeighborData(section, neighborMsk);
        }

        try {
            this.generateYZFaces(flags);
            this.generateXFaces(flags);
            if (this.hasFlatWater && (flags & 2) != 0) this.generateFlatWaterFluidGeometry();
        } catch (IdNotYetComputedException e) {
            e.auxBitMsk = neighborMsk;
            e.auxData = this.neighboringFaces;
            throw e;
        }

        //We only care if we have quads
        if (this.occupancy != null && section.lvl == 0 /*only generate occupancy for lowest lod level*/ && this.quadCount != 0 && (flags&1) != 0) {
            this.buildOccupancy();
        }

        //TODO:NOTE! when doing face culling of translucent blocks,
        // if the connecting type of the translucent block is the same AND the face is full, discard it
        // this stops e.g. multiple layers of glass (and ocean) from having 3000 layers of quads etc
        if (this.quadCount == 0) {
            var mesh = BuiltSection.emptyWithChildren(section.key, me.cortex.voxy.common.world.remote.RemoteLodWorld.renderChildren(section,true));
            mesh.stampNeighbors(neighbors, neighborMsk);
            return mesh;
        }

        if (this.quadCount >= 1<<16) {
            Logger.warn("Large quad count for section " + WorldEngine.pprintPos(section.key) + " is " + this.quadCount);
        }

        if (this.minX<0 || this.minY<0 || this.minZ<0 || 32<this.maxX || 32<this.maxY || 32<this.maxZ) {
            throw new IllegalStateException();
        }

        int[] offsets = new int[8];
        var buff = new MemoryBuffer(this.quadCount * 8L);
        long ptr = buff.address;
        int coff = 0;
        for (int buffer = 0; buffer < 8; buffer++) {// translucent, double sided quads, 6 faces
            offsets[buffer] = coff;
            int size = this.quadCounters[buffer];
            UnsafeUtil.memcpy(this.quadBufferPtr + (buffer*(8*(1<<16))), ptr + coff*8L, (size* 8L));
            coff += size;
        }



        int aabb = 0;
        aabb |= this.minX;
        aabb |= this.minY<<5;
        aabb |= this.minZ<<10;
        //Feel like a clown for missing the Math.max
        aabb |= Math.max(0,this.maxX-this.minX-1)<<15;
        aabb |= Math.max(0,this.maxY-this.minY-1)<<20;
        aabb |= Math.max(0,this.maxZ-this.minZ-1)<<25;

        //if (this.maxX<=this.minX||this.maxY<=this.minY||this.maxZ<=this.minZ) {
        //    throw new IllegalStateException("AABB bounds are not valid");
        //}

        MemoryBuffer occupancy = null;
        if (this.occupancy != null && !this.occupancy.isEmpty()) {
            occupancy = new MemoryBuffer(this.occupancy.writeSize());
            this.occupancy.write(occupancy.address, false);
        }

        var mesh = new BuiltSection(section.key, me.cortex.voxy.common.world.remote.RemoteLodWorld.renderChildren(section,true), aabb, buff, offsets, occupancy);
        mesh.stampNeighbors(neighbors, neighborMsk);
        return mesh;
    }

    public void free() {
        this.quadBuffer.free();
    }
}
