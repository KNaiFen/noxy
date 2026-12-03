package me.cortex.voxy.client.core.rendering.building;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import me.cortex.voxy.client.core.model.IdNotYetComputedException;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;

import java.util.List;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Consumer;

//TODO: Add a render cache


//TODO: to add remove functionallity add a "defunked" variable to the build task and set it to true on remove
// and process accordingly
public class RenderGenerationService {
    private static final int MAX_HOLDING_SECTION_COUNT = 1000;

    public static final AtomicInteger MESH_FAILED_COUNTER = new AtomicInteger();
    private static final AtomicInteger COUNTER = new AtomicInteger();
    private static final class BuildTask {
        WorldSection section;
        final long position;
        boolean hasDoneModelRequestInner;
        boolean hasDoneModelRequestOuter;
        int attempts;
        int addin;
        boolean running;
        boolean dirty;
        long priority = Long.MIN_VALUE;
        private BuildTask(long position) {
            this.position = position;
        }
        private void updatePriority() {
            int unique = COUNTER.incrementAndGet();
            int lvl = WorldEngine.MAX_LOD_LAYER-WorldEngine.getLevel(this.position);
            lvl = Math.min(lvl, 3);//Make the 2 highest quality have equal priority
            this.priority = (((lvl*3L + Math.min(this.attempts, 3))*2 + this.addin) <<32) + Integer.toUnsignedLong(unique);
            if(me.cortex.voxy.common.world.remote.RemoteLodHooks.worldId!=null)this.priority&=0xffffffffL;
            this.addin = 0;
        }
    }

    private final AtomicInteger holdingSectionCount = new AtomicInteger();//Used to limit section holding

    private final AtomicInteger taskQueueCount = new AtomicInteger();
    private final PriorityBlockingQueue<BuildTask> taskQueue = new PriorityBlockingQueue<>(5000, (a,b)-> Long.compareUnsigned(a.priority, b.priority));
    private final StampedLock taskMapLock = new StampedLock();
    private final Long2ObjectOpenHashMap<BuildTask> taskMap = new Long2ObjectOpenHashMap<>(5000);

    private final WorldEngine world;
    private final ModelBakerySubsystem modelBakery;
    private Consumer<BuiltSection> resultConsumer;
    private boolean waitForConsumption;
    private final java.util.function.LongConsumer buildCompletion = this::finishConsumedTask;
    private final boolean emitMeshlets;

    private final Service service;
    private final Set<BuildTask> parkedTasks = new HashSet<>();
    private boolean stopping;
    private final java.util.concurrent.atomic.AtomicLong nextRetryDiagnostic = new java.util.concurrent.atomic.AtomicLong();
    private java.util.function.LongSupplier pendingUploadBytes = () -> 0;

    public void setPendingUploadBytes(java.util.function.LongSupplier supplier) {
        this.pendingUploadBytes = supplier;
    }


    /*
    public RenderGenerationService(WorldEngine world, ModelBakerySubsystem modelBakery, ServiceManager sm, boolean emitMeshlets) {
        this(world, modelBakery, sm, emitMeshlets, ()->true);
    }*/

    public RenderGenerationService(WorldEngine world, ModelBakerySubsystem modelBakery, ServiceManager sm, boolean emitMeshlets) {
        this.emitMeshlets = emitMeshlets;
        this.world = world;
        this.modelBakery = modelBakery;

        this.service = sm.createService(()->{
            //Thread local instance of the factory
            var factory = new RenderDataFactory(this.world, this.modelBakery.factory, this.emitMeshlets);
            IntOpenHashSet seenMissed = new IntOpenHashSet(128);
            return new Pair<>(() -> {
                this.processJob(factory, seenMissed);
            }, factory::free);
        }, 10, "Section mesh generation service", () ->
                this.pendingUploadBytes.getAsLong() < ((long) NoxyRenderConfig.CONFIG.meshQueueLimitMiB << 20));
        this.service.setConcurrencyLimit(() -> NoxyRenderConfig.CONFIG.meshBuildConcurrency);
    }

