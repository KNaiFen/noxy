import java.nio.ByteBuffer;
import java.util.function.LongConsumer;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.service.SectionSavingService;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.other.Mapper;

public final class SaveFailureCheck {
    static class Storage extends SectionStorage {
        int attempts; boolean fail=true; long value; Runnable duringSave;
        Runnable duringFailure;
        final RuntimeException error=new IllegalStateException("expected disk failure");
        public int loadSection(WorldSection section){return 1;}
        public void saveSection(WorldSection section){synchronized(this){attempts++;}if(fail){if(duringFailure!=null)duringFailure.run();throw error;}value=section._unsafeGetRawDataArray()[0];if(duringSave!=null){var action=duringSave;duringSave=null;action.run();}}
        public void putIdMapping(int id,ByteBuffer data){}
        public Int2ObjectOpenHashMap<byte[]> getIdMappingsData(){return new Int2ObjectOpenHashMap<>();}
        public void flush(){}public void close(){}public void iteratePositions(int level,LongConsumer action){}
    }
    static void check(boolean condition,String message){if(!condition)throw new AssertionError(message);}
    public static void main(String[] args)throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        var boot=net.minecraft.server.Bootstrap.class.getDeclaredField("isBootstrapped");boot.setAccessible(true);boot.setBoolean(null,true);net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        for(boolean permanent:new boolean[]{false,true}){
            var storage=new Storage();var world=new WorldEngine(storage);var manager=new ServiceManager(i->{});
            var saving=new SectionSavingService(manager);world.setSaveCallback(saving::enqueueSave);
            var section=world.acquire(0,0,0,0);section.markDirty();world.saveSection(section);
            manager.tryRunAJob();check(storage.attempts==1&&!section.isStored(),"failed write confirmed");
            check(saving.getTaskCount()==1&&!saving.canAcceptIngest(),"failed task must retain budget and pause ingest");
            for(int i=0;i<32;i++){section._unsafeGetRawDataArray()[0]=i;section.markDirty();check(!world.saveSection(section),"failed saves must coalesce");}
            for(int i=0;i<1000;i++)manager.tryRunAJob();
            check(storage.attempts==1,"backoff was bypassed");
            if(!permanent){
                storage.fail=false;storage.duringSave=()->{section._unsafeGetRawDataArray()[0]=99;section.markDirty();world.saveSection(section);};
                Thread.sleep(275);while(saving.getTaskCount()!=0)manager.tryRunAJob();
                check(storage.attempts==3&&storage.value==99&&section.isStored(),"retry must persist latest and in-flight update");
                check(saving.canAcceptIngest(),"ingest did not resume");section.release();saving.shutdown();
            }else{
                section.release();long start=System.nanoTime();
                try{saving.shutdown();throw new AssertionError("permanent failure not reported");}
                catch(IllegalStateException e){check(e.getCause()==storage.error,"original failure lost");}
                check(storage.attempts==2&&System.nanoTime()-start<1_000_000_000L,"shutdown retried without bound");
            }
            check(saving.getTaskCount()==0&&world.getActiveSectionCount()==0,"save reference leaked");
            manager.shutdown();world.free();
        }
        var storage = new Storage();
        var failedTogether = new java.util.concurrent.CyclicBarrier(2);
        storage.duringFailure = () -> {
            try { failedTogether.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (Exception e) { throw new AssertionError(e); }
        };
        var world = new WorldEngine(storage);
        var manager = new ServiceManager(i -> {});
        var saving = new SectionSavingService(manager);
        world.setSaveCallback(saving::enqueueSave);
        var failed = world.acquire(0,0,0,0);
        failed.markDirty(); world.saveSection(failed); failed.release();
        var waiting = world.acquire(0,1,0,0);
        waiting.markDirty(); world.saveSection(waiting); waiting.release();
        var secondJob = new java.util.concurrent.FutureTask<>(manager::tryRunAJob);
        Thread.ofPlatform().daemon().start(secondJob);
        check(manager.tryRunAJob()==0 && secondJob.get(5, java.util.concurrent.TimeUnit.SECONDS)==0, "save jobs did not finish");
        check(storage.attempts==2 && saving.getTaskCount()==2, "expected two retained failures");
        storage.fail = false;
        saving.shutdown(); manager.shutdown();
        check(storage.attempts==4 && !world.isWorldUsed(), "successful final retries must release both sections");
        world.free();

        var readError = new IllegalStateException("parent read failed");
        var parentFailure = new WorldEngine(new Storage() {
            @Override public int loadSection(WorldSection section) {
                if (section.lvl == 1) throw readError;
                return 1;
            }
        });
        parentFailure.setSaveCallback((w,s,n,a)->{s.setNotDirty();return false;});
        var source = VoxelizedSection.createEmpty().setPosition(0,0,0).zero();
        source.section[0] = Mapper.withBlockBiome(0,1,0);
        source.lvl0NonAirCount = 1;
        try {
            WorldUpdater.insertUpdate(parentFailure, source);
            throw new AssertionError("Parent load failure lost");
        } catch (IllegalStateException e) {
            check(e == readError, "Wrong parent load failure");
        }
        check(parentFailure.getActiveSectionCount() == 0, "child section leaked after parent load failure");
        parentFailure.free();

        var mappingFailure = new IllegalStateException("mapping write failed");
        var mappings = new Storage() {
            boolean reject = true;
            final Int2ObjectOpenHashMap<byte[]> ids = new Int2ObjectOpenHashMap<>();
            @Override public void putIdMapping(int id, ByteBuffer data) {
                if (this.reject) { this.reject = false; throw mappingFailure; }
                byte[] copy = new byte[data.remaining()]; data.get(copy); ids.put(id, copy);
            }
            @Override public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() { return ids; }
        };
        var mapper = new Mapper(mappings);
        var stone = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
        try {
            mapper.getIdForBlockState(stone);
            throw new AssertionError("Mapping failure lost");
        } catch (IllegalStateException e) {
            check(e == mappingFailure, "Wrong mapping failure");
        }
        check(mapper.getBlockStateCount() == 1, "Failed mapping published");
        check(mapper.getIdForBlockState(stone) == 1, "Failed mapping consumed an ID");
        check(new Mapper(mappings).getIdForBlockState(stone) == 1, "Mapping not durable across reopen");

        var instance = new me.cortex.voxy.commonImpl.VoxyInstance() {
            boolean fail = true;
            @Override protected SectionStorage createStorage(me.cortex.voxy.commonImpl.WorldIdentifier id) {
                if (this.fail) { this.fail = false; throw mappingFailure; }
                return new Storage();
            }
        };
        var identifier = new me.cortex.voxy.commonImpl.WorldIdentifier(net.minecraft.world.level.Level.OVERWORLD, 0, null);
        try {
            instance.getOrCreate(identifier);
            throw new AssertionError("Create-world failure lost");
        } catch (IllegalStateException e) {
            check(e == mappingFailure, "Wrong create-world failure");
        }
        var retry = new java.util.concurrent.FutureTask<>(() -> instance.getOrCreate(identifier));
        Thread.ofPlatform().daemon().start(retry);
        check(retry.get(5,java.util.concurrent.TimeUnit.SECONDS).isLive(), "World lock remained held after creation failed");
        instance.shutdown();

        var root = java.nio.file.Files.createTempDirectory(java.nio.file.Path.of("."), "coverage-close-");
        try {
            for (boolean failFlush : new boolean[] {true, false}) {
                var path = root.resolve(failFlush ? "flush" : "close");
                var covered = new WorldEngine(new Storage() {
                    @Override public void flush() { if (failFlush) throw mappingFailure; }
                    @Override public void close() { if (!failFlush) throw mappingFailure; }
                });
                var coverage = new me.cortex.voxy.common.world.remote.CoverageStore(path);
                covered.setCoverage(coverage);
                coverage.beginWrite(0,0,0,1);
                coverage.received(0,0,0,1,0,false);
                covered.free();
                var reopened = new me.cortex.voxy.common.world.remote.CoverageStore(path);
                try {
                    check(!reopened.hasFull(0,0,0), "Coverage was confirmed after storage closing failed");
                } finally {
                    reopened.closeUnconfirmed();
                }
            }
        } finally {
            try (var files = java.nio.file.Files.walk(root)) {
                for (var file : files.sorted(java.util.Comparator.reverseOrder()).toList()) java.nio.file.Files.delete(file);
            }
        }
        System.out.println("SAVE_FAILURE_PASS retained budget, backoff, successful and failed shutdown, parent read failure, mapping durability and world lock");
    }
}
