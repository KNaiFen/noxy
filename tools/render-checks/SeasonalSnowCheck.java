import java.lang.reflect.*;
import java.util.*;
import me.cortex.voxy.client.compat.SeasonalSnow;
import me.cortex.voxy.client.core.model.*;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.*;
import org.lwjgl.system.MemoryUtil;
import sun.misc.Unsafe;

/** Real mesh output across all LODs; snow must change top material only, never voxel data. */
public class SeasonalSnowCheck {
    static Field field(Class<?> type, String name) throws Exception {
        var f = type.getDeclaredField(name); f.setAccessible(true); return f;
    }
    static class World extends WorldEngine {
        WorldSection neighbor;
        World() { super(null); }
        @Override public WorldSection acquire(int l, int x, int y, int z) { neighbor.acquire(); return neighbor; }
    }
    static SeasonalSnow snapshot(Biome biome, boolean enabled, boolean precip, float delta) {
        var snow = new SeasonalSnow(Map.of("test:plain", new SeasonalSnow.Climate(biome, precip, delta, 0x123456, 0, 0)), enabled);
        snow.addBiome(new Mapper.BiomeEntry(0, "test:plain")); return snow;
    }
    static long[] quads(BuiltSection mesh) {
        if (mesh.isEmpty()) return new long[0];
        var values = new long[(int)mesh.geometryBuffer.size / 8];
        for (int i = 0; i < values.length; i++) values[i] = MemoryUtil.memGetLong(mesh.geometryBuffer.address + i * 8L);
        return values;
    }
    static long[] mesh(RenderDataFactory factory, WorldSection section) {
        var result = factory.generateMesh(section);
        try { return quads(result); } finally { result.free(); }
    }
    static int snowy(long[] quads) {
        int count = 0;
        for (long q : quads) if (((q >>> 26) & 65535) == 3) {
            if ((q & 7) != 1) throw new AssertionError("Snow on a non-top face"); count++;
        }
        return count;
    }
    static void compare(long[] plain, long[] snow) {
        if (plain.length != snow.length) throw new AssertionError("Extra snow geometry");
        for (int i = 0; i < plain.length; i++) {
            long expected = (plain[i] & 7) == 1 ? (plain[i] & ~(65535L << 26)) | (3L << 26) : plain[i];
            if (snow[i] != expected) throw new AssertionError("Changed geometry/light/biome/culling at " + i);
        }
    }
    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        var boot = net.minecraft.server.Bootstrap.class.getDeclaredField("isBootstrapped"); boot.setAccessible(true); boot.setBoolean(null, true);
        net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        var unsafe = (Unsafe)field(Unsafe.class, "theUnsafe").get(null);
        var models = (ModelFactory)unsafe.allocateInstance(ModelFactory.class);
        int[] ids = new int[(1 << 20) + 4]; Arrays.fill(ids, -1);
        ids[0] = 0; ids[1] = 1; ids[2] = 2; ids[3] = 1;
        ids[ModelFactory.SNOW_VARIANT | 1] = 3; ids[ModelFactory.SNOW_VARIANT | 2] = 3;
        field(ModelFactory.class, "renderMappings").set(models, ids);
        field(ModelFactory.class, "snowCapable").set(models, new boolean[]{false, true, true, false});
        field(ModelFactory.class, "metadataCache").set(models, new long[]{0,
                (64L << 48) | 0x070707070707L, (32L << 48) | 0x040404040404L,
                (64L << 48) | 0x070707070707L});
        var biome = new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.8F).downfall(.4F)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .generationSettings(BiomeGenerationSettings.EMPTY).mobSpawnSettings(MobSpawnSettings.EMPTY).build();
        var winter = snapshot(biome, true, true, -.8F);
        var summer = snapshot(biome, true, true, 0);
        var denied = snapshot(biome, true, false, -.8F);
        var disabled = snapshot(biome, false, true, -.8F);
        var seasonField = field(ModelFactory.class, "seasonalSnow");
        if (!winter.climate(0).coldAt(new BlockPos(-32, 65, -32)) || summer.climate(0).coldAt(new BlockPos(0, 65, 0)))
            throw new AssertionError("Climate temperature");
        if (winter.birchColour(biome) != 0x123456) throw new AssertionError("Snapshot birch colour");
        var world = (World)unsafe.allocateInstance(World.class);
        world.neighbor = WorldSection._createRawUntrackedUnsafeSection(0, 0, 0, 0); world.neighbor.acquire();
        Arrays.fill(world.neighbor._unsafeGetRawDataArray(), Mapper.airWithLight(15));
        var factory = new RenderDataFactory(world, models, false);
        for (int level = 0; level <= 4; level++) for (int y : new int[]{0, 15, 31}) for (int block : new int[]{1, 2}) {
            var section = WorldSection._createRawUntrackedUnsafeSection(level, -1, 0, -1); section.acquire();
            var raw = section._unsafeGetRawDataArray(); Arrays.fill(raw, Mapper.airWithLight(15));
            int idx = WorldSection.getIndex(15, y, 15);
            raw[idx] = Mapper.composeMappingId((byte)15, block, 0) | (level == 0 ? 0 : 85);
            long[] stored = raw.clone();
            seasonField.set(models, null); long[] plain = mesh(factory, section);
            seasonField.set(models, winter); long[] snow = mesh(factory, section);
            compare(plain, snow); if (snowy(snow) != 1) throw new AssertionError("Missing top " + level + "/" + y + "/" + block);
            if (!Arrays.equals(stored, raw)) throw new AssertionError("Persistent voxel changed");
            for (var noSnow : new SeasonalSnow[]{summer, denied, disabled}) {
                seasonField.set(models, noSnow);
                if (!Arrays.equals(plain, mesh(factory, section))) throw new AssertionError("Season/config/biome disable");
            }
            seasonField.set(models, winter);
            long[] aboveArray = y == 31 ? world.neighbor._unsafeGetRawDataArray() : raw;
            int aboveIndex = y == 31 ? idx & 1023 : idx + 1024;
            for (int light : new int[]{0, 14, 0xAF}) {
                aboveArray[aboveIndex] = Mapper.airWithLight(light);
                if (snowy(mesh(factory, section)) != 0) throw new AssertionError("Unknown/shaded/lit air received snow");
            }
            aboveArray[aboveIndex] = Mapper.airWithLight(15);
            if (y < 30) {
                raw[idx + 2048] = Mapper.composeMappingId((byte)15, 3, 0);
                if (snowy(mesh(factory, section)) != 0) throw new AssertionError("Snow underneath a roof");
                raw[idx + 2048] = Mapper.airWithLight(15);
            }
            raw[idx] = Mapper.composeMappingId((byte)15, 3, 0);
            if (snowy(mesh(factory, section)) != 0) throw new AssertionError("Ineligible real snow/ice material replaced");
            section.release();
        }
        // Masked top texture is the actual input to model metadata/mipmap generation.
        var recolour = ModelFactory.class.getDeclaredMethod("snowTop", ColourDepthTextureData.class, int[].class); recolour.setAccessible(true);
        var top = new ColourDepthTextureData(new int[]{0xFF123456, 0x00123456}, new int[]{0x123481, 0xFFFFFF00}, 2, 1);
        var texture = new int[]{0xFFEFEFEE, 0xFFFFFFFF};
        var output = (ColourDepthTextureData)recolour.invoke(null, top, texture);
        if (!Arrays.equals(output.colour(), new int[]{0xFFEFEFEE, 0x00FFFFFF}) || !Arrays.equals(output.depth(), new int[]{0x123401, 0xFFFFFF00}))
            throw new AssertionError("Snow changed holes/depth or retained foliage tint");
        if (top.depth()[0] != 0x123481 || top.colour()[0] != 0xFF123456) throw new AssertionError("Base texture mutated");
        // Paired whole-section cost, warmed JIT, no allocations per snow candidate.
        var section = WorldSection._createRawUntrackedUnsafeSection(0, 0, 0, 0); section.acquire();
        var raw = section._unsafeGetRawDataArray(); Arrays.fill(raw, Mapper.airWithLight(15));
        for (int z = 0; z < 32; z++) for (int x = 0; x < 32; x++) {
            int height = 12 + (int)(4 * Math.sin(x * .25) + 3 * Math.cos(z * .25));
            for (int y = 0; y <= height; y++) raw[WorldSection.getIndex(x, y, z)] = Mapper.composeMappingId((byte)15, 1, 0);
        }
        long[][] times = new long[2][9]; int[] counts = new int[2];
        for (int round = -6; round < 9; round++) for (int mode = 0; mode < 2; mode++) {
            seasonField.set(models, mode == 0 ? null : winter); long start = System.nanoTime();
            for (int i = 0; i < 150; i++) {
                var mesh = factory.generateMesh(section); counts[mode] = (int)mesh.geometryBuffer.size / 8; mesh.free();
            }
            if (round >= 0) times[mode][round] = (System.nanoTime() - start) / 150;
        }
        Arrays.sort(times[0]); Arrays.sort(times[1]);
        if (counts[0] != counts[1]) throw new AssertionError("Uniform snow fragmented terrain geometry");
        System.out.println("SEASONAL_SNOW_BENCH baseline_ns=" + times[0][4] + " snow_ns=" + times[1][4] + " quads=" + counts[0]);
        section.release(); factory.free(); world.neighbor.release();
        System.out.println("SEASONAL_SNOW_PASS L0-L4 negative coordinates, top/bottom section boundaries, solid/natural leaf metadata, exact geometry, climate/config/light/roof rejection, original voxels and texture alpha/depth preserved");
    }
}
