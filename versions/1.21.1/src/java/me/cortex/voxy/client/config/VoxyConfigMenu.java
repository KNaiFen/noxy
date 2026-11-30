package me.cortex.voxy.client.config;

import me.cortex.voxy.client.ClientSessionEvents;
import me.cortex.voxy.client.config.SodiumConfigBuilder.*;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.SSAO;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.common.util.cpu.CpuLayout;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.caffeinemc.mods.sodium.api.config.ConfigEntryPoint;
import net.caffeinemc.mods.sodium.api.config.ConfigEntryPointForge;
import net.caffeinemc.mods.sodium.api.config.ConfigState;
import net.caffeinemc.mods.sodium.api.config.StorageEventHandler;
import net.caffeinemc.mods.sodium.api.config.option.OptionImpact;
import net.caffeinemc.mods.sodium.api.config.option.Range;
import net.caffeinemc.mods.sodium.api.config.structure.ConfigBuilder;
import net.caffeinemc.mods.sodium.client.config.ConfigManager;
import net.caffeinemc.mods.sodium.client.config.structure.OptionPage;
import net.caffeinemc.mods.sodium.client.gui.VideoSettingsScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;

@ConfigEntryPointForge("voxy")
public class VoxyConfigMenu implements ConfigEntryPoint {
    public static Screen open(Screen parent) {
        var config = ConfigManager.CONFIG;
        if (config != null) {
            for (var mod : config.getModOptions()) {
                if (mod.configId().equals("voxy")) {
                    for (var entry : mod.pages()) {
                        if (entry instanceof OptionPage page) return VideoSettingsScreen.createScreen(parent, page);
                    }
                }
            }
        }
        return parent;
    }

