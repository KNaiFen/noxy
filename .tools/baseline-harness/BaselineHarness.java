package noxy.baseline;

import com.google.gson.GsonBuilder;
import me.cortex.voxy.client.config.VoxyConfigMenu;
import me.cortex.voxy.client.compat.sr.FullDepth;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.caffeinemc.mods.sodium.client.config.ConfigManager;
import net.caffeinemc.mods.sodium.client.config.structure.OptionPage;
import net.caffeinemc.mods.sodium.client.gui.VideoSettingsScreen;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.api.v0.IrisApi;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.common.NeoForge;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Mod("noxy_baseline_harness")
public final class BaselineHarness {
    private static final String WORLD = "noxy_baseline_test";
    private final Map<String, Object> telemetry = new LinkedHashMap<>();
    private Path output;
    private boolean hasNoxy;
    private boolean requestedWorld;
    private int readyTicks;
    private int ticks;
    private int configPage = -1;
    private boolean capture;
    private boolean closing;
    private Screen configScreen;
    private List<OptionPage> pages = List.of();

    public BaselineHarness() {
        if (Boolean.getBoolean("noxy.baselineHarness")) {
            this.output = Path.of(System.getProperty("noxy.baselineOutput"));
            NeoForge.EVENT_BUS.addListener(this::tick);
            NeoForge.EVENT_BUS.addListener(this::frame);
        }
    }

    private void tick(ClientTickEvent.Post event) {
        if (closing) return;
        var mc = Minecraft.getInstance();
        if (mc.player == null) {
            if (!Boolean.getBoolean("noxy.baselineQuickPlay")
                    && !requestedWorld && mc.isGameLoadFinished() && mc.getOverlay() == null
                    && !mc.hasSingleplayerServer() && ++readyTicks == 40) {
                requestedWorld = true;
                hasNoxy = ModList.get().isLoaded("voxy");
                if (Files.isRegularFile(mc.gameDirectory.toPath().resolve("saves").resolve(WORLD).resolve("level.dat"))) {
                    mc.createWorldOpenFlows().openWorld(WORLD, () -> mc.setScreen(new TitleScreen()));
                } else {
                    var rules = new GameRules();
                    rules.getRule(GameRules.RULE_DAYLIGHT).set(false, null);
                    rules.getRule(GameRules.RULE_WEATHER_CYCLE).set(false, null);
                    var settings = new LevelSettings(WORLD, GameType.CREATIVE, false, Difficulty.PEACEFUL,
                            true, rules, WorldDataConfiguration.DEFAULT);
                    mc.createWorldOpenFlows().createFreshLevel(WORLD, settings, new WorldOptions(20261130L, true, false),
                            WorldPresets::createNormalWorldDimensions, new TitleScreen());
                }
                System.out.println("BASELINE_WORLD_REQUESTED " + WORLD);
            }
            return;
        }

        if (ticks == 0) {
            hasNoxy = ModList.get().isLoaded("voxy");
            mc.options.hideGui = true;
            System.out.println("BASELINE_WORLD_JOINED " + mc.player.position());
        }
        ++ticks;
        switch (ticks) {
            case 60 -> move(mc, 0, 0, -80);
            case 140 -> move(mc, 192, 0, -35);
            case 220 -> move(mc, 192, 192, 125);
            case 300 -> move(mc, 0, 192, -135);
            case 640 -> capture = true;
            case 650 -> {
                if (!hasNoxy) {
                    finish(mc);
                    return;
                }
                pages = ConfigManager.CONFIG.getModOptions().stream()
                        .filter(mod -> mod.configId().equals("voxy"))
                        .flatMap(mod -> mod.pages().stream()).filter(OptionPage.class::isInstance)
                        .map(OptionPage.class::cast).toList();
                if (pages.size() != 4) throw new IllegalStateException("Expected four Noxy pages, found " + pages.size());
                telemetry.put("configPages", pages.size());
                configPage = 0;
                configScreen = VoxyConfigMenu.open(mc.screen);
                if (configScreen == mc.screen) throw new IllegalStateException("Noxy config entry did not open");
                mc.setScreen(configScreen);
            }
            case 658, 674, 690, 706 -> capture = true;
            case 666, 682, 698 -> {
                configScreen = VideoSettingsScreen.createScreen(null, pages.get(++configPage));
                mc.setScreen(configScreen);
            }
            case 714 -> {
                mc.setScreen(null);
                finish(mc);
            }
        }
    }

