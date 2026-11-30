package me.cortex.voxy.client.config;

import com.google.common.collect.ImmutableList;
import me.cortex.voxy.client.ClientSessionEvents;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.SSAO;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.common.config.NoxyRenderConfig;
//? if 1.20.1 {
import me.jellysquid.mods.sodium.client.gui.options.storage.OptionStorage;
import me.jellysquid.mods.sodium.client.gui.options.*;
import me.jellysquid.mods.sodium.client.gui.options.control.CyclingControl;
import me.jellysquid.mods.sodium.client.gui.options.control.SliderControl;
import me.jellysquid.mods.sodium.client.gui.options.control.TickBoxControl;
//? }
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

public abstract class VoxyConfigScreenPages {
//? if 1.20.1 {
    private static final Component[] SSAO_MODE_LABELS = {
            Component.translatable("voxy.config.general.ssao_mode.auto"),
            Component.translatable("voxy.config.general.ssao_mode.basic"),
            Component.translatable("voxy.config.general.ssao_mode.better"),
            Component.translatable("voxy.config.general.ssao_mode.best")
    };
    private static int MAX_RENDER_DISTANCE = 64 * 16;

    private VoxyConfigScreenPages(){}

    public static OptionPage voxyOptionPage = null;
    private static SettingsStorage settingsStorage;

    public static OptionPage page() {
        List<OptionGroup> groups = new ArrayList<>();
        SettingsStorage storage = settingsStorage = new SettingsStorage();

        //General
        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.general.enabled"))
                        .setTooltip(Component.translatable("voxy.config.general.enabled.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, v) -> { s.enabled = v; storage.reload = true; }, s -> s.enabled)
                        .build()
                ).build()
        );

        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.serviceThreads"))
                        .setTooltip(Component.translatable("voxy.config.general.serviceThreads.tooltip"))
                        .setControl(opt->new SliderControl(opt, 1,
                                // CpuLayout.CORES.length, //Just do core size as max
                                Runtime.getRuntime().availableProcessors() * 2,//Note: this is threads not cores, the default value is half the core count, is fine as this should technically be the limit but CpuLayout.CORES.length is more realistic
                                1, v->Component.literal(Integer.toString(v))))
                        .setBinding((s, v)->{
                            s.serviceThreads = v;
                            var instance = VoxyCommon.getInstance();
                            if (instance != null) {
                                instance.updateDedicatedThreads();
                            }
                        }, s -> s.serviceThreads)
                        .setImpact(OptionImpact.HIGH)
                        .build()
                ).add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.general.useSodiumBuilder"))
                        .setTooltip(Component.translatable("voxy.config.general.useSodiumBuilder.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.VARIES)
                        .setBinding((s, v) -> {
                            s.dontUseSodiumBuilderThreads = !v;
                            storage.reload = true;
                            var instance = VoxyCommon.getInstance();
                            if (instance != null) {
                                instance.updateDedicatedThreads();
                            }
                        }, s->!s.dontUseSodiumBuilderThreads)
                        .build()
                ).add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.general.ingest"))
                        .setTooltip(Component.translatable("voxy.config.general.ingest.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, v) -> s.ingestEnabled = v, s -> s.ingestEnabled)
                        .setImpact(OptionImpact.MEDIUM)
                        .build()
                ).build()
        );

        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.general.rendering"))
                        .setTooltip(Component.translatable("voxy.config.general.rendering.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, v) -> { s.enableRendering = v; storage.reload = true; }, s -> s.enableRendering)
                        .setImpact(OptionImpact.HIGH)
                        .build()
                ).add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.general.naturalLeaves"))
                        .setTooltip(Component.translatable("voxy.config.general.naturalLeaves.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, v) -> { s.naturalLeaves = v; storage.reload = true; }, s -> s.naturalLeaves)
                        .setImpact(OptionImpact.HIGH)
                        .build()
                ).add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.subDivisionSize"))
                        .setTooltip(Component.translatable("voxy.config.general.subDivisionSize.tooltip"))
                        .setControl(opt -> new SliderControl(opt, 0, SUBDIV_IN_MAX, 1, v -> Component.literal(Integer.toString(Math.round(ln2subDiv(v))))))
                        .setBinding((s, v) -> s.subDivisionSize = ln2subDiv(v), s -> subDiv2ln(s.subDivisionSize))
                        .setImpact(OptionImpact.HIGH)
                        .build()
                ).add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.renderDistance"))
                        .setTooltip(Component.translatable("voxy.config.general.renderDistance.tooltip"))
                        // Range: 10 to MAX_RENDER_DISTANCE. Display: v*2
                        .setControl(opt -> new SliderControl(opt, 10, MAX_RENDER_DISTANCE, 1, v -> Component.literal(Integer.toString(v * 2))))
                        .setBinding((s, v) -> {
                            // Value stored as float fraction
                            s.sectionRenderDistance = (((float)v) / 16.0f);
                            storage.reload = true;

                            var vrsh = (IGetVoxyRenderSystem) Minecraft.getInstance().levelRenderer;
                            if (vrsh != null) {
                                var vrs = vrsh.voxy$getRenderSystem();
                                if (vrs != null) {
                                    vrs.setRenderDistance(s.sectionRenderDistance);
                                }
                            }
                        }, s -> Math.min(MAX_RENDER_DISTANCE, Math.round(s.sectionRenderDistance * 16)))
                        .setImpact(OptionImpact.LOW)
                        .build()
                ).build()
        );

