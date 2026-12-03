import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import com.sun.jna.Callback;
import com.sun.jna.CallbackReference;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import me.cortex.voxy.client.compat.SeasonalSnow;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import me.cortex.voxy.client.taskbar.WindowsTaskbar;
import me.cortex.voxy.common.platform.PlatformUtilImpl;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.compat.SableCompat;
import net.irisshaders.iris.gl.buffer.ShaderStorageBuffer;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

/** Boundary failures plus a production JAR gate. No Minecraft instance or graphics driver required. */
public final class CompatHardeningCheck implements Opcodes {
    private static final String HANDLE = "java/lang/invoke/MethodHandle";
    private static final String ARRAY = "[Ljava/lang/Object;";

    public static void main(String[] args) throws Exception {
        scanJar(Path.of(args[0]));
        var unsafe = (Unsafe) field(Unsafe.class, "theUnsafe").get(null);
        net.minecraft.SharedConstants.tryDetectVersion();
        field(net.minecraft.server.Bootstrap.class, "isBootstrapped").setBoolean(null, true);
        net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        if (!RunRegression.neoForge()) RunRegression.initForgeModLoader(unsafe);
        field(VoxyCommon.class, "PLATFORM_UTIL").set(null, new PlatformUtilImpl() {
            @Override public boolean isModLoaded(String mod) { return mod.equals("sable") || mod.equals("sereneseasons"); }
        });
        var level = (ClientLevel) unsafe.allocateInstance(ClientLevel.class);
        checkSable(level);
        checkSsbo(unsafe);
        checkSeason(unsafe, level);
        checkRemoteLifecycle();
        checkTaskbar(unsafe);
    }

    private static void scanJar(Path path) throws Exception {
        var fixture = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        fixture.visit(V21, ACC_PUBLIC, "NestedVarargs", null, "java/lang/Object", null);
        for (String call : List.of("invokeExact", "invokeWithArguments")) {
            var m = fixture.visitMethod(ACC_PUBLIC | ACC_STATIC, call, "(L" + HANDLE + ";L" + HANDLE + ";)Ljava/lang/Object;", null, null);
            m.visitCode();
            m.visitVarInsn(ALOAD, 1);
            m.visitInsn(ICONST_0);
            m.visitTypeInsn(ANEWARRAY, "java/lang/Object");
            m.visitMethodInsn(INVOKEVIRTUAL, HANDLE, call, "(" + ARRAY + ")Ljava/lang/Object;", false);
            m.visitTypeInsn(CHECKCAST, ARRAY);
            m.visitVarInsn(ASTORE, 2);
            m.visitVarInsn(ALOAD, 0);
            m.visitVarInsn(ALOAD, 2);
            m.visitMethodInsn(INVOKEVIRTUAL, HANDLE, call, "(" + ARRAY + ")Ljava/lang/Object;", false);
            m.visitInsn(ARETURN);
            m.visitMaxs(0, 0);
            m.visitEnd();
        }
        fixture.visitEnd();
        var castCount = new int[1];
        var counterexample = violations(fixture.toByteArray(), castCount);
        require(counterexample.stream().filter(s -> s.endsWith("invokeWithArguments")).count() == 2, "gate missed nested varargs calls");
        require(counterexample.stream().filter(s -> s.endsWith("CHECKCAST " + ARRAY)).count() == 2, "gate missed nested Object[] casts");
        require(castCount[0] == 2, "gate miscounted nested Object[] casts");
        castCount[0] = 0;
        int classes = 0, inner = 0;
        var errors = new ArrayList<String>();
        try (var jar = new ZipFile(path.toFile())) {
            for (var entry : jar.stream().filter(e -> e.getName().startsWith("me/cortex/voxy/") && e.getName().endsWith(".class")).toList()) {
                classes++;
                if (entry.getName().contains("$")) inner++;
                try (var bytes = jar.getInputStream(entry)) {
                    errors.addAll(violations(bytes.readAllBytes(), castCount));
                }
            }
        }
        require(classes > 0 && inner > 0, "missing production or inner classes: " + path);
        require(errors.isEmpty(), "MethodHandle bytecode violations: " + errors);
        System.out.printf("METHOD_HANDLE_GATE_PASS classes=%d inner=%d invokeWithArguments=0 linkedObjectArrayCasts=0 totalObjectArrayCasts=%d selfTest=4 path=%s%n",
                classes, inner, castCount[0], path);
    }

