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

/** Startup-only render settings. Restart after editing config/noxy-render.json. */
public final class NoxyRenderConfig {
    public static final NoxyRenderConfig CONFIG = load();

    @SerializedName(value = "noxy.forgeModelLayers", alternate = "voxy.forgeModelLayers") public boolean forgeModelLayers = true;
    @SerializedName(value = "noxy.modelDepthComparison", alternate = "voxy.modelDepthComparison") public boolean modelDepthComparison = true;
    @SerializedName(value = "noxy.compactTraversal", alternate = "voxy.compactTraversal") public boolean compactTraversal = true;
    @SerializedName(value = "noxy.compactTranslucent", alternate = "voxy.compactTranslucent") public boolean compactTranslucent = false;
    @SerializedName(value = "noxy.waitForModels", alternate = "voxy.waitForModels") public boolean waitForModels = false;
    @SerializedName(value = "noxy.budgetModelUploads", alternate = "voxy.budgetModelUploads") public boolean budgetModelUploads = false;
    @SerializedName(value = "noxy.reuseSceneUniform", alternate = "voxy.reuseSceneUniform") public boolean reuseSceneUniform = true;
    @SerializedName(value = "noxy.streamlineHiZBarriers", alternate = "voxy.streamlineHiZBarriers") public boolean streamlineHiZBarriers = true;
    @SerializedName(value = "noxy.cacheBiomeIds", alternate = "voxy.cacheBiomeIds") public boolean cacheBiomeIds = true;
    @SerializedName("features.terrainShadows") public boolean terrainShadows = true;
    @SerializedName("features.fullDistanceDepth") public boolean fullDistanceDepth = false;
    @SerializedName("diagnostics.shadowGpuTiming") public boolean shadowGpuTiming = true;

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
            // Persist newly added defaults while preserving all existing option values.
            Files.createDirectories(path.getParent());
            Files.writeString(path, gson.toJson(config));
            me.cortex.voxy.common.DiagnosticLog.event("noxy","CONFIG render_features values={}",gson.fromJson(gson.toJson(config),java.util.Map.class));
            return config;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not load " + path, e);
        }
    }
}
