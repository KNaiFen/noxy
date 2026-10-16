package me.cortex.voxy.client.compat;

import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.biome.Biome;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** Immutable captured climate; never reads the distant ClientLevel while meshing. */
public final class SeasonalSnow {
    private static boolean seasonRefresh;

    public static boolean isSeasonRefresh() { return seasonRefresh; }

    public static void runSeasonRefresh(Runnable refresh) {
        boolean previous = seasonRefresh;
        seasonRefresh = true;
        try { refresh.run(); } finally { seasonRefresh = previous; }
    }
    public record Climate(Biome biome, boolean snow, float temperatureAdjustment, int birchColour,
                          int grassColour, int foliageColour) {
        public boolean coldAt(BlockPos pos) {
            // SS 9.1.0.2 clamps adjusted temperatures to [-0.5, 2]; clamping cannot
            // change the result of this threshold. Biome retains vanilla altitude/noise.
            return this.snow && this.biome.getTemperature(pos) + this.temperatureAdjustment < 0.15F;
        }
    }

    private final Map<String, Climate> byName;
    private final Map<Biome, Climate> byBiome = new IdentityHashMap<>();
    private final AtomicReferenceArray<Climate> byId = new AtomicReferenceArray<>(512);
    public final boolean snowEnabled;

    public SeasonalSnow(Map<String, Climate> climates, boolean snowEnabled) {
        this.byName = Map.copyOf(climates);
        climates.values().forEach(c -> this.byBiome.put(c.biome, c));
        this.snowEnabled = snowEnabled;
    }

    public static SeasonalSnow capture(Mapper mapper) {
        //? if forge {
        if (VoxyCommon.getPlatformUtil().isModLoaded("sereneseasons")) {
            var snapshot = SereneSeasonsAccess.capture(Minecraft.getInstance().level);
            for (var biome : mapper.getBiomeEntries()) snapshot.addBiome(biome);
            return snapshot;
        }
        //? }
        return null;
    }

    public void addBiome(Mapper.BiomeEntry biome) {
        this.byId.set(biome.id, this.byName.get(biome.biome));
    }

    public Climate climate(int biomeId) {
        return this.byId.get(biomeId);
    }

    public int birchColour(Biome biome) {
        return this.byBiome.get(biome).birchColour;
    }

    public int colour(Biome biome, net.minecraft.world.level.ColorResolver resolver) {
        var climate = this.byBiome.get(biome);
        if (resolver == net.minecraft.client.renderer.BiomeColors.GRASS_COLOR_RESOLVER) return climate.grassColour;
        if (resolver == net.minecraft.client.renderer.BiomeColors.FOLIAGE_COLOR_RESOLVER) return climate.foliageColour;
        return resolver.getColor(biome, 0, 0);
    }
}
