package me.cortex.voxy.client.core.rendering.hierachical;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntConsumer;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.TimingStatistics;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.rendering.GeometryCache;
import me.cortex.voxy.client.core.rendering.SectionUpdateRouter;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.building.RenderGenerationService;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicAsyncGeometryManager;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.core.rendering.section.geometry.IGeometryData;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.AllocationArena;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.UnsafeUtil;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.commonImpl.VoxyCommon;
import org.lwjgl.system.MemoryUtil;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.StampedLock;

import static org.lwjgl.opengl.ARBUniformBufferObject.glBindBufferBase;
import static org.lwjgl.opengl.GL30C.glUniform1ui;
import static org.lwjgl.opengl.GL42C.GL_UNIFORM_BARRIER_BIT;
import static org.lwjgl.opengl.GL42C.glMemoryBarrier;
import static org.lwjgl.opengl.GL43C.*;

//TODO: create an "async upload stream", that is, the upload stream is a raw mapped buffer pointer that can be written to
// which is then synced to the gpu on "render thread sync",


//An "async host" for a NodeManager, has specific synchonius entry and exit points
// this is done off thread to reduce the amount of work done on the render thread, improving frame stability and reducing runtime overhead
public class AsyncNodeManager {
    private static final boolean VERIFY_NODE_MANAGER = VoxyCommon.isVerificationFlagOn("verifyNodeManager");
    private static final VarHandle RESULT_HANDLE;
    private static final VarHandle RESULT_CACHE_1_HANDLE;
    private static final VarHandle RESULT_CACHE_2_HANDLE;
    static {
        try {
            RESULT_HANDLE = MethodHandles.lookup().findVarHandle(AsyncNodeManager.class, "results", SyncResults.class);
            RESULT_CACHE_1_HANDLE = MethodHandles.lookup().findVarHandle(AsyncNodeManager.class, "resultCache1", SyncResults.class);
            RESULT_CACHE_2_HANDLE = MethodHandles.lookup().findVarHandle(AsyncNodeManager.class, "resultCache2", SyncResults.class);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            throw new RuntimeException(e);
        }
    }

    private final Thread thread;
    public final int maxNodeCount;
    private final long geometryCapacity;
    private volatile boolean running = true;
    private final Object submissionLock = new Object();
    private volatile Throwable uncaughtException;

    private final NodeManager manager;
    private final BasicAsyncGeometryManager geometryManager;
    private final IGeometryData geometryData;
    private final SectionUpdateRouter router;

    private final GeometryCache geometryCache = new GeometryCache(1L<<32);

    private final AtomicInteger workCounter = new AtomicInteger();
    private final AtomicLong pendingGeometryBytes = new AtomicLong();
    private final java.util.concurrent.atomic.AtomicBoolean appearanceRefresh = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean refreshingAppearance;

    public void refreshAppearance() {
        this.appearanceRefresh.set(true);
        LockSupport.unpark(this.thread);
    }

    @SuppressWarnings("FieldMayBeFinal")
    private volatile SyncResults results = null, resultCache1, resultCache2;
    private volatile boolean geometryAllocationBlocked;
    private volatile boolean nodeAllocationBlocked;
    private static final long TRANSACTION_BUDGET = 16L << 20;


    //locals for during iteration
    private final IntOpenHashSet tlnIdChange = new IntOpenHashSet();//"Encoded" add/remove id, first bit indicates if its add or remove, 1 is add
    //Top bit indicates clear or reset
    private final IntOpenHashSet cleanerIdResetClear = new IntOpenHashSet();//Tells the cleaner if it needs to clear the id to 0, or reset the id to the current frame

