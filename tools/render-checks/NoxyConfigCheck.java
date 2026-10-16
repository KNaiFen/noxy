import com.google.gson.JsonParser;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraftforge.fml.loading.FMLPaths;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Uses the real loaders to check saved settings across the Noxy name migration. */
public class NoxyConfigCheck {
    public static void main(String[] args) throws Exception {
        var game = Files.createTempDirectory(Path.of(".").toAbsolutePath(), "noxy-config-");
        FMLPaths.loadAbsolutePaths(game);
        var directory = FMLPaths.CONFIGDIR.get();
        Files.createDirectories(directory);
        var current = directory.resolve("noxy-config.json");
        var legacy = directory.resolve("voxy-config.json");
        var render = directory.resolve("noxy-render.json");
        try {
            VoxyCommon.setInstanceFactory(() -> null);
            var defaults = VoxyConfig.CONFIG;
            if (!defaults.enabled || !defaults.enableRendering || !defaults.ingestEnabled
                    || defaults.naturalLeaves || !Files.exists(current) || Files.exists(legacy)) {
                throw new AssertionError("Fresh configuration changed defaults or used the old filename");
            }

            Files.delete(current);
            String saved = """
                    {"enabled":false,"enable_rendering":false,"ingest_enabled":false,
                     "section_render_distance":48.5,"service_threads":3,"natural_leaves":true,
                     "ssao_mode":"best","fog_intensity":0.25}
                    """;
            Files.writeString(legacy, saved);
            var loader = VoxyConfig.class.getDeclaredMethod("loadOrCreate");
            loader.setAccessible(true);
            var migrated = (VoxyConfig) loader.invoke(null);
            if (migrated.enabled || migrated.enableRendering || migrated.ingestEnabled
                    || migrated.sectionRenderDistance != 48.5f || migrated.serviceThreads != 3
                    || !migrated.naturalLeaves || !"best".equals(migrated.ssaoMode)
                    || migrated.fogIntensity != 0.25f) {
                throw new AssertionError("Legacy settings were not loaded");
            }
            var json = JsonParser.parseString(Files.readString(current)).getAsJsonObject();
            for (var entry : JsonParser.parseString(saved).getAsJsonObject().entrySet()) {
                if (!entry.getValue().equals(json.get(entry.getKey()))) {
                    throw new AssertionError("Changed saved setting " + entry.getKey());
                }
            }
            if (!saved.equals(Files.readString(legacy))) throw new AssertionError("Old configuration changed");

            migrated.enabled = true;
            migrated.sectionRenderDistance = 64;
            migrated.naturalLeaves = false;
            migrated.save();
            var reloaded = (VoxyConfig) loader.invoke(null);
            if (!reloaded.enabled || reloaded.sectionRenderDistance != 64 || reloaded.naturalLeaves) {
                throw new AssertionError("New configuration did not take priority");
            }

            Files.writeString(render, """
                    {"voxy.forgeModelLayers":false,"voxy.modelDepthComparison":false,
                     "voxy.compactTraversal":false,"voxy.compactTranslucent":true,
                     "voxy.waitForModels":true,"voxy.budgetModelUploads":true,
                     "voxy.reuseSceneUniform":false,"voxy.streamlineHiZBarriers":false,
                     "voxy.cacheBiomeIds":false,"features.terrainShadows":false,
                     "diagnostics.shadowGpuTiming":false}
                    """);
            var oldRender = NoxyRenderConfig.CONFIG;
            var fields = List.of("forgeModelLayers", "modelDepthComparison", "compactTraversal",
                    "compactTranslucent", "waitForModels", "budgetModelUploads", "reuseSceneUniform",
                    "streamlineHiZBarriers", "cacheBiomeIds");
            boolean[] expected = {false, false, false, true, true, true, false, false, false};
            json = JsonParser.parseString(Files.readString(render)).getAsJsonObject();
            for (int i = 0; i < fields.size(); i++) {
                var name = fields.get(i);
                if (NoxyRenderConfig.class.getField(name).getBoolean(oldRender) != expected[i]
                        || json.get("noxy." + name).getAsBoolean() != expected[i]
                        || json.has("voxy." + name)) {
                    throw new AssertionError("Render setting migration failed: " + name);
                }
            }
            if (oldRender.terrainShadows || oldRender.shadowGpuTiming) throw new AssertionError("Shadow settings changed");
            var renderLoader = NoxyRenderConfig.class.getDeclaredMethod("load");
            renderLoader.setAccessible(true);
            var reloadedRender = (NoxyRenderConfig) renderLoader.invoke(null);
            for (int i = 0; i < fields.size(); i++) {
                if (NoxyRenderConfig.class.getField(fields.get(i)).getBoolean(reloadedRender) != expected[i]) {
                    throw new AssertionError("Canonical render settings were not loaded");
                }
            }
            Files.delete(render);
            var freshRender = (NoxyRenderConfig) renderLoader.invoke(null);
            boolean[] renderDefaults = {true, true, true, false, false, false, true, true, true};
            for (int i = 0; i < fields.size(); i++) {
                if (NoxyRenderConfig.class.getField(fields.get(i)).getBoolean(freshRender) != renderDefaults[i]) {
                    throw new AssertionError("Render default changed: " + fields.get(i));
                }
            }
            if (!freshRender.terrainShadows || !freshRender.shadowGpuTiming) throw new AssertionError("Shadow defaults changed");
            if (freshRender.modelUploadBudgetMicros != 900 || freshRender.geometryUploadBudgetKiB != 1024
                    || freshRender.meshBuildConcurrency != 0 || freshRender.meshQueueLimitMiB != 16
                    || !freshRender.spreadShadowUpdates || !freshRender.incrementalSeasonUpdates
                    || freshRender.rebuildDiagnostics) throw new AssertionError("Smoothness defaults changed");
            freshRender.modelUploadBudgetMicros = 901;
            freshRender.geometryUploadBudgetKiB = 1025;
            freshRender.meshBuildConcurrency = 3;
            freshRender.meshQueueLimitMiB = 17;
            freshRender.spreadShadowUpdates = false;
            freshRender.incrementalSeasonUpdates = false;
            freshRender.rebuildDiagnostics = true;
            freshRender.save();
            var roundTrip = (NoxyRenderConfig) renderLoader.invoke(null);
            if (roundTrip.modelUploadBudgetMicros != 901 || roundTrip.geometryUploadBudgetKiB != 1025
                    || roundTrip.meshBuildConcurrency != 3 || roundTrip.meshQueueLimitMiB != 17
                    || roundTrip.spreadShadowUpdates || roundTrip.incrementalSeasonUpdates
                    || !roundTrip.rebuildDiagnostics) throw new AssertionError("Smoothness save/reload failed");
            String valid = Files.readString(render);
            for (String invalid : List.of("99", "10001", "900.5", "2147483648", "null", "\"900\"")) {
                var invalidJson = JsonParser.parseString(valid).getAsJsonObject();
                invalidJson.add("noxy.modelUploadBudgetMicros", JsonParser.parseString(invalid));
                String invalidText = invalidJson.toString();
                Files.writeString(render, invalidText);
                try {
                    renderLoader.invoke(null);
                    throw new AssertionError("Accepted invalid model upload budget: " + invalid);
                } catch (java.lang.reflect.InvocationTargetException expectedFailure) {
                    if (!(expectedFailure.getCause() instanceof IllegalArgumentException)
                            && !(expectedFailure.getCause() instanceof ArithmeticException)) throw expectedFailure;
                }
                if (!Files.readString(render).equals(invalidText)) throw new AssertionError("Invalid config overwritten");
            }
            for (var bounds : List.of(new Object[]{"geometryUploadBudgetKiB", 64, 16384},
                    new Object[]{"meshBuildConcurrency", 0, 64}, new Object[]{"meshQueueLimitMiB", 1, 256})) {
                for (int value : new int[]{(int) bounds[1] - 1, (int) bounds[2] + 1}) {
                    var invalidJson = JsonParser.parseString(valid).getAsJsonObject();
                    invalidJson.addProperty("noxy." + bounds[0], value);
                    Files.writeString(render, invalidJson.toString());
                    try {
                        renderLoader.invoke(null);
                        throw new AssertionError("Accepted out-of-range " + bounds[0]);
                    } catch (java.lang.reflect.InvocationTargetException expectedFailure) {
                        if (!(expectedFailure.getCause() instanceof IllegalArgumentException)) throw expectedFailure;
                    }
                }
            }
            System.out.println("NOXY_CONFIG_PASS fresh defaults, old-file migration, unchanged backup, new-file priority, save/reload, 9 render aliases and canonical keys");
        } finally {
            Files.deleteIfExists(current);
            Files.deleteIfExists(legacy);
            Files.deleteIfExists(render);
            Files.delete(directory);
            Files.delete(FMLPaths.MODSDIR.get());
            Files.delete(game);
        }
    }
}
