import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.launch.platform.container.*;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.transformer.*;
import org.spongepowered.asm.service.*;

/** Transform actual dependency classes without launching Minecraft. */
public class ShadowMixinCheck {
    static final class Properties implements IGlobalPropertyService {
        record Key(String name) implements IPropertyKey {}
        final Map<IPropertyKey, Object> values = new HashMap<>();
        public IPropertyKey resolveKey(String name) { return new Key(name); }
        public <T> T getProperty(IPropertyKey key) { return (T) values.get(key); }
        public void setProperty(IPropertyKey key, Object value) { values.put(key, value); }
        public <T> T getProperty(IPropertyKey key, T fallback) { return (T) values.getOrDefault(key, fallback); }
        public String getPropertyString(IPropertyKey key, String fallback) { return String.valueOf(values.getOrDefault(key, fallback)); }
    }
    static class Service extends MixinServiceAbstract implements IClassProvider, IClassBytecodeProvider, IClassTracker, ITransformerProvider {
        final ClassLoader resources = ShadowMixinCheck.class.getClassLoader();
        public String getName() { return "Noxy native shadows offline integration"; }
        public boolean isValid() { return true; }
        public MixinEnvironment.Phase getInitialPhase() { return MixinEnvironment.Phase.DEFAULT; }
        public IClassProvider getClassProvider() { return this; }
        public IClassBytecodeProvider getBytecodeProvider() { return this; }
        public ITransformerProvider getTransformerProvider() { return this; }
        public IClassTracker getClassTracker() { return this; }
        public IMixinAuditTrail getAuditTrail() { return null; }
        public Collection<String> getPlatformAgents() { return List.of(); }
        public IContainerHandle getPrimaryContainer() { return new ContainerHandleVirtual("offline"); }
        public InputStream getResourceAsStream(String name) { return resources.getResourceAsStream(name); }
        public URL[] getClassPath() { return new URL[0]; }
        public Class<?> findClass(String name) throws ClassNotFoundException { return findClass(name, false); }
        public Class<?> findClass(String name, boolean init) throws ClassNotFoundException { return Class.forName(name, init, resources); }
        public Class<?> findAgentClass(String name, boolean init) throws ClassNotFoundException { return findClass(name, init); }
        public ClassNode getClassNode(String name) throws ClassNotFoundException, IOException { return getClassNode(name, true, 0); }
        public ClassNode getClassNode(String name, boolean transformers) throws ClassNotFoundException, IOException { return getClassNode(name, transformers, 0); }
        public ClassNode getClassNode(String name, boolean transformers, int flags) throws ClassNotFoundException, IOException {
            if (!transformers) throw new IllegalArgumentException("ModLauncher service does not currently support retrieval of untransformed bytecode");
            try (InputStream in = getResourceAsStream(name.replace('.', '/') + ".class")) {
                if (in == null) throw new ClassNotFoundException(name);
                var node = new ClassNode(); new ClassReader(in).accept(node, flags);
                return node;
            }
        }
        public Collection<ITransformer> getTransformers() { return List.of(); }
        public Collection<ITransformer> getDelegatedTransformers() { return List.of(); }
        public void addTransformerExclusion(String name) {}
        public void registerInvalidClass(String name) {}
        public boolean isClassLoaded(String name) { return false; }
        public String getClassRestrictions(String name) { return ""; }
    }
    static void installService(Service service) throws Exception {
        Method getInstance = MixinService.class.getDeclaredMethod("getInstance"); getInstance.setAccessible(true);
        Object instance = getInstance.invoke(null);
        for (var entry : Map.of("service", service, "propertyService", new Properties()).entrySet()) {
            Field f = MixinService.class.getDeclaredField(entry.getKey()); f.setAccessible(true); f.set(instance, entry.getValue());
        }
    }