    public void setResultConsumer(Consumer<BuiltSection> consumer) {
        this.resultConsumer = consumer;
    }
    public void setResultConsumer(Consumer<BuiltSection> consumer, boolean waitForConsumption) {
        this.resultConsumer = consumer;
        this.waitForConsumption = waitForConsumption;
    }

    //NOTE: the biomes are always fully populated/kept up to date

    //Asks the Model system to bake all blocks that currently dont have a model
    private void computeAndRequestRequiredModels(IntOpenHashSet seenMissedIds, int bitMsk, long[] auxData) {
        final var factory = this.modelBakery.factory;
        for (int i = 0; i < 6; i++) {
            if ((bitMsk&(1<<i))==0) continue;
            for (int j = 0; j < 32*32; j++) {
                int block = Mapper.getBlockId(auxData[j+(i*32*32)]);
                if (block != 0 && !factory.hasModelForBlockId(block)) {
                    if (seenMissedIds.add(block)) {
                        this.modelBakery.requestBlockBake(block);
                    }
                }
            }
        }
    }

    private void computeAndRequestRequiredModels(IntOpenHashSet seenMissedIds, WorldSection section) {
        //Know this is... very much not safe, however it reduces allocation rates and other garbage, am sure its "fine"
        final var factory = this.modelBakery.factory;
        for (long state : section._unsafeGetRawDataArray()) {
            int block = Mapper.getBlockId(state);
            if (block != 0 && !factory.hasModelForBlockId(block)) {
                if (seenMissedIds.add(block)) {
                    this.modelBakery.requestBlockBake(block);
                }
            }
        }
    }

    private WorldSection acquireSection(long pos) {
        return this.world.acquireIfExists(pos);
    }

    private static boolean putTaskFirst(long pos) {
        //Level 3 or 4
        return WorldEngine.getLevel(pos) > 2;
    }

