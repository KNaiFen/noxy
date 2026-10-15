import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.LongConsumer;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.config.section.*;
import me.cortex.voxy.common.config.storage.other.CompressionStorageAdaptor;
import me.cortex.voxy.common.config.storage.rocksdb.RocksDBStorageBackend;
import me.cortex.voxy.common.config.compressors.ZSTDCompressor;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.remote.CoverageStore;
import me.cortex.voxy.common.world.service.SectionSavingService;
import sun.misc.Unsafe;

/** Two real service workers save to ZSTD/RocksDB while the receiving thread changes data. */
public final class AsyncCoveredSaveCheck {
    static Field field(Class<?> c,String n)throws Exception{var f=c.getDeclaredField(n);f.setAccessible(true);return f;}
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    public static final class World extends WorldEngine {
        SectionSavingService saving;World(){super(null);}
        public void markDirty(WorldSection s,int flags,int neighbors){if((flags&UPDATE_TYPE_DONT_SAVE)==0)s.markDirty();}
        public boolean saveSection(WorldSection s,boolean nonBlocking,boolean acquired){return saving.enqueueSave(this,s,nonBlocking,acquired);}
    }
    static final class Storage extends SectionStorage {
        final SectionStorage delegate;final AtomicInteger saves=new AtomicInteger();
        CountDownLatch entered,proceed;
        Storage(Path path){delegate=new SectionSerializationStorage(new CompressionStorageAdaptor(new ZSTDCompressor(1),new RocksDBStorageBackend(path.toString())));}
        public int loadSection(WorldSection section){return delegate.loadSection(section);}
        public void saveSection(WorldSection section){saves.incrementAndGet();var waiting=entered;if(waiting!=null){entered=null;waiting.countDown();try{check(proceed.await(5,TimeUnit.SECONDS),"receiver did not release storage");}catch(InterruptedException e){throw new RuntimeException(e);}}delegate.saveSection(section);}
        public void putIdMapping(int id,ByteBuffer data){delegate.putIdMapping(id,data);}public Int2ObjectOpenHashMap<byte[]> getIdMappingsData(){return delegate.getIdMappingsData();}
        public void iteratePositions(int level,LongConsumer consumer){delegate.iteratePositions(level,consumer);}public void flush(){delegate.flush();}public void close(){delegate.close();}
    }
    public static void main(String[] args)throws Exception {
        var root=Files.createTempDirectory(Path.of("."),"async-save-");var storage=new Storage(root.resolve("storage"));
        var unsafe=(Unsafe)field(Unsafe.class,"theUnsafe").get(null);var world=(World)unsafe.allocateInstance(World.class);field(WorldEngine.class,"storage").set(world,storage);
        var manager=new ServiceManager(i->{});world.saving=new SectionSavingService(manager);var coverage=new CoverageStore(root.resolve("coverage"));coverage.remote(0,1,64);world.setCoverage(coverage);
        var section=WorldSection._createRawUntrackedUnsafeSection(2,0,0,0);section.acquire();Arrays.fill(section._unsafeGetRawDataArray(),0);var failure=new AtomicReference<Throwable>();
        var cpu=java.lang.management.ManagementFactory.getThreadMXBean();var workerCpu=new AtomicLong();long receiverCpu=cpu.getCurrentThreadCpuTime();
        long start=System.nanoTime();int redundant=0,peakJobs=0;boolean storageOpen=true;
        try{
            for(int round=0;round<48;round++){
                int mode=round%3;coverage.meshBegin(0,0,0,1);coverage.beginWrite(0,0,0,1);coverage.awaitingSave(section.key);coverage.meshEnd(world,0,0,0,1);section.markDirty();world.saveSection(section,true,false);
                storage.entered=new CountDownLatch(1);storage.proceed=new CountDownLatch(1);var entered=storage.entered;
                Runnable work=()->{long at=cpu.getCurrentThreadCpuTime();try{while(manager.tryRunAJob()==0){} }catch(Throwable error){failure.set(error);}finally{workerCpu.addAndGet(cpu.getCurrentThreadCpuTime()-at);}};
                var first=new Thread(work,"async-save-first");first.start();check(entered.await(5,TimeUnit.SECONDS),"save did not enter real storage");
                synchronized(coverage){coverage.meshBegin(0,0,0,1);if(mode!=0)section._unsafeGetRawDataArray()[0]^=1L<<56;section.markDirty();world.saveSection(section,true,false);if(mode==1)section._unsafeGetRawDataArray()[0]^=1L<<56;coverage.meshEnd(world,0,0,0,1);}
                peakJobs=Math.max(peakJobs,world.saving.getTaskCount());int before=storage.saves.get();
                var second=new Thread(work,"async-save-second");second.start();storage.proceed.countDown();first.join(5000);second.join(5000);check(!first.isAlive()&&!second.isAlive(),"save workers did not finish");if(failure.get()!=null)throw new AssertionError(failure.get());
                check(world.saving.getTaskCount()==0,"save queue did not drain");if(mode!=2)redundant+=storage.saves.get()-before;
                var loaded=WorldSection._createRawUntrackedUnsafeSection(2,0,0,0);loaded.acquire();try{check(storage.loadSection(loaded)==0&&Arrays.equals(loaded._unsafeGetRawDataArray(),section._unsafeGetRawDataArray()),"latest async data not stored");}finally{loaded.release();}
            }
            storage.flush();System.out.printf("ASYNC_SAVE_RESULT rounds=48 saves=%d redundant=%d peak_jobs=%d worker_cpu_s=%.6f receiver_cpu_s=%.6f wall_s=%.6f%n",storage.saves.get(),redundant,peakJobs,workerCpu.get()/1e9,(cpu.getCurrentThreadCpuTime()-receiverCpu)/1e9,(System.nanoTime()-start)/1e9);
            storage.close();storageOpen=false;var reopened=new Storage(root.resolve("storage"));
            var loaded=WorldSection._createRawUntrackedUnsafeSection(2,0,0,0);loaded.acquire();try{check(reopened.loadSection(loaded)==0&&Arrays.equals(loaded._unsafeGetRawDataArray(),section._unsafeGetRawDataArray())&&loaded.getNonEmptyChildren()==section.getNonEmptyChildren(),"RocksDB reopen lost final voxel/occupancy snapshot");}finally{loaded.release();reopened.close();}
            System.out.println("ASYNC_REOPEN_PASS");
            if(!Arrays.asList(args).contains("baseline"))check(storage.saves.get()==64&&redundant==0,"unchanged/restored snapshots caused another serialization");
        }finally{world.saving.shutdown();coverage.closeUnconfirmed();section.release();if(storageOpen)storage.close();try(var files=Files.walk(root)){for(var file:files.sorted(Comparator.reverseOrder()).toList())Files.delete(file);}}
    }
}
