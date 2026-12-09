package me.cortex.voxy.common.util;

public class HierarchicalBitSet {
    public static final int SET_FULL = -1;
    private final int limit;
    private int cnt;
    //If a bit is 1 it means all children are also set
    private long A = 0;
    private final long[] B = new long[64];
    private final long[] C = new long[64*64];
    private final long[] D = new long[64*64*64];
    //If a bit is 1 it means at least one child is set (for O(1) max-index maintenance)
    private long nonEmptyA = 0;
    private final long[] nonEmptyB = new long[64];
    private final long[] nonEmptyC = new long[64*64];
    public HierarchicalBitSet(int limit) {//Fixed size of 64^4
        if (limit < 0) {
            throw new IllegalArgumentException("Negative limit");
        }
        this.limit = limit;
        if (limit > (1<<(6*4))) {
            throw new IllegalArgumentException("Limit greater than capacity");
        }
    }

    private int endId = -1;

    public HierarchicalBitSet() {
        this(1<<(6*4));
    }

    public int allocateNext() {
        if (this.A==-1) {
            return -1;
        }
        if (this.cnt+1>this.limit) {
            return -1;//Limit reached
        }
        int idx = Long.numberOfTrailingZeros(~this.A);
        long bp = this.B[idx];
        idx = Long.numberOfTrailingZeros(~bp) + 64*idx;
        long cp = this.C[idx];
        idx = Long.numberOfTrailingZeros(~cp) + 64*idx;
        long dp = this.D[idx];
        idx =  Long.numberOfTrailingZeros(~dp) + 64*idx;
        if (idx >= this.limit) return -1;
        int ret = idx;

        //if (this.isSet(ret)) {
        //    throw new IllegalStateException();
        //}

        long oldDp = dp;
        dp |= 1L<<(idx&0x3f);
        int word = idx>>6;
        this.D[word] = dp;
        if (oldDp == 0) {
            this.markNonEmpty(word);
        }
        if (dp==-1) {
            idx >>= 6;
            cp |= 1L<<(idx&0x3f);
            this.C[idx>>6] = cp;
            if (cp==-1) {
                idx >>= 6;
                bp |= 1L<<(idx&0x3f);
                this.B[idx>>6] = bp;
                if (bp==-1) {
                    idx >>= 6;
                    this.A |= 1L<<(idx&0x3f);
                }
            }
        }
        this.cnt++;
        this.endId = Math.max(this.endId, ret);
        return ret;
    }

    private void markNonEmpty(int word) {
        int cIdx = word >> 6;
        long oldNc = this.nonEmptyC[cIdx];
        this.nonEmptyC[cIdx] = oldNc | (1L << (word & 0x3f));
        if (oldNc == 0) {
            int bIdx = cIdx >> 6;
            long oldNb = this.nonEmptyB[bIdx];
            this.nonEmptyB[bIdx] = oldNb | (1L << (cIdx & 0x3f));
            if (oldNb == 0) {
                this.nonEmptyA |= 1L << (bIdx & 0x3f);
            }
        }
    }

    private void clearNonEmpty(int word) {
        int cIdx = word >> 6;
        long newNc = this.nonEmptyC[cIdx] & ~(1L << (word & 0x3f));
        this.nonEmptyC[cIdx] = newNc;
        if (newNc == 0) {
            int bIdx = cIdx >> 6;
            long newNb = this.nonEmptyB[bIdx] & ~(1L << (cIdx & 0x3f));
            this.nonEmptyB[bIdx] = newNb;
            if (newNb == 0) {
                this.nonEmptyA &= ~(1L << (bIdx & 0x3f));
            }
        }
    }

    private int findMaxSet() {
        long a = this.nonEmptyA;
        if (a == 0) {
            return -1;
        }
        int bIdx = 63 - Long.numberOfLeadingZeros(a);
        int cIdx = (bIdx << 6) | (63 - Long.numberOfLeadingZeros(this.nonEmptyB[bIdx]));
        int dIdx = (cIdx << 6) | (63 - Long.numberOfLeadingZeros(this.nonEmptyC[cIdx]));
        return (dIdx << 6) | (63 - Long.numberOfLeadingZeros(this.D[dIdx]));
    }