    //TODO: add a generated render data cache
    private void processJob(RenderDataFactory factory, IntOpenHashSet seenMissedIds) {
        BuildTask task = this.taskQueue.poll();
        this.taskQueueCount.decrementAndGet();
        long runningStamp=this.taskMapLock.writeLock();
        task.running=true;
        this.taskMapLock.unlockWrite(runningStamp);
        var appearance = this.modelBakery.factory.appearance();
        WorldSection section = task.section;
        var sectionWorld = section == null ? this.world : section.getWorldEngine();
        var coverage = sectionWorld == null ? null : sectionWorld.getCoverage();
        long lookupGeneration = 0;
        BuiltSection mesh = null;
        RuntimeException buildFailure = null;

        try {
            factory.setSeasonalSnow(appearance.snow());
            // Capture the lookup generation even when a failed attempt has no geometry.
            if (coverage != null) {
                lookupGeneration = coverage.meshGeneration(task.position);
                if (section == null) {
                    coverage.prepareMesh(task.position);
                    lookupGeneration = coverage.meshGeneration(task.position);
                }
            }
            if (section == null) section = this.acquireSection(task.position);
            if (section != null) {
                section.assertNotFree();
                mesh = factory.generateMesh(section);
            }
        } catch (IdNotYetComputedException e) {
            if (NoxyRenderConfig.CONFIG.rebuildDiagnostics) {
                long now = System.nanoTime();
                long next = this.nextRetryDiagnostic.get();
                if (now >= next && this.nextRetryDiagnostic.compareAndSet(next, now + 1_000_000_000L)) {
                    me.cortex.voxy.common.Logger.info("Noxy mesh retry position=" + task.position + " missing=" + e.id
                            + " block=" + e.isIdBlockId + " attempts=" + task.attempts
                            + " baked=" + (e.isIdBlockId && this.modelBakery.factory.hasModelForBlockId(e.id))
                            + " model_pending=" + this.modelBakery.getProcessingCount());
                }
            }
            //Request the block
            if (e.isIdBlockId) {
                //TODO: maybe move this to _after_ task as been readded to queue??
                if (!this.modelBakery.factory.hasModelForBlockId(e.id)) {
                    if (seenMissedIds.add(e.id)) {
                        this.modelBakery.requestBlockBake(e.id);
                    }
                }
            }

            if (task.hasDoneModelRequestOuter || task.hasDoneModelRequestInner) {
                MESH_FAILED_COUNTER.incrementAndGet();
            }

            if (task.hasDoneModelRequestInner && task.hasDoneModelRequestOuter) {
                task.attempts++;
            } else {
                if (task.hasDoneModelRequestInner) {
                    task.attempts++;//This is because it can be baking and just model thing isnt keeping up
                }

                if (!task.hasDoneModelRequestInner) {
                    //The reason for the extra id parameter is that we explicitly add/check against the exception id due to e.g. requesting accross a chunk boarder wont be captured in the request
                    if (e.auxData == null)//the null check this is because for it to be, the inner must already be computed
                        this.computeAndRequestRequiredModels(seenMissedIds, section);
                    task.hasDoneModelRequestInner = true;
                }
                //If this happens... aahaha painnnn
                if (task.hasDoneModelRequestOuter) {
                    task.attempts++;
                }

                if ((!task.hasDoneModelRequestOuter) && e.auxData != null) {
                    this.computeAndRequestRequiredModels(seenMissedIds, e.auxBitMsk, e.auxData);
                    task.hasDoneModelRequestOuter = true;
                }

                task.addin = WorldEngine.getLevel(task.position)>2?1:0;//Single time addin which gives the models time to bake before the task executes
            }

            //Keep the lock on the section, and attach it to the task, this prevents needing to re-aquire it later
            if (task.section == null) {
                if (this.holdingSectionCount.get() < MAX_HOLDING_SECTION_COUNT) {
                    this.holdingSectionCount.incrementAndGet();
                    task.section = section;
                } else {
                    section.release();
                }
            }

            task.updatePriority();
            long stamp=this.taskMapLock.writeLock();
            task.running=false;
            task.dirty=false; // The model retry will read the latest section.
            this.taskMapLock.unlockWrite(stamp);
            this.taskQueueCount.incrementAndGet();
            if (NoxyRenderConfig.CONFIG.waitForModels) {
                this.parkUntilModel(task, e.id, e.isIdBlockId);
            } else {
                this.taskQueue.add(task);
                if (this.service.isLive()) {//Only execute if were not dead
                    this.service.execute();//Since we put in queue, release permit
                }
            }
            return;
        } catch (RuntimeException e) {
            buildFailure = e;
        } catch (Error e) {
            this.releaseJobSection(task, section);
            this.finishTask(task);
            throw e;
        }

        this.releaseJobSection(task, section);
        if (buildFailure != null) {
            me.cortex.voxy.common.Logger.error("Unable to build mesh at " + WorldEngine.pprintPos(task.position), buildFailure);
        }
        if (mesh == null) {
            mesh = BuiltSection.empty(task.position);
            mesh.stamp(coverage, lookupGeneration);
        }
        mesh.stampAppearance(this.modelBakery.factory, appearance.generation());
        this.publishResult(task, mesh);
    }

    private void releaseJobSection(BuildTask task, WorldSection section) {
        if (task.section != null) {
            this.holdingSectionCount.decrementAndGet();
            task.section = null;
        }
        if (section != null) section.release();
    }

    private void publishResult(BuildTask task, BuiltSection mesh) {
        if (this.waitForConsumption && this.resultConsumer != null) mesh.onBuildConsumed(this.buildCompletion);
        else this.finishTask(task);
        if (this.resultConsumer != null) {
            this.resultConsumer.accept(mesh);
        } else {
            mesh.free();
        }
    }

    private void finishConsumedTask(long position) {
        long stamp = this.taskMapLock.readLock();
        BuildTask task = this.taskMap.get(position);
        this.taskMapLock.unlockRead(stamp);
        this.finishTask(task);
    }