    private static List<String> violations(byte[] bytes, int[] castCount) throws AnalyzerException {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        var errors = new ArrayList<String>();
        for (var method : node.methods) {
            var path = node.name + "." + method.name + method.desc + ": ";
            var instructions = method.instructions.toArray();
            var invokes = new ArrayList<Integer>();
            var casts = new ArrayList<Integer>();
            for (int i = 0; i < instructions.length; i++) {
                if (isHandleCall(instructions[i])) {
                    invokes.add(i);
                    if (((MethodInsnNode) instructions[i]).name.equals("invokeWithArguments")) errors.add(path + "invokeWithArguments");
                }
                if (instructions[i] instanceof TypeInsnNode type && type.getOpcode() == CHECKCAST && type.desc.equals(ARRAY)) casts.add(i);
            }
            castCount[0] += casts.size();
            if (casts.isEmpty() || invokes.isEmpty()) continue;
            var frames = new Analyzer<>(new SourceInterpreter(ASM9) {
                @Override public SourceValue copyOperation(AbstractInsnNode insn, SourceValue value) { return value; }
            }).analyze(node.name, method);
            for (int cast : casts) {
                var before = frames[cast];
                if (before == null) continue;
                boolean linked = before.getStack(before.getStackSize() - 1).insns.stream().anyMatch(CompatHardeningCheck::isHandleCall);
                for (int invoke : invokes) {
                    var caller = frames[invoke];
                    if (caller == null) continue;
                    int args = Type.getArgumentTypes(((MethodInsnNode) instructions[invoke]).desc).length;
                    for (int i = caller.getStackSize() - args; i < caller.getStackSize(); i++) {
                        linked |= caller.getStack(i).insns.contains(instructions[cast]);
                    }
                }
                if (linked) errors.add(path + "CHECKCAST " + ARRAY);
            }
        }
        return errors;
    }

    private static boolean isHandleCall(AbstractInsnNode insn) {
        return insn instanceof MethodInsnNode call && call.owner.equals(HANDLE);
    }

