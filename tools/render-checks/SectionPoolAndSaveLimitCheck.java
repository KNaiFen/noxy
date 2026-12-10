import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.service.SectionSavingService;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class SectionPoolAndSaveLimitCheck {
    public static void main(String[] args) throws Exception {
        var reuseSize = WorldSection.class.getDeclaredMethod("computeReuseCacheSize", long.class);
        var ingestSize = SectionSavingService.class.getDeclaredMethod("computeIngestSoftLimit", long.class);
        reuseSize.setAccessible(true);
        ingestSize.setAccessible(true);
        long lowBoundary = 3896L << 20;
        long highBoundary = 6L << 30;
        for (long[] tier : new long[][] {
                {lowBoundary - 1, 64, 512}, {lowBoundary, 128, 800},
                {highBoundary - 1, 128, 800}, {highBoundary, 256, 1200}, {8L << 30, 256, 1200}
        }) {
            check((int) reuseSize.invoke(null, tier[0]) == tier[1], "Wrong array pool size at " + tier[0]);
            check((int) ingestSize.invoke(null, tier[0]) == tier[2], "Wrong ingest limit at " + tier[0]);
        }

        int poolLimit = field(WorldSection.class, "ARRAY_REUSE_CACHE_SIZE").getInt(null);
        int ingestLimit = field(SectionSavingService.class, "INGEST_SOFT_LIMIT").getInt(null);
        long heapMiB = Runtime.getRuntime().maxMemory() >> 20;
        check(poolLimit == Integer.parseInt(args[0]) && ingestLimit == Integer.parseInt(args[1]),
                "Wrong runtime limits at " + heapMiB + " MiB: " + poolLimit + "/" + ingestLimit);

        int sectionsReleased = checkPool(poolLimit);
        checkIngest(ingestLimit);
        System.out.printf("SECTION_POOL_AND_SAVE_LIMIT_PASS heapMiB=%d pool=%d ingest=%d released=%d%n",
                heapMiB, poolLimit, ingestLimit, sectionsReleased);
    }

    private static int checkPool(int limit) throws Exception {
        var arrays = (ConcurrentLinkedDeque<?>) field(WorldSection.class, "ARRAY_REUSE_CACHE").get(null);
        var count = (AtomicInteger) field(WorldSection.class, "ARRAY_REUSE_CACHE_COUNT").get(null);
        int threads = 16, rounds = 32, batchSize = limit / threads + 4;
        var readyToRelease = new CyclicBarrier(threads);
        var jobs = new ArrayList<Future<?>>();
        try (var workers = Executors.newFixedThreadPool(threads)) {
            for (int worker = 0; worker < threads; worker++) {
                jobs.add(workers.submit(() -> {
                    var sections = new WorldSection[batchSize];
                    for (int round = 0; round < rounds; round++) {
                        for (int i = 0; i < sections.length; i++) {
                            sections[i] = WorldSection._createRawUntrackedUnsafeSection(0, i, 0, 0);
                            sections[i].acquire();
                            checkCount(count, limit);
                        }
                        // Each round holds more arrays than the pool can accept. Faster workers can
                        // start borrowing again while others are still returning arrays.
                        readyToRelease.await(10, TimeUnit.SECONDS);
                        for (var section : sections) {
                            section.release();
                            check(section._unsafeGetRawDataArray() == null, "Released section still owns its array");
                            checkCount(count, limit);
                        }
                    }
                    return null;
                }));
            }
            for (var job : jobs) job.get(20, TimeUnit.SECONDS);
        }
        check(arrays.size() == count.get() && count.get() == limit, "Pool and count must agree at capacity");
        return threads * rounds * batchSize;
    }

    private static void checkIngest(int limit) throws Exception {
        var manager = new ServiceManager(i -> {});
        var saving = new SectionSavingService(manager);
        try {
            var outstanding = (AtomicInteger) field(SectionSavingService.class, "outstanding").get(saving);
            var failure = field(SectionSavingService.class, "storageFailure");
            outstanding.set(limit - 1);
            check(saving.canAcceptIngest(), "Ingest paused below the limit");
            check(saving.canAcceptFinalIngest(), "Final ingest paused below the limit");
            outstanding.set(limit);
            check(!saving.canAcceptIngest(), "Ingest accepted at the limit");
            if (limit < 1200) {
                check(saving.canAcceptFinalIngest(), "Final unload ingest dropped in low/mid-heap soft-limit band");
                outstanding.set(1199);
                check(saving.canAcceptFinalIngest(), "Final unload ingest paused below 1200 ceiling");
            }
            outstanding.set(1200);
            check(!saving.canAcceptFinalIngest(), "Final unload ingest accepted at 1200 ceiling");
            outstanding.set(0);
            failure.set(saving, new IllegalStateException("expected storage failure"));
            check(!saving.canAcceptIngest(), "Ingest accepted with a storage failure");
            check(!saving.canAcceptFinalIngest(), "Final ingest accepted with a storage failure");
            failure.set(saving, null);
            check(saving.canAcceptIngest(), "Ingest did not resume after recovery");
            check(saving.canAcceptFinalIngest(), "Final ingest did not resume after recovery");
        } finally {
            saving.shutdown();
            manager.shutdown();
        }
    }

    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void checkCount(AtomicInteger count, int limit) {
        int current = count.get();
        if (current < 0 || current > limit) throw new AssertionError("Pool count out of bounds: " + current);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
