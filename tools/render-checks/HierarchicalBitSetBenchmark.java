import java.lang.reflect.Method;
import java.util.Arrays;
import me.cortex.voxy.common.util.HierarchicalBitSet;

/**
 * Same-JVM Before/After microbenchmark for HierarchicalBitSet.free(endId)
 * comparing the original O(N) bit-by-bit scan against the O(1) non-empty hierarchy.
 */
public final class HierarchicalBitSetBenchmark {
    /** Exact copy of the pre-optimization HierarchicalBitSet for A/B comparison. */
    private static final class LegacyBitSet {
        private final int limit;
        private int cnt;
        private long A = 0;
        private final long[] B = new long[64];
        private final long[] C = new long[64 * 64];
        private final long[] D = new long[64 * 64 * 64];
        private int endId = -1;

        LegacyBitSet(int limit) {
            this.limit = limit;
        }

        void set(int idx) {
            this.endId = Math.max(this.endId, idx);
            long dp = this.D[idx >> 6] |= 1L << (idx & 0x3f);
            if (dp == -1) {
                idx >>= 6;
                long cp = (this.C[idx >> 6] |= 1L << (idx & 0x3f));
                if (cp == -1) {
                    idx >>= 6;
                    long bp = this.B[idx >> 6] |= 1L << (idx & 0x3f);
                    if (bp == -1) {
                        idx >>= 6;
                        this.A |= 1L << (idx & 0x3f);
                    }
                }
            }
            this.cnt++;
        }

        boolean isSet(int idx) {
            return (this.D[idx >> 6] & (1L << (idx & 0x3f))) != 0;
        }

        boolean free(int idx) {
            long v = this.D[idx >> 6];
            boolean wasSet = (v & (1L << (idx & 0x3f))) != 0;
            this.cnt -= wasSet ? 1 : 0;
            if (wasSet && idx == this.endId) {
                for (this.endId--; this.endId >= 0 && !this.isSet(this.endId); this.endId--);
            }
            this.D[idx >> 6] = v & ~(1L << (idx & 0x3f));
            idx >>= 6;
            this.C[idx >> 6] &= ~(1L << (idx & 0x3f));
            idx >>= 6;
            this.B[idx >> 6] &= ~(1L << (idx & 0x3f));
            idx >>= 6;
            this.A &= ~(1L << (idx & 0x3f));
            return wasSet;
        }

        int getMaxIndex() {
            return this.endId;
        }
    }

    private static Method setMethod() throws Exception {
        Method m = HierarchicalBitSet.class.getDeclaredMethod("set", int.class);
        m.setAccessible(true);
        return m;
    }

    private static void benchSparse(String name, int gap, int ops, Method setFn) throws Exception {
        var legacy = new LegacyBitSet(1 << 24);
        var opt = new HierarchicalBitSet(1 << 24);
        legacy.set(0);
        setFn.invoke(opt, 0);

        // Warmup
        for (int i = 0; i < 10; i++) {
            legacy.set(gap);
            legacy.free(gap);
            setFn.invoke(opt, gap);
            opt.free(gap);
        }

        long[] legacyTimes = new long[5];
        long[] optTimes = new long[5];
        long checksumLegacy = 0;
        long checksumOpt = 0;

        for (int round = 0; round < 5; round++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < ops; i++) {
                legacy.set(gap);
                legacy.free(gap);
                checksumLegacy += legacy.getMaxIndex();
            }
            legacyTimes[round] = System.nanoTime() - t0;

            long t1 = System.nanoTime();
            for (int i = 0; i < ops; i++) {
                setFn.invoke(opt, gap);
                opt.free(gap);
                checksumOpt += opt.getMaxIndex();
            }
            optTimes[round] = System.nanoTime() - t1;
        }

        if (checksumLegacy != checksumOpt || legacy.getMaxIndex() != opt.getMaxIndex()) {
            throw new AssertionError("Result mismatch on " + name);
        }
        Arrays.sort(legacyTimes);
        Arrays.sort(optTimes);
        double legacyNs = (double) legacyTimes[2] / ops;
        double optNs = (double) optTimes[2] / ops;
        double speedup = legacyNs / Math.max(1.0, optNs);
        System.out.printf("BENCH_PASS scene=%s gap=%d ops=%d legacy_ns=%.1f opt_ns=%.1f speedup=%.1fx checksum=%d%n",
                name, gap, ops, legacyNs, optNs, speedup, checksumOpt);
    }

    private static void benchDenseReverseFree(int count, int rounds) {
        var legacy = new LegacyBitSet(1 << 20);
        var opt = new HierarchicalBitSet(1 << 20);

        for (int w = 0; w < 3; w++) {
            for (int i = 0; i < count; i++) { legacy.set(i); opt.allocateNext(); }
            for (int i = count - 1; i >= 0; i--) { legacy.free(i); opt.free(i); }
        }

        long[] legacyTimes = new long[rounds];
        long[] optTimes = new long[rounds];
        long sumL = 0, sumO = 0;

        for (int r = 0; r < rounds; r++) {
            for (int i = 0; i < count; i++) legacy.set(i);
            long t0 = System.nanoTime();
            for (int i = count - 1; i >= 0; i--) {
                legacy.free(i);
                sumL += legacy.getMaxIndex();
            }
            legacyTimes[r] = System.nanoTime() - t0;

            for (int i = 0; i < count; i++) opt.allocateNext();
            long t1 = System.nanoTime();
            for (int i = count - 1; i >= 0; i--) {
                opt.free(i);
                sumO += opt.getMaxIndex();
            }
            optTimes[r] = System.nanoTime() - t1;
        }

        if (sumL != sumO || legacy.getMaxIndex() != opt.getMaxIndex()) {
            throw new AssertionError("Dense reverse free mismatch");
        }
        Arrays.sort(legacyTimes);
        Arrays.sort(optTimes);
        double legacyMs = legacyTimes[rounds / 2] / 1e6;
        double optMs = optTimes[rounds / 2] / 1e6;
        double speedup = (double) legacyTimes[rounds / 2] / Math.max(1L, optTimes[rounds / 2]);
        System.out.printf("BENCH_PASS scene=dense_reverse_free count=%d legacy_ms=%.3f opt_ms=%.3f speedup=%.2fx checksum=%d%n",
                count, legacyMs, optMs, speedup, sumO);
    }

    public static void main(String[] args) throws Exception {
        Method setFn = setMethod();
        benchSparse("sparse_64k", 65_536, 200, setFn);
        benchSparse("sparse_1m", 1_000_000, 40, setFn);
        benchSparse("sparse_16m", 16_000_000, 10, setFn);
        benchDenseReverseFree(100_000, 5);
    }
}
