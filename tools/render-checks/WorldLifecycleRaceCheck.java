import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.commonImpl.VoxyInstance;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.Level;

import static java.util.concurrent.TimeUnit.SECONDS;

public final class WorldLifecycleRaceCheck {
    private static final int ROUNDS = 300;
    private static final int READERS = 3;
    private static final int ACQUISITIONS_PER_ROUND = 64;

    private static final class MemoryStorage extends SectionStorage {
        int closeCount;

        @Override public int loadSection(WorldSection section) { return 1; }
        @Override public void saveSection(WorldSection section) {}
        @Override public void putIdMapping(int id, ByteBuffer data) {}
        @Override public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() { return new Int2ObjectOpenHashMap<>(); }
        @Override public void flush() {}
        @Override public void close() { this.closeCount++; }
        @Override public void iteratePositions(int level, LongConsumer action) {}
    }

    private static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void expectIllegalState(Runnable action) {
        try {
            action.run();
        } catch (IllegalStateException expected) {
            return;
        }
        throw new AssertionError("Expected IllegalStateException");
    }

    private static void checkBoundaries(VoxyInstance instance, WorldIdentifier id, Field lastActive)
            throws Exception {
        var alias = new WorldIdentifier(Level.OVERWORLD, id.biomeSeed, null);
        var original = instance.getOrCreate(id);
        check(instance.getNullable(alias) == original, "Equal identifier did not cache the same world");
        var refs = (AtomicInteger) field(WorldEngine.class, "refCount").get(original);

        original.acquireRef();
        try {
            lastActive.setLong(original, 0);
            check(!original.tryFreeIfIdle() && original.isLive() && refs.get() == 1,
                    "Idle cleanup closed a referenced world");
        } finally {
            original.releaseRef();
        }
        check(original.isLive() && !original.isWorldUsed() && refs.get() == 0,
                "Live world must return to zero references");
        expectIllegalState(original::releaseRef);
        check(refs.get() == 0, "Unbalanced release corrupted the live reference count");

        var section = original.acquire(0, 0, 0, 0);
        try {
            lastActive.setLong(original, 0);
            instance.cleanIdle();
            check(original.isLive() && original.isWorldUsed(), "Idle cleanup closed a world with a loaded section");
        } finally {
            section.release();
        }

        lastActive.setLong(original, 0);
        instance.cleanIdle();
        check(!original.isLive() && ((MemoryStorage) original.storage).closeCount == 1, "Idle world did not close");
        check(!original.tryAcquireRef() && !original.tryMarkActive() && refs.get() == Integer.MIN_VALUE,
                "Closed world accepted new activity");
        expectIllegalState(original::acquireRef);
        expectIllegalState(original::releaseRef);
        expectIllegalState(original::isWorldUsed);
        expectIllegalState(original::free);
        check(instance.getNullable(id) == null, "Idle cleanup left the old world available");

        var replacement = instance.getOrCreate(id, true);
        try {
            check(replacement != original && replacement.isLive() && replacement.isWorldUsed(),
                    "Recreation did not return a live world with a reference");
            check(instance.getNullable(alias) == replacement, "Stale weak cache hid the replacement world");
        } finally {
            replacement.releaseRef();
        }

        var standalone = new WorldEngine(new MemoryStorage());
        standalone.acquireRef();
        standalone.free();
        check(!standalone.isLive() && !standalone.tryAcquireRef() &&
                ((MemoryStorage) standalone.storage).closeCount == 1, "Explicit free did not preserve its contract");
    }

    private static int race(VoxyInstance instance, WorldIdentifier id, Field lastActive) throws Exception {
        var barrier = new CyclicBarrier(READERS + 2);
        var workers = Executors.newFixedThreadPool(READERS + 1);
        var results = new ArrayList<Future<?>>();
        int closedDuringRaces = 0;
        try {
            results.add(workers.submit(() -> {
                for (int round = 0; round < ROUNDS; round++) {
                    barrier.await(10, SECONDS);
                    instance.cleanIdle();
                    barrier.await(10, SECONDS);
                }
                return null;
            }));
            for (int reader = 0; reader < READERS; reader++) {
                results.add(workers.submit(() -> {
                    for (int round = 0; round < ROUNDS; round++) {
                        barrier.await(10, SECONDS);
                        for (int i = 0; i < ACQUISITIONS_PER_ROUND; i++) {
                            var world = instance.getOrCreate(id, true);
                            try {
                                check(world.isLive() && world.isWorldUsed(), "Acquisition returned a closed or unused world");
                            } finally {
                                world.releaseRef();
                            }
                        }
                        barrier.await(10, SECONDS);
                    }
                    return null;
                }));
            }
            for (int round = 0; round < ROUNDS; round++) {
                var world = instance.getOrCreate(id);
                lastActive.setLong(world, 0);
                barrier.await(10, SECONDS);
                barrier.await(10, SECONDS);
                if (!world.isLive()) closedDuringRaces++;
            }
            for (var result : results) result.get(10, SECONDS);
        } finally {
            workers.shutdownNow();
            check(workers.awaitTermination(10, SECONDS), "Race workers did not stop");
        }
        return closedDuringRaces;
    }

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        field(Bootstrap.class, "isBootstrapped").setBoolean(null, true);
        BuiltInRegistries.bootStrap();

        var lastActive = field(WorldEngine.class, "lastActiveTime");
        var id = new WorldIdentifier(Level.OVERWORLD, 0, null);
        var instance = new VoxyInstance() {
            @Override protected SectionStorage createStorage(WorldIdentifier identifier) { return new MemoryStorage(); }
        };
        int closedDuringRaces;
        try {
            checkBoundaries(instance, id, lastActive);
            closedDuringRaces = race(instance, id, lastActive);
        } finally {
            instance.shutdown();
        }
        check(Thread.getAllStackTraces().keySet().stream().noneMatch(t -> t.getName().equals("Active world cleaner")),
                "Active world cleaner survived instance shutdown");
        System.out.printf("WORLD_LIFECYCLE_RACE_PASS %d rounds, %d acquisitions, %d concurrent retirements%n",
                ROUNDS, ROUNDS * READERS * ACQUISITIONS_PER_ROUND, closedDuringRaces);
    }
}
