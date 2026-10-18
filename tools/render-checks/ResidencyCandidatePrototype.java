import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;

/** Synthetic residency/capacity experiment only; no GL, worker, renderer or production defaults. */
public final class ResidencyCandidatePrototype {
    enum Kind { TRAIN, TRACK }
    static final class Ledger {
        int heap, gpu, direct, peakHeap, peakGpu, peakDirect;
        long capacityGeneration;
        void check() {
            if (heap < 0 || heap > 64 || gpu < 0 || gpu > 20 || direct < 0 || direct > 4)
                throw new AssertionError("capacity exceeded " + heap + "/" + gpu + "/" + direct);
            peakHeap = Math.max(peakHeap, heap);
            peakGpu = Math.max(peakGpu, gpu);
            peakDirect = Math.max(peakDirect, direct);
        }
        void release(int heapBytes, int gpuBytes) {
            heap -= heapBytes; gpu -= gpuBytes;
            if (heapBytes != 0 || gpuBytes != 0) capacityGeneration++;
            check();
        }
    }
    static final class Asset {
        final Kind kind;
        final String name;
        final double center, radius, benefit;
        int size, resident, downloads = 1, attempts, demand = 1;
        long waitingSince, failedGeneration = -1;
        int failedDemand;
        boolean visible, needed = true;
        String waiting;
        Job job;
        Asset(Kind kind, String name, int size, double center, double radius, double benefit, boolean visible) {
            this.kind = kind; this.name = name; this.size = size;
            this.center = center; this.radius = radius; this.benefit = benefit; this.visible = visible;
        }
        double distance() { return Math.max(0, Math.abs(center) - radius); }
        double score(long tick) { return benefit / (1 + distance()) + (tick - waitingSince); }
    }
    static final class Job {
        final Asset asset;
        final int bytes;
        int buildSteps = 2, uploaded;
        boolean retired;
        Job(Asset asset) { this.asset = asset; this.bytes = asset.size; }
    }
    static final class Scene {
        final List<Asset> assets = new ArrayList<>();
        final List<Job> jobs = new ArrayList<>();
        final EnumMap<Kind, Ledger> ledgers = new EnumMap<>(Kind.class);
        int cursor, reclaimCursor, maxScanned, maxReclaimScanned;
        long tick;
        Scene() { for (Kind kind : Kind.values()) ledgers.put(kind, new Ledger()); }
        Asset add(Asset asset) {
            Ledger ledger = ledgers.get(asset.kind);
            if (ledger.heap == 64) throw new IllegalStateException("description-capacity");
            assets.add(asset); ledger.heap++; ledger.check();
            asset.waitingSince = tick;
            return asset;
        }
        boolean attempt(Asset asset) {
            Ledger ledger = ledgers.get(asset.kind);
            if (asset.failedGeneration == ledger.capacityGeneration && asset.failedDemand == asset.demand) return false;
            asset.attempts++;
            if (ledger.heap + 24 > 64 || ledger.gpu + asset.size > 20) {
                asset.waiting = ledger.heap + 24 > 64 ? "heap-capacity" : "gpu-capacity";
                asset.failedGeneration = ledger.capacityGeneration; asset.failedDemand = asset.demand;
                return false;
            }
            ledger.heap += 24; ledger.gpu += asset.size; ledger.check();
            asset.waiting = null;
            asset.job = new Job(asset); jobs.add(asset.job);
            return true;
        }
        boolean schedule() {
            var window = new ArrayList<Asset>(3);
            int scanned = Math.min(3, assets.size());
            for (int i = 0; i < scanned; i++) {
                Asset asset = assets.get(cursor++ % assets.size());
                if (asset.needed && asset.job == null && asset.resident == 0) window.add(asset);
            }
            maxScanned = Math.max(maxScanned, scanned);
            // At most three candidates: select in place, never sort the complete scene.
            while (!window.isEmpty()) {
                Asset best = window.get(0);
                for (Asset asset : window)
                    if ((asset.visible && !best.visible) || (asset.visible == best.visible && asset.score(tick) > best.score(tick))) best = asset;
                window.remove(best);
                if (attempt(best)) return true;
            }
            return false;
        }
        Asset reclaim(Kind pressuredKind) {
            Asset victim = null;
            int scanned = Math.min(3, assets.size());
            for (int i = 0; i < scanned; i++) {
                Asset asset = assets.get(reclaimCursor++ % assets.size());
                if (asset.kind == pressuredKind && !asset.visible && asset.resident != 0 && asset.job == null
                        && (victim == null || asset.benefit / (1 + asset.distance()) < victim.benefit / (1 + victim.distance()))) victim = asset;
            }
            maxReclaimScanned = Math.max(maxReclaimScanned, scanned);
            if (victim != null) {
                ledgers.get(victim.kind).release(0, victim.resident);
                victim.resident = 0; victim.waitingSince = tick;
            }
            return victim;
        }
        void cancel(Asset asset) {
            asset.needed = false; asset.demand++;
            if (asset.job != null) {
                asset.job.retired = true;
                asset.job = null;
            }
        }
        void progress() {
            tick++;
            if (jobs.isEmpty()) return;
            Job job = jobs.get(0); // One simulated worker, finite owner upload steps afterwards.
            Ledger ledger = ledgers.get(job.asset.kind);
            if (job.buildSteps != 0) { job.buildSteps--; return; }
            if (job.retired) {
                ledger.release(24, job.bytes);
                jobs.remove(0);
                return;
            }
            int part = Math.min(4, job.bytes - job.uploaded);
            ledger.direct += part; ledger.check();
            job.uploaded += part;
            ledger.direct -= part;
            if (job.uploaded == job.bytes) {
                // Candidate and compatible old mesh overlap until this exact publication.
                ledger.release(24, job.asset.resident);
                job.asset.resident = job.bytes;
                job.asset.job = null;
                jobs.remove(0);
            }
            ledger.check();
        }
        int drain() {
            int bound = 0;
            for (Job job : jobs) bound += job.buildSteps + (job.retired ? 1 : (job.bytes - job.uploaded + 3) / 4);
            int elapsed = 0;
            while (!jobs.isEmpty() && elapsed <= bound) { progress(); elapsed++; }
            require(jobs.isEmpty() && elapsed <= bound, "finite admitted work failed to drain");
            return elapsed;
        }
    }
    static void require(boolean value, String message) { if (!value) throw new AssertionError(message); }
    static Asset asset(Kind kind, String name, int size, double center, double radius, double benefit, boolean visible) {
        return new Asset(kind, name, size, center, radius, benefit, visible);
    }
    public static void main(String[] args) {
        Scene order = new Scene();
        Asset point = order.add(asset(Kind.TRAIN, "point", 4, 10, 0, 10, true));
        Asset longTrain = order.add(asset(Kind.TRAIN, "long", 4, 100, 99, 10, true));
        require(order.schedule() && longTrain.job != null && point.job == null, "origin distance misordered long train");
        require(10.0 / (1 + Math.abs(point.center)) > 10.0 / (1 + Math.abs(longTrain.center)), "origin negative control invalid");
        order.drain();

        Scene priority = new Scene();
        Asset invisible = priority.add(asset(Kind.TRACK, "invisible", 4, 0, 0, 1000, false));
        Asset visible = priority.add(asset(Kind.TRACK, "visible", 4, 100, 0, 1, true));
        require(priority.schedule() && visible.job != null && invisible.job == null, "visible priority was lost");
        priority.drain();
        Scene aging = new Scene();
        Asset young = aging.add(asset(Kind.TRAIN, "young", 4, 0, 0, 10, true));
        Asset old = aging.add(asset(Kind.TRAIN, "old", 4, 10, 0, 1, true));
        aging.tick = 20; young.waitingSince = 20;
        require(aging.schedule() && old.job != null, "waiting age did not improve same-priority progress");
        aging.drain();
        Scene reclaimOrder = new Scene();
        Asset nearer = reclaimOrder.add(asset(Kind.TRACK, "nearer", 4, 10, 0, 10, false));
        Asset farther = reclaimOrder.add(asset(Kind.TRACK, "farther", 4, 100, 0, 10, false));
        Asset protectedVisible = reclaimOrder.add(asset(Kind.TRACK, "visible", 4, 1000, 0, 1, true));
        for (Asset asset : reclaimOrder.assets) { reclaimOrder.attempt(asset); reclaimOrder.drain(); }
        require(reclaimOrder.reclaim(Kind.TRAIN) == null, "pressure in one category evicted another category");
        require(reclaimOrder.reclaim(Kind.TRACK) == farther && nearer.resident == 4 && protectedVisible.resident == 4,
                "reclaimer ignored lowest benefit or visibility");

        Scene overlap = new Scene();
        Asset updating = overlap.add(asset(Kind.TRAIN, "updating", 12, 1, 0, 1, true));
        require(overlap.attempt(updating), "initial admit"); overlap.drain();
        updating.size = 12; updating.demand++;
        require(!overlap.attempt(updating) && overlap.ledgers.get(Kind.TRAIN).gpu == 12, "old/new overlap escaped cap");
        updating.size = 8; updating.demand++;
        require(overlap.attempt(updating) && overlap.ledgers.get(Kind.TRAIN).gpu == 20 && updating.resident == 12, "old released before candidate ready");
        int replacementSteps = overlap.drain();
        require(updating.resident == 8 && overlap.ledgers.get(Kind.TRAIN).gpu == 8, "replacement did not release old mesh once");
        Asset retiring = overlap.add(asset(Kind.TRAIN, "retiring", 8, 10, 0, 1, false));
        overlap.attempt(retiring); overlap.cancel(retiring);
        require(overlap.ledgers.get(Kind.TRAIN).heap == 26 && overlap.ledgers.get(Kind.TRAIN).gpu == 16, "retired reservation returned early");
        int retiredSteps = overlap.drain();
        require(overlap.ledgers.get(Kind.TRAIN).heap == 2 && overlap.ledgers.get(Kind.TRAIN).gpu == 8, "retired reservation leaked");

        Scene bounded = new Scene();
        Asset huge = bounded.add(asset(Kind.TRAIN, "huge", 21, 0, 0, 100, true));
        Asset small = bounded.add(asset(Kind.TRAIN, "small", 4, 1, 0, 1, true));
        require(bounded.schedule() && small.job != null && huge.attempts == 1, "large rejection blocked later small item");
        for (int i = 0; i < 9; i++) bounded.schedule();
        require(huge.attempts == 1, "unchanged capacity/demand retried large item");
        huge.demand++;
        bounded.schedule();
        require(huge.attempts == 2, "changed demand did not allow one retry");
        bounded.drain();
        bounded.schedule();
        require(huge.attempts == 3, "actual capacity release did not permit retry");
        for (int i = 0; i < 9; i++) bounded.schedule();
        require(huge.attempts == 3, "same capacity generation retried again");
        small.visible = false;
        require(bounded.reclaim(Kind.TRAIN) == small && small.resident == 0 && bounded.ledgers.get(Kind.TRAIN).heap == 2, "sleep did not retain only bounded descriptions");
        small.visible = true; small.demand++;
        require(bounded.schedule() && small.job != null, "sleeping source did not restore");
        bounded.drain();
        require(small.downloads == 1 && small.resident == 4, "restore downloaded same source again");
        for (int i = 0; i < 8; i++) bounded.add(asset(Kind.TRACK, "extra" + i, 4, i, 0, 1, true));
        for (int i = 0; i < 12; i++) bounded.schedule();
        require(bounded.ledgers.get(Kind.TRACK).heap == 56 && bounded.ledgers.get(Kind.TRACK).gpu == 8,
                "heap cap failed to stop third task while GPU capacity remained");
        require(huge.waiting.equals("gpu-capacity") && bounded.assets.stream().anyMatch(a -> "heap-capacity".equals(a.waiting)),
                "waiting reason not observable");
        require(bounded.maxScanned == 3 && bounded.maxReclaimScanned <= 3, "candidate scan scaled with complete scene");
        int drainSteps = bounded.drain();
        Ledger trains = bounded.ledgers.get(Kind.TRAIN), tracks = bounded.ledgers.get(Kind.TRACK);
        require(trains.peakGpu <= 20 && tracks.peakGpu <= 20 && trains.gpu == 4 && tracks.gpu > 0, "category capacity was mixed");
        System.out.println("ordering passed: nearest envelope, visible priority, age improvement, max candidate scan=" + bounded.maxScanned);
        System.out.println("lifetime passed: old/new peak=" + overlap.ledgers.get(Kind.TRAIN).peakGpu + ", replacement drain=" + replacementSteps + ", retired drain=" + retiredSteps);
        System.out.println("admission passed: large attempts=3 before later capacity changes, small restored downloads=" + small.downloads + ", admitted stop drain=" + drainSteps);
        System.out.println("ledger peaks train=" + trains.peakHeap + "/" + trains.peakGpu + "/" + trains.peakDirect
                + " track=" + tracks.peakHeap + "/" + tracks.peakGpu + "/" + tracks.peakDirect + " (heap/GPU/direct synthetic units)");
        System.out.println("PASS synthetic residency only; real capacity, GPU release, worker timing and visual recovery are unverified");
    }
}
