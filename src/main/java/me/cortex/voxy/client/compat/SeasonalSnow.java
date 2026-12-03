package me.cortex.voxy.client.compat;

//? if forge {
import me.cortex.voxy.common.Logger;
//? }
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.FoliageColor;
import net.minecraft.world.level.biome.Biome;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;

/** Immutable captured climate; never reads the distant ClientLevel while meshing. */
public final class SeasonalSnow {
    private static boolean seasonRefresh;
    //? if forge {
    private static boolean captureWarning;
    //? }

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
    private static final VarHandle CLIMATE_ELEMENT = MethodHandles.arrayElementVarHandle(Climate[].class);
    private volatile Climate[] byId = new Climate[Mapper.MAX_BIOME_COUNT];
    public final boolean snowEnabled;

    public SeasonalSnow(Map<String, Climate> climates, boolean snowEnabled) {
        this.byName = Map.copyOf(climates);
        climates.values().forEach(c -> this.byBiome.put(c.biome, c));
        this.snowEnabled = snowEnabled;
    }

    public static SeasonalSnow capture(Mapper mapper) {
        //? if forge {
        var platform = VoxyCommon.getPlatformUtil();
        if (platform != null && platform.isModLoaded("sereneseasons")) {
            var client = Minecraft.getInstance();
            if (client == null || client.level == null) return null;
            try {
                var snapshot = SereneSeasonsAccess.capture(client.level);
                for (var biome : mapper.getBiomeEntries()) snapshot.addBiome(biome);
                return snapshot;
            } catch (RuntimeException | LinkageError e) {
                if (!captureWarning) {
                    captureWarning = true;
                    Logger.warn("Failed to capture Serene Seasons appearance", e);
                }
            }
        }
        //? }
        return null;
    }

    public synchronized void addBiome(Mapper.BiomeEntry biome) {
        if (biome.id < 0) return;
        var climates = this.byId;
        if (biome.id >= climates.length) {
            climates = Arrays.copyOf(climates, Math.max(climates.length * 2, biome.id + 1));
        }
        CLIMATE_ELEMENT.setRelease(climates, biome.id, this.byName.get(biome.biome));
        if (climates != this.byId) this.byId = climates;
    }

    public Climate climate(int biomeId) {
        var climates = this.byId;
        return biomeId >= 0 && biomeId < climates.length ? (Climate) CLIMATE_ELEMENT.getAcquire(climates, biomeId) : null;
    }

    public int birchColour(Biome biome) {
        var climate = this.byBiome.get(biome);
        return climate == null ? FoliageColor.getBirchColor() : climate.birchColour;
    }

    public int colour(Biome biome, net.minecraft.world.level.ColorResolver resolver) {
        var climate = this.byBiome.get(biome);
        if (climate != null) {
            if (resolver == net.minecraft.client.renderer.BiomeColors.GRASS_COLOR_RESOLVER) return climate.grassColour;
            if (resolver == net.minecraft.client.renderer.BiomeColors.FOLIAGE_COLOR_RESOLVER) return climate.foliageColour;
        }
        return resolver.getColor(biome, 0, 0);
    }
}
