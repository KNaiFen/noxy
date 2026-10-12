package me.cortex.voxy.common.config;

import com.google.gson.GsonBuilder;
import com.google.gson.annotations.SerializedName;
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
    @SerializedName("diagnostics.shadowGpuTiming") public boolean shadowGpuTiming = true;

    private static NoxyRenderConfig load() {
        var gson = new GsonBuilder().setPrettyPrinting().create();
        var path = VoxyCommon.getPlatformUtil().getConfigDir().resolve("noxy-render.json");
        try {
            NoxyRenderConfig config;
            if (Files.exists(path)) {
                try (var reader = Files.newBufferedReader(path)) {
                    config = Objects.requireNonNull(gson.fromJson(reader, NoxyRenderConfig.class),
                            "noxy-render.json must contain a JSON object");
                }
            } else {
                config = new NoxyRenderConfig();
            }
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
