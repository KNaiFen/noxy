package me.cortex.voxy.common.config;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.annotations.SerializedName;
//? if forge {
import com.electronwill.nightconfig.core.file.CommentedFileConfig;
import com.electronwill.nightconfig.toml.TomlFormat;
//? }
import me.cortex.voxy.commonImpl.VoxyCommon;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.Objects;

/** Render settings persisted in config/noxy-render.json. */
public final class NoxyRenderConfig {
    public static final NoxyRenderConfig CONFIG = load();

    @SerializedName(value = "noxy.forgeModelLayers", alternate = "voxy.forgeModelLayers") public boolean forgeModelLayers = true;
    @SerializedName(value = "noxy.modelDepthComparison", alternate = "voxy.modelDepthComparison") public boolean modelDepthComparison = true;
    @SerializedName(value = "noxy.compactTraversal", alternate = "voxy.compactTraversal") public boolean compactTraversal = true;
    @SerializedName(value = "noxy.compactTranslucent", alternate = "voxy.compactTranslucent") public boolean compactTranslucent = false;
    @SerializedName(value = "noxy.waitForModels", alternate = "voxy.waitForModels") public boolean waitForModels = false;
    @SerializedName(value = "noxy.budgetModelUploads", alternate = "voxy.budgetModelUploads") public boolean budgetModelUploads = false;
    @SerializedName(value = "noxy.reuseSceneUniform", alternate = "voxy.reuseSceneUniform") public volatile boolean reuseSceneUniform = true;
    @SerializedName(value = "noxy.streamlineHiZBarriers", alternate = "voxy.streamlineHiZBarriers") public volatile boolean streamlineHiZBarriers = true;
    @SerializedName(value = "noxy.cacheBiomeIds", alternate = "voxy.cacheBiomeIds") public volatile boolean cacheBiomeIds = true;
    @SerializedName("features.terrainShadows") public boolean terrainShadows = true;
    @SerializedName("features.fullDistanceDepth") public volatile boolean fullDistanceDepth = false;
    @SerializedName("diagnostics.shadowGpuTiming") public boolean shadowGpuTiming = true;
    @SerializedName("noxy.modelUploadBudgetMicros") public volatile int modelUploadBudgetMicros = 900;
    @SerializedName("noxy.geometryUploadBudgetKiB") public volatile int geometryUploadBudgetKiB = 1024;
    @SerializedName("noxy.meshBuildConcurrency") public volatile int meshBuildConcurrency = 0;
    @SerializedName("noxy.meshQueueLimitMiB") public volatile int meshQueueLimitMiB = 16;
    @SerializedName("noxy.spreadShadowUpdates") public volatile boolean spreadShadowUpdates = true;
    @SerializedName("noxy.incrementalSeasonUpdates") public volatile boolean incrementalSeasonUpdates = true;
    @SerializedName("diagnostics.rebuildDiagnostics") public volatile boolean rebuildDiagnostics = false;
    @SerializedName("features.distantBeacons") public volatile boolean distantBeacons = false;

    public void save() {
        var path = VoxyCommon.getPlatformUtil().getConfigDir().resolve("noxy-render.json");
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, new GsonBuilder().setPrettyPrinting().create().toJson(this));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save " + path, e);
        }
    }

    private static NoxyRenderConfig load() {
        var gson = new GsonBuilder().setPrettyPrinting().create();
        var path = VoxyCommon.getPlatformUtil().getConfigDir().resolve("noxy-render.json");
        try {
            JsonObject saved = new JsonObject();
            NoxyRenderConfig config;
            if (Files.exists(path)) {
                try (var reader = Files.newBufferedReader(path)) {
                    saved = Objects.requireNonNull(gson.fromJson(reader, JsonObject.class),
                            "noxy-render.json must contain a JSON object");
                    for (String name : new String[]{"noxy.modelUploadBudgetMicros", "noxy.geometryUploadBudgetKiB",
                            "noxy.meshBuildConcurrency", "noxy.meshQueueLimitMiB"}) {
                        if (saved.has(name)) {
                            var value = saved.get(name);
                            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
                                throw new IllegalArgumentException(path + ": " + name + " must be an integer");
                            }
                            value.getAsBigDecimal().intValueExact();
                        }
                    }
                    config = gson.fromJson(saved, NoxyRenderConfig.class);
                }
            } else {
                config = new NoxyRenderConfig();
            }
            //? if forge {
            if (!saved.has("features.fullDistanceDepth")) {
                Boolean previousDepth = null;
                Boolean previousEnabled = null;
                for (String name : new String[]{"voxy-sr-client.toml", "voxy_sr-client.toml", "voxy-sr-client.toml.legacy"}) {
                    var previous = path.resolveSibling(name);
                    if (!Files.exists(previous)) continue;
                    try (var legacy = CommentedFileConfig.builder(previous, TomlFormat.instance()).build()) {
                        legacy.load();
                        Object depth = legacy.get("depth.fullDistance");
                        Object enabled = legacy.get("enabled");
                        if (previousDepth == null && depth != null && !(depth instanceof Boolean)
                                || previousEnabled == null && enabled != null && !(enabled instanceof Boolean)) {
                            throw new IllegalArgumentException(previous + ": enabled and depth.fullDistance must be true or false");
                        }
                        if (previousDepth == null) previousDepth = (Boolean) depth;
                        if (previousEnabled == null) previousEnabled = (Boolean) enabled;
                        if (previousDepth != null && previousEnabled != null) break;
                    }
                }
                config.fullDistanceDepth = Boolean.TRUE.equals(previousDepth) && !Boolean.FALSE.equals(previousEnabled);
            }
            //? }
            if (config.modelUploadBudgetMicros < 100 || config.modelUploadBudgetMicros > 10000
                    || config.geometryUploadBudgetKiB < 64 || config.geometryUploadBudgetKiB > 16384
                    || config.meshBuildConcurrency < 0 || config.meshBuildConcurrency > 64
                    || config.meshQueueLimitMiB < 1 || config.meshQueueLimitMiB > 256) {
                throw new IllegalArgumentException(path + ": modelUploadBudgetMicros must be 100..10000, "
                        + "geometryUploadBudgetKiB 64..16384, meshBuildConcurrency 0..64, meshQueueLimitMiB 1..256");
            }
            // Persist newly added defaults while preserving all existing option values.
            config.save();
            me.cortex.voxy.common.DiagnosticLog.event("noxy","CONFIG render_features values={}",gson.fromJson(gson.toJson(config),java.util.Map.class));
            return config;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not load " + path, e);
        }
    }
}