    private void set(int idx) {
        //if (this.isSet(idx)) {
        //    throw new IllegalStateException();
        //}

        this.endId = Math.max(this.endId, idx);
        int word = idx>>6;
        long oldDp = this.D[word];
        long dp = oldDp | (1L<<(idx&0x3f));
        this.D[word] = dp;
        if (oldDp == 0) {
            this.markNonEmpty(word);
        }
        if (dp==-1) {
            idx >>= 6;
            long cp = (this.C[idx>>6] |= 1L<<(idx&0x3f));
            if (cp==-1) {
                idx >>= 6;
                long bp = this.B[idx>>6] |= 1L<<(idx&0x3f);
                if (bp==-1) {
                    idx >>= 6;
                    this.A |= 1L<<(idx&0x3f);
                }
            }
        }
        this.cnt++;
    }

    //Returns the next free index from idx
    private int findNextFree(int idx) {
        while (idx >= 0 && idx < this.limit) {
            int pos = Long.numberOfTrailingZeros(~this.A & -(1L << (idx >> 18)));
            if (pos == 64) return -1;
            idx = Math.max(pos << 18, idx);
            if (idx >= this.limit) return -1;

            pos = Long.numberOfTrailingZeros(~this.B[idx >> 18] & -(1L << ((idx >> 12) & 63)));
            idx = Math.max(((idx >> 18) << 18) + (pos << 12), idx);
            if (pos == 64) continue;
            if (idx >= this.limit) return -1;

            pos = Long.numberOfTrailingZeros(~this.C[idx >> 12] & -(1L << ((idx >> 6) & 63)));
            idx = Math.max(((idx >> 12) << 12) + (pos << 6), idx);
            if (pos == 64) continue;
            if (idx >= this.limit) return -1;

            pos = Long.numberOfTrailingZeros(~this.D[idx >> 6] & -(1L << (idx & 63)));
            idx = Math.max(((idx >> 6) << 6) + pos, idx);
            if (pos != 64) return idx < this.limit ? idx : -1;
        }
        return -1;
    }

    private int findConsecutive(int count) {
        if (count <= 0 || count > 64) throw new IllegalArgumentException("Invalid count: " + count);
        if (this.cnt + count > this.limit) return -2;
        long chkMsk = count == 64 ? -1L : (1L << count) - 1;
        for (int i = this.findNextFree(0); i >= 0 && i + count <= this.limit;) {
            int word = i >> 6;
            int shift = i & 63;
            long occupied = this.D[word] >>> shift;
            // i + count <= limit also guarantees the next word exists here.
            if (64 - shift < count) {
                occupied |= this.D[word + 1] << (64 - shift);
            }
            occupied &= chkMsk;
            if (occupied == 0) return i;
            i = this.findNextFree(i + Long.numberOfTrailingZeros(occupied) + 1);
        }
        return -2;
    }

    public boolean canAllocateConsecutive(int count) {
        return this.findConsecutive(count) >= 0;
    }

    public int allocateNextConsecutiveCounted(int count) {
        int start = this.findConsecutive(count);
        if (start >= 0) {
            for (int i = 0; i < count; i++) this.set(start + i);
        }
        return start;
    }


    public boolean free(int idx) {
        int word = idx>>6;
        long v = this.D[word];
        boolean wasSet = (v&(1L<<(idx&0x3f)))!=0;
        this.cnt -= wasSet?1:0;

        long newD = v&~(1L<<(idx&0x3f));
        this.D[word] = newD;
        if (wasSet && newD == 0) {
            this.clearNonEmpty(word);
        }

        if (wasSet && idx == this.endId) {
            if (newD != 0) {
                this.endId = (word << 6) | (63 - Long.numberOfLeadingZeros(newD));
            } else {
                this.endId = this.findMaxSet();
            }
        }

        idx >>= 6;
        this.C[idx>>6] &= ~(1L<<(idx&0x3f));
        idx >>= 6;
        this.B[idx>>6] &= ~(1L<<(idx&0x3f));
        idx >>= 6;
        this.A &= ~(1L<<(idx&0x3f));

        return wasSet;
    }

    public int getCount() {
        return this.cnt;
    }
    public int getLimit() {
        return this.limit;
    }

    public boolean isSet(int idx) {
        return (this.D[idx>>6]&(1L<<(idx&0x3f)))!=0;
    }


    public int getMaxIndex() {
        return this.endId;
    }
}
