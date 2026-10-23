import java.nio.ByteBuffer;
import java.util.function.LongConsumer;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.service.SectionSavingService;

public final class SaveFailureCheck {
    static final class Storage extends SectionStorage {
        int attempts; boolean fail=true; long value; Runnable duringSave;
        final RuntimeException error=new IllegalStateException("expected disk failure");
        public int loadSection(WorldSection section){return 1;}
        public void saveSection(WorldSection section){attempts++;if(fail)throw error;value=section._unsafeGetRawDataArray()[0];if(duringSave!=null){var action=duringSave;duringSave=null;action.run();}}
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
        System.out.println("SAVE_FAILURE_PASS retained budget, 32 updates coalesced, backoff, latest retry, in-flight change, bounded failed shutdown");
    }
}
