package me.cortex.voxy.client.compat;

import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.FoliageColor;
import net.minecraft.world.level.Level;
import sereneseasons.api.season.SeasonHelper;
import sereneseasons.init.ModConfig;
import sereneseasons.init.ModTags;
import sereneseasons.util.SeasonColorUtil;

import java.util.HashMap;

/** Loaded only when Serene Seasons is present. Capture on the render thread. */
final class SereneSeasonsAccess {
    static SeasonalSnow capture(Level level) {
        var config = ModConfig.seasons;
        var calendar = SeasonHelper.getSeasonState(level);
        boolean dimension = config.isDimensionWhitelisted(level.dimension());
        boolean enabled = dimension && config.generateSnowAndIce;
        float adjustment = config.getSeasonProperties(calendar.getSubSeason()).biomeTempAdjustment();
        var climates = new HashMap<String, SeasonalSnow.Climate>();
        for (var holder : level.registryAccess().registryOrThrow(Registries.BIOME).holders().toList()) {
            var biome = holder.value();
            boolean blacklisted = holder.is(ModTags.Biomes.BLACKLISTED_BIOMES);
            boolean tropical = holder.is(ModTags.Biomes.TROPICAL_BIOMES);
            int birch = FoliageColor.getBirchColor();
            if (dimension && config.changeBirchColor && !blacklisted) {
                var colour = tropical ? calendar.getTropicalSeason() : calendar.getSubSeason();
                birch = colour.getBirchColor();
                if (holder.is(ModTags.Biomes.LESSER_COLOR_CHANGE_BIOMES)) {
                    birch = SeasonColorUtil.mixColours(birch, FoliageColor.getBirchColor(), 0.75F);
                }
            }
            // Blacklisted/tropical terrain retains its actual snow; do not invent seasonal snow there.
            boolean snow = enabled && !blacklisted && !tropical && biome.hasPrecipitation();
            float delta = !blacklisted && !tropical && biome.getBaseTemperature() <= 0.8F ? adjustment : 0;
            climates.put(holder.key().location().toString(), new SeasonalSnow.Climate(biome, snow, delta, birch,
                    net.minecraft.client.renderer.BiomeColors.GRASS_COLOR_RESOLVER.getColor(biome, 0, 0),
                    net.minecraft.client.renderer.BiomeColors.FOLIAGE_COLOR_RESOLVER.getColor(biome, 0, 0)));
        }
        return new SeasonalSnow(climates, enabled);
    }
}