    @Override
    public void registerConfigLate(ConfigBuilder builder) {
        if (!VoxyCommon.isAvailable()) return;

        var cfg = VoxyConfig.CONFIG;
        var render = NoxyRenderConfig.CONFIG;
        var storage = new SettingsStorage();
        var version = VoxyCommon.getPlatformUtil().getModVersion("voxy");
        var options = builder.registerModOptions("voxy", "Noxy", version != null ? version : VoxyCommon.MOD_VERSION)
                .setIcon(ResourceLocation.parse("voxy:icon.png"));

        SodiumConfigBuilder.buildToSodium(builder, options, storage,
                post -> post.register("voxy:update_threads", () -> {
                    var instance = VoxyCommon.getInstance();
                    if (instance != null) instance.updateDedicatedThreads();
                }, "voxy:enabled"),
                new Page(Component.translatable("voxy.config.general"),
                        new Group(new BoolOption("voxy:enabled", general("enabled"),
                                () -> cfg.enabled, storage.change(v -> cfg.enabled = v, true))
                                .setPostChangeFlags("voxy:enabled").setEnabler(null)),
                        new Group(
                                new IntOption("voxy:thread_count", general("serviceThreads"),
                                        () -> cfg.serviceThreads, storage.change(v -> cfg.serviceThreads = v, false),
                                        new Range(1, CpuLayout.getCoreCount(), 1)).setPostChangeFlags("voxy:update_threads"),
                                new BoolOption("voxy:use_sodium_threads", general("useSodiumBuilder"),
                                        () -> !cfg.dontUseSodiumBuilderThreads, storage.change(v -> cfg.dontUseSodiumBuilderThreads = !v, true))
                                        .setPostChangeFlags("voxy:update_threads"),
                                new BoolOption("voxy:ingest_enabled", general("ingest"),
                                        () -> cfg.ingestEnabled, storage.change(v -> cfg.ingestEnabled = v, false))
                        )).setEnabler("voxy:enabled"),
                new Page(Component.translatable("voxy.config.rendering"),
                        new Group(
                                new BoolOption("voxy:rendering", general("rendering"),
                                        () -> cfg.enableRendering, storage.change(v -> cfg.enableRendering = v, true))
                                        .setEnabler("voxy:enabled"),
                                new BoolOption("voxy:natural_leaves", general("naturalLeaves"),
                                        () -> cfg.naturalLeaves, storage.change(v -> cfg.naturalLeaves = v, true)),
                                new IntOption("voxy:subdivsize", general("subDivisionSize"),
                                        () -> subDiv2ln(cfg.subDivisionSize), storage.change(v -> cfg.subDivisionSize = ln2subDiv(v), false),
                                        new Range(0, SUBDIV_IN_MAX, 1))
                                        .setFormatter(v -> Component.literal(Integer.toString(Math.round(ln2subDiv(v)))))
                                        .setImpact(OptionImpact.HIGH),
                                new IntOption("voxy:render_distance", general("renderDistance"),
                                        () -> Math.min(64 * 16, Math.round(cfg.sectionRenderDistance * 16)),
                                        storage.change(v -> cfg.sectionRenderDistance = v / 16.0f, true),
                                        new Range(10, 64 * 16, 1))
                                        .setFormatter(v -> Component.literal(Integer.toString(v * 2)))
                                        .setImpact(OptionImpact.MEDIUM)),
                        new Group(
                                new BoolOption("voxy:eviromental_fog", general("environmental_fog"),
                                        () -> cfg.useEnvironmentalFog, storage.change(v -> cfg.useEnvironmentalFog = v, true)),
                                new EnumOption<>("voxy:ssao_mode", SSAO.SSAOMode.class, general("ssao_mode"),
                                        cfg::getSSAOMode, storage.change(cfg::setSSAOMode, true))
                                        .setNameProvider(v -> general("ssao_mode." + v.name().toLowerCase(Locale.ROOT)))
                                        .setImpact(OptionImpact.MEDIUM)),
                        new Group(
                                new BoolOption("voxy:adapt_cloud_distance", general("adaptCloudDistance"),
                                        () -> cfg.adaptCloudDistance, storage.change(v -> cfg.adaptCloudDistance = v, true)),
                                new IntOption("voxy:cloud_distance", general("cloudDistance"),
                                        () -> cfg.cloudDistance, storage.change(v -> cfg.cloudDistance = v, true), new Range(0, 2048, 2))
                                        .setFormatter(v -> v == 0 ? general("cloudDistance.default") : Component.literal(Integer.toString(v)))),
                        new Group(
                                new IntOption("voxy:fog_intensity", general("fogIntensity"),
                                        () -> Math.round(cfg.fogIntensity * 100), storage.change(v -> cfg.fogIntensity = v / 100.0f, true),
                                        new Range(0, 300, 10)).setFormatter(VoxyConfigMenu::fogScale),
                                new IntOption("voxy:fog_density", general("fogDensity"),
                                        () -> Math.round(cfg.fogDensity * 100), storage.change(v -> cfg.fogDensity = v / 100.0f, true),
                                        new Range(0, 500, 10)).setFormatter(VoxyConfigMenu::fogScale),
                                new IntOption("voxy:sky_fog_distance", general("skyFogDistance"),
                                        () -> cfg.skyFogDistance, storage.change(v -> cfg.skyFogDistance = v, true), new Range(16, 512, 16))
                        ).setEnablerInherit(s -> !IrisUtil.irisShadersEnabledInConfig(), ConfigState.UPDATE_ON_REBUILD)
                ).setEnablerAND("voxy:enabled", "voxy:rendering"),
                new Page(noxy("performance"),
                        new Group(
                                storage.toggle("waitForModels", () -> render.waitForModels, v -> render.waitForModels = v, true),
                                storage.toggle("budgetModelUploads", () -> render.budgetModelUploads, v -> render.budgetModelUploads = v, true),
                                storage.budget("modelUploadBudgetMicros", 100, 10000, " µs", () -> render.modelUploadBudgetMicros, v -> render.modelUploadBudgetMicros = v),
                                storage.budget("geometryUploadBudgetKiB", 64, 16384, " KiB", () -> render.geometryUploadBudgetKiB, v -> render.geometryUploadBudgetKiB = v),
                                storage.budget("meshBuildConcurrency", 0, 64, "", () -> render.meshBuildConcurrency, v -> render.meshBuildConcurrency = v),
                                storage.budget("meshQueueLimitMiB", 1, 256, " MiB", () -> render.meshQueueLimitMiB, v -> render.meshQueueLimitMiB = v),
                                storage.toggle("spreadShadowUpdates", () -> render.spreadShadowUpdates, v -> render.spreadShadowUpdates = v, false),
                                storage.toggle("incrementalSeasonUpdates", () -> render.incrementalSeasonUpdates, v -> render.incrementalSeasonUpdates = v, false)
                                        .setTooltipSupplier(v -> noxy("incrementalSeasonUpdates.unavailable"))
                                        .setEnabler(s -> false)),
                        new Group(
                                storage.toggle("shadowGpuTiming", () -> render.shadowGpuTiming, v -> render.shadowGpuTiming = v, true),
                                storage.toggle("rebuildDiagnostics", () -> render.rebuildDiagnostics, v -> render.rebuildDiagnostics = v, false)
                        )).setEnablerAND("voxy:enabled", "voxy:rendering"),
                new Page(noxy("rendering"),
                        new Group(
                                storage.toggle("forgeModelLayers", () -> render.forgeModelLayers, v -> render.forgeModelLayers = v, true),
                                storage.toggle("modelDepthComparison", () -> render.modelDepthComparison, v -> render.modelDepthComparison = v, true),
                                storage.toggle("compactTraversal", () -> render.compactTraversal, v -> render.compactTraversal = v, true),
                                storage.toggle("compactTranslucent", () -> render.compactTranslucent, v -> render.compactTranslucent = v, true),
                                storage.toggle("reuseSceneUniform", () -> render.reuseSceneUniform, v -> render.reuseSceneUniform = v, false),
                                storage.toggle("streamlineHiZBarriers", () -> render.streamlineHiZBarriers, v -> render.streamlineHiZBarriers = v, false),
                                storage.toggle("cacheBiomeIds", () -> render.cacheBiomeIds, v -> render.cacheBiomeIds = v, false)),
                        new Group(
                                storage.toggle("terrainShadows", () -> render.terrainShadows, v -> render.terrainShadows = v, true),
                                storage.toggle("fullDistanceDepth", () -> render.fullDistanceDepth, v -> render.fullDistanceDepth = v, true),
                                storage.toggle("distantBeacons", () -> render.distantBeacons, v -> render.distantBeacons = v, true)
                        )).setEnablerAND("voxy:enabled", "voxy:rendering"));
    }