    public AsyncNodeManager(int maxNodeCount, IGeometryData geometryData, RenderGenerationService renderService) {
        this.scatterWrite = Shader.make()
                .define("INPUT_BUFFER_BINDING", 0).define("OUTPUT_BUFFER1_BINDING", 1).define("OUTPUT_BUFFER2_BINDING", 2)
                .add(ShaderType.COMPUTE, "voxy:util/scatter.comp").compile();
        try {
            this.multiMemcpy = Shader.make()
                    .define("INPUT_HEADER_BUFFER_BINDING", 0).define("INPUT_DATA_BUFFER_BINDING", 1).define("OUTPUT_BUFFER_BINDING", 2)
                    .add(ShaderType.COMPUTE, "voxy:util/memcpy.comp").compile();
        }catch(RuntimeException | Error failure){this.scatterWrite.free();throw failure;}
        this.resultCache1 = new SyncResults();
        this.resultCache2 = new SyncResults();
        //Note the current implmentation of ISectionWatcher is threadsafe
        //Note: geometry data is the data store/source, not the management, it is just a raw store of data
        // it MUST ONLY be accessed on the render thread
        // AsyncNodeManager will use an AsyncGeometryManager as the manager for the data store, and sync the results on the render thread
        this.geometryData = geometryData;
        this.geometryCapacity = ((BasicSectionGeometryData)geometryData).getGeometryCapacityBytes();

        this.maxNodeCount = maxNodeCount;

        this.thread = new Thread(()->{
            try {
                while (this.running) {
                    this.run();
                }
            } catch (Exception e) {
                Logger.error("Critical error occurred in async processor, things will be broken", e);
                throw e;
            }
        });
        this.thread.setUncaughtExceptionHandler((t,e)->{
            if (e == null) {
                e = new RuntimeException("null throwable");
            }
            synchronized (this.submissionLock) {
                this.uncaughtException = e;
                this.running = false;
            }
        });
        this.thread.setName("Async Node Manager");

        this.geometryManager = new BasicAsyncGeometryManager(((BasicSectionGeometryData)geometryData).getMaxSectionCount(), this.geometryCapacity);

        this.router = new SectionUpdateRouter();
        this.router.setCallbacks(pos->{//On initial render gen, try get from geometry cache
            var cachedGeometry = this.geometryCache.remove(pos);
            if (cachedGeometry != null) {//Use the cached geometry
                this.submitGeometryResult(cachedGeometry);
            } else {//Else we need to request it
                renderService.enqueueTask(pos);
            }
        }, renderService::enqueueTask, this::submitChildChange);
        renderService.setResultConsumer(this::submitGeometryResult, true);
        renderService.setPendingUploadBytes(this.pendingGeometryBytes::get);

        this.manager = new NodeManager(maxNodeCount, this.geometryManager, this.router);

        //Dont do the move... is just to much effort
        this.manager.setClear(new NodeManager.ICleaner() {
            @Override
            public void alloc(int id) {
                AsyncNodeManager.this.cleanerIdResetClear.remove(id);//Remove clear
                AsyncNodeManager.this.cleanerIdResetClear.add(id|(1<<31));//Add reset
            }

            @Override
            public void move(int from, int to) {
                //noop (sorry :( will cause some perf loss/incorrect cleaning )
            }

            @Override
            public void free(int id) {
                AsyncNodeManager.this.cleanerIdResetClear.remove(id|(1<<31));//Remove reset
                AsyncNodeManager.this.cleanerIdResetClear.add(id);//Add clear
            }
        });
        this.manager.setTLNCallbacks(id->{
            if (!this.tlnIdChange.remove(id)) {
                if (!this.tlnIdChange.add(id|(1<<31))) {
                    throw new IllegalStateException();
                }
            }
        }, id -> {
            if (!this.tlnIdChange.remove(id|(1<<31))) {
                if (!this.tlnIdChange.add(id)) {
                    throw new IllegalStateException();
                }
            }
        });
    }

    private SyncResults getMakeResultObject() {
        SyncResults resultSet = (SyncResults)RESULT_CACHE_1_HANDLE.getAndSet(this, null);
        if (resultSet == null) {//Not in the first object
            resultSet = (SyncResults)RESULT_CACHE_2_HANDLE.getAndSet(this, null);
        }
        if (resultSet == null) {
            throw new IllegalStateException("There should always be an object in the result set cache pair");
        }
        //Reset everything to default
        resultSet.reset();
        return resultSet;
    }

    private final Shader scatterWrite;
    private final Shader multiMemcpy;

    private long pendingScatterBytes() {
        long writes = this.manager.getNodeUpdates().size() + 2L * this.geometryManager.getUpdateIds().size();
        return ((writes + 3) / 4) * 80 + 8L * this.cleanerIdResetClear.size();
    }

