import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Finite model transaction experiment only: synthetic bytes, no GL, game hooks or production code. */
public final class ModelUploadTransactionPrototype {
    static final int ALIGNMENT = 16;
    static long align(long bytes) { return (bytes + ALIGNMENT - 1) / ALIGNMENT * ALIGNMENT; }
    record Model(int id, int stride, int index, boolean tinted) {
        long streamBytes() { return align(64) + (tinted && stride != 0 ? align(4L * stride) : 0); }
        long directBytes() { return 64 + 8184 + (tinted ? 4L * stride : 0); }
    }
    record Relocation(int biomes, List<Integer> modelIds, int colorTag) {
        Relocation { modelIds = List.copyOf(modelIds); }
        long streamBytes() { return align(4L * biomes * modelIds.size()) + modelIds.size() * align(4); }
        long directBytes() { return 4L * biomes * modelIds.size() + 8L * modelIds.size(); }
    }
    record Batch(List<Model> models, Relocation relocation) {
        Batch {
            models = List.copyOf(models);
            if (models.size() > 3) throw new IllegalArgumentException("model-prefix-limit");
        }
        long streamBytes() {
            long bytes = relocation == null ? 0 : relocation.streamBytes();
            for (Model model : models) bytes += model.streamBytes();
            return bytes;
        }
        long directBytes() {
            long bytes = relocation == null ? 0 : relocation.directBytes();
            for (Model model : models) bytes += model.directBytes();
            return bytes;
        }
    }
    static final class Ledger {
        long direct, retired;
        synchronized void reserve(long bytes) { direct += bytes; }
        synchronized void release(long bytes) {
            direct -= bytes;
            require(direct >= 0, "source released twice");
        }
    }
    static final class Owned {
        final Batch batch;
        final Ledger ledger;
        int frees;
        Owned(Batch batch, Ledger ledger) { this.batch = batch; this.ledger = ledger; ledger.reserve(batch.directBytes()); }
        void free() {
            require(++frees == 1, "owned source freed twice");
            ledger.release(batch.directBytes());
        }
    }
    static final class Stream {
        final long capacity;
        long inFlight, reserved;
        int commits;
        Stream(long capacity) { this.capacity = capacity; }
        boolean reserve(long bytes) {
            if (bytes > capacity) throw new IllegalArgumentException("transaction-exceeds-stream");
            if (bytes > capacity - inFlight - reserved) return false;
            reserved += bytes;
            return true;
        }
        void commit() { inFlight += reserved; reserved = 0; commits++; }
        void completeFence() { inFlight = 0; }
    }
    static final class Consumer {
        final Stream stream;
        final Map<Integer, Integer> gpuIndices = new HashMap<>();
        final Set<Integer> published = new HashSet<>();
        int colorTag;
        boolean failed;
        Runnable beforeCommit = () -> {};
        Consumer(Stream stream) { this.stream = stream; }
        boolean process(Owned source, boolean failBeforeCommit) {
            if (failed) throw new IllegalStateException("pipeline-generation-failed");
            if (!stream.reserve(source.batch.streamBytes())) return false;
            try {
                // Real GL writes are not rolled back. Stage here only to inspect the commit boundary.
                var candidate = new HashMap<>(gpuIndices);
                for (Model model : source.batch.models) candidate.put(model.id, model.index);
                Relocation relocation = source.batch.relocation;
                if (relocation != null)
                    for (int i = 0; i < relocation.modelIds.size(); i++) candidate.put(relocation.modelIds.get(i), i * relocation.biomes);
                for (Model model : source.batch.models)
                    require(!published.contains(model.id), "model published before commit");
                beforeCommit.run();
                if (failBeforeCommit) throw new IllegalStateException("injected-upload-failure");
                stream.commit();
                gpuIndices.clear(); gpuIndices.putAll(candidate);
                if (relocation != null) colorTag = relocation.colorTag;
                // This models the worker acknowledgement after commit, not a render-thread map write.
                for (Model model : source.batch.models) published.add(model.id);
                return true;
            } catch (IllegalStateException failure) {
                failed = true;
                // Reserved storage remains in flight until its completion event, even on failure.
                stream.commit();
                throw failure;
            } finally { source.free(); }
        }
    }
    static final class RetiredBuild {
        final Ledger ledger;
        final long reservation;
        boolean retired, finished;
        RetiredBuild(Ledger ledger, long reservation) {
            this.ledger = ledger; this.reservation = reservation; ledger.reserve(reservation);
        }
        void retire() { retired = true; ledger.retired += reservation; }
        void finishFailure() {
            require(retired && !finished, "invalid retired completion");
            finished = true;
            ledger.retired -= reservation;
            ledger.release(reservation);
        }
    }
    static void require(boolean value, String message) { if (!value) throw new AssertionError(message); }

