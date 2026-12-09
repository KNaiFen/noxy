package me.cortex.voxy.common.voxelization;

import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.other.Mipper;
import me.cortex.voxy.common.world.other.FlatWaterSummary;
import net.caffeinemc.mods.lithium.common.world.chunk.LithiumHashPalette;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.util.LinearCongruentialGenerator;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.SingleValuePalette;
import net.minecraft.world.level.chunk.DataLayer;
import java.util.WeakHashMap;

public class WorldConversionFactory {
    private static final boolean LITHIUM_INSTALLED = VoxyCommon.getPlatformUtil().isModLoaded("lithium") || VoxyCommon.getPlatformUtil().isModLoaded("radium") | VoxyCommon.getPlatformUtil().isModLoaded("canary");

    private static final class Cache {
        private final int[] biomeCache = new int[4*4*4];
        private final WeakHashMap<Mapper, Reference2IntOpenHashMap<BlockState>> localMapping = new WeakHashMap<>();
        private int[] paletteCache = new int[1024];
        private final long[] zoomCellCache = new long[5*5*5];
        private Reference2IntOpenHashMap<BlockState> getLocalMapping(Mapper mapper) {
            return this.localMapping.computeIfAbsent(mapper, (a_)->new Reference2IntOpenHashMap<>());
        }
        private int[] getPaletteCache(int size) {
            if (this.paletteCache.length < size) {
                this.paletteCache = new int[size];
            }
            return this.paletteCache;
        }
    }

    //TODO: create a mapping for world/mapper -> local mapping
    private static final ThreadLocal<Cache> THREAD_LOCAL = ThreadLocal.withInitial(Cache::new);

    /** Owned snapshot path: a single block/biome/light value remains identical at every mip. */
    public static VoxelizedSection convertAndMip(VoxelizedSection section, Mapper mapper,
            PalettedContainer<BlockState> blocks, PalettedContainerRO<Holder<Biome>> biomes,
            DataLayer blockLight, DataLayer skyLight) {
        if (blocks.data.storage() instanceof ZeroBitStorage
                && (blockLight == null || blockLight.isDefinitelyHomogenous())
                && (skyLight == null || skyLight.isDefinitelyHomogenous())) {
            var state = blocks.data.palette().valueFor(0);
            boolean air = state.isAir();
            Holder<Biome> biome = null;
            boolean uniform = true;
            if (!air) {
                biome = biomes.get(0, 0, 0);
                for (int y = 0; y < 4 && uniform; y++) for (int z = 0; z < 4 && uniform; z++) for (int x = 0; x < 4; x++)
                    if (biomes.get(x, y, z) != biome) { uniform = false; break; }
            }
            if (uniform) {
                int light = (skyLight == null ? 0 : skyLight.get(0, 0, 0))
                        | ((blockLight == null ? 0 : blockLight.get(0, 0, 0)) << 4);
                long value = air ? Mapper.airWithLight((byte) light)
                        : Mapper.composeMappingId((byte) light, mapper.getIdForBlockState(state), mapper.getIdForBiome(biome));
                int code = FlatWaterSummary.fromState(state);
                value = FlatWaterSummary.withCode(value, code);
                java.util.Arrays.fill(section.section, 0, 4096, value);
                for (int level = 1; level <= 4; level++) {
                    int levelCode = code == 2 ? (1 << level) + 1 : code;
                    int start = VoxelizedSection.getBaseIndexForLevel(level);
                    java.util.Arrays.fill(section.section, start, start + (4096 >> (level * 3)),
                            FlatWaterSummary.withCode(Mipper.withFullFaceMask(value), levelCode));
                }
                section.lvl0NonAirCount = state.isAir() ? 0 : 4096;
                return section;
            }
        }
        // These layers belong to the snapshot. Decode two packed light values per
        // byte without repeating coordinate conversion and virtual lookups per voxel.
        convert(section, mapper, blocks, biomes, (x, y, z) -> (byte) 0);
        byte[] sky = skyLight == null || skyLight.isDefinitelyHomogenous() ? null : skyLight.getData();
        byte[] block = blockLight == null || blockLight.isDefinitelyHomogenous() ? null : blockLight.getData();
        int skyValue = skyLight == null ? 0 : skyLight.get(0, 0, 0) * 17;
        int blockValue = blockLight == null ? 0 : blockLight.get(0, 0, 0) * 17;
        for (int i = 0; i < 2048; i++) {
            int s = sky == null ? skyValue : sky[i] & 255;
            int b = block == null ? blockValue : block[i] & 255;
            section.section[i * 2] |= (long) ((s & 15) | ((b & 15) << 4)) << 56;
            section.section[i * 2 + 1] |= (long) ((s >>> 4) | (b & 240)) << 56;
        }
        WorldVoxilizedSectionMipper.mipSection(section, mapper);
        return section;
    }

