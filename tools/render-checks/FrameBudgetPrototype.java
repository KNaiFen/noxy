import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;

/** Deterministic scheduling experiment only; no renderer, GL, or production defaults. */
public final class FrameBudgetPrototype {
    // Production entry order: VD at renderOpaque HEAD, terrain in pipeline, models at tail.
    enum Kind { OBJECT, TERRAIN, MODEL }
    record Work(long nanos, long bytes) {}

    static final class Budget {
        final long timeLimit, byteLimit;
        int cursor, turn = -1, first = -1, transactions;
        long nanos, bytes;
        final boolean[] visited = new boolean[3];

        Budget(long timeLimit, long byteLimit) {
            this.timeLimit = timeLimit;
            this.byteLimit = byteLimit;
        }

        void begin(boolean[] eligible) {
            turn = first = -1;
            transactions = 0;
            nanos = bytes = 0;
            Arrays.fill(visited, false);
            for (int offset = 0; offset < 3; offset++) {
                int candidate = (cursor + offset) % 3;
                if (eligible[candidate]) { turn = candidate; break; }
            }
        }

        boolean admit(Kind kind, Work work, boolean physicalSpace) {
            int index = kind.ordinal();
            // All calls in a category share one grant, including repeated viewport entries.
            if (visited[index]) return false;
            visited[index] = true;
            if (index == turn && (work == null || !physicalSpace)) turn = -1;
            if (work == null || !physicalSpace || (turn != -1 && turn != index)) return false;
            boolean firstGrant = transactions == 0;
            // Duration is known only after execution; time is a soft start gate.
            if (!firstGrant && (nanos >= timeLimit || work.bytes > byteLimit - bytes)) return false;
            if (firstGrant) {
                first = index;
                cursor = (index + 1) % 3;
                turn = -1;
            }
            // Charge only the owned work interval, never gaps between the three callbacks.
            nanos += work.nanos;
            bytes += work.bytes;
            transactions++;
            return true;
        }
    }

    public static void main(String[] args) {
        var budget = new Budget(100, 100); // Synthetic units, deliberately NOT nanosecond measurements.
        int[] progress = new int[3], last = {-1, -1, -1};
        int maxGap = 0;
        for (int frame = 0; frame < 300; frame++) {
            budget.begin(new boolean[]{true, true, true});
            for (var kind : Kind.values()) {
                if (budget.admit(kind, new Work(101, 101), true)) {
                    int index = kind.ordinal();
                    if (last[index] >= 0) maxGap = Math.max(maxGap, frame - last[index]);
                    last[index] = frame;
                    progress[index]++;
                }
            }
            if (budget.transactions != 1 || budget.nanos != 101 || budget.bytes != 101)
                throw new AssertionError("More than one soft overrun per frame");
            for (var kind : Kind.values())
                if (budget.admit(kind, new Work(1, 1), true)) throw new AssertionError("Repeated entry reset the grant");
            if (frame < 6) System.out.println("timeline frame=" + frame + " first=" + Kind.values()[budget.first]);
        }
        if (!Arrays.equals(progress, new int[]{100, 100, 100}) || maxGap != 3)
            throw new AssertionError("Continuously eligible category starved");

        // Negative control: three independent 'first item may overrun' policies cost 303/frame.
        System.out.println("saturated frames=300 progress=" + Arrays.toString(progress)
                + " maxServiceGap=3 sharedPeak=101 independentPeak=303 totalWork=30300");

        var queues = List.of(new ArrayDeque<Work>(), new ArrayDeque<Work>(), new ArrayDeque<Work>());
        long expectedNanos = 0, expectedBytes = 0;
        for (int index = 0; index < 3; index++) for (int item = 0; item < 25; item++) {
            var work = new Work((item % 4 + 1) * 23L, (index + 1) * 31L);
            queues.get(index).add(work);
            expectedNanos += work.nanos;
            expectedBytes += work.bytes;
        }
        long actualNanos = 0, actualBytes = 0;
        int completed = 0, frames = 0;
        while (completed < 75 && frames < 100) {
            budget.begin(new boolean[]{!queues.get(0).isEmpty(), !queues.get(1).isEmpty(), !queues.get(2).isEmpty()});
            for (var kind : Kind.values()) {
                var queue = queues.get(kind.ordinal());
                if (budget.admit(kind, queue.peek(), true)) { queue.remove(); completed++; }
            }
            actualNanos += budget.nanos;
            actualBytes += budget.bytes;
            frames++;
        }
        if (completed != 75 || actualNanos != expectedNanos || actualBytes != expectedBytes)
            throw new AssertionError("Drain changed total work or lost a transaction");
        System.out.println("drain completed=" + completed + " frames=" + frames
                + " totalTime=" + actualNanos + " totalBytes=" + actualBytes);

        budget.cursor = 1;
        budget.begin(new boolean[]{true, true, true});
        if (budget.admit(Kind.OBJECT, new Work(1, 1), true)) throw new AssertionError("Stole reserved first turn");
        if (budget.admit(Kind.TERRAIN, new Work(150, 150), false)) throw new AssertionError("Soft grant bypassed capacity");
        if (!budget.admit(Kind.MODEL, new Work(150, 150), true)) throw new AssertionError("Blocked turn stalled later category");
        if (budget.cursor != 0) throw new AssertionError("Cursor did not advance from actual progress");

        budget.cursor = 0;
        budget.begin(new boolean[]{true, true, false});
        if (!budget.admit(Kind.OBJECT, new Work(20, 20), true)
                || !budget.admit(Kind.TERRAIN, new Work(80, 80), true)
                || budget.nanos != 100 || budget.bytes != 100) throw new AssertionError("Remainder not shared");
        budget.begin(new boolean[]{false, false, false});
        for (var kind : Kind.values()) if (budget.admit(kind, null, true)) throw new AssertionError("Empty work admitted");

        budget.cursor = 0;
        budget.begin(new boolean[]{true, true, true});
        if (!budget.admit(Kind.OBJECT, new Work(20, 20), true)
                || !budget.admit(Kind.TERRAIN, new Work(150, 20), true)
                || budget.admit(Kind.MODEL, new Work(1, 1), true)
                || budget.nanos != 170) throw new AssertionError("Unpredicted cost did not close shared gate");

        // A stale readiness snapshot must release its turn, without granting an earlier callback twice.
        budget.cursor = 1;
        budget.begin(new boolean[]{true, true, true});
        budget.admit(Kind.OBJECT, new Work(1, 1), true);
        if (budget.admit(Kind.TERRAIN, null, true)
                || !budget.admit(Kind.MODEL, new Work(1, 1), true)) throw new AssertionError("Stale readiness deadlock");
        System.out.println("FRAME_BUDGET_PROTOTYPE_PASS fairness, overrun, capacity, shared remainder, drain, stale readiness");
        System.out.println("NOT_MEASURED real CPU/GPU cost, integration, residency, production thresholds");
    }
}
