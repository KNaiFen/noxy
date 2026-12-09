import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.common.util.AllocationArena;
import me.cortex.voxy.common.util.HierarchicalBitSet;
import me.cortex.voxy.common.world.other.FlatWaterSummary;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.other.Mipper;

/** Regression checks for fixed implicit-invariant violations and a documented voxel-packing contract. */
public final class ImplicitInvariantCounterexampleCheck {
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
        System.out.println("NOXY_INVARIANT_REGRESSION_SUMMARY fixed=" + fixed + " contracts=1 ALL_PASS");
    }
}