    private void run() {
        // A published transaction owns its geometry addresses until the render thread
        // has submitted it. Do not merge further changes into an unbounded frame.
        while (RESULT_HANDLE.getVolatile(this) != null && this.running) {
            LockSupport.park();
        }
        if (!this.running) return;
        if (this.appearanceRefresh.get()) {
            this.refreshingAppearance = true;
            this.appearanceRefresh.set(false);
            this.manager.beginAppearanceRefresh();
        }
        if (this.workCounter.get() <= 0 && !this.refreshingAppearance) {
            //TODO: here, instead of parking, we can do more work on other sub-tasks such as filtering the mesh build queue
            LockSupport.park();
            if ((this.workCounter.get() <= 0 && !this.appearanceRefresh.get()) || !this.running) {//No work
                return;
            }
            if (this.appearanceRefresh.get()) {
                this.refreshingAppearance = true;
                this.appearanceRefresh.set(false);
                this.manager.beginAppearanceRefresh();
            }
        }

        if (!this.running) {
            return;
        }


        int workDone = 0;
        boolean appearanceWork = this.refreshingAppearance;
        boolean moreAppearance = false;
        if (this.refreshingAppearance) {
            moreAppearance = this.manager.refreshAppearanceBatch(256);
        }

        for (int removed = 0; removed < 16 && this.pendingScatterBytes() < TRANSACTION_BUDGET; removed++) {
            long stamp = this.tlnLock.writeLock();
            if (this.tlnRem.isEmpty()) {
                this.tlnLock.unlockWrite(stamp);
                break;
            }
            var removals = this.tlnRem.longIterator();
            long pos = removals.nextLong();
            removals.remove();
            this.tlnLock.unlockWrite(stamp);
            this.manager.removeTopLevelNode(pos);
            workDone++;
        }

        LongOpenHashSet additions = null;
        long stamp = this.tlnLock.writeLock();
        if (this.tlnRem.isEmpty() && !this.tlnAdd.isEmpty() && this.pendingScatterBytes() < TRANSACTION_BUDGET) {
            additions = new LongOpenHashSet(64);
            var pending = this.tlnAdd.longIterator();
            while (additions.size() < 64 && pending.hasNext()) {
                additions.add(pending.nextLong());
                pending.remove();
            }
        }
        this.tlnLock.unlockWrite(stamp);
        if (additions != null) {
            var iter = additions.longIterator();
            while (iter.hasNext()) this.manager.insertTopLevelNode(iter.nextLong());
            workDone += additions.size();
        }

        boolean geometryBlocked = false;
        for (int remaining = 256; remaining > 0 && this.pendingScatterBytes() < TRANSACTION_BUDGET; remaining--) {
            if (!this.manager.canAllocateNodes(8)) break;
            WorldSection job;
            synchronized (this.submissionLock) {
                job = this.childUpdateQueue.poll();
                if (job != null) this.pendingChildUpdateKeys.remove(job.key);
            }
            if (job == null)
                break;
            workDone++;
            try {
                this.manager.processChildChange(job.key, me.cortex.voxy.common.world.remote.RemoteLodWorld.renderChildren(job,false));
            } finally {
                job.release();
            }
        }


        long consumedGeometryBytes = 0;
        long uploadBudget = Math.min((long) NoxyRenderConfig.CONFIG.geometryUploadBudgetKiB << 10, TRANSACTION_BUDGET);
        for (int limit = 0; limit < 300; limit++) {
            var next = this.geometryUpdateQueue.peek();
            if (next == null) break;
            if (!this.manager.canAllocateNodes(8) || !this.geometryManager.canAllocate(next)) {
                geometryBlocked = true;
                break;
            }
            long bytes = next.geometryBuffer == null ? 0 : next.geometryBuffer.size;
            if (limit > 0 && consumedGeometryBytes + bytes > uploadBudget) break;
            if (this.pendingScatterBytes() + consumedGeometryBytes + bytes + 16L * (limit + 1) > TRANSACTION_BUDGET
                    && (workDone > 0 || appearanceWork)) break;
            var job = this.geometryUpdateQueue.poll();
            if (job == null)
                break;
            workDone++;
            consumedGeometryBytes += bytes;

            try { this.manager.processGeometryResult(job); }
            finally { job.buildConsumed(); }
        }

        this.geometryAllocationBlocked = geometryBlocked;
        for (int batches = 0; batches < 4 && this.pendingScatterBytes() + consumedGeometryBytes < TRANSACTION_BUDGET; batches++) {
            if (!this.manager.canAllocateNodes(8)) break;
            var job = this.requestBatchQueue.poll();
            if (job == null)
                break;
            workDone++;
            try {
                long ptr = job.data.address;
                for (int i = 0; i < job.count; i++, ptr += 8) {
                    long pos = ((long) MemoryUtil.memGetInt(ptr) << 32)
                            | Integer.toUnsignedLong(MemoryUtil.memGetInt(ptr + 4));
                    this.manager.processRequest(pos);
                }
            } finally {
                job.data.free();
            }
        }


        boolean removalWork = false;
        for (int batches = 0; batches < 4; batches++) {
            var job = this.removeBatchQueue.peek();
            if (job == null) break;
            while (this.removeBatchOffset < NodeCleaner.OUTPUT_COUNT
                    && this.pendingScatterBytes() + consumedGeometryBytes < TRANSACTION_BUDGET) {
                long ptr = job.address + this.removeBatchOffset++ * 8L;
                long pos = ((long) MemoryUtil.memGetInt(ptr) << 32)
                        | Integer.toUnsignedLong(MemoryUtil.memGetInt(ptr + 4));
                if (pos == -1) continue;
                if (pos == 0 && this.removeBatchZeroCount++ > 0) {
                    Logger.error("Remove node pos is 0 " + this.removeBatchZeroCount + " times, this is really bad, please report");
                    continue;
                }
                this.manager.removeNodeGeometry(pos);
                removalWork = true;
            }
            // Keep the unfinished batch at the head and count it only once, when drained.
            if (this.removeBatchOffset < NodeCleaner.OUTPUT_COUNT) break;
            this.removeBatchQueue.remove().free();
            this.removeBatchOffset = 0;
            this.removeBatchZeroCount = 0;
            workDone++;
        }
        this.nodeAllocationBlocked = !this.manager.canAllocateNodes(8);

        if (this.workCounter.addAndGet(-workDone) < 0) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
            //Due to synchronization "issues", wait a millis (give up this time slice)
            if (this.workCounter.get() < 0) {
                Logger.error("Work counter less than zero, hope it fixes itself...");
                //return;
            }
        }

        if (workDone == 0 && !appearanceWork && !removalWork) {
            if (this.geometryAllocationBlocked || this.nodeAllocationBlocked) LockSupport.parkNanos(2_000_000L);
            return;
        }
        // Publish geometry and all references as one transaction; the next run
        // waits for consumption instead of merging more work into this frame.
        var results = this.getMakeResultObject();
        results.tlnDelta.addAll(this.tlnIdChange);
        this.tlnIdChange.clear();

        if (!this.geometryManager.getUploads().isEmpty()) {
            var iter = this.geometryManager.getUploads().int2ObjectEntrySet().fastIterator();
            while (iter.hasNext()) {
                var val = iter.next();
                results.geometryUpload.upload(val.getIntKey(), val.getValue());
                val.getValue().free();
            }
            this.geometryManager.getUploads().clear();
        }

        this.geometryManager.getHeapRemovals().clear();
        results.cleanerOperations.addAll(this.cleanerIdResetClear); this.cleanerIdResetClear.clear();

