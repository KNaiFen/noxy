package me.cortex.voxy.client.core.rendering.util;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlFence;
import me.cortex.voxy.client.core.gl.GlPersistentMappedBuffer;

import me.cortex.voxy.common.util.AllocationArena;
import me.cortex.voxy.common.util.MemoryBuffer;

import java.util.ArrayDeque;
import java.util.Deque;

import static me.cortex.voxy.common.util.AllocationArena.SIZE_LIMIT;
import static org.lwjgl.opengl.ARBDirectStateAccess.glCopyNamedBufferSubData;
import static org.lwjgl.opengl.ARBMapBufferRange.*;
import static org.lwjgl.opengl.GL11.glFinish;
import static org.lwjgl.opengl.GL42.glMemoryBarrier;
import static org.lwjgl.opengl.GL42C.GL_BUFFER_UPDATE_BARRIER_BIT;
import static org.lwjgl.opengl.GL44.GL_CLIENT_STORAGE_BIT;
import static org.lwjgl.opengl.GL44.GL_MAP_COHERENT_BIT;
import static org.lwjgl.opengl.GL45C.glFlushMappedNamedBufferRange;

public class UploadStream {
    public static final int BASE_ALLOCATION_ALIGNEMENT = Math.max(Capabilities.INSTANCE.ssboBindingAlignment, 16);

    private final AllocationArena allocationArena = new AllocationArena();
    private final GlPersistentMappedBuffer uploadBuffer;

    private final Deque<UploadFrame> frames = new ArrayDeque<>();
    private final LongArrayList uncommittedAllocations = new LongArrayList();
    private LongArrayList committedAllocations = new LongArrayList();
    private final Deque<UploadData> uploadList = new ArrayDeque<>();

    private static final boolean USE_COHERENT = false;

    public UploadStream(long size) {
        this.uploadBuffer = new GlPersistentMappedBuffer(size,GL_CLIENT_STORAGE_BIT|GL_MAP_WRITE_BIT|GL_MAP_UNSYNCHRONIZED_BIT|(USE_COHERENT?GL_MAP_COHERENT_BIT:GL_MAP_FLUSH_EXPLICIT_BIT)).name("UploadStream");
        this.allocationArena.setLimit(size);
    }

    private long caddr = -1;
    private long offset = 0;
    private long glFinishCount;
    public void upload(GlBuffer buffer, long destOffset, MemoryBuffer data) {//Note: does not free data, nor does it commit
        data.cpyTo(this.upload(buffer, destOffset, data.size));
    }

    public long uploadTo(GlBuffer buffer) {
        return this.upload(buffer, 0, buffer.size());
    }

    public long upload(GlBuffer buffer, long destOffset, long size) {
        long addr = this.rawUploadAddress((int) size);

        this.uploadList.add(new UploadData(buffer, addr, destOffset, size));

        return this.uploadBuffer.addr() + addr;
    }

    public long rawUpload(int size) {
        return this.uploadBuffer.addr() + this.rawUploadAddress(size);
    }

    /** Render-thread admission check for a complete transaction; never waits on the GPU. */
    public boolean canUpload(long bytes) {
        if (bytes == 0) return true;
        if (bytes > this.uploadBuffer.size()) throw new IllegalArgumentException("Upload transaction exceeds stream capacity: " + bytes);
        int aligned = (int) alignUp(bytes, BASE_ALLOCATION_ALIGNEMENT);
        if (this.allocationArena.canAlloc(aligned)) return true;
        this.reclaimCompletedFrames();
        return this.allocationArena.canAlloc(aligned);
    }

    public long capacity() { return this.uploadBuffer.size(); }

    public boolean hasInFlight() {
        return !this.frames.isEmpty() || !this.committedAllocations.isEmpty();
    }

