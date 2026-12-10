package me.cortex.voxy.commonImpl;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.thread.UnifiedServiceThreadPool;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.service.SectionSavingService;
import me.cortex.voxy.common.world.service.VoxelIngestService;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.locks.StampedLock;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

//TODO: add thread access verification (I.E. only accessible on a single thread)
public abstract class VoxyInstance {
    private volatile boolean isRunning = true;
    private final Thread worldCleaner;
    public final BooleanSupplier savingServiceRateLimiter;//Can run if this returns true
    protected final UnifiedServiceThreadPool threadPool;
    protected final SectionSavingService savingService;
    protected final VoxelIngestService ingestService;

    private final StampedLock activeWorldLock = new StampedLock();
    private final HashMap<WorldIdentifier, WorldEngine> activeWorlds = new HashMap<>();

    protected final ImportManager importManager;

    public VoxyInstance() {
        Logger.info("Initializing voxy instance");
        this.threadPool = new UnifiedServiceThreadPool();
        this.savingService = new SectionSavingService(this.getServiceManager());
        this.ingestService = new VoxelIngestService(this.getServiceManager());
        this.importManager = this.createImportManager();
        this.savingServiceRateLimiter = this.savingService::canAcceptIngest;
        this.worldCleaner = new Thread(()->{
            try {
                while (this.isRunning) {
                    java.util.concurrent.locks.LockSupport.parkNanos(1_000_000_000L);
                    if (!this.isRunning) break;
                    this.cleanIdle();
                }
            } catch (Exception e) {
                Logger.error("Exception in world cleaner",e);
            }
        });
        this.worldCleaner.setPriority(Thread.MIN_PRIORITY);
        this.worldCleaner.setName("Active world cleaner");
        this.worldCleaner.setDaemon(true);
        this.worldCleaner.start();
    }

    protected void setNumThreads(int threads) {
        if (threads<0) throw new IllegalArgumentException("Num threads <0");
        if (this.threadPool.setNumThreads(threads)) {
            Logger.info("Dedicated voxy thread pool size: " + threads);
        }
    }

    public void updateDedicatedThreads() {
        this.setNumThreads(3);
    }

    protected ImportManager createImportManager() {
        return new ImportManager();
    }

    public ServiceManager getServiceManager() {
        return this.threadPool.serviceManager;
    }
    public UnifiedServiceThreadPool getThreadPool() {
        return this.threadPool;
    }
    public VoxelIngestService getIngestService() {
        return this.ingestService;
    }
    public int getSavingTaskCount(){return this.savingService.getTaskCount();}
    public boolean hasStorageFailure(){return this.savingService.hasStorageFailure();}
    public boolean canAcceptFinalIngest(){return this.savingService.canAcceptFinalIngest();}
    public ImportManager getImportManager() {
        return this.importManager;
    }

    public WorldEngine getNullable(WorldIdentifier identifier) {
        if (!this.isRunning) return null;
        var cache = identifier.cachedEngineObject;
        if (cache != null) {
            var world = cache.get();
            if (world != null && world.isLive()) {
                if (world.instanceIn != this) {
                    throw new IllegalStateException("World cannot be in identifier cache, alive and not part of this instance");
                }
                if (world.tryMarkActive()) return world;
            }
            identifier.cachedEngineObject = null;
        }

        long stamp = this.activeWorldLock.readLock();
        try {
            var world = this.activeWorlds.get(identifier);
            if (world != null && world.tryMarkActive()) {
                identifier.cachedEngineObject = new WeakReference<>(world);
                return world;
            }
            identifier.cachedEngineObject = null;
            return null;
        } finally {
            this.activeWorldLock.unlockRead(stamp);
        }
    }

    public WorldEngine getOrCreate(WorldIdentifier identifier) {
        return this.getOrCreate(identifier, false);
    }

    public WorldEngine getOrCreate(WorldIdentifier identifier, boolean incrementRef) {
        if (!this.isRunning) {
            Logger.error("Tried getting world object on voxy instance but its not running");
            return null;
        }
        var world = this.getNullable(identifier);
        if (world != null) {
            if (incrementRef ? world.tryAcquireRef() : world.tryMarkActive()) return world;
            identifier.cachedEngineObject = null;
        }
        long stamp = this.activeWorldLock.writeLock();
        try {
            if (!this.isRunning) {
                Logger.error("Tried getting world object on voxy instance but its not running");
                return null;
            }

            world = this.activeWorlds.get(identifier);
            if (world == null || !world.isLive()) {
                this.activeWorlds.remove(identifier);
                world = this.createWorld(identifier);
            }
            if (incrementRef) {
                if (!world.tryAcquireRef()) {
                    this.activeWorlds.remove(identifier);
                    world = this.createWorld(identifier);
                    world.acquireRef();
                }
            } else {
                world.markActive();
            }
            identifier.cachedEngineObject = new WeakReference<>(world);
            return world;
        } finally {
            this.activeWorldLock.unlockWrite(stamp);
        }
    }