    private static boolean setupLithiumLocalPallet(Palette<BlockState> vp, Reference2IntOpenHashMap<BlockState> blockCache, Mapper mapper, int[] pc)  {
        if (vp instanceof LithiumHashPalette<BlockState>) {
            for (int i = 0; i < vp.getSize(); i++) {
                BlockState state = null;
                int blockId = -1;
                try { state = vp.valueFor(i); } catch (Exception e) {}
                if (state != null) {
                    blockId = blockCache.getOrDefault(state, -1);
                    if (blockId == -1) {
                        blockId = mapper.getIdForBlockState(state);
                        blockCache.put(state, blockId);
                    }
                }
                pc[i] = blockId | (state == null ? 0 : FlatWaterSummary.fromState(state) << 20);
            }
            return true;
        }
        return false;
    }
    private static int setupLocalPalette(Palette<BlockState> vp, Reference2IntOpenHashMap<BlockState> blockCache, Mapper mapper, int[] pc) {
        int c = vp.getSize();
        if (vp instanceof LinearPalette<BlockState>) {
            for (int i = 0; i < vp.getSize(); i++) {
                var state = vp.valueFor(i);
                int blockId = -1;
                if (state != null) {
                    blockId = blockCache.getOrDefault(state, -1);
                    if (blockId == -1) {
                        blockId = mapper.getIdForBlockState(state);
                        blockCache.put(state, blockId);
                    }
                }
                pc[i] = blockId | (state == null ? 0 : FlatWaterSummary.fromState(state) << 20);
            }
        } else if (vp instanceof HashMapPalette<BlockState> pal) {
            //var map = pal.map;
            //TODO: heavily optimize this by reading the map directly

            for (int i = 0; i < vp.getSize(); i++) {
                BlockState state = null;
                int blockId = -1;
                try { state = vp.valueFor(i); } catch (Exception e) {}
                if (state != null) {
                    blockId = blockCache.getOrDefault(state, -1);
                    if (blockId == -1) {
                        blockId = mapper.getIdForBlockState(state);
                        blockCache.put(state, blockId);
                    }
                }
                pc[i] = blockId | (state == null ? 0 : FlatWaterSummary.fromState(state) << 20);
            }

        } else if (vp instanceof SingleValuePalette<BlockState>) {
            int blockId = -1;
            var state = vp.valueFor(0);
            if (state != null) {
                blockId = blockCache.getOrDefault(state, -1);
                if (blockId == -1) {
                    blockId = mapper.getIdForBlockState(state);
                    blockCache.put(state, blockId);
                }
            }
            pc[0] = blockId | (state == null ? 0 : FlatWaterSummary.fromState(state) << 20);
        } else {
            if (!(LITHIUM_INSTALLED && setupLithiumLocalPallet(vp, blockCache, mapper, pc))) {
                throw new IllegalStateException("Unknown palette type: " + vp);
            }
        }
        return c;
    }

    public static VoxelizedSection convert(VoxelizedSection section,
                                           Mapper stateMapper,
                                           PalettedContainer<BlockState> blockContainer,
                                           PalettedContainerRO<Holder<Biome>> biomeContainer,
                                           ILightingSupplier lightSupplier) {
        return convert(section, stateMapper, blockContainer, biomeContainer, lightSupplier, false, 0);
    }

