import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongConsumer;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import net.minecraft.core.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.chunk.*;

public final class IngestSnapshotCheck {
    static final class Storage extends SectionStorage {
        CountDownLatch entered,release;
        public int loadSection(WorldSection section){if(entered!=null){var gate=entered;entered=null;gate.countDown();try{if(!release.await(5,TimeUnit.SECONDS))throw new AssertionError("load gate");}catch(InterruptedException e){throw new RuntimeException(e);}}return 1;}
        public void saveSection(WorldSection section){}
        public void putIdMapping(int id,ByteBuffer data){}
        public Int2ObjectOpenHashMap<byte[]> getIdMappingsData(){return new Int2ObjectOpenHashMap<>();}
        public void flush(){}public void close(){}public void iteratePositions(int level,LongConsumer action){}
    }
    static void check(boolean value,String text){if(!value)throw new AssertionError(text);}
    public static void main(String[] args)throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();var boot=net.minecraft.server.Bootstrap.class.getDeclaredField("isBootstrapped");boot.setAccessible(true);boot.setBoolean(null,true);net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        var registry=new MappedRegistry<Biome>(net.minecraft.core.registries.Registries.BIOME,com.mojang.serialization.Lifecycle.stable());
        var biome=registry.register(Biomes.PLAINS,new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.8f).downfall(.4f).specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build()).mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(BiomeGenerationSettings.EMPTY).build(),com.mojang.serialization.Lifecycle.stable());registry.freeze();
        var ids=new IdMapper<Holder<Biome>>();ids.add(biome);
        var blocks=new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY,Blocks.STONE.defaultBlockState(),PalettedContainer.Strategy.SECTION_STATES);
        var section=new LevelChunkSection(blocks,new PalettedContainer<>(ids,biome,PalettedContainer.Strategy.SECTION_BIOMES));
        var light=new DataLayer(15);var manager=new ServiceManager(i->{});var service=new VoxelIngestService(manager);var storage=new Storage();var world=new WorldEngine(storage);
        world.setSaveCallback((w,s,n,a)->{s.setNotDirty();return false;});
        var enqueue=VoxelIngestService.class.getDeclaredMethod("enqueue",WorldEngine.class,LevelChunkSection.class,int.class,int.class,int.class,DataLayer.class,DataLayer.class,boolean.class);enqueue.setAccessible(true);
        var enqueueFiltered=VoxelIngestService.class.getDeclaredMethod("enqueue",WorldEngine.class,LevelChunkSection.class,int.class,int.class,int.class,DataLayer.class,DataLayer.class,boolean.class,boolean.class);enqueueFiltered.setAccessible(true);
        // Paletted data must remain owned even after the original palette expands.
        enqueue.invoke(service,world,section,0,0,0,light,null,false);
        int i=0;for(var block:net.minecraft.core.registries.BuiltInRegistries.BLOCK){if(i==256)break;blocks.set(i&15,0,i>>4,block.defaultBlockState());i++;}light.set(0,0,0,0);
        manager.tryRunAJob();var result=world.acquire(0,0,0,0);check(world.getMapper().getBlockStateFromBlockId(Mapper.getBlockId(result._unsafeGetRawDataArray()[0])).is(Blocks.STONE),"live palette leaked");check(Mapper.getLightId(result._unsafeGetRawDataArray()[0])==240,"live light leaked");result.release();
        for(i=0;i<32;i++){blocks.set(0,0,0,i==31?Blocks.DIAMOND_BLOCK.defaultBlockState():Blocks.GOLD_BLOCK.defaultBlockState());enqueue.invoke(service,world,section,0,0,0,null,null,false);}
        check(service.getTaskCount()==1,"same-key burst not coalesced");manager.tryRunAJob();check(service.getTaskCount()==0,"duplicate jobs remain");
        result=world.acquire(0,0,0,0);check(world.getMapper().getBlockStateFromBlockId(Mapper.getBlockId(result._unsafeGetRawDataArray()[0])).is(Blocks.DIAMOND_BLOCK),"latest update missing");result.release();
        // Keep first update running; its replacement must not run concurrently.
        storage.entered=new CountDownLatch(1);var entered=storage.entered;storage.release=new CountDownLatch(1);
        enqueue.invoke(service,world,section,100,0,0,null,null,false);var worker=new Thread(manager::tryRunAJob);worker.start();check(entered.await(5,TimeUnit.SECONDS),"worker gate");
        blocks.set(0,0,0,Blocks.GOLD_BLOCK.defaultBlockState());enqueue.invoke(service,world,section,100,0,0,null,null,false);check(manager.tryRunAJob()!=0,"same-key replacement ran concurrently");
        storage.release.countDown();worker.join(5000);check(!worker.isAlive(),"worker stuck");check(service.getTaskCount()==1,"replacement not retained");manager.tryRunAJob();
        // A saturated queue retains existing keys, rejects new normal keys, and wakes final unloads.
        for(i=0;i<512;i++)check((boolean)enqueue.invoke(service,world,section,i+1000,0,0,null,null,false),"budget prematurely full");
        check(!(boolean)enqueue.invoke(service,world,section,2000,0,0,null,null,false),"unbounded queue");
        var accepted=new java.util.concurrent.atomic.AtomicBoolean();var unload=new Thread(()->{try{accepted.set((boolean)enqueue.invoke(service,world,section,2000,0,0,null,null,true));}catch(Exception e){throw new RuntimeException(e);}});unload.start();
        Thread.sleep(30);check(!accepted.get(),"final unload escaped budget");manager.tryRunAJob();unload.join(5000);check(accepted.get(),"final unload not retained");
        // Under save-queue throttling (existingOnly), final unloads still refresh already-pending keys without blocking on new keys.
        blocks.set(0,0,0,Blocks.DIAMOND_BLOCK.defaultBlockState());
        check(!(boolean)enqueueFiltered.invoke(service,world,section,3000,0,0,null,null,true,true),"throttled final unload admitted new key");
        check((boolean)enqueueFiltered.invoke(service,world,section,2000,0,0,null,null,true,true),"throttled final unload dropped existing pending key");
        service.shutdown();check(service.getTaskCount()==0&&!world.isWorldUsed(),"shutdown snapshot/reference leak");
        result=world.acquire(0,1000,0,0);check(world.getMapper().getBlockStateFromBlockId(Mapper.getBlockId(result._unsafeGetRawDataArray()[0])).is(Blocks.DIAMOND_BLOCK),"throttled final unload overwrite lost");result.release();
        manager.shutdown();world.free();
        System.out.println("INGEST_SNAPSHOT_PASS palette expansion, owned light, 32-to-1 coalescing, serial same-key apply, bounded 512 keys, final unload backpressure, throttled existing-key refresh, shutdown drain");
    }
}
