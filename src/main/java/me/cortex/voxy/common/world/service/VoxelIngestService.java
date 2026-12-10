package me.cortex.voxy.common.world.service;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldUpdater;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import me.cortex.voxy.commonImpl.compat.SableCompat;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import java.util.ArrayDeque;
import java.util.HashMap;

public class VoxelIngestService {
    private static final ThreadLocal<VoxelizedSection> SECTION_CACHE = ThreadLocal.withInitial(VoxelizedSection::createEmpty);
    private final Service service;
    // At most two 128 KiB estimated snapshots per key (running + replacement),
    // capped at 512 keys. No LevelChunk or live palette crosses threads.
    private static final int MAX_PENDING = 512;
    private record Key(WorldEngine world, int x, int y, int z) {}
    private record Snapshot(PalettedContainer<BlockState> blocks, PalettedContainerRO<Holder<Biome>> biomes,
                            DataLayer blockLight, DataLayer skyLight, boolean empty) {}
    private static final class Pending {
        final Key key; Snapshot latest;
        Pending(Key key, Snapshot latest){this.key=key;this.latest=latest;}
    }
    private final HashMap<Key,Pending> pending = new HashMap<>();
    private final ArrayDeque<Pending> ingestQueue = new ArrayDeque<>();
    private boolean stopping;
    private boolean pressureReported;

    public VoxelIngestService(ServiceManager pool) {
        this.service = pool.createServiceNoCleanup(()->this::processJob, 5000, "Ingest service");
    }

    private void processJob() {
        Pending task; Snapshot snapshot;
        synchronized(this.pending){
            task=this.ingestQueue.removeFirst();
            snapshot=task.latest;task.latest=null;
        }
        try {
            var key=task.key;var vs=SECTION_CACHE.get().setPosition(key.x,key.y,key.z);
            var converted=snapshot.empty?vs.zero():WorldConversionFactory.convertAndMip(vs,key.world.getMapper(),
                    snapshot.blocks,snapshot.biomes,snapshot.blockLight,snapshot.skyLight);
            WorldUpdater.insertUpdate(key.world,converted);
        } finally {
            synchronized(this.pending){
                if(task.latest!=null){this.ingestQueue.addLast(task);if(!this.stopping)this.service.execute();}
                else {this.pending.remove(task.key);task.key.world.releaseRef();this.pressureReported=false;this.pending.notifyAll();}
            }
        }
    }

    private boolean enqueue(WorldEngine world,LevelChunkSection section,int x,int y,int z,DataLayer block,DataLayer sky,boolean finalUpdate){
        return this.enqueue(world,section,x,y,z,block,sky,finalUpdate,false);
    }

    private boolean enqueue(WorldEngine world,LevelChunkSection section,int x,int y,int z,DataLayer block,DataLayer sky,boolean finalUpdate,boolean existingOnly){
        synchronized(this.pending){
            if(this.stopping)return false;
            var coverage=world.getCoverage();
            if(coverage!=null&&coverage.remote())return false;
            var key=new Key(world,x,y,z);var existing=this.pending.get(key);
            if(existingOnly&&existing==null)return false;
            while(finalUpdate&&existing==null&&this.pending.size()>=MAX_PENDING&&!this.stopping){
                // An unload has no later event to retry. Bound RAM by backpressuring
                // this rare saturated path, rather than dropping its final state.
                if(world.instanceIn!=null&&!world.instanceIn.canAcceptFinalIngest())return false;
                try{this.pending.wait(10);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException("Interrupted retaining final chunk snapshot",e);}
                existing=this.pending.get(key);
            }
            if(this.stopping)return false;
            if(existing==null&&this.pending.size()>=MAX_PENDING){
                if(!this.pressureReported){Logger.warn("Local ingest snapshot budget full; new sections deferred until a later update/unload");this.pressureReported=true;}
                return false;
            }
            // Capture on the calling chunk owner, while queue publication is excluded.
            // Copy compact palette storage, never expand 4096 BlockState references.
            Snapshot snapshot;
            if(section.hasOnlyAir()&&block==null&&sky==null)snapshot=new Snapshot(null,null,null,null,true);
            else {
                var source=section.getBiomes();PalettedContainerRO<Holder<Biome>> biomes;
                if(source instanceof PalettedContainer<Holder<Biome>> palette)biomes=palette.copy();
                else {var copy=source.recreate();for(int by=0;by<4;by++)for(int bz=0;bz<4;bz++)for(int bx=0;bx<4;bx++)copy.getAndSetUnchecked(bx,by,bz,source.get(bx,by,bz));biomes=copy;}
                snapshot=new Snapshot(section.getStates().copy(),biomes,block==null?null:block.copy(),sky==null?null:sky.copy(),false);
            }
            if(existing!=null){existing.latest=snapshot;return true;}
            world.acquireRef();var task=new Pending(key,snapshot);this.pending.put(key,task);this.ingestQueue.addLast(task);this.service.execute();return true;
        }
    }