        {
            //Geometry id metadata updates
            if (!this.geometryManager.getUpdateIds().isEmpty()) {
                var ids = this.geometryManager.getUpdateIds();
                var iter = ids.intIterator();
                while (iter.hasNext()) {
                    int val = iter.nextInt();
                    int scatterAddr = (val<<1)|(1<<31);//Since we write to the second buffer

                    //Geometry buffer is index of 1, so mutate to put it in that location, it is also 32 bytes, so needs to be split into 2 separate scatter writes
                    long ptrA = results.getScatterWritePtr(scatterAddr+0, 1);
                    long ptrB = results.getScatterWritePtr(scatterAddr+1, 0);

                    //Write update data
                    this.geometryManager.writeMetadataSplit(val, ptrA, ptrB);
                }
                ids.clear();
            }

            //Node updates
            if (!this.manager.getNodeUpdates().isEmpty()) {
                var ids = this.manager.getNodeUpdates();
                var iter = ids.intIterator();
                while (iter.hasNext()) {
                    int val = iter.nextInt();
                    //Dont need to modify the write location since we write to buffer 0
                    long ptr = results.getScatterWritePtr(val);
                    //Write updated data
                    this.manager.writeNode(val, ptr);
                }
                ids.clear();
            }
        }

        results.geometrySectionCount = this.geometryManager.getSectionCount();
        results.consumedGeometryBytes = consumedGeometryBytes;
        results.usedGeometry = this.geometryManager.getGeometryUsedBytes();
        results.currentMaxNodeId = this.manager.getCurrentMaxNodeId();
        results.nodeCount = this.manager.getNodeCount();

        if (!RESULT_HANDLE.compareAndSet(this, null, results)) {
            throw new IllegalArgumentException("Should always have null");
        }
        this.refreshingAppearance = moreAppearance;

