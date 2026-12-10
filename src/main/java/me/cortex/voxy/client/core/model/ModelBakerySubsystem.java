package me.cortex.voxy.client.core.model;


import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.other.Mapper;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

public class ModelBakerySubsystem {
    //Redo to just make it request the block faces with the async texture download stream which
    // basicly solves all the render stutter due to the baking

    private final ModelStore storage = new ModelStore();
    public final ModelFactory factory;
    private final Mapper mapper;

    private final Thread processingThread;
    private volatile boolean isRunning = true;
    private volatile Throwable processingThreadException;
    public ModelBakerySubsystem(Mapper mapper) {
        this.mapper = mapper;
        try {this.factory = new ModelFactory(mapper, this.storage);}
        catch(RuntimeException | Error failure){this.storage.free();throw failure;}
        this.processingThread = new Thread(()->{//TODO replace this with something good/integrate it into the async processor so that we just have less threads overall
            while (this.isRunning) {
                do {
                    Integer state;
                    while (this.isRunning && (state = this.newStates.poll()) != null) this.requestBlockBake(state);
                } while (this.isRunning && this.factory.processAllThings());
                LockSupport.park();
            }
        }, "Model factory processor");
        this.processingThread.setUncaughtExceptionHandler((t,e)->{
            this.isRunning = false;
            if (e == null) {
                e = new RuntimeException("unhandled excpetion not added");
            }
            this.processingThreadException = e;
        });
    }

    public void start() { this.processingThread.start(); }

    public void tick(long totalBudget) {
        this.tick(totalBudget, true);
    }

    public void tick(long totalBudget, boolean allowDeferFirst) {
        if (this.processingThreadException != null) {
            Logger.error(this.processingThreadException.getStackTrace().toString(), this.processingThreadException);
            throw new RuntimeException(this.processingThreadException);
        }
        if (this.factory.processUploads(totalBudget, allowDeferFirst)) LockSupport.unpark(this.processingThread);
    }

    public void shutdown() {
        synchronized (this) {
            this.isRunning = false;
        }
        LockSupport.unpark(this.processingThread);
        try {
            this.processingThread.join();
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }

        this.factory.free();
        this.storage.free();
    }

    //This is on this side only and done like this as only worker threads call this code
    private final ReentrantLock seenIdsLock = new ReentrantLock();
    private final ReentrantLock enqueueLock = new ReentrantLock();
    private final IntOpenHashSet seenIds = new IntOpenHashSet(6000);//TODO: move to a lock free concurrent hashmap
    public void requestBlockBake(int blockId) {
        int sourceId = blockId & (ModelFactory.SNOW_VARIANT - 1);
        if (blockId < 0 || blockId >= (ModelFactory.SNOW_VARIANT << 1)
                || (blockId >= ModelFactory.SNOW_VARIANT && this.factory.seasonalSnow == null)
                || this.mapper.getBlockStateCount() <= sourceId) {
            Logger.error("Error, got bakeing request for out of range state id. StateId: " + blockId + " max id: " + this.mapper.getBlockStateCount(), new Exception());
            return;
        }
        this.seenIdsLock.lock();
        if (!this.seenIds.add(blockId)) {
            this.seenIdsLock.unlock();
            return;
        }
        this.seenIdsLock.unlock();
        this.enqueueLock.lock();
        this.factory.addEntry(blockId);
        this.enqueueLock.unlock();
        LockSupport.unpark(this.processingThread);
    }

    private final java.util.concurrent.ConcurrentLinkedQueue<Integer> newStates = new java.util.concurrent.ConcurrentLinkedQueue<>();

    public synchronized void addState(Mapper.StateEntry state) {
        if (!this.isRunning || state.id == Mapper.AIR) return;
        this.newStates.add(state.id);
        LockSupport.unpark(this.processingThread);
    }

    public synchronized void addBiome(Mapper.BiomeEntry biomeEntry) {
        if (!this.isRunning) return;
        this.factory.addBiome(biomeEntry);
        LockSupport.unpark(this.processingThread);
    }

    public void refreshSeason(me.cortex.voxy.client.compat.SeasonalSnow snapshot) {
        this.factory.refreshSeason(snapshot);
        LockSupport.unpark(this.processingThread);
    }

    public void addDebugData(List<String> debug) {
        debug.add(String.format("IF/MC: %03d, %04d", this.factory.getInflightCount(),  this.factory.getBakedCount()));//Model bake queue/in flight/model baked count
    }

    public ModelStore getStore() {
        return this.storage;
    }

    public boolean areQueuesEmpty() {
        return this.newStates.isEmpty() && this.factory.getInflightCount() == 0;
    }

    public int getProcessingCount() {
        return this.factory.getInflightCount();
    }
}