    private static boolean shouldIngestSection(LevelChunkSection section, int cx, int cy, int cz) {
        return true;
    }

    public boolean enqueueIngest(WorldEngine engine, LevelChunk chunk) {
        return !SableCompat.isPlotChunk(chunk) && this.enqueueIngest(engine,chunk,false);
    }

    private boolean enqueueIngest(WorldEngine engine, LevelChunk chunk,boolean finalUpdate) {
        boolean saveThrottled = false;
        boolean finalSaveThrottled = false;
        if (engine.instanceIn != null) {
            if (engine.instanceIn.hasStorageFailure()) return false;
            if (!engine.instanceIn.savingServiceRateLimiter.getAsBoolean()) {
                if (!finalUpdate) return false;
                saveThrottled = true;
                finalSaveThrottled = !engine.instanceIn.canAcceptFinalIngest();
            }
        }
        var remote=me.cortex.voxy.common.world.remote.RemoteLodHooks.handler;
        if(remote!=null&&remote.handles(engine))return !saveThrottled&&remote.ingestColumn(engine,chunk);
        var coverage=engine.getCoverage();
        if(coverage!=null&&coverage.remote())return false;
        if (!this.service.isLive()) {
            return false;
        }
        if (!engine.isLive()) {
            throw new IllegalStateException("Tried inserting chunk into WorldEngine that was not alive");
        }

        engine.markActive();

        var lightingProvider = chunk.getLevel().getLightEngine();
        boolean gotLighting = false;

        int i = chunk.getMinSection() - 1;
        boolean allEmpty = true;
        for (var section : chunk.getSections()) {
            i++;
            if (section == null || !shouldIngestSection(section, chunk.getPos().x, i, chunk.getPos().z)) continue;
            allEmpty&=section.hasOnlyAir();
            //if (section.isEmpty()) continue;
            var pos = SectionPos.of(chunk.getPos(), i);
            if (lightingProvider.getDebugSectionType(LightLayer.SKY, pos) != LayerLightSectionStorage.SectionType.LIGHT_AND_DATA && lightingProvider.getDebugSectionType(LightLayer.BLOCK, pos) != LayerLightSectionStorage.SectionType.LIGHT_AND_DATA)
                continue;
            gotLighting = true;
        }

        if (allEmpty&&!gotLighting) {
            //Special case all empty chunk columns, we need to clear it out
            i = chunk.getMinSection() - 1;
            boolean anyUpdated = false;
            for (var section : chunk.getSections()) {
                i++;
                if (section == null || !shouldIngestSection(section, chunk.getPos().x, i, chunk.getPos().z)) continue;
                boolean accepted = this.enqueue(engine,section,chunk.getPos().x,i,chunk.getPos().z,null,null,finalUpdate,finalSaveThrottled);
                if(finalSaveThrottled){anyUpdated|=accepted;continue;}
                if(!accepted)return false;
            }
            return !finalSaveThrottled || anyUpdated;
        }

        if (!gotLighting) {
            return false;
        }

        var blp = lightingProvider.getLayerListener(LightLayer.BLOCK);
        var slp = lightingProvider.getLayerListener(LightLayer.SKY);


        i = chunk.getMinSection() - 1;
        boolean anyUpdated = false;
        for (var section : chunk.getSections()) {
            i++;
            if (section == null || !shouldIngestSection(section, chunk.getPos().x, i, chunk.getPos().z)) continue;
            //if (section.isEmpty()) continue;
            var pos = SectionPos.of(chunk.getPos(), i);

            var bl = blp.getDataLayerData(pos);

            var sl = slp.getDataLayerData(pos);

            //If its null for either, assume failure to obtain lighting and ignore section
            //if (blNone && slNone) {
            //    continue;
            //}
            boolean accepted = this.enqueue(engine,section,chunk.getPos().x,i,chunk.getPos().z,bl,sl,finalUpdate,finalSaveThrottled);
            if(finalSaveThrottled){anyUpdated|=accepted;continue;}
            if(!accepted)return false;
        }
        return !finalSaveThrottled || anyUpdated;
    }

