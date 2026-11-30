import com.google.gson.JsonParser;
import me.cortex.voxy.common.platform.PlatformUtil;
import me.cortex.voxy.commonImpl.VoxyCommon;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.transformer.IMixinTransformerFactory;

import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Only launcher discovery is supplied by the fixture; both packaged mixin configs are used verbatim. */
public final class NeoForgeMixinCheck {
    private static final String MERGED = "Lorg/spongepowered/asm/mixin/transformer/meta/MixinMerged;";

    public static void main(String[] args) throws Exception {
        var game = Path.of("mixins-" + args[0]).toAbsolutePath();
        RunRegression.setGameDirectory(game);
        var config = game.resolve("config");
        Files.createDirectories(config);
        Files.writeString(config.resolve("noxy-render.json"), "{\"features.fullDistanceDepth\":true}");
        var loaded = new HashSet<>(Set.of("iris", "sodium", "chunky", "super_resolution"));
        boolean withoutChunky = args[0].equals("missing-chunky");
        if (withoutChunky) loaded.remove("chunky");
        else if (!args[0].equals("standard")) loaded.add(args[0]);
        var platform = VoxyCommon.class.getDeclaredField("PLATFORM_UTIL");
        platform.setAccessible(true);
        platform.set(null, Proxy.newProxyInstance(PlatformUtil.class.getClassLoader(), new Class[]{PlatformUtil.class},
                (proxy, method, values) -> switch (method.getName()) {
                    case "isModLoaded" -> loaded.contains(values[0]);
                    case "getConfigDir" -> config;
                    case "isDedicatedServer" -> false;
                    case "getModVersion" -> null;
                    default -> throw new AssertionError(method);
                }));

        var service = new ShadowMixinCheck.Service();
        ShadowMixinCheck.installService(service);
        MixinBootstrap.init();
        MixinEnvironment.init(MixinEnvironment.Phase.DEFAULT);
        var env = MixinEnvironment.getDefaultEnvironment().setSide(MixinEnvironment.Side.CLIENT);
        var targets = new TreeMap<String, Set<String>>();
        int selected = 0;
        for (String resource : Arrays.copyOfRange(args, 1, args.length)) {
            Mixins.addConfiguration(resource);
            try (var in = new InputStreamReader(Objects.requireNonNull(service.getResourceAsStream(resource)), StandardCharsets.UTF_8)) {
                var json = JsonParser.parseReader(in).getAsJsonObject();
                String pkg = json.get("package").getAsString();
                var mixins = new ArrayList<String>();
                IMixinConfigPlugin plugin = null;
                for (String key : List.of("mixins", "client")) {
                    if (json.has(key)) json.getAsJsonArray(key).forEach(m -> mixins.add(m.getAsString()));
                }
                if (json.has("plugin")) {
                    plugin = (IMixinConfigPlugin) Class.forName(json.get("plugin").getAsString()).getConstructor().newInstance();
                    plugin.onLoad(pkg);
                    var extra = plugin.getMixins();
                    if (extra != null) mixins.addAll(extra);
                }
                for (String shortName : mixins) {
                    String name = pkg + "." + shortName;
                    var mixin = service.getClassNode(name);
                    var annotation = mixin.invisibleAnnotations.stream()
                            .filter(a -> a.desc.equals("Lorg/spongepowered/asm/mixin/Mixin;")).findFirst().orElseThrow();
                    boolean applies = false;
                    for (int i = 0; i < annotation.values.size(); i += 2) {
                        String key = (String) annotation.values.get(i);
                        if (!key.equals("value") && !key.equals("targets")) continue;
                        for (Object target : (List<?>) annotation.values.get(i + 1)) {
                            String className = target instanceof Type type ? type.getClassName() : target.toString().replace('/', '.');
                            boolean accepted = plugin == null || plugin.shouldApplyMixin(className, name);
                            if (shortName.startsWith("chunky.") && accepted == withoutChunky) {
                                throw new AssertionError("Unexpected Chunky mixin selection in " + args[0]);
                            }
                            if (!accepted) continue;
                            applies = true;
                            targets.computeIfAbsent(className, unused -> new TreeSet<>()).add(name);
                        }
                    }
                    if (applies) selected++;
                }
            }
        }
        var constructor = Class.forName("org.spongepowered.asm.mixin.transformer.MixinTransformer$Factory").getDeclaredConstructor();
        constructor.setAccessible(true);
        var transformer = ((IMixinTransformerFactory) constructor.newInstance()).createTransformer();
        com.llamalad7.mixinextras.MixinExtrasBootstrap.init();
        int mergedCount = 0;
        for (var target : targets.entrySet()) {
            var name = target.getKey();
            System.out.println("Transforming " + name + ": " + target.getValue());
            byte[] original;
            try (var in = Objects.requireNonNull(service.getResourceAsStream(name.replace('.', '/') + ".class"), name)) {
                original = in.readAllBytes();
            }
            byte[] result = transformer.transformClassBytes(name, name, original);
            var node = new ClassNode();
            new ClassReader(result).accept(node, 0);
            var actual = new HashSet<String>();
            for (var method : node.methods) {
                if (method.visibleAnnotations == null) continue;
                for (var annotation : method.visibleAnnotations) {
                    if (annotation.desc.equals(MERGED)) actual.add((String) annotation.values.get(annotation.values.indexOf("mixin") + 1));
                }
            }
            if (!actual.containsAll(target.getValue())) {
                var missing = new TreeSet<>(target.getValue());
                missing.removeAll(actual);
                throw new AssertionError(name + " did not apply " + missing);
            }
            mergedCount += target.getValue().size();
            if (name.equals("net.minecraft.client.renderer.LevelRenderer")) ShadowMixinCheck.verifyBeaconAnchor(node, -1, "chestSheet");
        }
        if (mergedCount < selected) throw new AssertionError("Missing target declarations");
        System.out.println("NEOFORGE_MIXIN_PASS " + args[0] + " Mixin " + env.getVersion()
                + " mixins=" + selected + " targets=" + targets.size() + " applications=" + mergedCount);
    }

}
