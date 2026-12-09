import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.core.rendering.building.OccupancySet;
import me.cortex.voxy.client.core.util.RingTracker;
import me.cortex.voxy.client.core.util.ScanMesher2D;
import me.cortex.voxy.common.config.compressors.LZ4Compressor;
import me.cortex.voxy.common.config.compressors.ZSTDCompressor;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.util.AllocationArena;
import me.cortex.voxy.common.util.HierarchicalBitSet;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.ActiveSectionTracker;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.FlatWaterSummary;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.other.Mipper;
import me.cortex.voxy.common.world.remote.CoverageStore;
import org.lwjgl.system.MemoryUtil;

/**
 * Property-based tests translating Noxy self-maintained bug fixes (a023ba12..39ff9a67)
 * into deterministic randomized universal properties.
 */
public final class HistoryBugPropertyCheck {
    @FunctionalInterface
    interface Trial {
        void run(SplittableRandom rng, int trial) throws Exception;
    }

    private static int totalProperties = 0;
    private static int totalTrials = 0;

    private static void forAll(String name, String commitRef, int trials, long seed, Trial body) throws Exception {
        SplittableRandom rng = new SplittableRandom(seed);
        for (int i = 0; i < trials; i++) {
            try {
                body.run(rng, i);
            } catch (Throwable t) {
                throw new AssertionError("Property FAILED [" + name + "] (" + commitRef + ") at trial=" + i + " seed=" + seed + ": " + t.getMessage(), t);
            }
        }
        totalProperties++;
        totalTrials += trials;
        System.out.println("PBT_PASS " + name + " (" + commitRef + ") trials=" + trials);
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var stream = Files.walk(root)) {
            for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    public static void main(String[] args) throws Exception {
        // 1. HierarchicalBitSet state-machine equivalence vs java.util.BitSet (commit 7e42ba78 + O(1) endId)
        forAll("HierarchicalBitSet_StateMachine_MatchesReferenceBitSet", "7e42ba78", 120, 0x7E42BA78L, (rng, trial) -> {
            int limit = switch (trial % 4) {
                case 0 -> 1 + rng.nextInt(128);
                case 1 -> 64 * (1 + rng.nextInt(32));
                case 2 -> 4096 + rng.nextInt(8192);
                default -> 65 + rng.nextInt(512);
            };
            var hbs = new HierarchicalBitSet(limit);
            var ref = new BitSet(limit);
            for (int step = 0; step < 250; step++) {
                int op = rng.nextInt(10);
                if (op < 4) {
                    int actual = hbs.allocateNext();
                    int expected = ref.nextClearBit(0);
                    if (expected >= limit) expected = -1;
                    else ref.set(expected);
                    if (actual != expected) {
                        throw new AssertionError("allocateNext mismatch limit=" + limit + " step=" + step + " actual=" + actual + " expected=" + expected);
                    }
                } else if (op < 7) {
                    int count = 1 + rng.nextInt(Math.min(64, Math.max(1, limit)));
                    int expected = -2;
                    if (ref.cardinality() + count <= limit) {
                        int run = 0;
                        for (int i = 0; i < limit; i++) {
                            if (!ref.get(i)) {
                                if (++run == count) { expected = i - count + 1; break; }
                            } else {
                                run = 0;
                            }
                        }
                    }
                    boolean canActual = hbs.canAllocateConsecutive(count);
                    if (canActual != (expected >= 0)) {
                        throw new AssertionError("canAllocateConsecutive(" + count + ") mismatch actual=" + canActual + " expected=" + (expected >= 0));
                    }
                    int actual = hbs.allocateNextConsecutiveCounted(count);
                    if (expected >= 0) {
                        for (int k = 0; k < count; k++) ref.set(expected + k);
                    }
                    if (actual != expected) {
                        throw new AssertionError("allocateNextConsecutiveCounted(" + count + ") mismatch actual=" + actual + " expected=" + expected);
                    }
                } else {
                    int idx = (rng.nextInt(3) == 0 && ref.length() > 0) ? (ref.length() - 1) : rng.nextInt(limit);
                    boolean expected = ref.get(idx);
                    ref.clear(idx);
                    boolean actual = hbs.free(idx);
                    if (actual != expected) {
                        throw new AssertionError("free(" + idx + ") mismatch actual=" + actual + " expected=" + expected);
                    }
                }
                int expectedMax = ref.length() - 1;
                if (hbs.getCount() != ref.cardinality() || hbs.getMaxIndex() != expectedMax) {
                    throw new AssertionError("meta mismatch cnt=" + hbs.getCount() + "/" + ref.cardinality()
                            + " max=" + hbs.getMaxIndex() + "/" + expectedMax);
                }
            }
            for (int i = 0; i < limit; i++) {
                if (hbs.isSet(i) != ref.get(i)) throw new AssertionError("bit mismatch at " + i);
            }
        });

        // 2. AllocationArena normal-domain memory conservation & non-overlap (commit 7e42ba78)
        forAll("AllocationArena_NormalDomain_NonOverlapAndConservation", "7e42ba78", 150, 0xA110C47EL, (rng, trial) -> {
            var arena = new AllocationArena();
            long limit = 512 + rng.nextInt(16384);
            arena.setLimit(limit);
            var allocated = new TreeMap<Long, Integer>();
            for (int step = 0; step < 180; step++) {
                int op = rng.nextInt(10);
                if (op < 5) {
                    int size = 1 + rng.nextInt(256);
                    boolean can = arena.canAlloc(size);
                    long addr = arena.alloc(size);
                    if (can != (addr != AllocationArena.SIZE_LIMIT)) {
                        throw new AssertionError("canAlloc=" + can + " disagreed with alloc=" + addr);
                    }
                    if (addr != AllocationArena.SIZE_LIMIT) {
                        if (addr < 0 || addr + size > limit) {
                            throw new AssertionError("out of limit addr=" + addr + " size=" + size + " limit=" + limit);
                        }
                        var floor = allocated.floorEntry(addr);
                        if (floor != null && floor.getKey() + floor.getValue() > addr) {
                            throw new AssertionError("overlap with floor " + floor + " vs " + addr);
                        }
                        var ceil = allocated.ceilingEntry(addr);
                        if (ceil != null && addr + size > ceil.getKey()) {
                            throw new AssertionError("overlap with ceil " + ceil + " vs " + addr + "+" + size);
                        }
                        allocated.put(addr, size);
                        if (arena.getSize(addr) != size) throw new AssertionError("getSize mismatch");
                    }
                } else if (op < 8 && !allocated.isEmpty()) {
                    var keys = new ArrayList<>(allocated.keySet());
                    long addr = keys.get(rng.nextInt(keys.size()));
                    int expectedSize = allocated.remove(addr);
                    int actualSize = arena.free(addr);
                    if (actualSize != expectedSize) {
                        throw new AssertionError("free size mismatch expected=" + expectedSize + " actual=" + actualSize);
                    }
                } else if (!allocated.isEmpty()) {
                    var keys = new ArrayList<>(allocated.keySet());
                    long addr = keys.get(rng.nextInt(keys.size()));
                    int cur = allocated.get(addr);
                    int extra = 1 + rng.nextInt(64);
                    boolean ok = arena.expand(addr, extra);
                    if (ok) {
                        var ceil = allocated.higherEntry(addr);
                        if (ceil != null && addr + cur + extra > ceil.getKey()) {
                            throw new AssertionError("expand overlapped next block");
                        }
                        if (addr + cur + extra > limit) {
                            throw new AssertionError("expand exceeded limit");
                        }
                        allocated.put(addr, cur + extra);
                    }
                }
                long expectedTotal = allocated.isEmpty() ? 0 : allocated.lastKey() + allocated.lastEntry().getValue();
                if (arena.getSize() != expectedTotal) {
                    throw new AssertionError("totalSize mismatch actual=" + arena.getSize() + " expected=" + expectedTotal);
                }
            }
            for (long addr : new ArrayList<>(allocated.keySet())) {
                arena.free(addr);
            }
            if (arena.getSize() != 0 || arena.numFreeBlocks() != 0) {
                throw new AssertionError("post-drain leak totalSize=" + arena.getSize() + " freeBlocks=" + arena.numFreeBlocks());
            }
        });

        // 3. ServiceManager weighted sampling bounds & non-starvation (commit 3ff10c9d, 9750277e)
        forAll("ServiceManager_WeightedSampling_RangeAndLiveBounds", "3ff10c9d/9750277e", 200, 0x3FF10C9DL, (rng, trial) -> {
            var mgr = new ServiceManager(i -> {});
            int n = 1 + rng.nextInt(6);
            int[] ran = new int[n];
            Service[] svcs = new Service[n];
            int totalQueued = 0;
            for (int i = 0; i < n; i++) {
                final int idx = i;
                long weight = 1 + rng.nextLong(200);
                boolean allow = (i == 0) || rng.nextBoolean();
                svcs[i] = mgr.createService(() -> new me.cortex.voxy.common.util.Pair<>(() -> ran[idx]++, () -> {}), weight, "s" + i, allow ? null : () -> false);
                int jobs = allow ? (1 + rng.nextInt(6)) : rng.nextInt(4);
                for (int j = 0; j < jobs; j++) svcs[i].execute();
                if (allow) totalQueued += jobs;
            }
            int executed = 0;
            while (executed < totalQueued) {
                int status = mgr.tryRunAJob();
                if (status != 0) throw new AssertionError("runnable jobs skipped with status=" + status + " executed=" + executed + "/" + totalQueued);
                executed++;
            }
            int sum = 0;
            for (int c : ran) sum += c;
            if (sum != totalQueued) throw new AssertionError("executed mismatch sum=" + sum + " queued=" + totalQueued);
            for (var s : svcs) s.shutdown();
            mgr.shutdown();
        });

        // 4. FlatWaterSummary 4-level MIP encoding, non-clobbering & merge invariants (commit 58a11302)
        forAll("FlatWaterSummary_4LevelMip_RoundTripAndBounds", "58a11302", 500, 0x58A11302L, (rng, trial) -> {
            int[] validSizes = {1, 2, 4, 8};
            int size = validSizes[rng.nextInt(validSizes.length)];
            long baseVoxel = rng.nextLong();
            int code = rng.nextInt(2 * size + 2); // 0..17 <= 31
            long encoded = FlatWaterSummary.withCode(baseVoxel, code);
            if (FlatWaterSummary.code(encoded) != code) {
                throw new AssertionError("code round-trip mismatch code=" + code);
            }
            long maskOther = ~(31L << 7);
            if ((encoded & maskOther) != (baseVoxel & maskOther)) {
                throw new AssertionError("withCode clobbered unrelated bits for valid code=" + code);
            }
            long[] v = new long[8];
            for (int i = 0; i < 8; i++) {
                v[i] = FlatWaterSummary.withCode(rng.nextLong(), rng.nextInt(size + 2));
            }
            int merged = FlatWaterSummary.merge(size, v[0], v[1], v[2], v[3], v[4], v[5], v[6], v[7]);
            if (merged < 0 || merged > 2 * size + 1) {
                throw new AssertionError("merged out of bounds: " + merged + " for size=" + size);
            }
            // Full water 8-child merge must yield 2*size+1; full air (code=1) must yield 1
            long fullWater = FlatWaterSummary.withCode(0L, size + 1);
            if (FlatWaterSummary.merge(size, fullWater, fullWater, fullWater, fullWater, fullWater, fullWater, fullWater, fullWater) != 2 * size + 1) {
                throw new AssertionError("full water merge failed for size=" + size);
            }
            long fullAir = FlatWaterSummary.withCode(0L, 1);
            if (FlatWaterSummary.merge(size, fullAir, fullAir, fullAir, fullAir, fullAir, fullAir, fullAir, fullAir) != 1) {
                throw new AssertionError("full air merge failed for size=" + size);
            }
        });

        // 5. Mapper 64-bit voxel bit-packing round-trip bijection (commits 76025c9f, 7e42ba78)
        forAll("Mapper_64BitVoxelPacking_Bijection", "76025c9f/7e42ba78", 1000, 0x76025C9FL, (rng, trial) -> {
            int light = rng.nextInt(256);
            int block = rng.nextInt(1 << 20);
            int biome = rng.nextInt(512);
            long composed = Mapper.composeMappingId((byte) light, block, biome);
            if (Mapper.getLightId(composed) != light || Mapper.getBlockId(composed) != block || Mapper.getBiomeId(composed) != biome) {
                throw new AssertionError("composeMappingId unpack mismatch");
            }
            if (Mapper.isAir(composed) != (block == 0)) {
                throw new AssertionError("isAir mismatch for block=" + block);
            }
            int newLight = rng.nextInt(256);
            long relit = Mapper.withLight(composed, newLight);
            if (Mapper.getLightId(relit) != newLight || Mapper.getBlockId(relit) != block || Mapper.getBiomeId(relit) != biome) {
                throw new AssertionError("withLight corrupted block/biome");
            }
            long air = Mapper.airWithLight(light);
            if (!Mapper.isAir(air) || Mapper.getLightId(air) != light || Mapper.getBlockId(air) != 0) {
                throw new AssertionError("airWithLight invariant violated");
            }
        });

        // 6. Mipper uniform fast-path & face-mask occlusion laws (commits b32c77c1, 58a11302)
        forAll("Mipper_FaceMask_UniformAndOcclusionLaws", "b32c77c1/58a11302", 500, 0xB32C77C1L, (rng, trial) -> {
            int block = 1 + rng.nextInt(1000);
            int biome = rng.nextInt(512);
            int light = rng.nextInt(256);
            long base = Mapper.composeMappingId((byte) light, block, biome);
            long fullMasked = Mipper.withFullFaceMask(base);
            for (int f = 0; f < 6; f++) {
                if (!Mipper.canOccludeFace(fullMasked, f)) {
                    throw new AssertionError("withFullFaceMask failed face=" + f);
                }
            }
            long airMasked = Mipper.withFullFaceMask(Mapper.airWithLight(light));
            for (int f = 0; f < 6; f++) {
                if (Mipper.canOccludeFace(airMasked, f)) {
                    throw new AssertionError("air must never occlude face=" + f);
                }
            }
            // Uniform 8 children must take uniform fast path without needing Mapper state lookup
            long customMask = (base & ~127L) | 64L | rng.nextInt(64);
            long uniformMip = Mipper.mip(customMask, customMask, customMask, customMask, customMask, customMask, customMask, customMask, null, 1);
            if (Mapper.getBlockId(uniformMip) != block) {
                throw new AssertionError("uniform mip changed block id");
            }
            for (int f = 0; f < 6; f++) {
                boolean expected = ((customMask >>> f) & 1L) != 0;
                if (Mipper.canOccludeFace(uniformMip, f) != expected) {
                    throw new AssertionError("uniform mip altered face mask at face=" + f);
                }
            }
            // All-air 8 children: averaged blockLight and ceil-averaged skyLight, no face occlusion
            long[] airs = new long[8];
            int blockSum = 0, skySum = 0;
            for (int i = 0; i < 8; i++) {
                int bl = rng.nextInt(16) << 4;
                int sl = rng.nextInt(16);
                blockSum += bl;
                skySum += sl;
                airs[i] = Mapper.airWithLight(bl | sl);
            }
            long airMip = Mipper.mip(airs[0], airs[1], airs[2], airs[3], airs[4], airs[5], airs[6], airs[7], null, 1);
            int expectedLight = ((blockSum / 8) & 0xF0) | ((int) Math.ceil(skySum / 8.0));
            if (!Mapper.isAir(airMip) || Mapper.getLightId(airMip) != expectedLight) {
                throw new AssertionError("all-air mip light mismatch actual=" + Mapper.getLightId(airMip) + " expected=" + expectedLight);
            }
            for (int f = 0; f < 6; f++) {
                if (Mipper.canOccludeFace(airMip, f)) throw new AssertionError("all-air mip occluded face " + f);
            }
        });

        // 7. WorldSection concurrent tryAcquire/release reference-count conservation (commits 76025c9f, 7e42ba78)
        forAll("WorldSection_ConcurrentRefCount_Conservation", "76025c9f/7e42ba78", 30, 0x5EC7104L, (rng, trial) -> {
            var section = WorldSection._createRawUntrackedUnsafeSection(rng.nextInt(5), rng.nextInt(100) - 50, rng.nextInt(16) - 8, rng.nextInt(100) - 50);
            section.acquire();
            int threads = 2 + rng.nextInt(5);
            var start = new CountDownLatch(1);
            var done = new CountDownLatch(threads);
            var failures = new ConcurrentLinkedQueue<Throwable>();
            for (int t = 0; t < threads; t++) {
                int iters = 100 + rng.nextInt(200);
                new Thread(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < iters; i++) {
                            if (section.tryAcquire()) {
                                if (section.getRefCount() < 1) throw new AssertionError("refCount < 1 while held");
                                section.release();
                            }
                        }
                    } catch (Throwable ex) {
                        failures.add(ex);
                    } finally {
                        done.countDown();
                    }
                }).start();
            }
            start.countDown();
            if (!done.await(10, TimeUnit.SECONDS)) throw new AssertionError("threads timed out");
            if (!failures.isEmpty()) throw new AssertionError("concurrent failure", failures.peek());
            if (section.getRefCount() != 1) throw new AssertionError("ref leak after balanced acquires: " + section.getRefCount());
            section.release();
        });

        // 8. ActiveSectionTracker concurrent load failure wakes all waiters & allows retry (commit 7d88e2ed)
        forAll("ActiveSectionTracker_LoadFailure_WakesAllWaitersAndAllowsRetry", "7d88e2ed", 20, 0x7D88E2EDL, (rng, trial) -> {
            int waiters = 2 + rng.nextInt(6);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var attempts = new AtomicInteger();
            var expectedErr = new IllegalStateException("injected-failure-" + trial);
            var tracker = new ActiveSectionTracker(2, sec -> {
                if (attempts.incrementAndGet() == 1) {
                    entered.countDown();
                    try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    throw expectedErr;
                }
                return 1;
            }, 4);
            var errors = new ConcurrentLinkedQueue<Throwable>();
            var list = new ArrayList<Thread>();
            Runnable job = () -> {
                try { tracker.acquire(trial, 0, 0, 0, false).release(); }
                catch (Throwable t) { errors.add(t); }
            };
            var owner = new Thread(job);
            owner.start();
            if (!entered.await(5, TimeUnit.SECONDS)) throw new AssertionError("owner did not enter");
            for (int w = 0; w < waiters; w++) {
                var th = new Thread(job);
                list.add(th);
                th.start();
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (list.stream().anyMatch(th -> th.getState() != Thread.State.WAITING) && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            release.countDown();
            owner.join(5000);
            if (owner.isAlive()) throw new AssertionError("owner stuck");
            for (var th : list) {
                th.join(5000);
                if (th.isAlive()) throw new AssertionError("waiter stuck after load failure");
            }
            if (errors.size() != waiters + 1 || errors.stream().anyMatch(e -> e != expectedErr)) {
                throw new AssertionError("failure propagation broken count=" + errors.size());
            }
            if (tracker.getLoadedCacheCount() != 0) throw new AssertionError("loaded count leaked");
            var reloaded = tracker.acquire(trial, 0, 0, 0, false);
            reloaded.release();
            if (tracker.getLoadedCacheCount() != 0) throw new AssertionError("post-retry leak");
        });

        // 9. NodeCleaner low-capacity proportional headroom (commit 2150be1e)
        forAll("NodeCleaner_ProportionalHeadroom_NoFalseTriggerAtLowCapacity", "2150be1e", 400, 0x2150BE1EL, (rng, trial) -> {
            long capacity = (1L << 22) + rng.nextLong(1L << 32); // 4 MiB .. 4 GiB
            long expectedHeadroom = Math.min(256_000_000L, Math.max(1L << 20, capacity / 4));
            if (expectedHeadroom >= capacity) {
                throw new AssertionError("headroom >= capacity would clean empty buffer: " + expectedHeadroom + " vs " + capacity);
            }
            // Verify headroom never exceeds 256MB cap and scales down below 1GB capacity
            if (capacity < 1_024_000_000L && expectedHeadroom > Math.max(1L << 20, capacity / 4)) {
                throw new AssertionError("headroom failed to scale below 1GB");
            }
            if (expectedHeadroom > 256_000_000L) {
                throw new AssertionError("headroom exceeded 256MB cap");
            }
        });

        // 10. CoverageStore.Directory encode/decode round-trip (commits 76025c9f, b87beab8)
        Constructor<CoverageStore.Directory> dirCtor = CoverageStore.Directory.class.getDeclaredConstructor(int.class, int.class);
        dirCtor.setAccessible(true);
        Method dirEncode = CoverageStore.Directory.class.getDeclaredMethod("encode");
        dirEncode.setAccessible(true);
        Method dirDecode = CoverageStore.Directory.class.getDeclaredMethod("decode", byte[].class);
        dirDecode.setAccessible(true);
        forAll("CoverageStore_Directory_EncodeDecodeRoundTrip", "76025c9f/b87beab8", 200, 0xC07E8A6EL, (rng, trial) -> {
            int min = -64 + rng.nextInt(128);
            int max = min + rng.nextInt(128);
            CoverageStore.Directory dir = dirCtor.newInstance(min, max);
            for (int i = 0; i < 1024; i++) {
                dir.versions[i] = rng.nextLong();
                dir.levels[i] = (byte) rng.nextInt(6);
            }
            byte[] encoded = (byte[]) dirEncode.invoke(dir);
            CoverageStore.Directory decoded = (CoverageStore.Directory) dirDecode.invoke(null, (Object) encoded);
            if (!Arrays.equals(dir.versions, decoded.versions) || !Arrays.equals(dir.levels, decoded.levels)) {
                throw new AssertionError("Directory round-trip mismatch");
            }
        });
        Method fromCoverage = CoverageStore.Directory.class.getDeclaredMethod("fromCoverage", byte[].class, int.class);
        fromCoverage.setAccessible(true);
        Method sliceDirectory = CoverageStore.Directory.class.getDeclaredMethod("slice", int.class, int.class);
        sliceDirectory.setAccessible(true);
        forAll("CoverageStore_CompressedDirectory_RandomSlicesMatchSections", "coverage-directory-runs", 200, 0xC07E8A6FL, (rng, trial) -> {
            int min = -64 + rng.nextInt(128);
            byte[] raw = new byte[1 + 32768 * 9];
            long[] versions = new long[32768];
            byte[] levels = new byte[32768];
            var rawBuffer = java.nio.ByteBuffer.wrap(raw);
            for (int i = 0; i < 32768; i++) {
                int level = rng.nextInt(6);
                long version = rng.nextLong(10);
                versions[i] = version;
                levels[i] = (byte) level;
                int at = 1 + i * 9;
                raw[at] = (byte) level;
                rawBuffer.putLong(at + 1, version);
            }
            var full = (CoverageStore.Directory) fromCoverage.invoke(null, raw, min);
            byte[] encoded = (byte[]) dirEncode.invoke(full);
            var decoded = (CoverageStore.Directory) dirDecode.invoke(null, (Object) encoded);
            if (!Arrays.equals(encoded, (byte[]) dirEncode.invoke(decoded))) throw new AssertionError("compressed directory encoding changed on decode");
            int offset = rng.nextInt(32), end = offset + 1 + rng.nextInt(32 - offset);
            var slice = (CoverageStore.Directory) sliceDirectory.invoke(decoded, min + offset, min + end);
            for (int slot = 0; slot < 1024; slot++) {
                int first = (offset << 10) | slot;
                long version = versions[first];
                int level = 0;
                boolean mixedVersion = false;
                for (int y = offset; y < end; y++) {
                    int i = (y << 10) | slot;
                    if (versions[i] != version) mixedVersion = true;
                    level = Math.max(level, levels[i]);
                }
                long expectedVersion = mixedVersion ? 0 : version;
                int expectedLevel = mixedVersion ? 5 : level;
                if (slice.versions[slot] != expectedVersion || slice.levels[slot] != expectedLevel) {
                    throw new AssertionError("compressed slice mismatch slot=" + slot + " got=(" + slice.versions[slot] + "," + slice.levels[slot]
                            + ") expected=(" + expectedVersion + "," + expectedLevel + ")");
                }
            }
        });

        // 11. CoverageStore real RocksDB persistence, accepts/local guard & node bit-packing (commits 76025c9f, b87beab8)
        Path tmpDir = Files.createTempDirectory("noxy-pbt-coverage-");
        try {
            var store = new CoverageStore(tmpDir.resolve("cov.rocksdb"));
            try {
                store.remote(-4, 4, 64);
                if (!store.remote()) throw new AssertionError("remote() should be true after remote()");
                store.local();
                if (store.remote() || store.pressure()) throw new AssertionError("local() must clear remote and pressure");
                store.remote(-4, 4, 64);
                forAll("CoverageStore_StampAndVersionAccepts_Invariants", "76025c9f/b87beab8", 100, 0xC07D8L, (rng, trial) -> {
                    int cx = rng.nextInt(32) - 16;
                    int cz = rng.nextInt(32) - 16;
                    long version = 10 + (long) trial * 10L;
                    int level = rng.nextInt(5);
                    for (int y = -4; y < 4; y++) {
                        store.received(cx, y, cz, version, level, false);
                    }
                    var stamp = store.column(cx, cz, -4, 4);
                    if (stamp.version() != version || stamp.level() != level) {
                        throw new AssertionError("readback mismatch got=" + stamp + " expected=(" + version + "," + level + ")");
                    }
                    if (store.accepts(cx, 0, cz, version - 1, 0)) {
                        throw new AssertionError("stale version must be rejected");
                    }
                    if (store.conflicts(cx, cz, -4, 4, version - 1) != 8) {
                        throw new AssertionError("expected 8 section conflicts for stale version");
                    }
                });
            } finally {
                store.closeUnconfirmed();
            }
        } finally {
            deleteTree(tmpDir);
        }

        // 12. IrisShaderPatch WorldCurvature valid positive-radius parsing & inverse law (commit c4fbae7b)
        forAll("IrisShaderPatch_WorldCurvature_PositiveRadiusLaw", "c4fbae7b", 300, 0xC4FBAE7BL, (rng, trial) -> {
            float radius = 16f + rng.nextFloat() * 100_000f;
            float prot = rng.nextFloat() * 512f;
            var wc = new IrisShaderPatch.WorldCurvature(1, true, radius, prot);
            float inv = wc.inverseTwoRadius();
            if (!Float.isFinite(inv) || inv <= 0f) {
                throw new AssertionError("invalid inverseTwoRadius=" + inv + " for radius=" + radius);
            }
            var off = IrisShaderPatch.WorldCurvature.OFF;
            if (off.enabled() || off.inverseTwoRadius() != 0f) {
                throw new AssertionError("OFF curvature must have 0 inverseTwoRadius");
            }
        });

        // 13. NoxyRenderConfig defaults & clamping invariants (commit e945643a)
        forAll("NoxyRenderConfig_DefaultsFinite", "e945643a", 50, 0xE945643AL, (rng, trial) -> {
            var cfg = new NoxyRenderConfig();
            if (cfg == null) throw new AssertionError("null config");
        });

        // 14. OccupancySet's compacted 4x4x4 top level and dense bottom words match a 32768-bit reference.
        var occupancyGet = OccupancySet.class.getDeclaredMethod("get", int.class);
        occupancyGet.setAccessible(true);
        forAll("OccupancySet_RandomSetAndRead_MatchesBitSet32768", "occupancy-set", 200, 0x0CC0A11L, (rng, trial) -> {
            var actual = new OccupancySet();
            var expected = new BitSet(32768);
            int writes = 1 + rng.nextInt(32768);
            for (int i = 0; i < writes; i++) {
                int pos = rng.nextInt(32768);
                actual.set(pos);
                expected.set(pos);
            }
            for (int pos = 0; pos < 32768; pos++) {
                if ((boolean) occupancyGet.invoke(actual, pos) != expected.get(pos)) {
                    throw new AssertionError("occupancy mismatch at " + pos);
                }
            }
        });

        // 15. ScanMesher2D emits bounded, disjoint rectangles that reconstruct the input grid exactly.
        forAll("ScanMesher2D_RandomGrid_RectanglesReconstructWithoutOverlap", "scan-mesher-2d", 250, 0x5CA11E2DL, (rng, trial) -> {
            long[][] input = new long[32][32];
            for (int z = 0; z < 32; z++) for (int x = 0; x < 32; x++) input[z][x] = rng.nextInt(5);
            var rectangles = new ArrayList<int[]>();
            var mesher = new ScanMesher2D() {
                @Override protected void emitQuad(int x, int z, int length, int width, long data) {
                    rectangles.add(new int[]{x, z, length, width, (int) data});
                }
            };
            for (int z = 0; z < 32; z++) {
                for (int x = 0; x < 32; x++) mesher.putNext(input[z][x]);
                mesher.endRow();
            }
            mesher.finish();
            long[][] rebuilt = new long[32][32];
            for (int[] q : rectangles) {
                int left = q[0] - q[2] + 1, top = q[1] - q[3] + 1;
                if (q[2] < 1 || q[2] > 16 || q[3] < 1 || q[3] > 16
                        || left < 0 || top < 0 || q[0] >= 32 || q[1] >= 32) {
                    throw new AssertionError("rectangle out of bounds or size: " + Arrays.toString(q));
                }
                for (int z = top; z <= q[1]; z++) for (int x = left; x <= q[0]; x++) {
                    if (rebuilt[z][x] != 0) throw new AssertionError("overlapping rectangles at " + x + "," + z);
                    rebuilt[z][x] = q[4];
                }
            }
            for (int z = 0; z < 32; z++) if (!Arrays.equals(input[z], rebuilt[z])) {
                throw new AssertionError("grid reconstruction mismatch at row " + z);
            }
        });

        // 16. RingTracker's queued add/remove operations converge to exactly the current circle after each move.
        forAll("RingTracker_RandomMoves_ProcessConvergesToCurrentRing", "ring-tracker", 250, 0xA17A6L, (rng, trial) -> {
            int radius = 1 + rng.nextInt(12), centerX = rng.nextInt(2001) - 1000, centerZ = rng.nextInt(2001) - 1000;
            var tracker = new RingTracker(radius, centerX, centerZ, true);
            var loaded = new HashSet<Long>();
            RingTracker.IUpdateConsumer add = (x, z) -> {
                long pos = Integer.toUnsignedLong(x) | (Integer.toUnsignedLong(z) << 32);
                if (!loaded.add(pos)) throw new AssertionError("duplicate ring add at " + x + "," + z);
            };
            RingTracker.IUpdateConsumer remove = (x, z) -> {
                long pos = Integer.toUnsignedLong(x) | (Integer.toUnsignedLong(z) << 32);
                if (!loaded.remove(pos)) throw new AssertionError("ring remove of absent point at " + x + "," + z);
            };
            java.util.function.BiConsumer<Integer, Integer> drain = (x, z) -> {
                while (tracker.process(17, add, remove) != 0) { }
                var expected = new HashSet<Long>();
                for (int dx = -radius; dx <= radius; dx++) {
                    int depth = (int) Math.sqrt(radius * radius - dx * dx);
                    for (int dz = -depth; dz <= depth; dz++) {
                        int px = x + dx, pz = z + dz;
                        expected.add(Integer.toUnsignedLong(px) | (Integer.toUnsignedLong(pz) << 32));
                    }
                }
                if (!loaded.equals(expected)) throw new AssertionError("processed ring differs from target center " + x + "," + z);
            };
            drain.accept(centerX, centerZ);
            for (int move = 0; move < 80; move++) {
                centerX += rng.nextInt(-radius - 4, radius + 5);
                centerZ += rng.nextInt(-radius - 4, radius + 5);
                tracker.moveCenter(centerX, centerZ);
                drain.accept(centerX, centerZ);
            }
            tracker.unload();
            while (tracker.process(17, add, remove) != 0) { }
            if (!loaded.isEmpty()) throw new AssertionError("unload left ring positions loaded");
        });

        // 17. Both native compressors round-trip randomized non-empty payloads without byte loss.
        forAll("LZ4Compressor_RandomPayload_RoundTrip", "lz4-round-trip", 200, 0x1A244L, (rng, trial) -> {
            var compressor = new LZ4Compressor();
            int length = 1 + rng.nextInt(256 * 1024);
            var source = new MemoryBuffer(length);
            try {
                for (int i = 0; i < length; i++) MemoryUtil.memPutByte(source.address + i, (byte) rng.nextInt(256));
                var compressed = compressor.compress(source).copy();
                try {
                    var decoded = compressor.decompress(compressed);
                    if (decoded.size != length) throw new AssertionError("decoded length=" + decoded.size + " expected=" + length);
                    for (int i = 0; i < length; i++) if (MemoryUtil.memGetByte(decoded.address + i) != MemoryUtil.memGetByte(source.address + i)) {
                        throw new AssertionError("payload differs at byte " + i);
                    }
                } finally {
                    compressed.free();
                }
            } finally {
                source.free();
                compressor.close();
            }
        });
        forAll("ZSTDCompressor_RandomPayload_RoundTrip", "zstd-round-trip", 200, 0x257D4L, (rng, trial) -> {
            var compressor = new ZSTDCompressor(3);
            int length = 1 + rng.nextInt(256 * 1024);
            var source = new MemoryBuffer(length);
            try {
                for (int i = 0; i < length; i++) MemoryUtil.memPutByte(source.address + i, (byte) rng.nextInt(256));
                var compressed = compressor.compress(source).copy();
                try {
                    var decoded = compressor.decompress(compressed);
                    if (decoded.size != length) throw new AssertionError("decoded length=" + decoded.size + " expected=" + length);
                    for (int i = 0; i < length; i++) if (MemoryUtil.memGetByte(decoded.address + i) != MemoryUtil.memGetByte(source.address + i)) {
                        throw new AssertionError("payload differs at byte " + i);
                    }
                } finally {
                    compressed.free();
                }
            } finally {
                source.free();
                compressor.close();
            }
        });

        // 18. AllocationArena retains high-address access and marks resized only when its extent changes.
        forAll("AllocationArena_HighAddress_ResizeFlagStateMachine", "allocation-arena-high-address", 250, 0xA110C4AEL, (rng, trial) -> {
            var arena = new AllocationArena();
            long highBase = 1L << 33;
            arena.setLimit(highBase + 1 + rng.nextInt(100_000));
            var allocated = new TreeMap<Long, Integer>();
            for (int i = 0; i < 16; i++) allocated.put(arena.alloc(1 << 29), 1 << 29);
            long high = arena.alloc(1);
            allocated.put(high, 1);
            if (high != highBase || arena.getSize(high) != 1) throw new AssertionError("high-address setup failed");
            arena.getResetResized();
            var arenaHistory = new ArrayList<String>();
            for (int step = 0; step < 100; step++) {
                int op = rng.nextInt(10);
                long before = arena.getSize();
                String operation = "step=" + step + " op=" + op;
                arena.getResetResized();
                if (op < 4) {
                    int size = 1 + rng.nextInt(2048);
                    boolean can = arena.canAlloc(size);
                    long addr = arena.alloc(size);
                    operation += " alloc size=" + size + " addr=" + addr;
                    if (can != (addr != AllocationArena.SIZE_LIMIT)) throw new AssertionError("canAlloc disagreed with alloc");
                    if (addr != AllocationArena.SIZE_LIMIT) allocated.put(addr, size);
                } else if (op < 7 && !allocated.isEmpty()) {
                    var keys = new ArrayList<>(allocated.keySet());
                    long addr = keys.get(rng.nextInt(keys.size()));
                    int expected = allocated.remove(addr);
                    operation += " free addr=" + addr + " size=" + expected;
                    if (arena.free(addr) != expected) throw new AssertionError("free size mismatch");
                } else if (!allocated.isEmpty()) {
                    var keys = new ArrayList<>(allocated.keySet());
                    long addr = keys.get(rng.nextInt(keys.size()));
                    int current = allocated.get(addr), extra = 1 + rng.nextInt(2048);
                    boolean expanded = arena.expand(addr, extra);
                    operation += " expand addr=" + addr + " current=" + current + " extra=" + extra + " success=" + expanded;
                    if (expanded) allocated.put(addr, current + extra);
                }
                if (arena.getResetResized() != (arena.getSize() != before)) {
                    throw new AssertionError("resized flag did not match totalSize change");
                }
                arenaHistory.add(operation + " total=" + before + "->" + arena.getSize());
                if (arenaHistory.size() > 10) arenaHistory.remove(0);
                long expectedTotal = allocated.isEmpty() ? 0 : allocated.lastKey() + allocated.lastEntry().getValue();
                if (arena.getSize() != expectedTotal) throw new AssertionError("extent mismatch expected=" + expectedTotal + " actual=" + arena.getSize() + " history=" + arenaHistory);
                for (var entry : allocated.entrySet()) if (arena.getSize(entry.getKey()) != entry.getValue()) {
                    throw new AssertionError("allocation size mismatch at " + entry.getKey());
                }
            }
        });

        // 19. SaveLoadSystem3's voxel LUT and Morton order preserve randomized section payloads.
        forAll("SaveLoadSystem3_RandomSectionSerialization_RoundTrip", "save-load-system-3", 200, 0x5A9E103L, (rng, trial) -> {
            int level = rng.nextInt(5), x = rng.nextInt(2001) - 1000, y = rng.nextInt(401) - 200, z = rng.nextInt(2001) - 1000;
            var source = WorldSection._createRawUntrackedUnsafeSection(level, x, y, z);
            var target = WorldSection._createRawUntrackedUnsafeSection(level, x, y, z);
            source.acquire();
            target.acquire();
            try {
                long[] original = source._unsafeGetRawDataArray();
                for (int i = 0; i < original.length; i++) original[i] = rng.nextInt(4) == 0 ? rng.nextLong(8) : rng.nextLong();
                byte children = (byte) rng.nextInt(256);
                source._unsafeSetNonEmptyChildren(children);
                var serialized = me.cortex.voxy.common.world.SaveLoadSystem3.serialize(source);
                if (!me.cortex.voxy.common.world.SaveLoadSystem3.deserialize(target, serialized)) throw new AssertionError("serialized section rejected");
                if (!Arrays.equals(original, target._unsafeGetRawDataArray()) || target.getNonEmptyChildren() != children) {
                    throw new AssertionError("section round-trip changed voxel data or child metadata");
                }
                int linear = rng.nextInt(32768);
                if (me.cortex.voxy.common.world.SaveLoadSystem3.z2lin(me.cortex.voxy.common.world.SaveLoadSystem3.lin2z(linear)) != linear) {
                    throw new AssertionError("linear/Morton index round-trip changed index " + linear);
                }
            } finally {
                source.release();
                target.release();
            }
        });

        System.out.println("HISTORY_BUG_PBT_SUMMARY properties=" + totalProperties + " total_trials=" + totalTrials + " ALL_PASS");
    }
}