    public int getTaskCount() {
        synchronized(this.pending){return this.pending.size();}
    }

    public void shutdown() {
        synchronized(this.pending){this.stopping=true;this.pending.notifyAll();}
        this.service.shutdown();
        // Preserve the last accepted unload update before the saving service closes.
        RuntimeException failure=null;
        while(!this.ingestQueue.isEmpty())try{this.processJob();}catch(RuntimeException e){
            if(failure==null)failure=e;else failure.addSuppressed(e);
        }
        if(failure!=null)throw failure;
    }

    //Utility method to ingest a chunk into the given WorldIdentifier or world
    public static boolean tryIngestChunk(WorldIdentifier worldId, LevelChunk chunk) {
        return !SableCompat.isPlotChunk(chunk) && tryIngestChunk(worldId,chunk,false);
    }
    private static boolean tryIngestChunk(WorldIdentifier worldId, LevelChunk chunk,boolean finalUpdate) {
        if (worldId == null) return false;
        var instance = VoxyCommon.getInstance();
        if (instance == null) return false;
        if (!instance.isIngestEnabled(worldId)) return false;
        var engine = instance.getOrCreate(worldId);
        if (engine == null) return false;
        return instance.getIngestService().enqueueIngest(engine, chunk,finalUpdate);
    }

    //Try to automatically ingest the chunk into the correct world
    public static boolean tryAutoIngestChunk(LevelChunk chunk) {
        return !SableCompat.isPlotChunk(chunk) && tryIngestChunk(WorldIdentifier.of(chunk.getLevel()), chunk, false);
    }

    public static boolean ingestBeforeUnload(LevelChunk chunk) {
        return !SableCompat.isPlotChunk(chunk) && tryIngestChunk(WorldIdentifier.of(chunk.getLevel()),chunk,true);
    }

    private boolean rawIngest0(WorldEngine engine, LevelChunkSection section, int x, int y, int z, DataLayer bl, DataLayer sl) {
        if(!engine.instanceIn.savingServiceRateLimiter.getAsBoolean())return false;
        var remote=me.cortex.voxy.common.world.remote.RemoteLodHooks.handler;
        if(remote!=null&&remote.handles(engine)){remote.ingestSection(engine,section,x,y,z,bl,sl);return true;}
        return this.enqueue(engine,section,x,y,z,bl,sl,false);
    }

    public static boolean rawIngest(Level level, WorldIdentifier id, LevelChunkSection section, int x, int y, int z, DataLayer bl, DataLayer sl) {
        if (id == null || SableCompat.isPlotChunk(level, x, z)) return false;
        var engine = id.getOrCreateEngine();
        if (engine == null) return false;
        return rawIngest(engine, section, x, y, z, bl, sl);
    }

    public static boolean rawIngest(Level level, WorldEngine engine, LevelChunkSection section, int x, int y, int z, DataLayer bl, DataLayer sl) {
        return !SableCompat.isPlotChunk(level, x, z) && rawIngest(engine, section, x, y, z, bl, sl);
    }

    private static boolean rawIngest(WorldEngine engine, LevelChunkSection section, int x, int y, int z, DataLayer bl, DataLayer sl) {
        if (!shouldIngestSection(section, x, y, z)) return false;
        if (engine.instanceIn == null) return false;
        if (!engine.instanceIn.isIngestEnabled(null)) return false;//TODO: dont pass in null
        return engine.instanceIn.getIngestService().rawIngest0(engine, section, x, y, z, bl, sl);
    }
}
