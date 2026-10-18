import java.util.Arrays;
import java.util.ArrayList;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;

/** Isolated ownership model. No production WorldSection, game, GL or performance claim. */
public final class UniformSectionPrototype {
    static final int VOLUME = 32768;
    static final long SKY_AIR = 15L << 56;

    record Snapshot(long uniform, long[] dense) {
        long get(int index) { return dense == null ? uniform : dense[index]; }
    }

    static final class Section {
        final long uniform;
        volatile long[] dense;
        int materializations, returns;

        // Input is exclusively owned, and this Section has not been published yet.
        Section(long[] input) {
            uniform = input[0];
            boolean same = true;
            for (long value : input) same &= value == uniform;
            if (same) returns++; // Return the actual input allocation, never a fictitious uniform array.
            else dense = input;
        }

        Section(long value) { uniform = value; }

        long get(int index) {
            long[] data = dense;
            return data == null ? uniform : data[index];
        }

        long[] writable() {
            long[] data = dense;
            if (data != null) return data;
            synchronized (this) {
                if (dense == null) {
                    data = new long[VOLUME];
                    Arrays.fill(data, uniform);
                    materializations++;
                    dense = data; // Publish only after the whole fill.
                }
                return dense;
            }
        }

        // Caller must own the existing data consistency lock, excluding voxel writers.
        Snapshot snapshot() {
            long[] data = dense;
            return new Snapshot(uniform, data == null ? null : data.clone());
        }

        // Caller has joined all readers/writers; invoke once, with no later access.
        void release() {
            if (dense != null) { returns++; dense = null; }
        }
    }

    public static void main(String[] args) throws Exception {
        long[] initial = new long[VOLUME];
        Arrays.fill(initial, SKY_AIR);
        var folded = new Section(initial);
        check(folded.dense == null && folded.returns == 1, "fold before publication returns actual input");
        var uniformSave = folded.snapshot();
        check(uniformSave.dense == null && uniformSave.get(VOLUME - 1) == SKY_AIR
                && folded.materializations == 0, "uniform save reads scalar without materializing");
        folded.release();
        check(folded.returns == 1, "uniform release returns no second array");

        initial = new long[VOLUME];
        initial[0] = SKY_AIR;
        var mixedLight = new Section(initial);
        check(mixedLight.dense == initial && mixedLight.get(0) != mixedLight.get(1),
                "zero-lit AIR and sky-lit AIR are different full encodings");
        mixedLight.release();
        check(mixedLight.returns == 1, "dense input returned exactly once");

        var unchangedDense = new Section(new long[VOLUME]);
        long[] retained = unchangedDense.writable();
        retained[0] = 1;
        retained[0] = 0;
        check(unchangedDense.dense == retained, "published dense never folds again");
        unchangedDense.release();
        check(unchangedDense.returns == 2 && unchangedDense.materializations == 1,
                "one folded input plus one materialized allocation returned");

        final int workers = 16, rounds = 64;
        try (var executor = Executors.newFixedThreadPool(workers)) {
            for (int round = 0; round < rounds; round++) {
                var section = new Section(SKY_AIR);
                var start = new CountDownLatch(1);
                var filled = new CyclicBarrier(workers);
                var tasks = new ArrayList<Callable<long[]>>();
                for (int worker = 0; worker < workers; worker++) {
                    final int slot = worker;
                    tasks.add(() -> {
                        start.await();
                        long[] data = section.writable();
                        boolean complete = true;
                        for (int i = 0; i < VOLUME; i++)
                            complete &= section.get(i) == SKY_AIR;
                        filled.await();
                        check(complete, "fully filled array visible before writes");
                        data[slot] = slot + 1L; // Distinct indices; voxel-write synchronization is not this model's job.
                        return data;
                    });
                }
                var results = new ArrayList<java.util.concurrent.Future<long[]>>();
                for (var task : tasks) results.add(executor.submit(task));
                start.countDown();
                long[] expected = results.getFirst().get();
                for (var result : results) check(result.get() == expected, "all writers receive identical array");
                for (int i = 0; i < workers; i++) check(section.get(i) == i + 1L, "first writes are not lost");
                check(section.materializations == 1, "exactly one materialization");
                section.release();
                check(section.returns == 1, "release only real materialized array");
            }

            var section = new Section(SKY_AIR);
            Object dataLock = new Object();
            var captured = new CountDownLatch(1);
            var writer = executor.submit(() -> {
                captured.await();
                synchronized (dataLock) { section.writable()[0] = 2; }
                return null;
            });
            Snapshot saved;
            synchronized (dataLock) {
                section.writable()[0] = 1;
                saved = section.snapshot();
                captured.countDown();
            }
            writer.get();
            check(saved.get(0) == 1 && section.get(0) == 2 && saved.get(1) == SKY_AIR,
                    "private dense snapshot stays stable while subsequent writer proceeds");
            section.release();
            check(saved.get(0) == 1 && section.returns == 1, "save snapshot does not borrow released array");
        }
        System.out.println("PASS full64 AIR distinction; prepublication fold; read-only snapshots; dense remains dense");
        System.out.println("PASS concurrent materialization: rounds=64 workers=16 arrays_per_round=1 lost_writes=0");
        System.out.println("PASS stable private save snapshot and actual-allocation-only release; production integration unverified");
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