    protected abstract SectionStorage createStorage(WorldIdentifier identifier);

    private WorldEngine createWorld(WorldIdentifier identifier) {
        if (!this.isRunning) {
            throw new IllegalStateException("Cannot create world while not running");
        }
        if (this.activeWorlds.containsKey(identifier)) {
            throw new IllegalStateException("Existing world with identifier");
        }
        Logger.info("Creating new world engine: " + identifier.getLongHash() + "@" + System.identityHashCode(this));
        var world = new WorldEngine(this.createStorage(identifier), this);
        world.setSaveCallback(this.savingService::enqueueSave);
        var remote=me.cortex.voxy.common.world.remote.RemoteLodHooks.handler;
        if (remote != null) {
            try {
                remote.worldCreated(world, identifier);
            } catch (RuntimeException | Error failure) {
                try {
                    world.free();
                } catch (RuntimeException | Error cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }
        this.activeWorlds.put(identifier, world);
        return world;
    }

    public void cleanIdle() {
        List<WorldIdentifier> idleWorlds = null;
        {
            long stamp = this.activeWorldLock.readLock();
            try {
                for (var pair : this.activeWorlds.entrySet()) {
                    var world = pair.getValue();
                    if (world.isLive() && world.isWorldIdle()) {
                        if (idleWorlds == null) idleWorlds = new ArrayList<>();
                        idleWorlds.add(pair.getKey());
                    }
                }
            } finally {
                this.activeWorldLock.unlockRead(stamp);
            }
        }

        if (idleWorlds != null) {
            //Shutdown and clear all idle worlds
            long stamp = this.activeWorldLock.writeLock();
            try {
                for (var id : idleWorlds) {
                    var world = this.activeWorlds.get(id);
                    if (world != null && world.tryFreeIfIdle()) {
                        this.activeWorlds.remove(id);
                        id.cachedEngineObject = null;
                        Logger.info("Shutting down idle world: " + id.getLongHash());
                    }
                }
            } finally {
                this.activeWorldLock.unlockWrite(stamp);
            }
        }
    }

    public void addDebug(List<String> debug) {
        debug.add("MemoryBuffer, Count/Size (mb): " + MemoryBuffer.getCount() + "/" + (MemoryBuffer.getTotalSize()/1_000_000));
        //TODO: fixme, doing this.activeWorlds.values() is not thread safe
        debug.add("I/S/AWSC: " + this.ingestService.getTaskCount() + "/" + this.savingService.getTaskCount() + "/[" + this.activeWorlds.values().stream().map(a->""+a.getActiveSectionCount()).collect(Collectors.joining(", ")) + "]");//Active world section count
    }

    public void shutdown() {
        var remote=me.cortex.voxy.common.world.remote.RemoteLodHooks.handler;
        if (remote != null) {
            try {
                remote.beforeShutdown();
            } catch (RuntimeException | LinkageError e) {
                Logger.error("Remote LOD shutdown hook failed; continuing Noxy shutdown", e);
            }
        }
        Logger.info("Shutting down voxy instance");
        this.isRunning = false;
        java.util.concurrent.locks.LockSupport.unpark(this.worldCleaner);
        try {
            this.worldCleaner.join();
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
        this.cleanIdle();

        if (!this.activeWorlds.isEmpty()) {
            long stamp = this.activeWorldLock.readLock();
            try {
                for (var world : this.activeWorlds.values()) {
                    this.importManager.cancelImport(world);
                }
            } finally {
                this.activeWorldLock.unlockRead(stamp);
            }
        }

        try {this.ingestService.shutdown();} catch (Exception e) {Logger.error(e);}
        try {this.savingService.shutdown();} catch (Exception e) {Logger.error(e);}


        long stamp = this.activeWorldLock.writeLock();
        try {
            if (!this.activeWorlds.isEmpty()) {
                boolean printedNotice = false;
                for (var world : new ArrayList<>(this.activeWorlds.values())) {
                    if (world.isWorldUsed()) {
                        if (!printedNotice) {
                            printedNotice = true;
                            Logger.error("Not all worlds shutdown, force closing worlds");
                        }
                        this.activeWorldLock.unlockWrite(stamp);
                        stamp = 0;
                        while (world.isWorldUsed()) {
                            try {
                                //noinspection BusyWait
                                Thread.sleep(10);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new RuntimeException(e);
                            }
                        }
                        stamp = this.activeWorldLock.writeLock();
                    }
                    //Free the world
                    world.free();
                }
                this.activeWorlds.clear();
            }

            try {this.threadPool.shutdown();} catch (Exception e) {Logger.error(e);}

            if (!this.activeWorlds.isEmpty()) {
                throw new IllegalStateException("Not all worlds shutdown");
            }
            Logger.info("Instance shutdown");
        } finally {
            if (stamp != 0) this.activeWorldLock.unlockWrite(stamp);
        }
    }

    public boolean isIngestEnabled(WorldIdentifier worldId) {
        return true;
    }

    public boolean isRunning() {
        return this.isRunning;
    }
}