    public static VoxelizedSection convert(VoxelizedSection section,
                                           Mapper stateMapper,
                                           PalettedContainer<BlockState> blockContainer,
                                           PalettedContainerRO<Holder<Biome>> biomeContainer,
                                           ILightingSupplier lightSupplier,
                                           boolean shouldZoom,
                                           long zoomSeed) {
        //Cheat by creating a local pallet then read the data directly
        var cache = THREAD_LOCAL.get();
        var blockCache = cache.getLocalMapping(stateMapper);

        var biomes = cache.biomeCache;
        var data = section.section;
        var zoomCells = cache.zoomCellCache;
        var vp = blockContainer.data.palette();
        var pc = cache.getPaletteCache(vp.getSize());
        GlobalPalette<BlockState> bps = null;

        int pcc = 0;
        if (blockContainer.data.palette() instanceof GlobalPalette<BlockState> _bps) {
            bps = _bps;
            pcc = bps.getSize();
        } else {
            pcc = setupLocalPalette(vp, blockCache, stateMapper, pc);
            pcc = Math.max(0,pcc-1);
        }

        boolean allAirZeroBit = blockContainer.data.storage() instanceof ZeroBitStorage && vp.valueFor(0).isAir();
        if (!allAirZeroBit) {
            int i = 0;
            int inital = -1;
            for (int y = 0; y < 4; y++) {
                for (int z = 0; z < 4; z++) {
                    for (int x = 0; x < 4; x++) {
                        int bid = stateMapper.getIdForBiome(biomeContainer.get(x, y, z));
                        biomes[i++] = bid;
                        if (inital==-1) inital = bid;
                        shouldZoom &= inital == bid;//Evil hacky trick, we only need to zoom if on a biome boarder
                    }
                }
            }

            if (shouldZoom) {
                computeZoomCells(biomes, zoomSeed, zoomCells);
            }
        }


        int nonZeroCnt = 0;
        if (blockContainer.data.storage() instanceof SimpleBitStorage bStor) {
            var bDat = bStor.getRaw();
            int iterPerLong = (64 / bStor.getBits()) - 1;

            int MSK = (1 << bStor.getBits()) - 1;
            int eBits = bStor.getBits();

            long sample = 0;
            int c = 0;
            int dec = 0;
            for (int i = 0; i <= 0xFFF; i++) {
                if (dec-- == 0) {
                    sample = bDat[c++];
                    dec = iterPerLong;
                }
                int bId;
                if (bps == null) {
                    bId = pc[Math.min((int) (sample & MSK), pcc)];
                } else {
                    var state = bps.valueFor((int) (sample&MSK));
                    bId = stateMapper.getIdForBlockState(state) | (FlatWaterSummary.fromState(state) << 20);
                }
                sample >>>= eBits;

                byte light = lightSupplier.supply(i&0xF, (i>>8)&0xF, (i>>4)&0xF);
                nonZeroCnt += ((bId & 0xfffff) != 0)?1:0;
                data[i] = FlatWaterSummary.withCode(Mapper.composeMappingId(light, bId & 0xfffff, biomes[Integer.compress(i,0b1100_1100_1100)]), bId >>> 20);
            }
        } else {
            if (!(blockContainer.data.storage() instanceof ZeroBitStorage)) {
                throw new IllegalStateException();
            }
            int code = pc[0] >>> 20;
            int bId = pc[0] & 0xfffff;
            if (bId == 0) {//Its air
                for (int i = 0; i <= 0xFFF; i++) {
                    data[i] = FlatWaterSummary.withCode(Mapper.airWithLight(lightSupplier.supply(i&0xF, (i>>8)&0xF, (i>>4)&0xF)), code);
                }
            } else {
                nonZeroCnt = 4096;
                for (int i = 0; i <= 0xFFF; i++) {
                    byte light = lightSupplier.supply(i&0xF, (i>>8)&0xF, (i>>4)&0xF);
                    data[i] = FlatWaterSummary.withCode(Mapper.composeMappingId(light, bId, biomes[Integer.compress(i,0b1100_1100_1100)]), code);
                }
            }
        }
        section.lvl0NonAirCount = nonZeroCnt;
        return section;
    }


    private static void computeZoomCells(int[] biomes, long zoomSeed, long[] zoomInfo) {
        for (int cy = 0; cy<4; cy++) {
            for (int cz = 0; cz<4; cz++) {
                for (int cx = 0; cx<4; cx++) {

                }
            }
        }
    }

    //Support for other mods etc that use this entry point
    @Deprecated(forRemoval = true)
    public static void mipSection(VoxelizedSection section, Mapper mapper) {
        WorldVoxilizedSectionMipper.mipSection(section, mapper);
    }
}