    private void move(Minecraft mc, int x, int z, float yaw) {
        var server = mc.getSingleplayerServer();
        var id = mc.player.getUUID();
        server.execute(() -> {
            ServerPlayer player = server.getPlayerList().getPlayer(id);
            var level = server.overworld();
            var spawn = level.getSharedSpawnPos();
            int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING, spawn.getX(), spawn.getZ()) + 45;
            level.setDayTime(6000);
            level.setWeatherParameters(6000, 0, false, false);
            player.getAbilities().flying = true;
            player.onUpdateAbilities();
            player.teleportTo(level, spawn.getX() + x + .5, y, spawn.getZ() + z + .5, yaw, 12);
        });
    }

    private void frame(RenderFrameEvent.Post event) {
        if (!capture) return;
        capture = false;
        var mc = Minecraft.getInstance();
        String file = "world.png";
        if (configPage >= 0) {
            if (mc.screen != configScreen) throw new IllegalStateException("Noxy config screen was replaced");
            file = "config-" + (configPage + 1) + ".png";
        } else {
            telemetry.put("irisEnabled", IrisApi.getInstance().isShaderPackInUse());
            telemetry.put("shaderPack", Iris.getCurrentPackName());
            telemetry.put("superResolutionLoaded", ModList.get().isLoaded("super_resolution"));
            telemetry.put("clientPosition", mc.player.position().toString());
            telemetry.put("clientChunks", mc.level.getChunkSource().getLoadedChunksCount());
            telemetry.put("frameWidth", mc.getWindow().getWidth());
            telemetry.put("frameHeight", mc.getWindow().getHeight());
            telemetry.put("voxyAvailable", hasNoxy && VoxyCommon.isAvailable());
            telemetry.put("instanceCreated", hasNoxy && VoxyCommon.getInstance() != null);
            VoxyRenderSystem renderer = hasNoxy ? IGetVoxyRenderSystem.getNullable() : null;
            telemetry.put("renderSystemCreated", renderer != null);
            telemetry.put("pipelineClass", renderer == null ? null : renderer.getPipeline().getClass().getSimpleName());
            telemetry.put("fullDepthSetting", hasNoxy && NoxyRenderConfig.CONFIG.fullDistanceDepth);
            telemetry.put("fullDepthAvailable", hasNoxy && FullDepth.available());
            telemetry.put("fullDepthActive", hasNoxy && FullDepth.active());
            if (renderer != null) {
                List<String> stats = new ArrayList<>();
                renderer.addDebugInfo(stats);
                renderer.getEngine().addDebugData(stats);
                telemetry.put("activeSections", renderer.getEngine().getActiveSectionCount());
                telemetry.put("renderStats", stats);
            }
            save();
        }
        try (var image = Screenshot.takeScreenshot(mc.getMainRenderTarget())) {
            image.writeToFile(output.resolve(file));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        System.out.println("BASELINE_SCREENSHOT " + file);
    }

    private void finish(Minecraft mc) {
        closing = true;
        System.out.println("BASELINE_DISCONNECT_BEGIN");
        mc.level.disconnect();
        mc.disconnect(new TitleScreen());
        telemetry.put("worldDisconnected", mc.level == null && !mc.hasSingleplayerServer());
        telemetry.put("rendererReleased", !hasNoxy || IGetVoxyRenderSystem.getNullable() == null);
        telemetry.put("instanceReleased", !hasNoxy || VoxyCommon.getInstance() == null);
        save();
        System.out.println("BASELINE_DISCONNECT_DONE");
        mc.stop();
    }

    private void save() {
        try {
            Files.writeString(output.resolve("telemetry.json"),
                    new GsonBuilder().setPrettyPrinting().serializeNulls().create().toJson(telemetry) + "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
