import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.function.LongConsumer;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.remote.*;
import me.cortex.voxy.common.world.service.SectionSavingService;
import sun.misc.Unsafe;

/** Exercise real covered save jobs, including mutations while a snapshot is stored. */
public final class CoveredSaveCheck {
    static Field field(Class<?> c,String n)throws Exception{var f=c.getDeclaredField(n);f.setAccessible(true);return f;}
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    static final class Storage extends SectionStorage {
        int saves;Runnable duringSave;long[] data;byte children;
        public int loadSection(WorldSection section){if(data==null)return 1;System.arraycopy(data,0,section._unsafeGetRawDataArray(),0,data.length);section._unsafeSetNonEmptyChildren(children);return 0;}
        public void saveSection(WorldSection section){saves++;data=section.copyData();children=section.getNonEmptyChildren();var action=duringSave;duringSave=null;if(action!=null)action.run();}
        public void putIdMapping(int id,ByteBuffer data){}
        public Int2ObjectOpenHashMap<byte[]> getIdMappingsData(){return new Int2ObjectOpenHashMap<>();}
        public void flush(){}public void close(){}public void iteratePositions(int level,LongConsumer action){}
    }
    public static final class World extends WorldEngine {
        Map<Long,WorldSection> sections;SectionSavingService saving;int publishes;
        World(){super(null);}
        public WorldSection acquire(int l,int x,int y,int z){var s=sections.computeIfAbsent(getWorldSectionId(l,x,y,z),k->{var v=WorldSection._createRawUntrackedUnsafeSection(l,x,y,z);v.acquire();Arrays.fill(v._unsafeGetRawDataArray(),Mapper.AIR);return v;});s.acquire();return s;}
        public void markDirty(WorldSection s,int flags,int neighbors){publishes++;if((flags&UPDATE_TYPE_DONT_SAVE)==0)s.markDirty();}
        public boolean saveSection(WorldSection s,boolean nonBlocking,boolean acquired){return saving.enqueueSave(this,s,nonBlocking,acquired);}
    }
    public static void main(String[] args)throws Exception{
        var root=Files.createTempDirectory(Path.of("."),"covered-save-check-");var path=root.resolve("coverage");
        var u=(Unsafe)field(Unsafe.class,"theUnsafe").get(null);var world=(World)u.allocateInstance(World.class);
        world.sections=new HashMap<>();var storage=new Storage();field(WorldEngine.class,"storage").set(world,storage);
        field(WorldEngine.class,"isLive").setBoolean(world,true);
        var manager=new ServiceManager(i->{});world.saving=new SectionSavingService(manager);
        var coverage=new CoverageStore(path);coverage.remote(0,1,64);world.setCoverage(coverage);
        var source=VoxelizedSection.createEmpty();source.setPosition(0,0,0);Arrays.fill(source.section,Mapper.AIR);
        try{
            for(int round=1;round<=2;round++){
                coverage.restrict(0,0,0,1,round);coverage.meshBegin(0,0,0,1);
                var batch=new RemoteLodWorld.Batch(world);RemoteLodWorld.insertSparse(world,source,2,round,true,batch);batch.finish();coverage.meshEnd(world,0,0,0,1);
                while(world.saving.getTaskCount()!=0)manager.tryRunAJob();
                check(storage.saves==3,"initial AIR must save once; identical stored AIR must not save again");
            }
            var section=world.sections.get(WorldEngine.getWorldSectionId(2,0,0,0));
            for(Object lock:List.of(section,coverage)){
                int before=storage.saves;
                var failure=new java.util.concurrent.atomic.AtomicReference<Throwable>();
                Thread worker;boolean coalesced=true;
                synchronized(lock){
                    section.markDirty();coverage.awaitingSave(section.key);world.saveSection(section,true,false);
                    worker=new Thread(()->{try{manager.tryRunAJob();}catch(Throwable error){failure.set(error);}},"covered-save-lock-check");worker.start();
                    long deadline=System.nanoTime()+5_000_000_000L;
                    while(worker.getState()!=Thread.State.BLOCKED&&worker.isAlive()&&System.nanoTime()<deadline)Thread.sleep(1);
                    check(worker.getState()==Thread.State.BLOCKED,"save must be waiting for the held snapshot lock");
                    synchronized(coverage){for(int update=0;update<31;update++){
                        section._unsafeGetRawDataArray()[0]^=1L<<56;section.markDirty();
                        coalesced&=!world.saveSection(section,true,false);
                    }}
                }
                worker.join(5000);check(!worker.isAlive(),"save worker did not finish");
                if(failure.get()!=null)throw new AssertionError("save worker failed",failure.get());
                while(world.saving.getTaskCount()!=0)manager.tryRunAJob();
                check(coalesced,"writes before the snapshot must coalesce while waiting for its lock");
                check(world.saving.getTaskCount()==0&&storage.saves==before+1,"waiting mutations must produce exactly one stored snapshot");
                check(Arrays.equals(storage.data,section._unsafeGetRawDataArray()),"waiting mutations were not persisted");
            }
            final CoverageStore writing=coverage;
            for(int mode=0;mode<3;mode++){
                coverage.beginWrite(0,0,0,1);coverage.awaitingSave(section.key);world.saveSection(section,true,false);int before=storage.saves;final int mutation=mode;
                storage.duringSave=()->{synchronized(writing){writing.meshBegin(0,0,0,1);if(mutation==1)section._unsafeGetRawDataArray()[0]^=1L<<56;if(mutation==2)section._unsafeSetNonEmptyChildren((byte)1);writing.meshEnd(world,0,0,0,1);}};
                manager.tryRunAJob();check(world.saving.getTaskCount()==(mode==0?0:1),"coverage-only update is complete; light/occupancy mutation requires another save");
                while(world.saving.getTaskCount()!=0)manager.tryRunAJob();check(storage.saves-before==(mode==0?1:2),"save count");
                check(Arrays.equals(storage.data,section._unsafeGetRawDataArray())&&storage.children==section.getNonEmptyChildren(),"latest snapshot persisted");
            }
            var tracker=new ActiveSectionTracker(1,storage::loadSection,2);var loaded=tracker.acquire(2,0,0,0,false);check(loaded.isStored(),"loaded data retains stored state");loaded.release();
            var absent=new ActiveSectionTracker(1,s->1,2);loaded=absent.acquire(2,0,0,0,false);check(!loaded.isStored(),"new AIR still needs its first save");loaded.release();
            coverage.checkpoint(storage::flush);coverage.closeUnconfirmed();coverage=new CoverageStore(path);coverage.remote(0,1,64);world.setCoverage(coverage);
            check(coverage.column(0,0,0,1).equals(new CoverageStore.Stamp(2,2)),"AIR coverage survives checkpoint/reopen");
            var deferred=new RemoteLodWorld.Batch(world);int beforeDeferred=storage.saves;
            Arrays.fill(source.section,Mapper.composeMappingId((byte)15,1,0));
            for(int round=3;round<=4;round++){
                synchronized(coverage){coverage.restrict(0,0,0,1,round);coverage.meshBegin(0,0,0,1);RemoteLodWorld.insertSparse(world,source,2,round,false,deferred);deferred.publish();coverage.meshEnd(world,0,0,0,1);}
                check(world.saving.getTaskCount()==0&&storage.saves==beforeDeferred,"published network response saved before the writeback boundary");
                check(coverage.column(0,0,0,1).equals(new CoverageStore.Stamp(round,2)),"deferred save delayed visible coverage");
                coverage.checkpoint(storage::flush);
                var pending=(Map<?,?>)field(CoverageStore.class,"pendingSaves").get(coverage);
                check(pending.values().stream().anyMatch(v->!((Set<?>)v).isEmpty()),"checkpoint confirmed a retained unsaved node");
            }
            deferred.finish();while(world.saving.getTaskCount()!=0)manager.tryRunAJob();
            check(storage.saves==beforeDeferred+3,"shared parent writeback was not coalesced across responses");
            coverage.checkpoint(storage::flush);coverage.closeUnconfirmed();coverage=new CoverageStore(path);coverage.remote(0,1,64);world.setCoverage(coverage);
            check(coverage.column(0,0,0,1).equals(new CoverageStore.Stamp(4,2)),"deferred writeback did not survive checkpoint/reopen");
            var beforeOverwrite = world.publishes;
            check(!RemoteLodHooks.handles(world), "fixture must have no active remote handler");
            WorldUpdater.insertUpdate(world,source);
            check(world.publishes == beforeOverwrite && coverage.column(0,0,0,1).equals(new CoverageStore.Stamp(4,2)),
                    "local update overwrote remote coverage while receiver was inactive");
            for (int page=1;page<=12;page++) coverage.column(page*32,0,0,1);
            coverage.remote(0,1,1);
            check(coverage.usage().pages() == 8, "reduced coverage budget did not evict excess pages");
            coverage.column(13*32,0,0,1);
            check(coverage.usage().pages() == 8, "coverage page miss exceeded reduced budget");
            System.out.println("COVERED_SAVE_PASS initial AIR, unchanged revisions, section/coverage lock wait coalescing, coverage-only generation, concurrent light/occupancy writes, load state and checkpoint reopen");
        }finally{
            while(world.saving.getTaskCount()!=0)manager.tryRunAJob();world.saving.shutdown();for(var s:world.sections.values()){check(s.getRefCount()==1,"reference leak");s.release();}coverage.closeUnconfirmed();
            try(var files=Files.walk(root)){for(var file:files.sorted(Comparator.reverseOrder()).toList())Files.delete(file);}
        }
    }
}
