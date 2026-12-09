import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.ISectionWatcher;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.building.RenderDataFactory;
import me.cortex.voxy.client.core.rendering.hierachical.NodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.NodeStore;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.thread.MultiThreadPrioritySemaphore;
import me.cortex.voxy.common.thread.UnifiedServiceThreadPool;
import me.cortex.voxy.common.util.AllocationArena;
import me.cortex.voxy.common.util.HierarchicalBitSet;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.other.FlatWaterSummary;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.other.Mipper;
import me.cortex.voxy.common.world.remote.CoverageStore;
import org.lwjgl.system.MemoryUtil;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;

/** Regression checks for fixed implicit-invariant violations and a documented voxel-packing contract. */
public final class ImplicitInvariantCounterexampleCheck {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        var result = type.getDeclaredField(name);
        result.setAccessible(true);
        return result;
    }

    private static void expectIllegalArgument(Runnable operation, String name) {
        try {
            operation.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(name + " must reject its input");
    }

    public static void main(String[] args) throws Exception {
        int fixed = 0;

        // NX-CE-1: legal addresses >= 2^33 must remain addressable by unsigned slot decoding.
        {
            var arena = new AllocationArena();
            for (int i = 0; i < 16; i++) {
                long addr = arena.alloc(1 << 29);
                if (addr != ((long) i << 29)) throw new AssertionError("setup failed at i=" + i);
            }
            long highAddr = arena.alloc(1);
            if (highAddr != (1L << 33) || arena.getSize(highAddr) != 1 || arena.free(highAddr) != 1) {
                throw new AssertionError("high-address allocation did not round-trip at " + highAddr);
            }
            fixed++;
            System.out.println("FIX_PASS NX-CE-1 AllocationArena high address 2^33 getSize/free");
        }

        // NX-CE-2: a rejected allocation leaves the resize flag and arena extent untouched.
        {
            var arena = new AllocationArena();
            arena.setLimit(100);
            arena.alloc(80);
            arena.getResetResized();
            long failed = arena.alloc(50);
            if (failed != AllocationArena.SIZE_LIMIT || arena.getSize() != 80 || arena.getResetResized()) {
                throw new AssertionError("failed allocation changed arena state");
            }
            fixed++;
            System.out.println("FIX_PASS NX-CE-2 failed allocation preserves resized=false and totalSize");
        }

        // NX-CE-3: extending the backing extent through a successful tail expansion sets resized.
        {
            var arena = new AllocationArena();
            arena.setLimit(1000);
            long addr = arena.alloc(100);
            arena.getResetResized();
            if (!arena.expand(addr, 50) || arena.getSize() != 150 || !arena.getResetResized()) {
                throw new AssertionError("tail expand failed to report extent growth");
            }
            fixed++;
            System.out.println("FIX_PASS NX-CE-3 successful tail expand reports resized=true");
        }

        // NX-CE-4: invalid allocation sizes are rejected before mutating arena state.
        {
            var arena = new AllocationArena();
            for (int size : new int[]{0, -1, Integer.MAX_VALUE}) {
                if (arena.canAlloc(size)) throw new AssertionError("canAlloc accepted invalid size=" + size);
                expectIllegalArgument(() -> arena.alloc(size), "alloc(" + size + ")");
                if (arena.getSize() != 0 || arena.getResetResized()) throw new AssertionError("invalid alloc mutated state");
            }
            fixed++;
            System.out.println("FIX_PASS NX-CE-4 invalid allocation sizes rejected without mutation");
        }

        // NX-CE-5: water codes stay inside five bits and over-wide merges cannot wrap into valid codes.
        {
            long base = Mapper.composeMappingId((byte) 15, 42, 3) | (1L << 12);
            long encoded = FlatWaterSummary.withCode(base, 33);
            if (FlatWaterSummary.code(encoded) != 1 || ((encoded ^ base) & (1L << 12)) != 0) {
                throw new AssertionError("water code overflow corrupted adjacent voxel bits");
            }
            long full16 = FlatWaterSummary.withCode(0L, 17);
            int merged = FlatWaterSummary.merge(16, full16, full16, full16, full16, full16, full16, full16, full16);
            if (merged != 0) throw new AssertionError("over-wide merge returned wrapped code " + merged);
            fixed++;
            System.out.println("FIX_PASS NX-CE-5 water code masking and over-wide merge guard");
        }

        // NX-CE-6: invalid curvature radii disable curvature and have a finite zero inverse.
        {
            for (float radius : new float[]{0f, -1000f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
                var curvature = new IrisShaderPatch.WorldCurvature(1, true, radius, 0f);
                float inverse = curvature.inverseTwoRadius();
                if (curvature.enabled() || !Float.isFinite(inverse) || inverse != 0f) {
                    throw new AssertionError("invalid radius remained active: " + radius + " inverse=" + inverse);
                }
            }
            var valid = new IrisShaderPatch.WorldCurvature(1, true, 1000f, 0f);
            if (!valid.enabled() || valid.inverseTwoRadius() != 1f / 2000f) throw new AssertionError("positive radius changed");
            fixed++;
            System.out.println("FIX_PASS NX-CE-6 invalid curvature radius disables curvature");
        }

        // NX-CE-7: negative bitset limits are invalid at construction.
        {
            expectIllegalArgument(() -> new HierarchicalBitSet(-1), "HierarchicalBitSet(-1)");
            if (new HierarchicalBitSet(0).allocateNext() != -1) throw new AssertionError("zero limit must remain empty");
            fixed++;
            System.out.println("FIX_PASS NX-CE-7 negative HierarchicalBitSet limit rejected");
        }

        // NX-CE-9: coalescing adjacent free extents must not overflow the 30-bit size field.
        {
            var arena = new AllocationArena();
            int halfGiB = 1 << 29;
            long first = arena.alloc(halfGiB);
            long second = arena.alloc(halfGiB);
            long third = arena.alloc(halfGiB);
            long fourth = arena.alloc(halfGiB);
            arena.free(second);
            arena.free(third);
            if (arena.getLargestFreeBlockSize(0) != (1 << 30) - 1) {
                throw new AssertionError("coalesced free extent overflowed its encoded size");
            }
            arena.free(fourth);
            if (arena.getSize() != halfGiB) throw new AssertionError("tail free left stale extent " + arena.getSize());
            arena.free(first);
            if (arena.getSize() != 0 || arena.numFreeBlocks() != 0) throw new AssertionError("free range leaked after drain");
            fixed++;
            System.out.println("FIX_PASS NX-CE-9 coalesced free ranges are split at SIZE_MSK");
        }

        // NX-CE-8 documents Mapper.withBlockBiome's packed-field replacement contract.
        {
            long orig = FlatWaterSummary.withCode(Mipper.withFullFaceMask(Mapper.composeMappingId((byte) 15, 7, 2)), 2);
            long updated = Mapper.withBlockBiome(orig, 8, 3);
            boolean faceCleared = Mipper.canOccludeFace(updated, 0);
            int waterCodeAfter = FlatWaterSummary.code(updated);
            if (faceCleared || waterCodeAfter != 0) {
                throw new AssertionError("Mapper.withBlockBiome packed-field contract changed");
            }
            System.out.println("CONTRACT_PASS NX-CE-8 Mapper.withBlockBiome replaces low 27 packed bits");
        }

        // NX-CE-10: a clear during a cleanup callback must not subtract a removed entry twice.
        {
            var cleanupEntered = new java.util.concurrent.CountDownLatch(1);
            var cleanupResume = new java.util.concurrent.CountDownLatch(1);
            var map = new me.cortex.voxy.common.thread.WeakConcurrentCleanableHashMap<java.util.function.LongSupplier, Object>(value -> {
                cleanupEntered.countDown();
                try {
                    if (!cleanupResume.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("clear did not complete");
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            });
            java.util.function.LongSupplier key = () -> 0;
            map.computeIfAbsent(key, Object::new);
            var field = map.getClass().getDeclaredField("k2i");
            field.setAccessible(true);
            var refs = (java.util.Map<?, ?>) field.get(map);
            ((java.lang.ref.Reference<?>) refs.keySet().iterator().next()).enqueue();
            var cleaner = new java.util.concurrent.FutureTask<Void>(() -> { map.cleanup(); return null; });
            Thread.ofPlatform().daemon().start(cleaner);
            try {
                if (!cleanupEntered.await(5, java.util.concurrent.TimeUnit.SECONDS) || !map.clear().isEmpty()) {
                    throw new AssertionError("removed entry remained visible during cleanup");
                }
            } finally {
                cleanupResume.countDown();
            }
            cleaner.get(5, java.util.concurrent.TimeUnit.SECONDS);
            if (map.size() != 0) throw new AssertionError("clear and cleanup disagreed on size");
            fixed++;
            System.out.println("FIX_PASS NX-CE-10 weak map cleanup and clear account for each removal once");
        }
        for (String result : args.length > 1 ? new String[]{args[1]} : new String[]{"11", "12", "13", "14", "15", "16"}) {
            String description = switch (result) {
                case "11" -> meshBoundary(true);
                case "12" -> missingSections();
                case "13" -> pooledPermits();
                case "14" -> mergeChildren();
                case "15" -> failedMeshBegin();
                case "16" -> meshBoundary(false);
                default -> throw new IllegalArgumentException(result);
            };
            fixed++;
            System.out.println("FIX_PASS NX-CE-" + result + " " + description);
        }
        System.out.println("NOXY_INVARIANT_REGRESSION_SUMMARY fixed=" + fixed + " contracts=1 ALL_PASS");
    }

    private static final class MeshWorld extends WorldEngine {
        WorldSection neighbor;
        MeshWorld() { super(null); }
        @Override public WorldSection acquire(int level, int x, int y, int z) {
            neighbor.acquire();
            return neighbor;
        }
    }

    private static String meshBoundary(boolean fluid) throws Exception {
        var unsafe = (Unsafe) field(Unsafe.class, "theUnsafe").get(null);
        var models = (ModelFactory) unsafe.allocateInstance(ModelFactory.class);
        field(ModelFactory.class, "renderMappings").set(models, new int[]{0, 1, 2, 3});
        field(ModelFactory.class, "metadataCache").set(models, new long[]{0,
                fluid ? (12L << 48) | 0x040404040404L : 0, (64L << 48) | 0x070707070707L,
                (18L << 48) | 0x040404040404L});
        field(ModelFactory.class, "fluidStateLUT").set(models, new int[]{0, 3, 0, 3});
        field(ModelFactory.class, "waterModels").set(models, new boolean[4]);
        field(ModelFactory.class, "sourceWaterBlocks").set(models, new byte[]{1, 1, 1, 1});
        var world = (MeshWorld) unsafe.allocateInstance(MeshWorld.class);
        world.neighbor = WorldSection._createRawUntrackedUnsafeSection(0, 0, 0, 0);
        world.neighbor.acquire();
        var section = WorldSection._createRawUntrackedUnsafeSection(0, 0, 0, 0);
        section.acquire();
        var mesher = new RenderDataFactory(world, models, false);
        try {
            long air = Mapper.airWithLight(15), wall = Mapper.composeMappingId((byte) 15, 2, 0);
            long shape = Mapper.composeMappingId((byte) 15, 1, 0);
            for (int axis = fluid ? 2 : 0; axis < (fluid ? 3 : 2); axis++) {
                for (int side = 0; side < 2; side++) {
                    int plane = side * 31;
                    int x = axis == 2 ? plane : 9, y = axis == 0 ? plane : 11, z = axis == 1 ? plane : 13;
                    var raw = section._unsafeGetRawDataArray();
                    Arrays.fill(raw, air);
                    Arrays.fill(world.neighbor._unsafeGetRawDataArray(), fluid ? air : wall);
                    raw[WorldSection.getIndex(x, y, z)] = shape;
                    if (!fluid) raw[WorldSection.getIndex(x, y + (axis == 0 ? 1 - 2 * side : 0),
                            z + (axis == 1 ? 1 - 2 * side : 0))] = wall;
                    var mesh = mesher.generateMesh(section);
                    try {
                        check(!mesh.isEmpty(), "boundary shape produced no geometry");
                        int faces = 0;
                        for (int i = 0; i < mesh.geometryBuffer.size / 8; i++) {
                            long quad = MemoryUtil.memGetLong(mesh.geometryBuffer.address + i * 8L);
                            int model = (int) (quad >>> 26) & 65535, face = (int) quad & 7;
                            if (model == (fluid ? 3 : 1)) {
                                faces |= 1 << face;
                                if (fluid && face == (axis * 2 + side)) {
                                    check(i < mesh.offsets[1], "waterlogged X face missed the translucent pass: " + face);
                                }
                            }
                        }
                        int expected = fluid ? 1 << (axis * 2 + side) : 3 << (axis * 2);
                        check((faces & expected) == expected, "missing boundary face: axis=" + axis + " side=" + side);
                    } finally { mesh.free(); }
                }
            }
        } finally {
            mesher.free();
            section.release();
            world.neighbor.release();
        }
        return fluid ? "both X boundary waterlogged faces enter the translucent buffer"
                : "recessed Y/Z faces survive opaque walls on either side of the boundary voxel";
    }

    private static String missingSections() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var reads = new AtomicInteger();
        long missing = WorldEngine.getWorldSectionId(0, 8, 0, 0);
        long racing = WorldEngine.getWorldSectionId(0, 9, 0, 0);
        net.minecraft.SharedConstants.tryDetectVersion();
        field(net.minecraft.server.Bootstrap.class, "isBootstrapped").setBoolean(null, true);
        net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        var world = new WorldEngine(new SectionStorage() {
            public int loadSection(WorldSection section) {
                if (section.key == missing) reads.incrementAndGet();
                if (section.key == racing) {
                    entered.countDown();
                    try { check(release.await(5, TimeUnit.SECONDS), "missing load timed out"); }
                    catch (InterruptedException e) { throw new AssertionError(e); }
                }
                return 1;
            }
            public void saveSection(WorldSection section) { throw new AssertionError("unexpected save"); }
            public void putIdMapping(int id, ByteBuffer data) {}
            public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() { return new Int2ObjectOpenHashMap<>(); }
            public void flush() {}
            public void close() {}
            public void iteratePositions(int level, LongConsumer action) {}
        });
        try {
            check(world.acquireIfExists(missing) == null && world.acquireIfExists(missing) == null, "negative LRU hit leaked an empty section");
            world.acquire(missing).release();
            check(world.acquireIfExists(missing) == null && reads.get() == 1, "negative cache was lost after neighbor probe");

            var load = new FutureTask<>(() -> world.acquire(racing));
            var probe = new FutureTask<>(() -> world.acquireIfExists(racing));
            Thread.ofPlatform().daemon().start(load);
            try {
                check(entered.await(5, TimeUnit.SECONDS), "owner did not reach storage");
                var reader = Thread.ofPlatform().daemon().start(probe);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (reader.getState() != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(1);
                check(reader.getState() == Thread.State.WAITING, "concurrent probe did not wait for the load");
            } finally { release.countDown(); }
            var held = load.get(5, TimeUnit.SECONDS);
            try {
                check(probe.get(5, TimeUnit.SECONDS) == null, "waiting probe returned an unstored section");
                check(world.acquireIfExists(racing) == null && held.getRefCount() == 1, "live probe misreported emptiness or leaked a reference");
                held.markStored();
                var stored = world.acquireIfExists(racing);
                check(stored == held, "stored AIR section was hidden");
                stored.release();
            } finally { held.release(); }
            var stored = world.acquireIfExists(racing);
            check(stored == held, "stored AIR section was hidden in the LRU");
            stored.release();

            var voxel = VoxelizedSection.createEmpty().setPosition(16, 0, 0);
            Arrays.fill(voxel.section, Mapper.composeMappingId((byte) 15, 1, 0));
            voxel.lvl0NonAirCount = 4096;
            var dirty = new HashMap<Long, WorldSection>();
            world.setSaveCallback((engine, candidate, nonBlocking, alreadyAcquired) -> {
                if (!alreadyAcquired) candidate.acquire();
                dirty.put(candidate.key, candidate);
                return true;
            });
            try {
                WorldUpdater.insertUpdate(world, voxel);
                var present = world.acquireIfExists(missing);
                check(present != null && present.shouldSave() && !present.isStored(), "dirty WorldUpdater data was hidden before save");
                present.release();
            } finally {
                dirty.values().forEach(s -> { s.setNotDirty(); s.release(); });
            }
            check(world.getActiveSectionCount() == 0, "section references leaked");
        } finally { world.free(); }
        return "missing loads stay cached and invisible; stored AIR and unsaved WorldUpdater writes stay visible";
    }

    private static String pooledPermits() throws Exception {
        var pool = new UnifiedServiceThreadPool();
        var semaphore = pool.groupSemaphore;
        var first = (MultiThreadPrioritySemaphore.Block) field(UnifiedServiceThreadPool.class, "selfBlock").get(pool);
        var second = semaphore.createBlock();
        var pooled = (Semaphore) field(MultiThreadPrioritySemaphore.class, "pooledSemaphore").get(semaphore);
        var secondWake = (Semaphore) field(MultiThreadPrioritySemaphore.Block.class, "blockSemaphore").get(second);
        var polled = new Semaphore(0);
        var ran = new CountDownLatch(1);
        var allowed = new AtomicBoolean();
        var service = pool.serviceManager.createService(() -> new me.cortex.voxy.common.util.Pair<>(ran::countDown, () -> {}),
                1, "backoff", () -> { polled.release(); return allowed.get(); });
        try {
            service.execute();
            int original = secondWake.availablePermits();
            for (int i = 0; i < 32; i++) {
                polled.drainPermits();
                var local = new FutureTask<Void>(() -> { first.acquire(); return null; });
                Thread.ofPlatform().daemon().start(local);
                check(polled.tryAcquire(5, TimeUnit.SECONDS), "worker did not enter pooled backoff");
                first.release(1);
                local.get(5, TimeUnit.SECONDS);
                check(secondWake.availablePermits() == original && pooled.availablePermits() == 1,
                        "local preemption multiplied the other block's wakeups");
            }
            // The second block can spend its wake while the first holds the only pooled permit.
            polled.drainPermits();
            var local = new FutureTask<Void>(() -> { first.acquire(); return null; });
            Thread.ofPlatform().daemon().start(local);
            check(polled.tryAcquire(5, TimeUnit.SECONDS), "worker did not hold pooled permit");
            var other = new FutureTask<Void>(() -> { second.acquire(); return null; });
            Thread.ofPlatform().daemon().start(other);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (secondWake.availablePermits() != 0 && System.nanoTime() < deadline) Thread.sleep(1);
            check(secondWake.availablePermits() == 0, "second worker did not spend its wakeup");
            first.release(1);
            local.get(5, TimeUnit.SECONDS);
            allowed.set(true);
            check(ran.await(5, TimeUnit.SECONDS), "returned pooled work was stranded");
            second.release(1);
            other.get(5, TimeUnit.SECONDS);

            for (int i = 0; i < 8; i++) service.execute();
            check(service.steal() && pooled.availablePermits() == 7, "steal left a pooled permit");
            check(service.drain() == 7 && pooled.availablePermits() == 0, "drain left pooled permits");
        } finally {
            service.shutdown();
            second.free();
            pool.shutdown();
        }
        return "32 local preemptions keep permits bounded; returned work wakes a waiting block; steal/drain reclaim permits";
    }

    private static String mergeChildren() throws Exception {
        var watched = new Long2IntOpenHashMap();
        var manager = new NodeManager(16, null, new ISectionWatcher() {
            public int get(long pos) { return watched.get(pos); }
            public boolean watch(long pos, int flags) { return (watched.put(pos, get(pos) | flags) & flags) != flags; }
            public boolean unwatch(long pos, int flags) {
                int before = get(pos), after = before & ~flags;
                if (after == 0) watched.remove(pos); else watched.put(pos, after);
                return before != after;
            }
        });
        long parent = WorldEngine.getWorldSectionId(2, 0, 0, 0);
        var positions = new long[8];
        for (int i = 0; i < 8; i++) positions[i] = WorldEngine.getWorldSectionId(1, i & 1, i >> 2, (i >> 1) & 1);
        manager.insertTopLevelNode(parent);
        manager.processGeometryResult(BuiltSection.emptyWithChildren(parent, (byte) 0x55));
        manager.processRequest(parent);
        for (int i = 0; i < 8; i += 2) manager.processGeometryResult(BuiltSection.emptyWithChildren(positions[i], (byte) (1 << i)));
        var store = (NodeStore) field(NodeManager.class, "nodeData").get(manager);
        var active = (Long2IntOpenHashMap) field(NodeManager.class, "activeSectionMap").get(manager);
        int parentId = active.get(parent) & NodeStore.NODE_ID_MSK;
        int oldPtr = store.getChildPtr(parentId);
        check(store.getChildPtrCount(parentId) == 4, "four materialized children required");
        // Pin 5, 14 and 15; leave the sole free extent [6,14) separated from the old [1,5).
        check(store.allocate() == 5 && store.allocate(8) == 6 && store.allocate(2) == 14, "unexpected allocator layout");
        store.free(6, 8);
        manager.processChildChange(parent, (byte) 0xff);
        for (int i = 1; i < 7; i += 2) manager.processGeometryResult(BuiltSection.emptyWithChildren(positions[i], (byte) (1 << i)));
        check(store.isNodeRequestInFlight(parentId) && manager.canAllocateNodes(8) && !manager.canAllocateNodes(9), "8-slot gate setup");
        int finalMask = 0xff ^ 1 ^ 128;
        manager.processChildChange(parent, (byte) finalMask);
        int next = store.getChildPtr(parentId);
        check(next == 6 && store.getChildPtrCount(parentId) == 6 && store.getNodeChildExistence(parentId) == finalMask,
                "parent does not point to the merged six slots");
        check(!store.isNodeRequestInFlight(parentId) && store.getNodeRequest(parentId) == NodeStore.REQUEST_ID_MSK
                && field(NodeManager.class, "activeNodeRequestCount").getInt(manager) == 0 && store.getAllChildrenAreLeaf(parentId),
                "request or parent state was not finalized");
        for (int id = oldPtr; id < oldPtr + 4; id++) check(!store.nodeExists(id), "old slot survived: " + id);
        check(!active.containsKey(positions[0]) && !active.containsKey(positions[7])
                && !watched.containsKey(positions[0]) && !watched.containsKey(positions[7]), "removed children remain registered");
        for (int i = 1; i <= 6; i++, next++) {
            check((active.get(positions[i]) & NodeStore.NODE_ID_MSK) == next && store.nodePosition(next) == positions[i]
                    && store.getNodeChildExistence(next) == (byte) (1 << i) && store.getNodeGeometry(next) == -2
                    && watched.containsKey(positions[i]), "invalid merged child " + i);
        }
        manager.removeTopLevelNode(parent);
        check(active.isEmpty() && watched.isEmpty(), "merged tree could not be released");
        return "one 8-slot extent supports removing two children and materializing the final six";
    }

    private static String failedMeshBegin() throws Exception {
        var root = Files.createTempDirectory("noxy-ce-mesh-begin-");
        var dbPath = root.resolve("coverage.rocksdb");
        var coverage = new CoverageStore(root.resolve("coverage"));
        long node = CoverageStore.node(0, 0, 15, 0);
        long lowerMip = CoverageStore.node(1, 0, 7, 0);
        long faceNeighbor = CoverageStore.node(1, -1, 7, 0);
        var db = CoverageStore.openDatabase(dbPath).join();
        var section = WorldSection._createRawUntrackedUnsafeSection(0, 0, 15, 0);
        section.acquire();
        try {
            coverage.meshBegin(0, 0, 31, 32);
            coverage.meshEnd(0, 0, 31, 32);
            long generation = coverage.meshGeneration(node), mip = coverage.meshGeneration(lowerMip);
            long face = coverage.neighborMeshGeneration(faceNeighbor, 1);
            // A truncated RocksDB value fails during page load, after the first page was already available.
            byte[] pageKey = ByteBuffer.allocate(9).put((byte) 1).putLong(CoverageStore.node(4, 0, 1, 0)).array();
            db.put(pageKey, new byte[]{0});
            try {
                coverage.meshBegin(0, 0, 31, 33);
                throw new AssertionError("meshBegin accepted a truncated disk page");
            } catch (BufferUnderflowException expected) {
                check(field(CoverageStore.class, "writeDepth").getInt(coverage) == 0
                        && !coverage.deferUpdate(section, 1, 1) && section.getRefCount() == 1, "failed meshBegin leaked update depth or a reference");
                check((generation & 1) == 0 && (mip & 1) == 0 && (face & 1) == 0
                        && coverage.meshGeneration(node) == generation && coverage.meshGeneration(lowerMip) == mip
                        && coverage.neighborMeshGeneration(faceNeighbor, 1) == face, "failed meshBegin changed a loaded page's generations");
            }
            db.put(pageKey, ByteBuffer.allocate(1 + 32768 * 9).array());
            coverage.meshBegin(0, 0, 31, 33);
            long upper = CoverageStore.node(0, 0, 16, 0);
            check((coverage.meshGeneration(node) & coverage.meshGeneration(upper) & 1) == 1, "retry did not mark both pages as writing");
            coverage.meshEnd(0, 0, 31, 33);
            check(((coverage.meshGeneration(node) | coverage.meshGeneration(upper)) & 1) == 0, "retry left odd generations");
        } finally {
            section.release();
            CoverageStore.closeDatabase(dbPath);
            coverage.closeUnconfirmed();
            try (var files = Files.walk(root)) {
                for (var path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        return "later RocksDB page failure leaves even generations and no deferred updates; retry succeeds";
    }
}
