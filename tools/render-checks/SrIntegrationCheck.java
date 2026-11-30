import com.google.gson.JsonParser;
import me.cortex.voxy.client.compat.sr.FullDepth;
import me.cortex.voxy.client.mixin.ClientVoxyMixinPlugin;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.common.platform.PlatformUtil;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.*;
import net.irisshaders.iris.shaderpack.ShaderPack;
import org.joml.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.transformer.*;

import java.lang.reflect.*;
import java.lang.Math;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.util.*;

/** Real API bytecode, configuration and transformed SR/FG data; only launcher discovery is a fixture. */
public class SrIntegrationCheck {
    static String mode;
    static final String PACKAGE = "me.cortex.voxy.client.mixin";
    static final List<String> SR_MIXINS = List.of("sr.MixinDepthUniform", "sr.MixinDepthState", "sr.MixinDepthDispatch", "sr.MixinDepthConstants");
    static class Service extends ShadowMixinCheck.Service {
        @Override public ClassNode getClassNode(String name, boolean transform, int flags) throws ClassNotFoundException, java.io.IOException {
            var node = super.getClassNode(name, transform, flags);
            if (mode.equals("incompatible") && node.name.endsWith("/DLSS")) {
                for (var method : node.methods) for (var instruction : method.instructions)
                    if (instruction instanceof MethodInsnNode call && call.name.equals("isDepthInverted")) call.name = "unsupportedDepth";
            }
            return node;
        }
    }
    static class Loader extends ClassLoader {
        final Map<String, byte[]> classes;
        Loader(Map<String, byte[]> classes) { super(SrIntegrationCheck.class.getClassLoader()); this.classes = classes; }
        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!classes.containsKey(name)) return super.loadClass(name, resolve);
            var loaded = findLoadedClass(name);
            if (loaded == null) { var bytes = classes.get(name); loaded = defineClass(name, bytes, 0, bytes.length); }
            if (resolve) resolveClass(loaded);
            return loaded;
        }
    }
    static NoxyRenderConfig loadConfig() throws Exception {
        var load = NoxyRenderConfig.class.getDeclaredMethod("load"); load.setAccessible(true);
        return (NoxyRenderConfig) load.invoke(null);
    }
    static sun.misc.Unsafe unsafe() throws ReflectiveOperationException {
        var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (sun.misc.Unsafe) field.get(null);
    }

    static void setActivePack(boolean enabled) throws Exception {
        var field = Iris.class.getDeclaredField("currentPack");
        field.setAccessible(true);
        field.set(null, enabled ? unsafe().allocateInstance(ShaderPack.class) : null);
    }

    static void setCurrentPipeline(Object pipeline) throws Exception {
        var field = PipelineManager.class.getDeclaredField("pipeline");
        field.setAccessible(true);
        field.set(Iris.getPipelineManager(), pipeline);
    }
    static void migration(Path config) throws Exception {
        var render = config.resolve("noxy-render.json");
        for (String name : List.of("voxy-sr-client.toml", "voxy_sr-client.toml", "voxy-sr-client.toml.legacy")) {
            var old = config.resolve(name);
            String saved = "enabled=true\n[depth]\nfullDistance=true\n[compatibility]\nvoxyShaderReload=true\n";
            Files.deleteIfExists(render); Files.writeString(old, saved);
            if (!loadConfig().fullDistanceDepth || !saved.equals(Files.readString(old))) throw new AssertionError("Legacy migration " + name);
            Files.writeString(render, "{\"features.fullDistanceDepth\":false,\"features.terrainShadows\":false}");
            var current = loadConfig();
            if (current.fullDistanceDepth || current.terrainShadows) throw new AssertionError("Current settings lost priority");
            Files.delete(render); Files.writeString(old, saved.replace("enabled=true", "enabled=false"));
            if (loadConfig().fullDistanceDepth) throw new AssertionError("Disabled legacy addon enabled depth");
            Files.delete(old);
        }
        Files.delete(render);
        Files.writeString(config.resolve("voxy-sr-client.toml"), "enabled=false\n");
        Files.writeString(config.resolve("voxy-sr-client.toml.legacy"), "enabled=true\n[depth]\nfullDistance=true\n");
        if (loadConfig().fullDistanceDepth) throw new AssertionError("Legacy backup overrode current master switch");
        Files.delete(render);
        Files.writeString(config.resolve("voxy-sr-client.toml"), "[depth]\nfullDistance=true\n");
        Files.writeString(config.resolve("voxy-sr-client.toml.legacy"), "enabled=false\n");
        if (loadConfig().fullDistanceDepth) throw new AssertionError("Depth key prevented master-switch migration from backup");
        Files.delete(config.resolve("voxy-sr-client.toml")); Files.delete(config.resolve("voxy-sr-client.toml.legacy")); Files.delete(render);
        if (loadConfig().fullDistanceDepth) throw new AssertionError("Fresh default changed");
        System.out.println("SR_MIGRATION_PASS three legacy names, master switch, current JSON priority, old files unchanged, fresh default off");
    }
    public static void main(String[] args) throws Exception {
        mode = args[0];
        var game = Path.of(mode + "-game").toAbsolutePath();
        RunRegression.setGameDirectory(game);
        var config = game.resolve("config"); Files.createDirectories(config);
        var render = config.resolve("noxy-render.json");
        if (RunRegression.neoForge() && mode.equals("default")) {
            Files.deleteIfExists(render);
            Files.writeString(config.resolve("voxy-sr-client.toml"), "enabled=true\n[depth]\nfullDistance=true\n");
        } else {
            Files.writeString(render, "{\"features.fullDistanceDepth\":" + !mode.equals("default") + "}");
        }
        var platform = VoxyCommon.class.getDeclaredField("PLATFORM_UTIL"); platform.setAccessible(true);
        platform.set(null, Proxy.newProxyInstance(PlatformUtil.class.getClassLoader(), new Class[]{PlatformUtil.class}, (proxy, method, values) -> switch (method.getName()) {
            case "getConfigDir" -> config;
            case "isModLoaded" -> values[0].equals(RunRegression.neoForge() ? "iris" : "oculus") && !mode.equals("missing-iris") || values[0].equals("voxy_sr") && mode.equals("duplicate");
            case "getModVersion" -> null;
            case "isDedicatedServer" -> false;
            default -> throw new AssertionError(method);
        }));
        ShadowMixinCheck.installService(new Service());
        if (mode.equals("migration")) { migration(config); return; }
        var plugin = new ClientVoxyMixinPlugin();
        try { plugin.onLoad(PACKAGE); }
        catch (IllegalStateException e) {
            if (!mode.equals("duplicate") || !e.getMessage().contains("standalone Voxy SR")) throw e;
            System.out.println("SR_DUPLICATE_PASS " + e.getMessage()); return;
        }
        if (mode.equals("duplicate")) throw new AssertionError("Duplicate addon accepted");
        boolean enabled = mode.equals("named") || mode.equals("srg") || mode.equals("combined");
        for (String mixin : SR_MIXINS)
            if (plugin.shouldApplyMixin("unused", PACKAGE + "." + mixin) != enabled) throw new AssertionError("Wrong selection " + mode + " " + mixin);
        if (FullDepth.available() != enabled || FullDepth.active()) throw new AssertionError("Depth activated before shader adoption");
        if (NoxyRenderConfig.CONFIG.fullDistanceDepth == mode.equals("default")) throw new AssertionError("Missing API changed saved choice");
        if (JsonParser.parseString(Files.readString(render)).getAsJsonObject().get("features.fullDistanceDepth").getAsBoolean() != !mode.equals("default")) throw new AssertionError("Missing API changed disk choice");
        if (!enabled) { System.out.println("SR_SELECTION_PASS " + mode + " sr=0 preserved=" + NoxyRenderConfig.CONFIG.fullDistanceDepth); return; }
        MixinBootstrap.init(); MixinEnvironment.init(MixinEnvironment.Phase.DEFAULT);
        var env = MixinEnvironment.getDefaultEnvironment().setSide(MixinEnvironment.Side.CLIENT);
        if (!mode.equals("srg")) env.setOption(MixinEnvironment.Option.DISABLE_REFMAP, true); else env.setObfuscationContext("searge");
        var mixins = new ArrayList<>(List.of("iris.MixinIris", "iris.MixinIrisRenderingPipeline", "iris.MixinStandardMacros")); mixins.addAll(SR_MIXINS);
        String json = "{\"required\":true,\"minVersion\":\"0.8.5\",\"package\":\"" + PACKAGE + "\",\"compatibilityLevel\":\"JAVA_17\",\"refmap\":\"voxy.refmap.json\",\"client\":" + new com.google.gson.Gson().toJson(mixins) + ",\"injectors\":{\"defaultRequire\":1}}";
        Files.writeString(Path.of("sr-offline.mixins.json"), json); Mixins.addConfiguration("sr-offline.mixins.json");
        if (mode.equals("combined")) {
            for (var entry : Map.of(
                    "sr-native", Map.entry("io.homo.superresolution.shadercompat.mixin.core",List.of("IrisMixin","IrisRenderingPipelineMixin","IrisRenderingPipelineAccessor")),
                    "sr-api", Map.entry("io.homo.irisapi.mixin.macros",List.of("StandardMacrosEventMixin")),
                    "mod-sr", Map.entry("dev.modsrcompat.mixin",List.of("FgSceneViewMixin"))).entrySet()) {
                String extra = "{\"required\":true,\"minVersion\":\"0.8.5\",\"package\":\""+entry.getValue().getKey()+"\",\"compatibilityLevel\":\"JAVA_17\",\"client\":"+new com.google.gson.Gson().toJson(entry.getValue().getValue())+",\"injectors\":{\"defaultRequire\":1}}";
                Files.writeString(Path.of(entry.getKey()+".mixins.json"),extra); Mixins.addConfiguration(entry.getKey()+".mixins.json");
            }
        }
        var factory = Class.forName("org.spongepowered.asm.mixin.transformer.MixinTransformer$Factory").getDeclaredConstructor(); factory.setAccessible(true);
        var transformer = ((IMixinTransformerFactory) factory.newInstance()).createTransformer(); com.llamalad7.mixinextras.MixinExtrasBootstrap.init();
        var service = new Service(); var transformed = new HashMap<String, byte[]>();
        var handlers = new ClassNode(); handlers.version = Opcodes.V17; handlers.access = Opcodes.ACC_PUBLIC; handlers.name = "TransformedDepthHooks"; handlers.superName = "java/lang/Object";
        var targets = new ArrayList<>(List.of("net.irisshaders.iris.Iris", "net.irisshaders.iris.pipeline.IrisRenderingPipeline", "net.irisshaders.iris.gl.shader.StandardMacros", "net.irisshaders.iris.gl.program.ProgramBuilder", "io.homo.superresolution.shadercompat.ShaderCompatSRWorkModeProvider", "io.homo.superresolution.shadercompat.IrisShaderCompatUpscaleDispatcher", "io.homo.superresolution.common.framegeneration.constants.FGConstantsBuilder"));
        if (mode.equals("combined")) targets.add("io.homo.superresolution.common.framegeneration.constants.MinecraftCameraState");
        for (String target : targets) {
            byte[] original; try (var in = service.getResourceAsStream(target.replace('.', '/') + ".class")) { original = in.readAllBytes(); }
            byte[] result = transformer.transformClassBytes(target, target, original);
            if (Arrays.equals(original, result)) throw new AssertionError("Not transformed " + target);
            transformed.put(target, result);
            var node = new ClassNode(); new ClassReader(result).accept(node, 0);
            if (target.endsWith("StandardMacros")) {
                var defines = new HashSet<String>();
                for (var method : node.methods) for (var instruction : method.instructions)
                    if (instruction instanceof LdcInsnNode ldc && ldc.cst instanceof String value) defines.add(value);
                if (!defines.containsAll(Set.of("NOXY_SR_FULL_DEPTH","VOXYSR_FULL_DEPTH"))) throw new AssertionError("SR capability macros missing");
            }
            for (var method : node.methods) if (method.name.contains("voxy$srDepthDispatch") || method.name.contains("voxy$srDepthState")) {
                method.access = (method.access & ~Opcodes.ACC_PRIVATE) | Opcodes.ACC_PUBLIC;
                handlers.methods.add(method);
            }
        }
        var writer = new ClassWriter(0); handlers.accept(writer); transformed.put("TransformedDepthHooks", writer.toByteArray());
        var loader = new Loader(transformed); var hooks = loader.loadClass("TransformedDepthHooks");
        var instanceHooks = unsafe().allocateInstance(hooks);
        var stateType = Class.forName("io.homo.superresolution.common.workmode.SRWorkModeState");
        var state = stateType.getMethod("defaults").invoke(null);
        var stateCallback = new org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<>("state", false, state);
        Method stateHook = Arrays.stream(hooks.getDeclaredMethods()).filter(m -> m.getName().contains("voxy$srDepthState")).findFirst().orElseThrow();
        stateHook.invoke(instanceHooks, stateCallback);
        var initialization = stateType.getMethod("initializationDescription").invoke(state);
        if ((boolean) initialization.getClass().getMethod("isDepthInverted").invoke(initialization)) throw new AssertionError("Unadopted depth changed initialization");
        var pipeline = (IrisRenderingPipeline) unsafe().allocateInstance(IrisRenderingPipeline.class);
        var otherDimension = (IrisRenderingPipeline) unsafe().allocateInstance(IrisRenderingPipeline.class);
        var vanilla = (VanillaRenderingPipeline) unsafe().allocateInstance(VanillaRenderingPipeline.class);
        setActivePack(true);
        setCurrentPipeline(otherDimension);
        FullDepth.trackCompilation(() -> {
            FullDepth.adopt();
            if (FullDepth.active()) throw new AssertionError("Marked the old pipeline while compiling another");
            return pipeline;
        });
        setCurrentPipeline(pipeline);
        stateHook.invoke(instanceHooks, stateCallback);
        if (!(boolean) initialization.getClass().getMethod("isDepthInverted").invoke(initialization)) throw new AssertionError("Adopted inverse depth flag missing");
        var p = new Matrix4f().perspective(1, 1.7f, .05f, 1024).translate(.02f, -.01f, .03f).rotateX(.02f);
        var previous = new Matrix4f().perspective(1.05f, 1.7f, .05f, 1024).translate(-.01f, .03f, -.02f);
        var dispatch = new io.homo.superresolution.common.upscale.DispatchResource(128, 72, new Vector2f(128,72), 193,109,new Vector2f(193,109), 5,16,1,1.7f,.05f,1024,new Vector2f(.37f,-.23f),8,new Matrix4f(),p,new Matrix4f(p),new Matrix4f(),new Matrix4f(),previous,new Matrix4f(previous),new Matrix4f(),.7f,io.homo.superresolution.api.InputResourceSet.create());
        Method dispatchHook = Arrays.stream(hooks.getDeclaredMethods()).filter(m -> m.getName().contains("voxy$srDepthDispatch")).findFirst().orElseThrow();
        var dispatchCallback = new org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<>("dispatch", true, dispatch);
        dispatchHook.invoke(null, dispatchCallback);
        var changed = (io.homo.superresolution.common.upscale.DispatchResource) dispatchCallback.getReturnValue();
        if (changed.cameraFar() != Float.POSITIVE_INFINITY || changed.resources() != dispatch.resources() || changed.jitterOffset() != dispatch.jitterOffset() || changed.preExposure() != dispatch.preExposure()) throw new AssertionError("Dispatch resources changed");
        if (!changed.projectionMatrix().equals(FullDepth.projection(p)) || !changed.lastProjectionMatrix().equals(FullDepth.projection(previous))
                || !changed.modelViewProjectionMatrix().equals(new Matrix4f(changed.projectionMatrix()).mul(changed.modelViewMatrix()))
                || !changed.lastModelViewProjectionMatrix().equals(new Matrix4f(changed.lastProjectionMatrix()).mul(changed.lastModelViewMatrix()))) throw new AssertionError("Current/previous projection pair lost");
        for (var projection : List.of(p, previous)) for (float distance : new float[]{.1f, 4, 1024, 16384}) {
            var point = new Vector4f(.1f, -.2f, -distance, 1); var before = projection.transform(point, new Vector4f()); var after = FullDepth.projection(projection).transform(point, new Vector4f());
            if (before.x != after.x || before.y != after.y || before.w != after.w || Math.abs((after.z/after.w*.5f+.5f) - .05f/before.w) > 1e-6) throw new AssertionError("Inverse clip-W projection " + distance);
        }
        String builderName = "io.homo.superresolution.common.framegeneration.constants.FGConstantsBuilder";
        String cameraName = builderName + "$CameraFrame";
        try (var in = service.getResourceAsStream(cameraName.replace('.', '/') + ".class")) { transformed.put(cameraName, in.readAllBytes()); }
        var builder = loader.loadClass(builderName); var camera = loader.loadClass(cameraName);
        var cameraConstructor = camera.getConstructors()[0];
        Object current = cameraConstructor.newInstance(5,changed.projectionMatrix(),new Matrix4f(),new Vector3d(1,2,3),new Vector3f(0,1,0),new Vector3f(1,0,0),new Vector3f(0,0,-1),.05f,1024,1,1.7f);
        Object prior = cameraConstructor.newInstance(4,changed.lastProjectionMatrix(),new Matrix4f(),new Vector3d(0,2,3),new Vector3f(0,1,0),new Vector3f(1,0,0),new Vector3f(0,0,-1),.05f,1024,1.05f,1.7f);
        var build = builder.getMethod("build",camera,camera,boolean.class,boolean.class,boolean.class,float.class,float.class,float.class,float.class);
        var constants = (io.homo.superresolution.common.framegeneration.constants.FrameGenerationConstants) build.invoke(null,current,prior,false,true,false,.37f,-.23f,1,1);
        if (constants.depthInverted()!=1 || constants.cameraFar()!=Float.POSITIVE_INFINITY || constants.cameraMotionIncluded()!=1 || constants.reset()!=0 || constants.jitterOffsetX()!=.37f) throw new AssertionError("FG depth metadata/history changed");
        if (!new Matrix4f().set(constants.cameraViewToClip()).equals(changed.projectionMatrix(),1e-6f)) throw new AssertionError("FG projection mismatch");
        if (!new Matrix4f().set(constants.cameraViewToClip()).mul(new Matrix4f().set(constants.clipToCameraView())).equals(new Matrix4f(),1e-4f)) throw new AssertionError("FG inverse mismatch");
        if (!FullDepth.projection(new Matrix4f()).equals(new Matrix4f())) throw new AssertionError("First-frame projection became singular");
        NoxyRenderConfig.CONFIG.fullDistanceDepth = false;
        if (FullDepth.active()) throw new AssertionError("Runtime switch left SR depth active");
        NoxyRenderConfig.CONFIG.fullDistanceDepth = true;
        setActivePack(false);
        if (FullDepth.active()) throw new AssertionError("Disabled shader pack left SR depth active");
        setActivePack(true);
        setCurrentPipeline(otherDimension);
        if (FullDepth.active()) throw new AssertionError("Unadopted dimension inherited SR depth");
        var compileFailure = new IllegalStateException("injected compile failure");
        try {
            FullDepth.trackCompilation(() -> { FullDepth.adopt(); throw compileFailure; });
            throw new AssertionError("Compile failure swallowed");
        } catch (IllegalStateException failure) {
            if (failure != compileFailure) throw failure;
        }
        setCurrentPipeline(vanilla);
        if (FullDepth.active()) throw new AssertionError("Vanilla fallback inherited SR depth");
        setCurrentPipeline(FullDepth.trackCompilation(() -> otherDimension));
        if (FullDepth.active()) throw new AssertionError("Adoption escaped failed construction");
        setCurrentPipeline(pipeline);
        if (!FullDepth.active()) throw new AssertionError("Adoption lost on return to the original pipeline");
        FullDepth.clear(pipeline);
        var unchanged = new org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<>("dispatch", true, dispatch);
        dispatchHook.invoke(null, unchanged);
        if (unchanged.getReturnValue() != dispatch) throw new AssertionError("Cleared adoption changed base dispatch");
        var cleared = (io.homo.superresolution.common.framegeneration.constants.FrameGenerationConstants) build.invoke(null,current,null,true,true,false,0,0,1,1);
        if (cleared.depthInverted()!=0 || cleared.cameraFar()!=1024 || cleared.reset()!=1) throw new AssertionError("Clear did not restore base FG contract");
        System.out.println("SR_INTEGRATION_PASS " + mode + " Mixin " + env.getVersion() + " targets=" + targets.size() + ", initialization, current/previous inverse clip-W, dispatch resources, real FG builder matrices/history/flags, clear");
    }
}