    public static void main(String[] args) throws Exception {
        RunRegression.setGameDirectory(Path.of(".").toAbsolutePath());
        installService(new Service());
        MixinBootstrap.init();
        MixinEnvironment.init(MixinEnvironment.Phase.DEFAULT);
        var env = MixinEnvironment.getDefaultEnvironment().setSide(MixinEnvironment.Side.CLIENT);
        if (args[0].equals("named")) env.setOption(MixinEnvironment.Option.DISABLE_REFMAP, true);
        else env.setObfuscationContext("searge");
        Mixins.addConfiguration("offline.mixins.json");
        Class<?> factoryType = Class.forName("org.spongepowered.asm.mixin.transformer.MixinTransformer$Factory");
        Constructor<?> ctor = factoryType.getDeclaredConstructor(); ctor.setAccessible(true);
        IMixinTransformer transformer = ((IMixinTransformerFactory) ctor.newInstance()).createTransformer();
        com.llamalad7.mixinextras.MixinExtrasBootstrap.init();
        int transformed = 0;
        for (String name : Files.readAllLines(Path.of(args[1]))) {
            byte[] original;
            try (InputStream in = ShadowMixinCheck.class.getClassLoader().getResourceAsStream(name.replace('.', '/') + ".class")) {
                original = in.readAllBytes();
            }
            byte[] result = transformer.transformClassBytes(name, name, original);
            if (Arrays.equals(original, result)) throw new AssertionError("Target was not transformed: " + name);
            if (name.equals("net.minecraft.client.renderer.LevelRenderer")) {
                var node = new ClassNode(); new ClassReader(result).accept(node, 0);
                verifyBeaconAnchor(node, 23, args[0].equals("named") ? "entityGlintDirect" : null);
            }
            if (name.equals("net.irisshaders.iris.gl.shader.StandardMacros")) {
                var node = new ClassNode(); new ClassReader(result).accept(node, 0);
                var published = new HashSet<String>();
                for (var method : node.methods) for (var instruction : method.instructions)
                    if (instruction instanceof LdcInsnNode ldc && ldc.cst instanceof String value) published.add(value);
                if (!published.containsAll(Set.of("NOXY", "NOXY_WORLD_POSITION", "NOXY_TERRAIN_SHADOWS",
                        "NOXY_SHADOWS_PARTITIONED", "NOXY_SHADOWS_COMPARE", "NOXY_SHADOWS_TEMPORAL",
                        "NOXY_SHADOWS_SETTINGS", "VOXY_SHADOWS_WORLD_POSITION", "VOXY_LOD_SHADOWS_CASCADED")))
                    throw new AssertionError("Noxy capability macros missing from transformed Iris " + published);
            }
            Path path = Path.of(args[2], name.replace('.', '/') + ".class");
            Files.createDirectories(path.getParent()); Files.write(path, result);
            transformed++;
        }
        System.out.println("OFFLINE_MIXIN_PASS mode=" + args[0] + " targets=" + transformed);
    }

    static void verifyBeaconAnchor(ClassNode node, int expectedBatch, String expectedRenderType) {
        int count = 0;
        for (var method : node.methods) {
            int batch = -1;
            String renderType = null;
            for (var insn : method.instructions) {
                if (!(insn instanceof MethodInsnNode call)) continue;
                if (call.owner.equals("net/minecraft/client/renderer/MultiBufferSource$BufferSource")
                        && call.desc.equals("(Lnet/minecraft/client/renderer/RenderType;)V")) {
                    batch++;
                    renderType = insn.getPrevious() instanceof MethodInsnNode select ? select.name : null;
                }
                if (call.owner.equals(node.name) && call.name.endsWith("$late")) {
                    count++;
                    if ((expectedBatch >= 0 && batch != expectedBatch)
                            || (expectedRenderType != null && !expectedRenderType.equals(renderType))) {
                        throw new AssertionError("Late Beacon call follows the wrong batch: #" + batch + " / " + renderType);
                    }
                }
            }
        }
        if (count != 1) throw new AssertionError("Expected one late Beacon call, got " + count);
        System.out.println("BEACON_ANCHOR_PASS after " + (expectedRenderType == null ? "batch #" + expectedBatch : expectedRenderType));
    }
}