    public static void main(String[] args) throws Exception {
        Ledger ledger = new Ledger();
        var models = new ArrayList<>(List.of(new Model(1, 2, 0, true), new Model(2, 2, 2, true)));
        var ids = new ArrayList<>(List.of(1, 2));
        Batch frozen = new Batch(models, new Relocation(3, ids, 33));
        require(frozen.streamBytes() == 224 && frozen.directBytes() == 16552, "aligned/direct formula changed");
        models.clear(); ids.clear();
        var queue = new ArrayBlockingQueue<Owned>(4);
        Owned first = new Owned(frozen, ledger);
        queue.add(first);
        require(queue.remove() == first, "FIFO prefix changed");
        CountDownLatch start = new CountDownLatch(1), done = new CountDownLatch(1);
        AtomicInteger accepted = new AtomicInteger(), rejected = new AtomicInteger();
        AtomicReference<Throwable> producerFailure = new AtomicReference<>();
        Thread producer = new Thread(() -> {
            try {
                start.await();
                for (int i = 0; i < 200; i++) {
                    Owned appended = new Owned(new Batch(List.of(new Model(100 + i, 3, 6 + i * 3, true)), null), ledger);
                    if (queue.offer(appended)) accepted.incrementAndGet();
                    else { rejected.incrementAndGet(); appended.free(); }
                }
            } catch (Throwable failure) { producerFailure.set(failure); }
            finally { done.countDown(); }
        }, "finite-model-producer");
        producer.start(); start.countDown(); done.await(); producer.join();
        if (producerFailure.get() != null) throw new AssertionError("producer failed", producerFailure.get());
        require(first.batch.models.size() == 2 && first.batch.relocation.modelIds.size() == 2
                && accepted.get() == 4 && rejected.get() == 196, "producer expanded frozen batch or queue overflowed");
        Stream stream = new Stream(1024);
        Consumer consumer = new Consumer(stream);
        stream.inFlight = 900;
        require(!consumer.process(first, false) && first.frees == 0 && consumer.published.isEmpty(), "temporary full stream consumed source");
        stream.completeFence();
        AtomicInteger commitBoundaryObserved = new AtomicInteger();
        consumer.beforeCommit = () -> {
            require(consumer.published.isEmpty() && consumer.gpuIndices.isEmpty() && consumer.colorTag == 0,
                    "observer saw intermediate old-stride metadata or relocated table");
            commitBoundaryObserved.incrementAndGet();
        };
        require(consumer.process(first, false) && first.frees == 1 && consumer.published.equals(Set.of(1, 2)), "commit did not publish exact frozen prefix");
        require(commitBoundaryObserved.get() == 1, "commit boundary was not observed");
        consumer.beforeCommit = () -> {};
        require(consumer.gpuIndices.get(1) == 0 && consumer.gpuIndices.get(2) == 3 && consumer.colorTag == 33,
                "old-stride metadata and relocation published inconsistently");
        require(!consumer.published.contains(100) && queue.size() == 4, "new-stride tail was not deferred");
        stream.completeFence();
        Owned tail = queue.remove();
        consumer.process(tail, false);
        require(consumer.gpuIndices.get(100) == 6 && consumer.colorTag == 33, "new-stride tail did not use committed table");
        while (!queue.isEmpty()) { stream.completeFence(); consumer.process(queue.remove(), false); }
        require(ledger.direct == 0, "accepted/rejected source ownership leaked");
        System.out.println("concurrency passed: frozen models=2, relocation models=2, appended accepted=4 rejected=196, temporary-space wait retained source");

        // Disabled time budget consumes a fixed entry snapshot; budgeted mode consumes one.
        for (boolean budgeted : new boolean[]{true, false}) {
            var pending = new ArrayBlockingQueue<Owned>(4);
            for (int i = 0; i < 2; i++) pending.add(new Owned(new Batch(List.of(new Model(300 + i, 0, 0, false)), null), ledger));
            List<Owned> entrySnapshot = new ArrayList<>();
            pending.drainTo(entrySnapshot, budgeted ? 1 : 4);
            pending.add(new Owned(new Batch(List.of(new Model(302, 0, 0, false)), null), ledger));
            Consumer mode = new Consumer(new Stream(1024));
            for (Owned item : entrySnapshot) { mode.stream.completeFence(); mode.process(item, false); }
            require(mode.published.size() == (budgeted ? 1 : 2) && !mode.published.contains(302), "time-budget mode chased late producer");
            while (!pending.isEmpty()) pending.remove().free();
        }
        Owned tooLarge = new Owned(new Batch(List.of(), new Relocation(200, List.of(1, 2), 44)), ledger);
        boolean oversizeRejected = false;
        try { consumer.process(tooLarge, false); }
        catch (IllegalArgumentException expected) { oversizeRejected = true; tooLarge.free(); }
        require(oversizeRejected && tooLarge.frees == 1 && stream.reserved == 0, "oversize did not fail before mutation");

        Owned failedUpload = new Owned(new Batch(List.of(new Model(999, 0, 0, false)), null), ledger);
        Consumer failing = new Consumer(new Stream(1024));
        boolean failed = false;
        try { failing.process(failedUpload, true); }
        catch (IllegalStateException expected) { failed = true; }
        require(failed && failing.failed && failing.published.isEmpty() && failedUpload.frees == 1
                && failing.stream.inFlight == 64, "partial failure published or prematurely returned stream storage");
        failing.stream.completeFence();
        RetiredBuild retired = new RetiredBuild(ledger, 500);
        retired.retire();
        require(ledger.direct == 500 && ledger.retired == 500, "retired worker reservation returned before finish");
        retired.finishFailure();
        require(ledger.direct == 0 && ledger.retired == 0, "retired failure did not return source once");
        System.out.println("transaction passed: stream=224 direct=16552, relocation atomic, post-commit mapping publication, both budget modes bounded, oversize fast rejection");
        System.out.println("failure passed: generation invalidated, no publication, stream held until fence, retired reservation=500 then zero, all sources freed once");
        System.out.println("PASS synthetic finite transactions only; actual GL atomicity, native memory, concurrent Minecraft inputs and performance are unverified");
    }
}
