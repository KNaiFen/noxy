import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.ISectionWatcher;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.NodeManager;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.core.rendering.section.geometry.IGeometryManager;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.remote.CoverageStore;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import sun.misc.Unsafe;

public final class P1RenderStabilityCheck {
    private static Unsafe unsafe;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Field field(Class<?> type, String name) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Method method(Class<?> type, String name, Class<?>... args) throws Exception {
        var method = type.getDeclaredMethod(name, args);
        method.setAccessible(true);
        return method;
    }

    private static void coverage() throws Exception {
        var root = Files.createTempDirectory(Path.of("."), "p1-coverage-");
        var coverage = new CoverageStore(root.resolve("coverage"));
        try {
            coverage.remote(0, 1, 64);
            coverage.active(0, 0, 0);
            for (int x = 0; x < 48; x++) coverage.column(x * 32, 0, 0, 1);
            coverage.beginWrite(64, 0, 0, 1);
            coverage.received(64, 0, 0, 1, 1, false);
            var pages = field(CoverageStore.class, "pages");
            var previous = (Long2ObjectOpenHashMap<?>) pages.get(coverage);
            method(CoverageStore.class, "trimTo", int.class).invoke(coverage, 3);
            var current = (Long2ObjectOpenHashMap<?>) pages.get(coverage);
            check(previous.size() == 48 && current.size() == 3, "bulk trim or immutable publication failed");
            for (int x : new int[] {0, 2, 47}) {
                check(current.containsKey(CoverageStore.node(4, x, 0, 0)), "radius, changed or latest page evicted");
            }
            jobs(false, coverage);
            jobs(true, null);
        } finally {
            coverage.closeUnconfirmed();
            try (var created = Files.walk(root)) {
                for (var path : created.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static BuiltSection geometry(long pos, int mask, boolean empty) {
        return empty ? BuiltSection.emptyWithChildren(pos, (byte) mask)
                : new BuiltSection(pos, (byte) mask, 0, new MemoryBuffer(8), new int[8], null);
    }

    private static void collapse(boolean empty, boolean removeBeforeResult, boolean alreadyRunning) throws Exception {
        var watched = new HashMap<Long, Integer>();
        var scheduled = new HashMap<Long, Integer>();
        var watcher = new ISectionWatcher() {
            public int get(long pos) { return watched.getOrDefault(pos, 0); }
            public boolean watch(long pos, int flags) {
                int added = flags & ~get(pos);
                watched.put(pos, get(pos) | flags);
                if ((added & WorldEngine.UPDATE_TYPE_BLOCK_BIT) != 0) scheduled.merge(pos, 1, Integer::sum);
                return added != 0;
            }
            public boolean unwatch(long pos, int flags) {
                int remaining = get(pos) & ~flags;
                watched.put(pos, remaining);
                return remaining == 0;
            }
        };
        var ids = new AtomicInteger();
        var geometry = new IGeometryManager() {
            public int uploadSection(BuiltSection mesh) { mesh.free(); return ids.incrementAndGet(); }
            public int uploadReplaceSection(int id, BuiltSection mesh) { mesh.free(); return id; }
            public void removeSection(int id) {}
            public void downloadAndRemove(int id, Consumer<BuiltSection> callback) {}
        };
        var manager = new NodeManager(1024, geometry, watcher);
        manager.setTLNCallbacks(id -> {}, id -> {});
        long parent = WorldEngine.getWorldSectionId(2, 0, 0, 0);
        long target = WorldEngine.getWorldSectionId(1, 0, 0, 0);
        long child = WorldEngine.getWorldSectionId(0, 0, 0, 0);
        manager.insertTopLevelNode(parent);
        manager.processGeometryResult(geometry(parent, 1, false));
        manager.processRequest(parent);
        manager.processGeometryResult(geometry(target, 1, empty));
        manager.processRequest(target);
        manager.processGeometryResult(geometry(child, 0, true));
        var active = (Long2IntOpenHashMap) field(NodeManager.class, "activeSectionMap").get(manager);
        var collapsing = (LongOpenHashSet) field(NodeManager.class, "remote$collapse").get(manager);
        var rebuilding = (Long2LongOpenHashMap) field(NodeManager.class, "remote$rebuilding").get(manager);
        int inner = active.get(target);
        check(active.containsKey(child), "target did not expand");
        if (alreadyRunning) {
            var nodes = field(NodeManager.class, "nodeData").get(manager);
            int nodeMask = field(NodeManager.class, "NODE_ID_MSK").getInt(null);
            method(nodes.getClass(), "markNodeGeometryInFlight", int.class).invoke(nodes, inner & nodeMask);
        }
        int before = scheduled.get(target);
        manager.processChildChange(target, (byte) 0);
        manager.processChildChange(target, (byte) 0);
        check(scheduled.get(target) == before + (alreadyRunning ? 0 : 1) && collapsing.contains(target), "collapse scheduling did not respect in-flight state");
        if (removeBeforeResult) {
            rebuilding.put(target, 1);
            manager.processChildChange(parent, (byte) 0);
            manager.processGeometryResult(geometry(parent, 0, false));
            check(!active.containsKey(target) && !rebuilding.containsKey(target), "child removal left rebuilding marker");
        } else {
            if (alreadyRunning) {
                var models = (ModelFactory) unsafe.allocateInstance(ModelFactory.class);
                field(ModelFactory.class, "appearance").set(models, new ModelFactory.Appearance(1, null));
                var stale = BuiltSection.empty(target);
                stale.stampAppearance(models, 0);
                manager.processGeometryResult(stale);
                check(scheduled.get(target) == before + 1 && collapsing.contains(target), "stale mesh lost the collapse or its retry");
            }
            manager.processGeometryResult(geometry(target, 0, empty));
            check(active.containsKey(target) && active.get(target) != inner && !active.containsKey(child), "replacement failed to collapse target");
        }
        check(!collapsing.contains(target), "collapse marker leaked");
        manager.removeTopLevelNode(parent);
    }

    private static class TestWorld extends WorldEngine {
        WorldSection section;
        TestWorld() { super(null); }
        @Override public WorldSection acquireIfExists(long key) {
            section.acquire();
            return section;
        }
        @Override public WorldSection acquire(int level, int x, int y, int z) {
            section.acquire();
            return section;
        }
    }

    private static class FailingMesh extends RenderDataFactory {
        Throwable failure;
        FailingMesh() { super(null, null, false); }
        @Override public BuiltSection generateMesh(WorldSection section) {
            if (failure instanceof RuntimeException error) throw error;
            if (failure instanceof Error error) throw error;
            return BuiltSection.emptyWithChildren(section.key, (byte) 1);
        }
    }

    private static void jobs(boolean wait, CoverageStore coverage) throws Exception {
        var world = (TestWorld) unsafe.allocateInstance(TestWorld.class);
        world.setCoverage(coverage);
        var section = WorldSection._createRawUntrackedUnsafeSection(0, 0, 0, 0);
        world.section = section;
        section.acquire();
        var models = (ModelFactory) unsafe.allocateInstance(ModelFactory.class);
        field(ModelFactory.class, "appearance").set(models, new ModelFactory.Appearance(11, null));
        var bakery = (ModelBakerySubsystem) unsafe.allocateInstance(ModelBakerySubsystem.class);
        field(ModelBakerySubsystem.class, "factory").set(bakery, models);
        var services = new ServiceManager(i -> {});
        var renderer = new RenderGenerationService(world, bakery, services, false);
        var type = RenderGenerationService.class;
        var service = (Service) field(type, "service").get(renderer);
        var tasks = (Long2ObjectOpenHashMap<?>) field(type, "taskMap").get(renderer);
        var heldCount = (AtomicInteger) field(type, "holdingSectionCount").get(renderer);
        var work = method(type, "processJob", RenderDataFactory.class, IntOpenHashSet.class);
        var factory = (FailingMesh) unsafe.allocateInstance(FailingMesh.class);
        var output = new AtomicReference<BuiltSection>();
        renderer.setResultConsumer(mesh -> check(output.compareAndSet(null, mesh), "duplicate result"), wait);
        try {
            factory.failure = new IllegalStateException("test mesh error");
            renderer.enqueueTask(section.key);
            var task = tasks.get(section.key);
            var running = field(task.getClass(), "running");
            if (wait) {
                section.acquire();
                field(task.getClass(), "section").set(task, section);
                heldCount.incrementAndGet();
            }
            check(service.steal(), "failed lookup permit");
            work.invoke(renderer, factory, new IntOpenHashSet());
            var fallback = output.getAndSet(null);
            check(fallback != null && fallback.isEmpty() && fallback.childExistence == 0
                    && fallback.appearanceStamp().generation() == 11, "fallback result incorrect");
            check(fallback.coverage() == coverage && (coverage == null || fallback.generation() == coverage.meshGeneration(section.key)),
                    "fallback lost lookup stamp");
            check(section.getRefCount() == 1 && heldCount.get() == 0, "failed build leaked section");
            check(running.getBoolean(task) == wait && tasks.containsKey(section.key) == wait, "completion timing changed");
            fallback.buildConsumed();
            fallback.free();
            check(!running.getBoolean(task) && tasks.isEmpty(), "fallback left task running");
            factory.failure = null;
            renderer.enqueueTask(section.key);
            check(service.steal(), "task not schedulable after failure");
            work.invoke(renderer, factory, new IntOpenHashSet());
            var retried = output.getAndSet(null);
            check(retried != null && retried.childExistence == 1, "new build did not complete");
            retried.buildConsumed();
            retried.free();
            check(tasks.isEmpty() && section.getRefCount() == 1, "retry leaked ownership");

            var fatal = new AssertionError("test fatal mesh error");
            factory.failure = fatal;
            renderer.enqueueTask(section.key);
            check(service.steal(), "fatal permit");
            try {
                work.invoke(renderer, factory, new IntOpenHashSet());
                throw new AssertionError("fatal failure not thrown");
            } catch (InvocationTargetException e) {
                if (e.getCause() != fatal) throw e;
            }
            check(tasks.isEmpty() && output.get() == null && section.getRefCount() == 1 && heldCount.get() == 0, "fatal path leaked ownership");
        } finally {
            renderer.shutdown();
            services.shutdown();
            section.release();
        }
    }

    private static void quads() throws Exception {
        var models = (ModelFactory) unsafe.allocateInstance(ModelFactory.class);
        field(ModelFactory.class, "renderMappings").set(models, new int[] {0, 1});
        field(ModelFactory.class, "fluidStateLUT").set(models, new int[] {-1, -1});
        field(ModelFactory.class, "waterModels").set(models, new boolean[2]);
        field(ModelFactory.class, "sourceWaterBlocks").set(models, new byte[] {1, 1});
        long metadata = 1L << 59;
        for (int face = 0; face < 6; face++) metadata |= (face == 1 ? 22L : 255L) << (8 * face);
        field(ModelFactory.class, "metadataCache").set(models, new long[] {0, metadata});
        var faceLayers = new long[2][][];
        faceLayers[1] = new long[6][];
        faceLayers[1][1] = new long[] {(2L << 32) | 0xF000, (3L << 32) | 0xF011, (4L << 32) | 0xF022,
                (5L << 32) | 0xF033, (6L << 32) | 0xF044};
        field(ModelFactory.class, "faceLayers").set(models, faceLayers);
        var world = (TestWorld) unsafe.allocateInstance(TestWorld.class);
        var section = WorldSection._createRawUntrackedUnsafeSection(0, 0, 0, 0);
        world.section = WorldSection._createRawUntrackedUnsafeSection(0, 0, 0, 0);
        section.acquire();
        world.section.acquire();
        var mesher = new RenderDataFactory(world, models, false);
        try {
            var emit = method(RenderDataFactory.class, "emitQuad", int.class, long.class);
            var storage = (MemoryBuffer) field(RenderDataFactory.class, "quadBuffer").get(mesher);
            long end = storage.address + 65535L * Long.BYTES;
            long canary = 0x123456789abcdef0L;
            MemoryUtil.memPutLong(end, canary);
            for (int i = 0; i < 65544; i++) emit.invoke(mesher, 0, (long) i);
            int[] counters = (int[]) field(RenderDataFactory.class, "quadCounters").get(mesher);
            int dropped = field(RenderDataFactory.class, "droppedQuads").getInt(mesher);
            check(counters[0] == 65535 && dropped == 9 && MemoryUtil.memGetLong(end) == canary,
                    "emitQuad did not clamp at its directional limit");
            var capped = new MemoryBuffer(counters[0] * 8L).cpyFrom(storage.address);
            var cappedMesh = new BuiltSection(section.key, (byte) 0, 0, capped,
                    new int[] {0, 65535, 65535, 65535, 65535, 65535, 65535, 65535}, null);
            try {
                check(!cappedMesh.isEmpty() && MemoryUtil.memGetLong(capped.address + 65534L * 8) == 65534,
                        "clamped geometry cannot form a valid mesh");
            } finally {
                cappedMesh.free();
            }
            var data = section._unsafeGetRawDataArray();
            for (int y = 0; y < 32; y++) for (int z = 0; z < 32; z++) for (int x = 0; x < 32; x++) {
                if (((x + y + z) & 1) == 0) data[WorldSection.getIndex(x, y, z)] = Mapper.composeMappingId((byte) 15, 1, 0);
            }
            var mesh = mesher.generateMesh(section);
            try {
                check(field(RenderDataFactory.class, "droppedQuads").getInt(mesher) == 0, "drop count carried between sections");
                check(mesh.geometryBuffer.size == Arrays.stream(counters).sum() * 8L && mesh.offsets.length == 8,
                        "layered section produced invalid mesh");
            } finally {
                mesh.free();
            }
        } finally {
            mesher.free();
            world.section.release();
            section.release();
        }
    }

    private static void childQueue() throws Exception {
        check(GLFW.glfwInit(), "GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 6);
        long window = GLFW.glfwCreateWindow(32, 32, "P1 child queue", 0, 0);
        check(window != 0, "GL context");
        GLFW.glfwMakeContextCurrent(window);
        GL.createCapabilities();
        var backing = new GlBuffer(65536);
        var geometry = new BasicSectionGeometryData(128, backing);
        var services = new ServiceManager(i -> {});
        var render = new RenderGenerationService(null, null, services, false);
        var async = new AsyncNodeManager(1024, geometry, render);
        var submit = method(AsyncNodeManager.class, "submitChildChange", WorldSection.class);
        var section = WorldSection._createRawUntrackedUnsafeSection(0, 0, 0, 0);
        section.acquire();
        try {
            for (int i = 0; i < 1000; i++) submit.invoke(async, section);
            check(async.getPendingChildUpdateCount() == 1 && section.getRefCount() == 2, "duplicate child update retained multiple references");
            async.start();
            for (int round = 0; round < 2; round++) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while ((async.getPendingChildUpdateCount() != 0 || section.getRefCount() != 1) && System.nanoTime() < deadline) {
                    async.tick(null, null);
                    Thread.sleep(1);
                }
                check(async.getPendingChildUpdateCount() == 0 && section.getRefCount() == 1, "child update was not consumed");
                if (round == 0) {
                    synchronized (field(AsyncNodeManager.class, "submissionLock").get(async)) {
                        submit.invoke(async, section);
                        check(async.getPendingChildUpdateCount() == 1 && section.getRefCount() == 2, "key did not become eligible after consumption");
                    }
                }
            }
        } finally {
            async.stop();
            check(section.getRefCount() == 1, "shutdown leaked section");
            section.release();
            render.shutdown();
            services.shutdown();
            geometry.free();
            backing.free();
            GLFW.glfwDestroyWindow(window);
            GLFW.glfwTerminate();
        }
    }

    public static void main(String[] args) throws Exception {
        unsafe = (Unsafe) field(Unsafe.class, "theUnsafe").get(null);
        System.setProperty("voxy.verifyBuiltSectionOffsets", "true");
        coverage();
        collapse(false, false, false);
        collapse(true, false, false);
        collapse(true, false, true);
        collapse(false, true, false);
        quads();
        childQueue();
        System.out.println("P1_RENDER_PASS queue ownership, coverage eviction, collapse, mesh capacity and failure recovery");
    }
}
