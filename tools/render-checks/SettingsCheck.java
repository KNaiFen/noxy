import com.google.gson.JsonParser;
import me.cortex.voxy.client.config.VoxyConfigScreenPages;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.jellysquid.mods.sodium.client.gui.options.Option;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.loading.FMLPaths;
import sun.misc.Unsafe;

import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;

/** Real Sodium options: main-menu batch apply without a window or OpenGL context. */
public class SettingsCheck {
    public static void main(String[] args) throws Exception {
        var game = Files.createTempDirectory(Path.of(".").toAbsolutePath(), "noxy-settings-");
        FMLPaths.loadAbsolutePaths(game);
        Files.createDirectories(FMLPaths.CONFIGDIR.get());
        try {
            VoxyCommon.setInstanceFactory(() -> null);
            // Embeddium derives option IDs from Forge's discovered mod files.
            // This offline fixture has no loaded mod files; use Forge's real initializer.
            net.minecraftforge.fml.ModList.of(java.util.List.of(), java.util.List.of());
            var unsafeField = Unsafe.class.getDeclaredField("theUnsafe");
            unsafeField.setAccessible(true);
            var unsafe = (Unsafe) unsafeField.get(null);
            var instance = Minecraft.class.getDeclaredField("instance");
            unsafe.putObject(unsafe.staticFieldBase(instance), unsafe.staticFieldOffset(instance),
                    unsafe.allocateInstance(Minecraft.class));
            var general = VoxyConfigScreenPages.page();
            var performance = VoxyConfigScreenPages.performancePage();
            var rendering = VoxyConfigScreenPages.renderingPage();
            if (performance.getOptions().size() != 10 || rendering.getOptions().size() != 10)
                throw new AssertionError("Missing settings controls: perf=" + performance.getOptions().size() + " render=" + rendering.getOptions().size());
            var storages = new HashSet<>();
            for (var page : java.util.List.of(general, performance, rendering)) {
                for (var option : page.getOptions()) {
                    storages.add(option.getStorage());
                    if (!option.getFlags().isEmpty()) throw new AssertionError("Premature Sodium renderer reload");
                }
            }
            if (storages.size() != 1) throw new AssertionError("Pages do not share one save batch");
            var config = NoxyRenderConfig.CONFIG;
            boolean oldWait = config.waitForModels, oldCompact = config.compactTraversal;
            @SuppressWarnings("unchecked") var wait = (Option<Boolean>) performance.getOptions().get(0);
            @SuppressWarnings("unchecked") var compact = (Option<Boolean>) rendering.getOptions().get(2);
            wait.setValue(!oldWait);
            compact.setValue(!oldCompact);
            wait.applyChanges();
            compact.applyChanges();
            if (config.waitForModels != oldWait || config.compactTraversal != oldCompact)
                throw new AssertionError("Compiled settings published before worker shutdown");
            wait.getStorage().save();
            if (config.waitForModels == oldWait || config.compactTraversal == oldCompact)
                throw new AssertionError("Batch settings not applied");
            var json = JsonParser.parseString(Files.readString(FMLPaths.CONFIGDIR.get().resolve("noxy-render.json"))).getAsJsonObject();
            if (json.get("noxy.waitForModels").getAsBoolean() != config.waitForModels
                    || json.get("noxy.compactTraversal").getAsBoolean() != config.compactTraversal)
                throw new AssertionError("Batch settings not saved");
            for (String field : java.util.List.of("cacheBiomeIds", "spreadShadowUpdates", "incrementalSeasonUpdates", "rebuildDiagnostics")) {
                if (!Modifier.isVolatile(NoxyRenderConfig.class.getField(field).getModifiers()))
                    throw new AssertionError("Live worker setting is not volatile: " + field);
            }
            System.out.println("SETTINGS_PASS three pages, 20 controls, shared batch, deferred contract changes, saved JSON, live visibility");
        } finally {
            for (String name : java.util.List.of("noxy-config.json", "noxy-render.json", "embeddium-options.json"))
                Files.deleteIfExists(FMLPaths.CONFIGDIR.get().resolve(name));
            Files.delete(FMLPaths.CONFIGDIR.get());
            Files.delete(FMLPaths.MODSDIR.get());
            Files.delete(game);
        }
    }
}