    private static void checkSable(Level level) throws Exception {
        require(!SableCompat.isPlotChunk((LevelChunk) null) && !SableCompat.hasLoadedSubLevels(null), "null Sable input");
        String compat = SableCompat.class.getName(), fixture = SubLevelContainer.class.getName();
        for (String missing : List.of("getLoadedCount", "inBounds")) {
            var isolated = new ClassLoader(CompatHardeningCheck.class.getClassLoader()) {
                @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                    if (!name.equals(compat) && !name.startsWith(compat + "$") && !name.equals(fixture)) return super.loadClass(name, resolve);
                    var type = findLoadedClass(name);
                    if (type == null) {
                        try (var input = getResourceAsStream(name.replace('.', '/') + ".class")) {
                            byte[] bytes = input.readAllBytes();
                            if (name.equals(fixture)) {
                                var node = new ClassNode();
                                new ClassReader(bytes).accept(node, 0);
                                node.methods.removeIf(m -> m.name.equals(missing));
                                var writer = new ClassWriter(0);
                                node.accept(writer);
                                bytes = writer.toByteArray();
                            }
                            type = defineClass(name, bytes, 0, bytes.length);
                        } catch (java.io.IOException e) {
                            throw new ClassNotFoundException(name, e);
                        }
                    }
                    if (resolve) resolveClass(type);
                    return type;
                }
            };
            var stub = isolated.loadClass(fixture);
            field(stub, "plotLevel").set(null, level);
            var count = field(stub, "loadedCount");
            count.setInt(null, 1);
            var access = isolated.loadClass(compat);
            var depth = access.getMethod("hasLoadedSubLevels", Level.class);
            var plot = access.getMethod("isPlotChunk", Level.class, int.class, int.class);
            if (missing.equals("getLoadedCount")) {
                require((boolean) depth.invoke(null, level), "fallback list not read");
                field(stub, "nullList").setBoolean(null, true);
                require(!(boolean) depth.invoke(null, level), "null fallback list");
                field(stub, "depthFailure").set(null, new IllegalStateException("injected Sable depth failure"));
                require(!(boolean) depth.invoke(null, level), "depth failure escaped");
                field(stub, "depthFailure").set(null, null);
                field(stub, "nullList").setBoolean(null, false);
                require(!(boolean) depth.invoke(null, level) && field(stub, "listLookups").getInt(null) == 3, "depth did not stay fused");
                require((boolean) plot.invoke(null, level, 0, 0) && !(boolean) plot.invoke(null, level, 1, 0), "depth broke Plot detection");
                field(stub, "plotFailure").set(null, new NoSuchMethodError("injected Sable Plot failure"));
                require((boolean) plot.invoke(null, level, 1, 0), "Plot runtime failure admitted unknown chunk");
                field(stub, "plotFailure").set(null, null);
                require((boolean) plot.invoke(null, level, 1, 0), "Plot did not stay fused");
            } else {
                require((boolean) plot.invoke(null, level, 1, 0), "Plot linkage failure admitted unknown chunk");
                require((boolean) depth.invoke(null, level), "Plot linkage failure disabled Depth");
            }
        }
        SubLevelContainer.plotLevel = level;
        var fatal = new AssertionError("injected non-LinkageError");
        SubLevelContainer.plotFailure = fatal;
        try {
            SableCompat.isPlotChunk(level, 0, 0);
            throw new IllegalStateException("fatal Sable failure swallowed");
        } catch (AssertionError expected) {
            require(expected == fatal, "fatal Sable failure changed");
        }
        System.out.println("SABLE_FAILURES_PASS null input/list, list fallback, independent runtime/linkage fuses, fatal error identity");
    }

    private static void checkSsbo(Unsafe unsafe) throws Exception {
        var holder = (ShaderStorageBufferHolder) unsafe.allocateInstance(ShaderStorageBufferHolder.class);
        var valid = (ShaderStorageBuffer) unsafe.allocateInstance(ShaderStorageBuffer.class);
        var zero = (ShaderStorageBuffer) unsafe.allocateInstance(ShaderStorageBuffer.class);
        field(ShaderStorageBuffer.class, "id").setInt(valid, 7);
        field(ShaderStorageBufferHolder.class, "buffers").set(holder, new ShaderStorageBuffer[]{valid, null, zero});
        var create = IrisVoxyRenderPipelineData.class.getDeclaredMethod("createSSBOLayouts",
                it.unimi.dsi.fastutil.ints.Int2ObjectMap.class, ShaderStorageBufferHolder.class);
        create.setAccessible(true);
        var map = new Int2ObjectLinkedOpenHashMap<String>();
        map.put(-1, "#define HEADER 1");
        require(create.invoke(null, map, null) == null, "header-only layout produced a binding");
        map.put(0, "{ float x; }");
        for (int i = 0; i < 2; i++) {
            var set = (IrisVoxyRenderPipelineData.SSBOSet) create.invoke(null, map, holder);
            require(set.count() == 1 && set.layout().startsWith(map.get(-1) + "\n") && map.size() == 2, "SSBO layout mutated header or slots");
        }
        for (int slot : new int[]{-2, 0, 1, 2, 3, 10}) {
            var invalid = new Int2ObjectLinkedOpenHashMap<String>();
            invalid.put(slot, "{ float x; }");
            try {
                create.invoke(null, invalid, slot == 0 ? null : holder);
                throw new AssertionError("Invalid SSBO accepted: " + slot);
            } catch (InvocationTargetException e) {
                require(e.getCause() instanceof IllegalArgumentException && e.getCause().getMessage().contains("voxy.json"), "unclear SSBO rejection " + e.getCause());
            }
        }
        System.out.println("IRIS_SSBO_PASS repeated header, header-only, negative, missing holder, empty slot, zero handle, array-end and out-of-range");
    }

    private static void checkSeason(Unsafe unsafe, ClientLevel level) throws Exception {
        require(me.cortex.voxy.client.taskbar.Taskbar.INSTANCE instanceof me.cortex.voxy.client.taskbar.Taskbar.NoopTaskbar,
                "taskbar tried to use a missing client window");
        require(SeasonalSnow.capture(null) == null, "capture without Minecraft");
        var client = (Minecraft) unsafe.allocateInstance(Minecraft.class);
        field(Minecraft.class, "instance").set(null, client);
        require(SeasonalSnow.capture(null) == null, "capture without a level");
        field(Minecraft.class, "level").set(client, level);
        // The uninitialized client level cannot supply Serene Seasons data.
        require(SeasonalSnow.capture(null) == null, "failed Serene Seasons capture escaped");
        var models = (ModelFactory) unsafe.allocateInstance(ModelFactory.class);
        var appearance = new ModelFactory.Appearance(3, new SeasonalSnow(Map.of(), true));
        field(ModelFactory.class, "appearance").set(models, appearance);
        models.refreshSeason(null);
        require(models.appearance() == appearance, "failed capture replaced old appearance");
        System.out.println("SEASON_CAPTURE_FAILURE_PASS missing client/level, failing snapshot, old appearance retained");
    }

    private static void checkRemoteLifecycle() throws Exception {
        var closed = new java.util.concurrent.atomic.AtomicInteger();
        var instance = new me.cortex.voxy.commonImpl.VoxyInstance() {
            @Override protected me.cortex.voxy.common.config.section.SectionStorage createStorage(me.cortex.voxy.commonImpl.WorldIdentifier id) {
                return new me.cortex.voxy.common.config.section.SectionStorage() {
                    public int loadSection(me.cortex.voxy.common.world.WorldSection section) { return 1; }
                    public void saveSection(me.cortex.voxy.common.world.WorldSection section) {}
                    public void putIdMapping(int id, java.nio.ByteBuffer data) {}
                    public it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<byte[]> getIdMappingsData() { return new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>(); }
                    public void flush() {}
                    public void close() { closed.incrementAndGet(); }
                    public void iteratePositions(int level, java.util.function.LongConsumer visitor) {}
                };
            }
        };
        var creationError = new IllegalStateException("injected remote world registration failure");
        var remote = new me.cortex.voxy.common.world.remote.RemoteLodHooks.Handler() {
            boolean reject = true;
            public boolean isStorageReady() { return true; }
            public void worldCreated(me.cortex.voxy.common.world.WorldEngine world, me.cortex.voxy.commonImpl.WorldIdentifier identifier) {
                if (reject) throw creationError;
            }
            public void beforeShutdown() { throw new NoSuchMethodError("injected remote shutdown failure"); }
            public boolean handles(me.cortex.voxy.common.world.WorldEngine world) { return false; }
            public boolean ingestColumn(me.cortex.voxy.common.world.WorldEngine world, LevelChunk chunk) { throw new AssertionError(); }
            public void ingestSection(me.cortex.voxy.common.world.WorldEngine world, net.minecraft.world.level.chunk.LevelChunkSection section,
                    int x, int y, int z, net.minecraft.world.level.chunk.DataLayer block, net.minecraft.world.level.chunk.DataLayer sky) { throw new AssertionError(); }
        };
        me.cortex.voxy.common.world.remote.RemoteLodHooks.handler = remote;
        var id = new me.cortex.voxy.commonImpl.WorldIdentifier(Level.OVERWORLD, 0, null);
        try {
            try {
                instance.getOrCreate(id);
                throw new AssertionError("Remote world creation failure swallowed");
            } catch (IllegalStateException failure) {
                require(failure == creationError && closed.get() == 1 && instance.getNullable(id) == null,
                        "Unregistered remote world was retained");
            }
            remote.reject = false;
            require(instance.getOrCreate(id).isLive(), "Retry after remote world failure did not create a new world");
        } finally {
            instance.shutdown();
            me.cortex.voxy.common.world.remote.RemoteLodHooks.handler = null;
        }
        require(closed.get() == 2 && !instance.isRunning(), "Remote hook prevented Noxy shutdown");
        System.out.println("REMOTE_LIFECYCLE_PASS failed world closed before retry; shutdown continues after linkage failure");
    }

    public interface ProgressState extends Callback { int callback(Pointer self, Pointer window, int state); }
    public interface Release extends Callback { int callback(Pointer self); }

    private static void checkTaskbar(Unsafe unsafe) throws Exception {
        var calls = new ArrayList<Integer>();
        ProgressState progress = (self, window, state) -> {
            calls.add(state);
            return state == 0 ? 0x80004005 : 0;
        };
        Release release = self -> {
            calls.add(-1);
            return 0x80000000; // ULONG, never interpreted as an HRESULT.
        };
        var taskbar = (WindowsTaskbar) unsafe.allocateInstance(WindowsTaskbar.class);
        try (var table = new Memory(11L * Native.POINTER_SIZE); var pointer = new Memory(Native.POINTER_SIZE)) {
            table.setPointer(2L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(release));
            table.setPointer(10L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(progress));
            pointer.setPointer(0, table);
            taskbar.setPointer(pointer);
            taskbar.setIsError();
            try {
                taskbar.close();
                throw new AssertionError("Failed COM progress reset did not propagate");
            } catch (IllegalStateException failure) {
                require(failure.getMessage().contains("10"), "Release count overwrote the progress error");
            }
            taskbar.close();
            require(taskbar.getPointer() == null && calls.equals(List.of(4, 0, -1)), "COM release was duplicated or missed: " + calls);
            java.lang.ref.Reference.reachabilityFence(progress);
            java.lang.ref.Reference.reachabilityFence(release);
        }
        System.out.println("TASKBAR_COM_PASS TBPF_ERROR=4, failed progress reset, unsigned Release result and idempotent close");
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
