package me.cortex.voxy.common.util;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;

import java.util.Random;

public class HierarchicalBitSet {
    public static final int SET_FULL = -1;
    private final int limit;
    private int cnt;
    //If a bit is 1 it means all children are also set
    private long A = 0;
    private final long[] B = new long[64];
    private final long[] C = new long[64*64];
    private final long[] D = new long[64*64*64];
    public HierarchicalBitSet(int limit) {//Fixed size of 64^4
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

        dp |= 1L<<(idx&0x3f);
        this.D[idx>>6] = dp;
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

    private void set(int idx) {
        //if (this.isSet(idx)) {
        //    throw new IllegalStateException();
        //}

        this.endId = Math.max(this.endId, idx);
        long dp = this.D[idx>>6] |= 1L<<(idx&0x3f);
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
        long v = this.D[idx>>6];
        boolean wasSet = (v&(1L<<(idx&0x3f)))!=0;
        this.cnt -= wasSet?1:0;

        if (wasSet && idx == this.endId) {
            //Need to go back until we find the endIdx bit
            for (this.endId--; this.endId>=0 && !this.isSet(this.endId); this.endId--);
            //this.endId++;
        }

        this.D[idx>>6] = v&~(1L<<(idx&0x3f));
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


    public static void main3(String[] args)  {
        var h = new HierarchicalBitSet(1<<19);
        for (int i = 0; i < 1<<19; i++) {
            if (h.allocateNext() != i) {
                throw new IllegalStateException("At:" + i);
            }
            if (h.endId != i) {
                throw new IllegalStateException();
            }
        }
        for (int i = 0; i < 1<<18; i++) {
            if (!h.free(i)) {
                throw new IllegalStateException();
            }
        }
        for (int i = (1<<19)-1; i != (1<<18)-1; i--) {
            if (h.endId != i) {
                throw new IllegalStateException();
            }
            if (!h.free(i)) {
                throw new IllegalStateException();
            }
        }
        if (h.endId != -1) {
            throw new IllegalStateException();
        }
    }

    public static void main2(String[] args) {
        var h = new HierarchicalBitSet();
        for (int i = 0; i < 64*32; i++) {
            h.set(i);
        }
        h.set(0);
        {
            int i = 0;
            while (i<64*32) {
                int j = h.findNextFree(i);
                if (h.isSet(j)) {
                    throw new IllegalStateException();
                }
                for (int k = i; k < j; k++) {
                    if (!h.isSet(k)) {
                        throw new IllegalStateException();
                    }
                }
                i = j + 1;
            }
        }
        var r = new Random(0);
        for (int i = 0; i < 500; i++) {
            h.free(r.nextInt(64*32));
        }

        h.allocateNextConsecutiveCounted(10);
    }


    public static void main(String[] args) {
        for (int i = 0; i < 100; i++) {
            var r = new Random(i*12345L);
            var h = new HierarchicalBitSet();
            IntSet set = new IntOpenHashSet(10000);
            for (int j = 0; j < 100_000; j++) {
                int q = h.allocateNext();
                if (q != j || !set.add(q)) {
                    throw new IllegalStateException();
                }
            }
            for (int j = 0; j < 100_000; j++) {
                int op = r.nextInt(5);
                int extra = r.nextInt(8)+1;
                if (op == 0) {
                    int v = h.allocateNext();
                    if (v < 0) {
                        throw new IllegalStateException();
                    }
                    if (!set.add(v)) {
                        throw new IllegalStateException();
                    }
                } else if (op == 1) {
                    int base = h.allocateNextConsecutiveCounted(extra);
                    if (base < 0) {
                        throw new IllegalStateException();
                    }
                    for (int q = 0; q < extra; q++) {
                        if (!set.add(q+base)) {
                            throw new IllegalStateException();
                        }
                    }
                } else if (op < 5 && !set.isEmpty()) {
                    int rr = r.nextInt(set.size());
                    var s = set.iterator();
                    if (rr != 0) {
                        s.skip(rr);
                    }

                    int q = s.nextInt();
                    s.remove();

                    if (!h.free(q)) {
                        throw new IllegalStateException();
                    }
                }
            }
        }
    }
}