    private static final class SettingsStorage implements StorageEventHandler {
        private final List<Runnable> pending = new ArrayList<>();
        private boolean reload;

        private <T> Consumer<T> change(Consumer<T> setter, boolean reload) {
            return value -> {
                this.pending.add(() -> setter.accept(value));
                this.reload |= reload;
            };
        }

        private BoolOption toggle(String key, Supplier<Boolean> getter, Consumer<Boolean> setter, boolean reload) {
            return new BoolOption("voxy:" + key.toLowerCase(Locale.ROOT), noxy(key), getter, change(setter, reload));
        }

        private IntOption budget(String key, int min, int max, String unit, Supplier<Integer> getter, Consumer<Integer> setter) {
            return new IntOption("voxy:" + key.toLowerCase(Locale.ROOT), noxy(key), getter, change(setter, false), new Range(min, max, 1))
                    .setFormatter(v -> Component.literal(v + unit));
        }

        @Override
        public void afterSave() {
            var minecraft = Minecraft.getInstance();
            var renderer = (IGetVoxyRenderSystem) minecraft.levelRenderer;
            boolean inWorld = minecraft.level != null;
            if (this.reload && inWorld) renderer.voxy$shutdownRenderer();

            this.pending.forEach(Runnable::run);
            this.pending.clear();
            VoxyConfig.CONFIG.save();
            NoxyRenderConfig.CONFIG.save();

            if (this.reload) {
                if (inWorld) {
                    if (!VoxyConfig.CONFIG.enabled) {
                        VoxyCommon.shutdownInstance();
                    } else if (ClientSessionEvents.inSession && VoxyCommon.getInstance() == null) {
                        VoxyCommon.createInstance();
                    }
                }
                IrisUtil.reload();
                if (inWorld && VoxyConfig.CONFIG.isRenderingEnabled() && renderer.voxy$getRenderSystem() == null) {
                    renderer.voxy$createRenderer();
                }
                this.reload = false;
            }
        }
    }

    private static Component general(String key) { return Component.translatable("voxy.config.general." + key); }
    private static Component noxy(String key) { return Component.translatable("voxy.config.noxy." + key); }
    private static Component fogScale(int value) { return Component.literal(String.format(Locale.ROOT, "%.1f", value / 100.0f)); }

    private static final int SUBDIV_IN_MAX = 100;
    private static final double SUBDIV_MIN = 28;
    private static final double SUBDIV_CONST = Math.log(256 / SUBDIV_MIN) / Math.log(2);

    private static float ln2subDiv(int value) {
        return (float) (SUBDIV_MIN * Math.pow(2, SUBDIV_CONST * value / SUBDIV_IN_MAX));
    }

    private static int subDiv2ln(float value) {
        return (int) (Math.log(value / SUBDIV_MIN) / Math.log(2) / SUBDIV_CONST * SUBDIV_IN_MAX);
    }
}