        if (VERIFY_NODE_MANAGER) {
            this.manager.verifyIntegrity();
        }
    }

    private IntConsumer tlnAddCallback; private IntConsumer tlnRemoveCallback;
    //Render thread synchronization
    public void tick(GlBuffer nodeBuffer, NodeCleaner cleaner) {//TODO: dont pass nodeBuffer here??, do something else thats better
        if (this.uncaughtException != null) {
            throw new RuntimeException(this.uncaughtException);//Propagate internal exception
        }
        var published = (SyncResults) RESULT_HANDLE.getVolatile(this);
        if (published == null || !UploadStream.INSTANCE.canUpload(published.uploadBytes())) return;
        var store = (BasicSectionGeometryData) this.geometryData;
        var upload = published.geometryUpload;
        if (!upload.dataUploadPoints.isEmpty() && !store.ensureAccessable(upload.maxElementAccess)) return;
        var results = (SyncResults)RESULT_HANDLE.getAndSet(this, null);//Acquire the results
        if (results == null) {//There are no new results to process, return
            return;
        }

        //top level node add/remove
        if (!results.tlnDelta.isEmpty()) {
            var iter = results.tlnDelta.intIterator();
            while (iter.hasNext()) {
                int val = iter.nextInt();
                if ((val&(1<<31))!=0) {//Add node
                    this.tlnAddCallback.accept(val&(-1>>>1));
                } else {
                    this.tlnRemoveCallback.accept(val);
                }
            }
            //Dont need to clear as is not used again
        }

        {//Update basic geometry data
            store.setSectionCount(results.geometrySectionCount);

            if (!upload.dataUploadPoints.isEmpty()) {
                TimingStatistics.A.start();

                int copies = upload.dataUploadPoints.size();
                int upCopies = UploadStream.alignUpAlloc(copies*16);
                int scratchSize = (int) upload.arena.getSize() * 8;
                int upScratchSize = UploadStream.alignUpAlloc(scratchSize);
                long ptr = UploadStream.INSTANCE.rawUploadAddress(upScratchSize + upCopies);
                UnsafeUtil.memcpy(upload.scratchHeaderBuffer.address, UploadStream.INSTANCE.getBaseAddress() + ptr, copies * 16L);
                UnsafeUtil.memcpy(upload.scratchDataBuffer.address, UploadStream.INSTANCE.getBaseAddress() + ptr + upCopies, scratchSize);
                UploadStream.INSTANCE.commit();//Commit the buffer

                this.multiMemcpy.bind();
                glBindBufferRange(GL_SHADER_STORAGE_BUFFER, 0, UploadStream.INSTANCE.getRawBufferId(), ptr, upCopies);
                glBindBufferRange(GL_SHADER_STORAGE_BUFFER, 1, UploadStream.INSTANCE.getRawBufferId(), ptr+upCopies, upScratchSize);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, ((BasicSectionGeometryData) this.geometryData).getGeometryBuffer().id);

                if (copies > 500) {
                    Logger.warn("Large amount of copies, lag will probably happen: " + copies);
                }

                glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
                glDispatchCompute(copies, 1, 1);//Execute the copies
                glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);

                TimingStatistics.A.stop();
            }
        }

        TimingStatistics.B.start();
        if (!results.scatterWriteLocationMap.isEmpty()) {//Scatter write
            int count = results.scatterWriteLocationMap.size();//Number of writes, not chunks or uvec4 count
            int chunks = (count+3)/4;
            int streamSize = chunks*80;//80 bytes per chunk, it is guaranteed the buffer is big enough
            long ptr = UploadStream.INSTANCE.rawUploadAddress(streamSize);//Internally implicitly aligned alloc
            MemoryUtil.memCopy(results.scatterWriteBuffer.address, UploadStream.INSTANCE.getBaseAddress() + ptr, streamSize);
            UploadStream.INSTANCE.commit();//Commit the buffer

            this.scatterWrite.bind();
            glBindBufferRange(GL_SHADER_STORAGE_BUFFER, 0, UploadStream.INSTANCE.getRawBufferId(), ptr, UploadStream.alignUpAlloc(streamSize));
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, nodeBuffer.id);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, ((BasicSectionGeometryData) this.geometryData).getMetadataBuffer().id);
            glUniform1ui(0, count);
            glMemoryBarrier(GL_UNIFORM_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);
            glDispatchCompute((count+127)/128, 1, 1);
            glMemoryBarrier(GL_UNIFORM_BARRIER_BIT|GL_SHADER_STORAGE_BARRIER_BIT);
        }
        TimingStatistics.B.stop();

        TimingStatistics.C.start();
        if (!results.cleanerOperations.isEmpty()) {
            cleaner.updateIds(results.cleanerOperations);
        }
        TimingStatistics.C.stop();

        this.currentMaxNodeId = results.currentMaxNodeId;
        this.nodeCount = results.nodeCount;
        this.usedGeometryAmount = results.usedGeometry;

        this.pendingGeometryBytes.addAndGet(-results.consumedGeometryBytes);
        //Insert the result set into the cache
        if (!RESULT_CACHE_1_HANDLE.compareAndSet(this, null, results)) {
            //Failed to insert into result set 1, insert it into result set 2
            if (!RESULT_CACHE_2_HANDLE.compareAndSet(this, null, results)) {
                throw new IllegalStateException("Could not insert result into cache");
            }
        }
        LockSupport.unpark(this.thread);
    }


    public void setTLNAddRemoveCallbacks(IntConsumer add, IntConsumer remove) {
        this.tlnAddCallback = add;
        this.tlnRemoveCallback = remove;
    }

    private int currentMaxNodeId = -1;
    private int nodeCount;

    public boolean isGeometryAllocationBlocked() {
        return this.geometryAllocationBlocked;
    }

    public boolean isNodeAllocationBlocked() {
        return this.nodeAllocationBlocked;
    }

    public int getSectionCount() {
        return this.geometryData.getSectionCount();
    }

    public int getMaxSectionCount() {
        return this.geometryManager.getMaxSectionCount();
    }

    public int getNodeCount() {
        return this.nodeCount;
    }
    public int getCurrentMaxNodeId() {
        return this.currentMaxNodeId;
    }

    private long usedGeometryAmount = 0;
    public long getUsedGeometryCapacity() {
        return this.usedGeometryAmount;
    }

    public long getGeometryCapacity() {
        return this.geometryCapacity;
    }


    //==================================================================================================================
    //Incoming events

    //TODO: add atomic counters for each event type probably
    private record RequestBatch(int count, MemoryBuffer data) {}
    private final ConcurrentLinkedDeque<RequestBatch> requestBatchQueue = new ConcurrentLinkedDeque<>();
    private final ArrayDeque<WorldSection> childUpdateQueue = new ArrayDeque<>();
    private final LongOpenHashSet pendingChildUpdateKeys = new LongOpenHashSet();
    private final ConcurrentLinkedDeque<BuiltSection> geometryUpdateQueue = new ConcurrentLinkedDeque<>();

    private final ConcurrentLinkedDeque<MemoryBuffer> removeBatchQueue = new ConcurrentLinkedDeque<>();
    private int removeBatchOffset;
    private int removeBatchZeroCount;

    private final StampedLock tlnLock = new StampedLock();
    private final LongOpenHashSet tlnAdd = new LongOpenHashSet();
    private final LongOpenHashSet tlnRem = new LongOpenHashSet();

    private void addWork() {
        if (!this.running) {
            if (this.uncaughtException != null) {
                throw new RuntimeException(this.uncaughtException);//Propagate internal exception
            }
            throw new IllegalStateException("Not running");
        }
        if (this.workCounter.getAndIncrement() == 0) {
            LockSupport.unpark(this.thread);
        }
    }

    void submitRequestBatch(int count, MemoryBuffer data) {//Only called from render thread
        synchronized (this.submissionLock) {
            if (!this.running) {
                data.free();
                if (this.uncaughtException != null) throw new RuntimeException(this.uncaughtException);
                return;
            }
            this.requestBatchQueue.add(new RequestBatch(count, data));
            this.addWork();
        }
    }

    private void submitChildChange(WorldSection section) {
        synchronized (this.submissionLock) {
            if (!this.running || !this.pendingChildUpdateKeys.add(section.key)) return;
            section.acquire();//We must acquire the section before putting in the queue
            this.childUpdateQueue.add(section);
            this.addWork();
        }
    }

    public int getPendingChildUpdateCount() {
        synchronized (this.submissionLock) {
            return this.childUpdateQueue.size();
        }
    }

    private void submitGeometryResult(BuiltSection geometry) {
        synchronized (this.submissionLock) {
            if (this.running) {
                this.pendingGeometryBytes.addAndGet(geometry.geometryBuffer == null ? 0 : geometry.geometryBuffer.size);
                this.geometryUpdateQueue.add(geometry);
                this.addWork();
                return;
            }
        }
        geometry.free();
        geometry.buildConsumed();
    }

    public void submitRemoveBatch(MemoryBuffer batch) {//Only called from render thread
        this.removeBatchQueue.add(batch);
        this.addWork();
        LockSupport.unpark(this.thread);
    }

    public void addTopLevel(long section) {//Only called from render thread
        if (!this.running) throw new IllegalStateException("Not running");
        long stamp = this.tlnLock.writeLock();
        int state = 0;
        if (!this.tlnRem.remove(section)) {
            state += this.tlnAdd.add(section)?1:0;
        } else {
            state -= 1;
        }
        if (state != 0) {
            if (this.workCounter.getAndAdd(state) == 0) {
                LockSupport.unpark(this.thread);
            }
        }
        this.tlnLock.unlockWrite(stamp);
    }

    public void removeTopLevel(long section) {//Only called from render thread
        if (!this.running) throw new IllegalStateException("Not running");
        long stamp = this.tlnLock.writeLock();
        int state = 0;
        if (!this.tlnAdd.remove(section)) {
            state += this.tlnRem.add(section)?1:0;
        } else {
            state -= 1;
        }
        if (state != 0) this.workCounter.addAndGet(state);
        this.tlnLock.unlockWrite(stamp);
        LockSupport.unpark(this.thread);
    }

    //==================================================================================================================

    public void start() {
        this.thread.start();
    }

    public void stop() {
        synchronized (this.submissionLock) {
            this.running = false;
        }
        LockSupport.unpark(this.thread);
        try {
            while (this.thread.isAlive()) {
                LockSupport.unpark(this.thread);
                this.thread.join(1000);
            }
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }

        while (true) {
            var buffer = this.requestBatchQueue.poll();
            if (buffer == null) break;
            buffer.data.free();
        }

        while (true) {
            var buffer = this.removeBatchQueue.poll();
            if (buffer == null) break;
            buffer.free();
        }

        while (true) {
            var buffer = this.geometryUpdateQueue.poll();
            if (buffer == null) break;
            buffer.free();
            buffer.buildConsumed();
        }

        synchronized (this.submissionLock) {
            this.pendingChildUpdateKeys.clear();
            WorldSection section;
            while ((section = this.childUpdateQueue.poll()) != null) section.release();
        }

        if (RESULT_HANDLE.get(this) != null) {
            var result = (SyncResults)RESULT_HANDLE.getAndSet(this, null);
            result.geometryUpload.free();
            result.scatterWriteBuffer.free();
        }

        if (RESULT_CACHE_1_HANDLE.get(this) != null) {//Clear cache 1
            var result = (SyncResults)RESULT_CACHE_1_HANDLE.getAndSet(this, null);
            result.geometryUpload.free();
            result.scatterWriteBuffer.free();
        }

        if (RESULT_CACHE_2_HANDLE.get(this) != null) {//Clear cache 2
            var result = (SyncResults)RESULT_CACHE_2_HANDLE.getAndSet(this, null);
            result.geometryUpload.free();
            result.scatterWriteBuffer.free();
        }

        this.scatterWrite.free();
        this.multiMemcpy.free();
        this.geometryCache.free();
    }

    public void addDebug(List<String> debug) {
        debug.add("UC/GC,#N: " + (this.getUsedGeometryCapacity()/(1<<20))+"/"+(this.getGeometryCapacity()/(1<<20)) + "," + (this.geometryData.getSectionCount()));
        //debug.add("GUQ/NRC: " + this.geometryUpdateQueue.size()+"/"+this.removeBatchQueue.size());
    }

    public boolean hasWork() {
        return this.workCounter.get()!=0 || RESULT_HANDLE.getVolatile(this) != null
                || this.appearanceRefresh.get() || this.refreshingAppearance;
    }

    public void worldEvent(WorldSection section, int flags, int neighborMask) {
        synchronized (this.submissionLock) {
            if (!this.running) return;
            this.geometryCache.clear(section.key);
            this.router.forwardEvent(section, flags);

            if (neighborMask != 0) {//trigger rebuilds for neighbors
                if ((neighborMask&0b000001)!=0) this.router.triggerRemesh(WorldEngine.getWorldSectionId(section.lvl, section.x, section.y-1, section.z));//-y
                if ((neighborMask&0b000010)!=0) this.router.triggerRemesh(WorldEngine.getWorldSectionId(section.lvl, section.x, section.y+1, section.z));//+y
                if ((neighborMask&0b000100)!=0) this.router.triggerRemesh(WorldEngine.getWorldSectionId(section.lvl, section.x-1, section.y, section.z));//-x
                if ((neighborMask&0b001000)!=0) this.router.triggerRemesh(WorldEngine.getWorldSectionId(section.lvl, section.x+1, section.y, section.z));//+x
                if ((neighborMask&0b010000)!=0) this.router.triggerRemesh(WorldEngine.getWorldSectionId(section.lvl, section.x, section.y, section.z-1));//-z
                if ((neighborMask&0b100000)!=0) this.router.triggerRemesh(WorldEngine.getWorldSectionId(section.lvl, section.x, section.y, section.z+1));//+z
            }
        }
    }

    //Results object, which is to be synced between the render thread and worker thread
    private static final class SyncResults {
        int nodeCount;
        //Contains
        // geometry uploads and id invalidations and the data
        // node ids to invalidate/update and its data
        // top level node ids to add/remove
        // cleaner move and set operations

        //Node id updates + size
        private int currentMaxNodeId;// the id of the ending of the node ids

        //TLN add/rem
        private final IntOpenHashSet tlnDelta = new IntOpenHashSet();

        //Deltas for geometry store
        private int geometrySectionCount;
        private long usedGeometry;
        private long consumedGeometryBytes;
        private final ComputeMemoryCopy geometryUpload = new ComputeMemoryCopy();

        //Gpu geometry downloads



        //Scatter writes for both geometry and node metadata
        private MemoryBuffer scatterWriteBuffer = new MemoryBuffer(8192*2);
        private final Int2IntOpenHashMap scatterWriteLocationMap = new Int2IntOpenHashMap(1024);
        {this.scatterWriteLocationMap.defaultReturnValue(-1);}

        //Cleaner operations
        private final IntOpenHashSet cleanerOperations = new IntOpenHashSet();

        public void reset() {
            this.consumedGeometryBytes = 0;
            this.cleanerOperations.clear();
            this.scatterWriteLocationMap.clear();
            this.currentMaxNodeId = 0;
            this.tlnDelta.clear();
            this.geometrySectionCount = 0;
            this.usedGeometry = 0;
            this.geometryUpload.reset();
        }

        long uploadBytes() {
            long geometry = UploadStream.alignUp(this.geometryUpload.arena.getSize() * 8, UploadStream.BASE_ALLOCATION_ALIGNEMENT);
            long headers = UploadStream.alignUp(this.geometryUpload.dataUploadPoints.size() * 16L, UploadStream.BASE_ALLOCATION_ALIGNEMENT);
            long scatter = UploadStream.alignUp(((this.scatterWriteLocationMap.size() + 3L) / 4) * 80, UploadStream.BASE_ALLOCATION_ALIGNEMENT);
            return geometry + headers + scatter + UploadStream.alignUp(this.cleanerOperations.size() * 8L, UploadStream.BASE_ALLOCATION_ALIGNEMENT);
        }

        //Get or create a scatter write address for the given location
        public long getScatterWritePtr(int location) {
            return this.getScatterWritePtr(location, 0);
        }

        //ensureExtra is used to ensure that allocations are "effectivly" in the same memory block (kinda?)
        public long getScatterWritePtr(int location, int ensureExtra) {
            int loc = this.scatterWriteLocationMap.get(location);
            if (loc == -1) {//Location doesnt exist, create it
                this.ensureScatterBufferCapacity(1+ensureExtra);//Ensure can contain capacity for this + extra
                int baseId = this.scatterWriteLocationMap.size();
                int chunkBase = (baseId/4)*5;//Base uvec4 index
                int innerId   = baseId&3;
                MemoryUtil.memPutInt(this.scatterWriteBuffer.address + (chunkBase*16L) + (innerId*4L), location);//Set the write location
                int writeLocation = (chunkBase+1+innerId);//Write location in uvec4
                this.scatterWriteLocationMap.put(location, writeLocation);
                return this.scatterWriteBuffer.address + (writeLocation*16L);
            } else {
                return this.scatterWriteBuffer.address + (16L*loc);
            }
        }

        private void ensureScatterBufferCapacity(int extra) {
            int requiredChunks = ((this.scatterWriteLocationMap.size()+extra)+3)/4;//4 entries in a chunk
            long requiredSize = requiredChunks*5L*16L;//5 uvec4 per chunk, 16 bytes per uvec4
            if (this.scatterWriteBuffer.size <= requiredSize) {//Needs resize
                long newSize = (long) ((this.scatterWriteBuffer.size*1.5) + extra*80L);
                newSize = ((newSize+79)/80)*80;//Ceil to chunk size

                Logger.info("Expanding scatter update buffer to " + newSize);

                var newBuffer = new MemoryBuffer(newSize);
                this.scatterWriteBuffer.cpyTo(newBuffer.address);
                this.scatterWriteBuffer.free();
                this.scatterWriteBuffer = newBuffer;
            }
        }
    }

    private static class ComputeMemoryCopy {
        public int currentElemCopyAmount;
        public int maxElementAccess;
        private MemoryBuffer scratchHeaderBuffer = new MemoryBuffer(1<<16);
        private MemoryBuffer scratchDataBuffer = new MemoryBuffer(1<<20);

        private final AllocationArena arena = new AllocationArena();
        private final Int2IntOpenHashMap dataUploadPoints = new Int2IntOpenHashMap();//Points to the header index
        {this.dataUploadPoints.defaultReturnValue(-1);}


        public void remove(int point) {
            int header = this.dataUploadPoints.remove(point);
            if (header == -1) {//No upload for point
                return;
            }
            int size = MemoryUtil.memGetInt(this.scratchHeaderBuffer.address + header*16L + 8L);
            this.currentElemCopyAmount -= size;
            //Free the old memory addr from arena
            if (this.arena.free(MemoryUtil.memGetInt(this.scratchHeaderBuffer.address + header*16L)) != size) {
                throw new IllegalStateException("Freed memory not same size as expected");
            }
            if (MemoryUtil.memGetInt(this.scratchHeaderBuffer.address + header*16L + 4L) != point) {
                throw new IllegalStateException("Destination not the same as point");
            }

            //If we were the end upload header, return as we dont need to shuffle
            if (header == this.dataUploadPoints.size()) {
                long A = this.scratchHeaderBuffer.address + header*16L;
                //Zero the memory, for consistancy
                MemoryUtil.memPutLong(A, 0);
                MemoryUtil.memPutLong(A+8, 0);
                return;
            }

            //Else: we need to move the ending upload header from the end to where the freed point was
            int endingPoint = MemoryUtil.memGetInt(this.scratchHeaderBuffer.address + this.dataUploadPoints.size()*16L + 4);
            if (this.dataUploadPoints.get(endingPoint) != this.dataUploadPoints.size()) {
                throw new IllegalStateException("ending header not pointing at end point");
            }

            //Move the end header to the old header location
            long A = this.scratchHeaderBuffer.address + this.dataUploadPoints.size()*16L;
            long B = this.scratchHeaderBuffer.address + header*16L;
            MemoryUtil.memPutLong(B, MemoryUtil.memGetLong(A)); MemoryUtil.memPutLong(A, 0);
            MemoryUtil.memPutLong(B+8, MemoryUtil.memGetLong(A+8)); MemoryUtil.memPutLong(A+8, 0);

            //Update the map
            this.dataUploadPoints.put(endingPoint, header);
        }

        public void upload(int point, MemoryBuffer data) {
            if ((data.size%8)!=0) throw new IllegalStateException("Data must be of size multiple 8");
            int elemSize = (int) (data.size / 8);
            this.maxElementAccess = Math.max(this.maxElementAccess, point + elemSize);
            int header = this.dataUploadPoints.get(point);
            if (header != -1) {
                //If we already have a header location, we just need to reallocate the data
                long headerPtr = this.scratchHeaderBuffer.address + header*16L;
                if (MemoryUtil.memGetInt(headerPtr+4L) != point) {
                    throw new IllegalStateException("Existing destination not the point");
                }
                int pSize = MemoryUtil.memGetInt(headerPtr+8L);//Previous size
                if (pSize == elemSize) {
                    //The data we are replacing is the same size, so just overwrite it, this is the easiest
                    data.cpyTo(this.scratchDataBuffer.address+MemoryUtil.memGetInt(headerPtr)*8L);
                } else {
                    //Dealloc
                    if (this.arena.free(MemoryUtil.memGetInt(headerPtr)) != pSize) {
                        throw new IllegalStateException("Freed allocation not size as expected");
                    }

                    this.currentElemCopyAmount -= pSize;
                    this.currentElemCopyAmount += elemSize;

                    int alloc = this.allocScratchDataPos(elemSize);//New allocation position
                    //Copy data into position
                    data.cpyTo(this.scratchDataBuffer.address+alloc*8L);

                    //Update the header
                    MemoryUtil.memPutInt(headerPtr, alloc);
                    MemoryUtil.memPutInt(headerPtr+8, elemSize);
                }
            } else {
                //We need to create and allocate a new header for the upload
                header = this.dataUploadPoints.size();
                this.dataUploadPoints.put(point, header);

                if (this.scratchHeaderBuffer.size<=header*16L) {
                    //We must resize the header buffer
                    long newSize = Math.max(this.scratchHeaderBuffer.size*2, header*16L);
                    Logger.info("Resizing scratch header buffer to: " + newSize);
                    var newScratch = new MemoryBuffer(newSize);
                    this.scratchHeaderBuffer.cpyTo(newScratch.address);
                    this.scratchHeaderBuffer.free();
                    this.scratchHeaderBuffer = newScratch;
                }

                long headerPtr = this.scratchHeaderBuffer.address + header*16L;//Header resize has happened so this is a stable address

                this.currentElemCopyAmount += elemSize;

                int alloc = this.allocScratchDataPos(elemSize);//New allocation position
                //Copy data into position
                data.cpyTo(this.scratchDataBuffer.address+alloc*8L);

                //Set header data
                MemoryUtil.memPutInt(headerPtr, alloc);
                MemoryUtil.memPutInt(headerPtr+4, point);
                MemoryUtil.memPutInt(headerPtr+8, elemSize);
            }
        }

        //This is done here as it enables easily doing scratch data resizing
        private int allocScratchDataPos(int size) {
            int pos = (int) this.arena.alloc(size);
            if (this.scratchDataBuffer.size <= (pos+size)*8L) {
                //We must resize :cri:
                long newSize = Math.max(this.scratchDataBuffer.size*2, (pos+size)*8L);
                Logger.info("Resizing scratch data buffer to: " + newSize);
                var newScratch = new MemoryBuffer(newSize);
                this.scratchDataBuffer.cpyTo(newScratch.address);
                this.scratchDataBuffer.free();
                this.scratchDataBuffer = newScratch;
            }
            return pos;
        }

        public void reset() {
            this.maxElementAccess = 0;
            this.currentElemCopyAmount = 0;
            this.dataUploadPoints.clear();
            this.arena.reset();
        }

        public void free() {
            this.scratchHeaderBuffer.free(); this.scratchHeaderBuffer = null;
            this.scratchDataBuffer.free(); this.scratchDataBuffer = null;
        }
    }
}
