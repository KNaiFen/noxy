package me.cortex.voxy.common.world.service;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;

import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import me.cortex.voxy.common.util.Pair;

//TODO: add an option for having synced saving, that is when call enqueueSave, that will instead, instantly
// save to the db, this can be useful for just reducing the amount of thread pools in total
// might have some issues with threading if the same section is saved from multiple threads?
public class SectionSavingService {
    private static final int SOFT_MAX_QUEUE_SIZE = 5_000;
    private static final int FINAL_INGEST_SOFT_LIMIT = 1200;
    private static final int INGEST_SOFT_LIMIT = computeIngestSoftLimit(Runtime.getRuntime().maxMemory());

    static int computeIngestSoftLimit(long maxMemory) {
        if (maxMemory < (1L << 32) - (200L << 20)) return 512;
        if (maxMemory < (6L << 30)) return 800;
        return 1200;
    }

    private final Service service;
    private static final class SaveEntry {
        final WorldEngine engine;
        final WorldSection section;
        boolean failed;
        SaveEntry(WorldEngine engine, WorldSection section) { this.engine=engine;this.section=section; }
    }
    private final ConcurrentLinkedDeque<SaveEntry> saveQueue = new ConcurrentLinkedDeque<>();
    private final AtomicInteger outstanding = new AtomicInteger();
    private volatile long retryAfter;
    private volatile RuntimeException storageFailure;
    private int failures;
    private int failedEntries;
    private boolean closing;

    public SectionSavingService(ServiceManager sm) {
        this.service = sm.createService(() -> new Pair<>(this::processJob, () -> {}), 100,
                "Section saving service", () -> System.nanoTime() >= this.retryAfter);
    }

    private RuntimeException processJob() {
        var task = this.saveQueue.pop();
        var section = task.section;
        section.assertNotFree();
        boolean saved = false;
        RuntimeException finalFailure = null;
        try {
            if(task.engine.getCoverage()==null){
                section.setNotDirty();
                task.engine.storage.saveSection(section);section.markStored();
            }else saveCovered(task.engine,section);
            saved = true;
            synchronized (this) {
                if(task.failed)this.failedEntries--;
                if(this.failedEntries==0){this.failures = 0; this.storageFailure = null; this.retryAfter = 0;}
            }
        } catch (RuntimeException e) {
            section.markDirty();
            synchronized (this) {
                if(!task.failed){task.failed=true;this.failedEntries++;}
                this.storageFailure = e;
                long delayMillis = Math.min(5000, 250L << Math.min(this.failures++, 5));
                this.retryAfter = System.nanoTime() + delayMillis * 1_000_000L;
                Logger.error("Section save failed:",WorldEngine.pprintPos(section.key),"retry_ms=",delayMillis,"retained_jobs=",this.getTaskCount(), e);
            }
            if (!this.closing) {
                this.saveQueue.addFirst(task);
                this.service.execute();
                return null; // Retain the queue flag and reference; updates coalesce into this entry.
            }
            // Shutdown has made its final attempt. Report the failure to the caller,
            // release RAM, and leave coverage unconfirmed rather than claiming a save.
            section.setNotDirty();
            finalFailure = e;
        }
        section.exchangeIsInSaveQueue(false);
        this.outstanding.decrementAndGet();
        if(saved && section.shouldSave())task.engine.saveSection(section,true,false);
        section.release();
        return finalFailure;
    }

    private void saveCovered(WorldEngine world,WorldSection section) {
        var coverage=world.getCoverage();
        synchronized(section){
            var snapshot=WorldSection._createRawUntrackedUnsafeSection(section.lvl,section.x,section.y,section.z);snapshot.acquire();
            try{
                long generation;
                synchronized(coverage){
                    // Keep writes coalesced while waiting for the previous save or
                    // an incoming batch. Only writes after this snapshot need a new job.
                    section.setNotDirty();
                    generation=coverage.meshGeneration(section.key);section.copyDataTo(snapshot._unsafeGetRawDataArray());
                    snapshot._unsafeSetNonEmptyChildren(section.getNonEmptyChildren());snapshot.addNonEmptyBlockCount(section.getNonEmptyBlockCount());
                }
                long started=me.cortex.voxy.common.world.remote.RemoteLodDiagnostics.start();
                try{world.storage.saveSection(snapshot);}finally{me.cortex.voxy.common.world.remote.RemoteLodDiagnostics.end(me.cortex.voxy.common.world.remote.RemoteLodDiagnostics.Metric.CLIENT_STORAGE_SAVE,started);}
                boolean current;
                synchronized(coverage){
                    section.markStored();
                    // Mesh generations also track coverage-only changes. A matching stored
                    // snapshot is already complete, even if that generation moved on.
                    if(generation!=coverage.meshGeneration(section.key)
                            &&section.getNonEmptyChildren()==snapshot.getNonEmptyChildren()
                            &&java.util.Arrays.equals(section._unsafeGetRawDataArray(),snapshot._unsafeGetRawDataArray()))
                        generation=coverage.meshGeneration(section.key);
                    current=coverage.saved(section.key,generation);
                }
                if(!current)section.markDirty();
            }finally{snapshot.release();}
        }
        coverage.checkpointIfDue(world.storage::flush);
    }

    /*
    public void enqueueSave(WorldSection section) {
        if (section._getSectionTracker() != null && section._getSectionTracker().engine != null) {
            this.enqueueSave(section._getSectionTracker().engine, section);
        } else {
            Logger.error("Tried saving world section, but did not have world associated");
        }
    }*/

    public boolean enqueueSave(WorldEngine in, WorldSection section, boolean nonBlocking, boolean sectionAlreadyAcquired) {
        //If its not enqueued for saving then enqueue it
        if (section.exchangeIsInSaveQueue(true)) {
            if (!sectionAlreadyAcquired) {
                section.acquire(); //Acquire the section for use
            }

            //Hard limit the save count to prevent OOM
            if ((!nonBlocking) && this.getTaskCount() > SOFT_MAX_QUEUE_SIZE) {
                //wait a bit
                Thread.yield();
                /*
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }*/
                //If we are still full, process entries in the queue ourselves instead of waiting for the service
                while (this.getTaskCount() > SOFT_MAX_QUEUE_SIZE && this.service.isLive() && this.storageFailure==null) {
                    if (!this.service.steal()) {
                        break;
                    }
                    this.processJob();
                }
            }

            this.outstanding.incrementAndGet();
            this.saveQueue.add(new SaveEntry(in, section));
            if(!this.closing)this.service.execute();
            return true;
        }
        return false;
    }

    public void shutdown() {
        this.service.shutdown();
        this.closing = true;
        RuntimeException failure = null;
        // Producers have stopped. One final attempt per retained entry, without backoff.
        while (!this.saveQueue.isEmpty()) {
            var attemptFailure = this.processJob();
            if(failure == null)failure = attemptFailure;
        }
        if(failure != null)throw new IllegalStateException("Section storage remained unavailable at shutdown; unsaved data was not confirmed", failure);
    }

    public int getTaskCount() {
        return this.outstanding.get();
    }

    public boolean hasStorageFailure() { return this.storageFailure != null; }

    public boolean canAcceptIngest() { return this.storageFailure == null && this.getTaskCount() < INGEST_SOFT_LIMIT; }

    public boolean canAcceptFinalIngest() { return this.storageFailure == null && this.getTaskCount() < FINAL_INGEST_SOFT_LIMIT; }
}