        OptionImpl<VoxyConfig, Boolean> adaptCloudDistanceOption = OptionImpl.createBuilder(boolean.class, storage)
                .setName(Component.translatable("voxy.config.general.adaptCloudDistance"))
                .setTooltip(Component.translatable("voxy.config.general.adaptCloudDistance.tooltip"))
                .setControl(TickBoxControl::new)
                .setBinding((s, v) -> s.adaptCloudDistance = v, s -> s.adaptCloudDistance)
                .setImpact(OptionImpact.LOW)
                .build();

        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.general.environmental_fog"))
                        .setTooltip(Component.translatable("voxy.config.general.environmental_fog.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, v) -> { s.useEnvironmentalFog = v; storage.reload = true; }, s -> s.useEnvironmentalFog)
                        .setImpact(OptionImpact.LOW)
                        .build()
                ).add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.skyFogDistance"))
                        .setTooltip(Component.translatable("voxy.config.general.skyFogDistance.tooltip"))
                        .setControl(opt -> new SliderControl(opt, 16, 512, 16, v -> Component.literal(Integer.toString(v))))
                        .setBinding((s, v) -> s.skyFogDistance = v, s -> s.skyFogDistance)
                        .build()
                ).add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.fogIntensity"))
                        .setTooltip(Component.translatable("voxy.config.general.fogIntensity.tooltip"))
                        .setControl(opt -> new SliderControl(opt, 0, 300, 10, v -> Component.literal(String.format("%.1f", v / 100.0f))))
                        .setBinding((s, v) -> s.fogIntensity = v / 100.0f, s -> (int)(s.fogIntensity * 100))
                        .build()
                ).add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.fogDensity"))
                        .setTooltip(Component.translatable("voxy.config.general.fogDensity.tooltip"))
                        .setControl(opt -> new SliderControl(opt, 0, 50, 1, v -> Component.literal(String.format("%.1f", v / 10.0f))))
                        .setBinding((s, v) -> s.fogDensity = v / 10.0f, s -> (int)(s.fogDensity * 10))
                        .build()
                ).add(adaptCloudDistanceOption).add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.cloudDistance"))
                        .setTooltip(Component.translatable("voxy.config.general.cloudDistance.tooltip"))
                        .setEnabled(!adaptCloudDistanceOption.getValue())
                        .setControl(opt -> new SliderControl(opt, 0, 2048, 2, v -> {
                            if (adaptCloudDistanceOption.getValue())
                                return Component.translatable("voxy.config.general.cloudDistance.adaptive");
                            return v < 1 ? Component.translatable("voxy.config.general.cloudDistance.default") : Component.literal(Integer.toString(v));
                        }))
                        .setBinding((s, v) -> s.cloudDistance = v, s -> s.cloudDistance)
                        .setImpact(OptionImpact.VARIES)
                        .build()
                ).add(OptionImpl.createBuilder(SSAO.SSAOMode.class, storage)
                        .setName(Component.translatable("voxy.config.general.ssao_mode"))
                        .setTooltip(Component.translatable("voxy.config.general.ssao_mode.tooltip"))
                        .setControl(opt -> new CyclingControl<>(opt, SSAO.SSAOMode.class, SSAO_MODE_LABELS))
                        .setBinding((s, v) -> {
                            s.setSSAOMode(v);
                            storage.reload = true;
                        }, VoxyConfig::getSSAOMode)
                        .setImpact(OptionImpact.HIGH)
                        .build()
                ).build()
        );
        return new OptionPage(Component.translatable("voxy.config.title"), ImmutableList.copyOf(groups));
    }

    private static final class SettingsStorage implements OptionStorage<VoxyConfig> {
        private boolean reload;
        private final List<Runnable> pending = new ArrayList<>();

        @Override
        public VoxyConfig getData() {
            return VoxyConfig.CONFIG;
        }

        @Override
        public void save() {
            var minecraft = Minecraft.getInstance();
            var renderer = (IGetVoxyRenderSystem) minecraft.levelRenderer;
            // Stop mesh workers before publishing changes to model/mesh contracts.
            if (this.reload && minecraft.level != null) {
                renderer.voxy$shutdownRenderer();
            }
            this.pending.forEach(Runnable::run);
            this.pending.clear();
            VoxyConfig.CONFIG.save();
            NoxyRenderConfig.CONFIG.save();
            if (this.reload) {
                // Sodium applies every binding before calling storage.save().
                if (minecraft.level != null) {
                    if (!VoxyConfig.CONFIG.enabled) {
                        VoxyCommon.shutdownInstance();
                    } else if (ClientSessionEvents.inSession && VoxyCommon.getInstance() == null) {
                        VoxyCommon.createInstance();
                    }
                }
                IrisUtil.reload();
                // An active shader-pack reload already recreates Noxy via MixinIris.
                if (minecraft.level != null && VoxyConfig.CONFIG.isRenderingEnabled()
                        && renderer.voxy$getRenderSystem() == null) {
                    renderer.voxy$createRenderer();
                }
                this.reload = false;
            }
        }
    }

    private static OptionImpl<VoxyConfig, Boolean> renderToggle(String key, Consumer<Boolean> setter,
                                                                Supplier<Boolean> getter, boolean reload) {
        var storage = settingsStorage;
        return OptionImpl.createBuilder(boolean.class, storage)
                .setName(Component.translatable("voxy.config.noxy." + key))
                .setTooltip(Component.translatable("voxy.config.noxy." + key + ".tooltip"))
                .setControl(TickBoxControl::new)
                .setBinding((s, v) -> {
                    storage.pending.add(() -> setter.accept(v));
                    storage.reload |= reload;
                }, s -> getter.get())
                .build();
    }

    private static OptionImpl<VoxyConfig, Integer> renderBudget(String key, int min, int max, String unit,
                                                                Consumer<Integer> setter, Supplier<Integer> getter) {
        return OptionImpl.createBuilder(int.class, settingsStorage)
                .setName(Component.translatable("voxy.config.noxy." + key))
                .setTooltip(Component.translatable("voxy.config.noxy." + key + ".tooltip"))
                .setControl(opt -> new SliderControl(opt, min, max, 1, v -> Component.literal(v + unit)))
                .setBinding((s, v) -> setter.accept(v), s -> getter.get())
                .build();
    }

    public static OptionPage performancePage() {
        var config = NoxyRenderConfig.CONFIG;
        return new OptionPage(Component.translatable("voxy.config.noxy.performance"), ImmutableList.of(
                OptionGroup.createBuilder()
                        .add(renderToggle("waitForModels", v -> config.waitForModels = v, () -> config.waitForModels, true))
                        .add(renderToggle("budgetModelUploads", v -> config.budgetModelUploads = v, () -> config.budgetModelUploads, true))
                        .add(renderBudget("modelUploadBudgetMicros", 100, 10000, " µs", v -> config.modelUploadBudgetMicros = v, () -> config.modelUploadBudgetMicros))
                        .add(renderBudget("geometryUploadBudgetKiB", 64, 16384, " KiB", v -> config.geometryUploadBudgetKiB = v, () -> config.geometryUploadBudgetKiB))
                        .add(renderBudget("meshBuildConcurrency", 0, 64, "", v -> config.meshBuildConcurrency = v, () -> config.meshBuildConcurrency))
                        .add(renderBudget("meshQueueLimitMiB", 1, 256, " MiB", v -> config.meshQueueLimitMiB = v, () -> config.meshQueueLimitMiB))
                        .add(renderToggle("spreadShadowUpdates", v -> config.spreadShadowUpdates = v, () -> config.spreadShadowUpdates, false))
                        .add(renderToggle("incrementalSeasonUpdates", v -> config.incrementalSeasonUpdates = v, () -> config.incrementalSeasonUpdates, false))
                        .build(),
                OptionGroup.createBuilder()
                        .add(renderToggle("shadowGpuTiming", v -> config.shadowGpuTiming = v, () -> config.shadowGpuTiming, true))
                        .add(renderToggle("rebuildDiagnostics", v -> config.rebuildDiagnostics = v, () -> config.rebuildDiagnostics, false))
                        .build()));
    }

    public static OptionPage renderingPage() {
        var config = NoxyRenderConfig.CONFIG;
        return new OptionPage(Component.translatable("voxy.config.noxy.rendering"), ImmutableList.of(
                OptionGroup.createBuilder()
                        .add(renderToggle("forgeModelLayers", v -> config.forgeModelLayers = v, () -> config.forgeModelLayers, true))
                        .add(renderToggle("modelDepthComparison", v -> config.modelDepthComparison = v, () -> config.modelDepthComparison, true))
                        .add(renderToggle("compactTraversal", v -> config.compactTraversal = v, () -> config.compactTraversal, true))
                        .add(renderToggle("compactTranslucent", v -> config.compactTranslucent = v, () -> config.compactTranslucent, true))
                        .add(renderToggle("reuseSceneUniform", v -> config.reuseSceneUniform = v, () -> config.reuseSceneUniform, false))
                        .add(renderToggle("streamlineHiZBarriers", v -> config.streamlineHiZBarriers = v, () -> config.streamlineHiZBarriers, false))
                        .add(renderToggle("cacheBiomeIds", v -> config.cacheBiomeIds = v, () -> config.cacheBiomeIds, false))
                        .build(),
                OptionGroup.createBuilder()
                        .add(renderToggle("terrainShadows", v -> config.terrainShadows = v, () -> config.terrainShadows, true))
                        .add(renderToggle("fullDistanceDepth", v -> config.fullDistanceDepth = v, () -> config.fullDistanceDepth, true))
                        .add(renderToggle("distantBeacons", v -> config.distantBeacons = v, () -> config.distantBeacons, true))
                        .build()));
    }

    private static final int SUBDIV_IN_MAX = 100;
    private static final double SUBDIV_MIN = 28;
    private static final double SUBDIV_MAX = 256;
    private static final double SUBDIV_CONST = Math.log(SUBDIV_MAX/SUBDIV_MIN)/Math.log(2);


    //In range is 0->200
    //Out range is 28->256
    private static float ln2subDiv(int in) {
        return (float) (SUBDIV_MIN*Math.pow(2, SUBDIV_CONST*((double)in/SUBDIV_IN_MAX)));
    }

    //In range is ... any?
    //Out range is 0->200
    private static int subDiv2ln(float in) {
        return (int) (((Math.log(((double)in)/SUBDIV_MIN)/Math.log(2))/SUBDIV_CONST)*SUBDIV_IN_MAX);
    }
//? }
}