    public long rawUploadAddress(int size) {
        if (size < 0) {
            throw new IllegalStateException("Negative size");
        }

        //Force natural size alignment, this should ensure that _all_ allocations are aligned to this size, note, this only effects the allocation block
        // not how much data is moved or copied
        size = alignUp(size, BASE_ALLOCATION_ALIGNEMENT);
        //size = (size+15)&~15;//Alignment to 16 bytes

        if (size > this.uploadBuffer.size()) {
            throw new IllegalArgumentException();
        }

        long addr;
        if (this.caddr == -1 || !this.allocationArena.expand(this.caddr, (int) size)) {
            if ((!USE_COHERENT)&&this.caddr!=-1) {
                glFlushMappedNamedBufferRange(this.uploadBuffer.id, this.caddr, this.offset);
            }
            this.caddr = this.allocationArena.alloc((int) size);//TODO: replace with allocFromLargest
            for (int attempts = 0; this.caddr == SIZE_LIMIT && attempts < 9; attempts++) {
                if (!this.hasInFlight()) break;
                this.tick(false);
                this.caddr = this.allocationArena.alloc(size);
                if (this.caddr != SIZE_LIMIT || !this.hasInFlight()) break;
                this.glFinishCount++;
                glFinish();
                this.tick(false);
                this.caddr = this.allocationArena.alloc(size);
            }
            if (this.caddr == SIZE_LIMIT) {
                this.offset = 0;
                throw new IllegalStateException("Upload stream has no space for " + size + " bytes");
            }
            this.uncommittedAllocations.add(this.caddr);
            this.offset = size;
            addr = this.caddr;
        } else {//Could expand the allocation so just update it
            addr = this.caddr + this.offset;
            this.offset += size;
        }

        if (this.caddr + size > this.uploadBuffer.size()) {
            throw new IllegalStateException();
        }

        return addr;
    }

    public void commit() {
        if ((!USE_COHERENT)&&this.caddr != -1) {
            //Flush this allocation
            glFlushMappedNamedBufferRange(this.uploadBuffer.id, this.caddr, this.offset);
        }

        if (!this.uploadList.isEmpty()) {
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
            //Execute all the copies
            for (var entry : this.uploadList) {
                glCopyNamedBufferSubData(this.uploadBuffer.id, entry.target.id, entry.uploadOffset, entry.targetOffset, entry.size);
            }
            this.uploadList.clear();
            glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
        }
        // Raw SSBO uploads also finish their allocation at commit. Keeping it
        // open re-flushes old bytes and can expand an allocation after its fence.
        this.caddr = -1;
        this.offset = 0;
        this.committedAllocations.addAll(this.uncommittedAllocations);
        this.uncommittedAllocations.clear();
    }

    public void tick() {
        this.tick(true);
    }
    private void tick(boolean commit) {
        if (commit) {
            this.commit();
        }

        if (!this.committedAllocations.isEmpty()) {
            this.frames.add(new UploadFrame(new GlFence(), this.committedAllocations));
            this.committedAllocations = new LongArrayList();
        }

        this.reclaimCompletedFrames();
    }

    private void reclaimCompletedFrames() {
        while (!this.frames.isEmpty()) {
            //Since the ordering of frames is the ordering of the gl commands if we encounter an unsignaled fence
            // all the other fences should also be unsignaled
            if (!this.frames.peek().fence.signaled()) {
                break;
            }
            //Release all the allocations from the frame
            var frame = this.frames.pop();
            frame.allocations.forEach(this.allocationArena::free);
            frame.fence.free();
        }
    }

    public long getBaseAddress() {
        return this.uploadBuffer.addr();
    }

    public int getRawBufferId() {
        return this.uploadBuffer.id;
    }

    private record UploadFrame(GlFence fence, LongArrayList allocations) {}
    private record UploadData(GlBuffer target, long uploadOffset, long targetOffset, long size) {}

    //A upload instance instead of passing one around by reference
    // MUST ONLY BE USED ON THE RENDER THREAD
    public static final UploadStream INSTANCE = new UploadStream(1<<26);//64 mb upload buffer

    public static long alignUp(long val, long alignment) {
        return ((val+alignment-1)/alignment)*alignment;
    }
    public static int alignUp(int val, int alignment) {
        return ((val+alignment-1)/alignment)*alignment;
    }
    public static int alignUpAlloc(int val) {
        return ((val+BASE_ALLOCATION_ALIGNEMENT-1)/BASE_ALLOCATION_ALIGNEMENT)*BASE_ALLOCATION_ALIGNEMENT;
    }
}
