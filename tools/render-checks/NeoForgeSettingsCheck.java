import com.google.gson.JsonParser;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.config.VoxyConfigMenu;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.caffeinemc.mods.sodium.client.config.builder.ConfigBuilderImpl;
import net.caffeinemc.mods.sodium.client.config.structure.Config;
import net.caffeinemc.mods.sodium.client.config.structure.StatefulOption;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import sun.misc.Unsafe;

import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;

/** Verifies the real Sodium config's pages and deferred bindings without opening a game window. */
public final class NeoForgeSettingsCheck {
    public static void main(String[] args) throws Exception {
        var unsafeField = Unsafe.class.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        var unsafe = (Unsafe) unsafeField.get(null);
        var instance = Minecraft.class.getDeclaredField("instance");
        unsafe.putObject(unsafe.staticFieldBase(instance), unsafe.staticFieldOffset(instance), unsafe.allocateInstance(Minecraft.class));

        var parent = new Screen(Component.literal("parent")) {};
        if (VoxyConfigMenu.open(parent) != parent) throw new AssertionError("Missing Noxy page did not return the parent");
        var directory = VoxyCommon.getPlatformUtil().getConfigDir();
        Files.createDirectories(directory);
        Files.deleteIfExists(directory.resolve("noxy-config.json"));
        Files.deleteIfExists(directory.resolve("noxy-render.json"));
        VoxyCommon.setInstanceFactory(() -> null);
        var builder = new ConfigBuilderImpl(null, "voxy");
        new VoxyConfigMenu().registerConfigLate(builder);
        var mods = List.copyOf(builder.build());
        var config = new Config(mods);
        var pages = mods.getFirst().pages();
        if (pages.size() != 4 || count(pages.get(0)) + count(pages.get(1)) != 15
                || count(pages.get(2)) != 10 || count(pages.get(3)) != 10) {
            throw new AssertionError("Incomplete Sodium options: " + pages);
        }
        var storage = new HashSet<>();
        for (var page : pages) for (var group : page.groups()) for (var option : group.options()) {
            storage.add(((StatefulOption<?>) option).getStorage());
        }
        if (storage.size() != 1) throw new AssertionError("Each page must use the same save batch");
        if (option(config, "incrementalseasonupdates").isEnabled()) throw new AssertionError("Season integration enabled on NeoForge");

        var wait = NeoForgeSettingsCheck.<Boolean>option(config, "waitformodels");
        var leaves = NeoForgeSettingsCheck.<Boolean>option(config, "natural_leaves");
        var intensity = NeoForgeSettingsCheck.<Integer>option(config, "fog_intensity");
        var density = NeoForgeSettingsCheck.<Integer>option(config, "fog_density");
        wait.modifyValue(true);
        leaves.modifyValue(true);
        intensity.modifyValue(30);
        density.modifyValue(140);
        var apply = StatefulOption.class.getDeclaredMethod("applyChanges");
        apply.setAccessible(true);
        for (var option : List.of(wait, leaves, intensity, density)) apply.invoke(option);
        if (NoxyRenderConfig.CONFIG.waitForModels || VoxyConfig.CONFIG.naturalLeaves
                || VoxyConfig.CONFIG.fogIntensity != 1.0f || VoxyConfig.CONFIG.fogDensity != 0.0f) {
            throw new AssertionError("Renderer configuration published before saving");
        }
        var flush = Config.class.getDeclaredMethod("flushStorageHandlers");
        flush.setAccessible(true);
        flush.invoke(config);
        var render = JsonParser.parseString(Files.readString(directory.resolve("noxy-render.json"))).getAsJsonObject();
        var voxy = JsonParser.parseString(Files.readString(directory.resolve("noxy-config.json"))).getAsJsonObject();
        if (!render.get("noxy.waitForModels").getAsBoolean() || !voxy.get("natural_leaves").getAsBoolean()
                || voxy.get("fog_intensity").getAsFloat() != 0.3f || voxy.get("fog_density").getAsFloat() != 1.4f) {
            throw new AssertionError("Sodium did not persist the deferred changes");
        }
        System.out.println("NEOFORGE_SETTINGS_PASS four pages, 20 Noxy controls, shared save batch and fractional fog");
    }

    private static int count(net.caffeinemc.mods.sodium.client.config.structure.Page page) {
        return page.groups().stream().mapToInt(g -> g.options().size()).sum();
    }

    @SuppressWarnings("unchecked")
    private static <T> StatefulOption<T> option(Config config, String id) {
        return (StatefulOption<T>) config.getOption(ResourceLocation.fromNamespaceAndPath("voxy", id));
    }
}
