package me.cortex.voxy.common.world.service;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;

import java.util.concurrent.ConcurrentLinkedDeque;

//TODO: add an option for having synced saving, that is when call enqueueSave, that will instead, instantly
// save to the db, this can be useful for just reducing the amount of thread pools in total
// might have some issues with threading if the same section is saved from multiple threads?
public class SectionSavingService {
    private static final int SOFT_MAX_QUEUE_SIZE = 5_000;

    private final Service service;
    private record SaveEntry(WorldEngine engine, WorldSection section) {}
    private final ConcurrentLinkedDeque<SaveEntry> saveQueue = new ConcurrentLinkedDeque<>();

    public SectionSavingService(ServiceManager sm) {
        this.service = sm.createServiceNoCleanup(() -> this::processJob, 100, "Section saving service");
    }

    private void processJob() {
        var task = this.saveQueue.pop();
        var section = task.section;
        section.assertNotFree();
        try {
            if(task.engine.getCoverage()==null){
                section.setNotDirty();
                if(section.exchangeIsInSaveQueue(false)){task.engine.storage.saveSection(section);section.markStored();}
            }else saveCovered(task.engine,section);
        } catch (Exception e) {
            Logger.error("Section save failed:",WorldEngine.pprintPos(section.key),"queue_jobs=",this.getTaskCount(), e);
        }
        section.release();
    }

    private void saveCovered(WorldEngine world,WorldSection section) {
        var coverage=world.getCoverage();
        synchronized(section){
            var snapshot=WorldSection._createRawUntrackedUnsafeSection(section.lvl,section.x,section.y,section.z);snapshot.acquire();
            try{
                long generation;
                synchronized(coverage){
                    // Keep the queue entry owned until this snapshot is stored and
                    // checked, including updates arriving during storage I/O.
                    section.setNotDirty();
                    generation=coverage.meshGeneration(section.key);section.copyDataTo(snapshot._unsafeGetRawDataArray());
                    snapshot._unsafeSetNonEmptyChildren(section.getNonEmptyChildren());snapshot.addNonEmptyBlockCount(section.getNonEmptyBlockCount());
                }
                boolean stored=false;
                long started=me.cortex.voxy.common.world.remote.RemoteLodDiagnostics.start();
                try{world.storage.saveSection(snapshot);stored=true;}finally{
                    me.cortex.voxy.common.world.remote.RemoteLodDiagnostics.end(me.cortex.voxy.common.world.remote.RemoteLodDiagnostics.Metric.CLIENT_STORAGE_SAVE,started);
                    synchronized(coverage){
                        section.exchangeIsInSaveQueue(false);
                        if(stored){
                            section.markStored();
                            // Mesh generations also track coverage-only changes. A matching stored
                            // snapshot is already complete, even if that generation moved on.
                            boolean dirty=section.setNotDirty();
                            long latest=coverage.meshGeneration(section.key);
                            boolean current=!dirty&&generation==latest
                                    ||section.getNonEmptyChildren()==snapshot.getNonEmptyChildren()
                                    &&java.util.Arrays.equals(section._unsafeGetRawDataArray(),snapshot._unsafeGetRawDataArray());
                            if(current)coverage.saved(section.key,latest);
                            if(!current){section.markDirty();world.saveSection(section,true,false);}
                        }else{
                            // Failed I/O must leave the section eligible for saving again.
                            section.markDirty();
                        }
                    }
                }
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
                while (this.getTaskCount() > SOFT_MAX_QUEUE_SIZE && this.service.isLive()) {
                    if (!this.service.steal()) {
                        break;
                    }
                    this.processJob();
                }
            }

            this.saveQueue.add(new SaveEntry(in, section));
            this.service.execute();
            return true;
        }
        return false;
    }

    public void shutdown() {
        if (this.service.numJobs() != 0) {
            Logger.error("Voxy section saving still in progress, estimated " + this.service.numJobs() + " sections remaining.");
            this.service.blockTillEmpty();
        }
        this.service.shutdown();
        //Manually save any remaining entries
        while (!this.saveQueue.isEmpty()) {
            this.processJob();
        }
    }

    public int getTaskCount() {
        return this.service.numJobs();
    }
}
