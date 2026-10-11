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

    @SerializedName("voxy.forgeModelLayers") public boolean forgeModelLayers = true;
    @SerializedName("voxy.modelDepthComparison") public boolean modelDepthComparison = true;
    @SerializedName("voxy.compactTraversal") public boolean compactTraversal = true;
    @SerializedName("voxy.compactTranslucent") public boolean compactTranslucent = false;
    @SerializedName("voxy.waitForModels") public boolean waitForModels = false;
    @SerializedName("voxy.budgetModelUploads") public boolean budgetModelUploads = false;
    @SerializedName("voxy.reuseSceneUniform") public boolean reuseSceneUniform = true;
    @SerializedName("voxy.streamlineHiZBarriers") public boolean streamlineHiZBarriers = true;
    @SerializedName("voxy.cacheBiomeIds") public boolean cacheBiomeIds = true;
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
            return config;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not load " + path, e);
        }
    }
}