    private void finishTask(BuildTask task) {
        long stamp=this.taskMapLock.writeLock();
        task.running=false;
        if(task.dirty){
            task.dirty=false;
            task.updatePriority();
            this.taskQueueCount.incrementAndGet();
            this.taskQueue.add(task);
            if(this.service.isLive())this.service.execute();
        }else if(this.taskMap.remove(task.position)!=task){
            throw new IllegalStateException();
        }
        this.taskMapLock.unlockWrite(stamp);
    }

    private void parkUntilModel(BuildTask task, int id, boolean blockId) {
        synchronized (this.parkedTasks) {
            if (this.stopping) {
                this.taskQueue.add(task);
                if (this.service.isLive()) this.service.execute();
                return;
            }
            this.parkedTasks.add(task);
            // Capture the ID only, never retain the exception's temporary neighbour array.
            this.modelBakery.factory.awaitModel(id, blockId, () -> {
                synchronized (this.parkedTasks) {
                    if (!this.parkedTasks.remove(task)) return;
                    this.taskQueue.add(task);
                    this.service.execute();
                }
            });
        }
    }


    public void enqueueTask(long pos) {
        if (!this.service.isLive()) {
            return;
        }
        long stamp = this.taskMapLock.writeLock();
        BuildTask task = this.taskMap.get(pos);
        boolean isOurs=task==null;
        if(isOurs){task=new BuildTask(pos);this.taskMap.put(pos,task);}
        else if(task.running)task.dirty=true;
        this.taskMapLock.unlockWrite(stamp);

        if (isOurs) {//If its not ours we dont care about it
            //Set priority and insert into queue and execute
            task.updatePriority();
            this.taskQueue.add(task);
            this.taskQueueCount.incrementAndGet();
            this.service.execute();
        }
    }

    /*
    public void enqueueTask(int lvl, int x, int y, int z) {
        this.enqueueTask(WorldEngine.getWorldSectionId(lvl, x, y, z));
    }
    */

    public void shutdown() {
        synchronized (this.parkedTasks) {
            this.stopping = true;
            for (var task : this.parkedTasks) {
                this.taskQueue.add(task);
                this.service.execute();
            }
            this.parkedTasks.clear();
        }
        //Steal and free as much work as possible
        while (this.service.numJobs() != 0) {
            int i = this.service.drain();
            if (i == 0) break;
            {
                long stamp = this.taskMapLock.writeLock();
                for (int j = 0; j < i; j++) {
                    var task = this.taskQueue.remove();
                    if (task.section != null) {
                        task.section.release();
                        this.holdingSectionCount.decrementAndGet();
                    }
                    if (this.taskMap.remove(task.position) != task) {
                        throw new IllegalStateException();
                    }
                }
                this.taskMapLock.unlockWrite(stamp);
                this.taskQueueCount.addAndGet(-i);
            }
        }

        //Shutdown the threads
        this.service.shutdown();

        //Cleanup any remaining data
        while (!this.taskQueue.isEmpty()) {
            var task = this.taskQueue.remove();
            this.taskQueueCount.decrementAndGet();
            if (task.section != null) {
                task.section.release();
                this.holdingSectionCount.decrementAndGet();
            }

            long stamp = this.taskMapLock.writeLock();
            if (this.taskMap.remove(task.position) != task) {
                throw new IllegalStateException();
            }
            this.taskMapLock.unlockWrite(stamp);
        }
        if (this.taskQueueCount.get() != 0) {
            throw new IllegalStateException();
        }
    }

    private long lastChangedTime = 0;
    public void addDebugData(List<String> debug) {
        if (System.currentTimeMillis()-this.lastChangedTime > 100) {
            MESH_FAILED_COUNTER.set(0);
            this.lastChangedTime = System.currentTimeMillis();
        }
        debug.add("RSSQ/TFC: " + this.taskQueueCount.get() + "/" + MESH_FAILED_COUNTER.get());//render section service queue, Task Fail Counter

    }

    public int getTaskCount() {
        return this.taskQueueCount.get();
    }
}
