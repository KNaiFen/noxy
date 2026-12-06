import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.Arrays;
import java.util.concurrent.*;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.remote.*;
import sun.misc.Unsafe;

/** Real RocksDB checkpoints interleaved with receive/save; no game or user cache. */
public final class CoverageCheckpointCheck {
    private static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    private static byte[] guard(int pageY){return ByteBuffer.allocate(9).put((byte)3).putLong(CoverageStore.node(4,0,pageY,0)).array();}
    private static final class World extends WorldEngine {
        CoverageDatabase db;
        byte[] guard;
        World(){super(null);}
        @Override public WorldSection acquire(int l,int x,int y,int z){
            check(db.get(guard)[0]==1,"refinement must set the guard before acquiring voxels");
            var section=WorldSection._createRawUntrackedUnsafeSection(l,x,y,z);
            section.acquire();Arrays.fill(section._unsafeGetRawDataArray(),Mapper.AIR);return section;
        }
    }
    public static void main(String[] args)throws Exception {
        var root=Files.createTempDirectory(Path.of("."),"checkpoint-check-");
        var path=root.resolve("coverage");var pool=Executors.newSingleThreadExecutor();
        CoverageStore coverage=new CoverageStore(path);coverage.remote(0,1,64);
        try{
            coverage.beginWrite(0,0,0,1);coverage.received(0,0,0,10,2,false);
            CoverageStore current=coverage;
            var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
            var checkpoint=pool.submit(()->current.checkpoint(()->{
                entered.countDown();try{if(!release.await(5,TimeUnit.SECONDS))throw new AssertionError("flush release");}
                catch(InterruptedException e){Thread.currentThread().interrupt();throw new RuntimeException(e);}
            }));
            check(entered.await(5,TimeUnit.SECONDS),"checkpoint reached flush");
            try{
                check(!Thread.holdsLock(current),"test does not own coverage");
                // A stalled disk flush must not own coverage or stop another page's reception.
                current.beginWrite(32,0,0,1);current.received(32,0,0,30,1,false);
                current.beginWrite(0,0,0,1);current.received(0,0,0,11,1,false);
                current.checkpoint(()->{throw new AssertionError("overlapping checkpoint");});
            }finally{release.countDown();}
            checkpoint.get(5,TimeUnit.SECONDS);
            current.closeUnconfirmed();coverage=new CoverageStore(path);coverage.remote(0,1,64);
            check(coverage.column(0,0,0,1).level()==5,"write during flush remains unsafe after reopen");
            check(coverage.column(32,0,0,1).level()==5,"new page during flush remains unsafe");
            coverage.beginWrite(0,0,0,1);coverage.received(0,0,0,20,2,false);
            final CoverageStore writing=coverage;
            var db=CoverageStore.openDatabase(path.resolveSibling("coverage.rocksdb")).join();
            try{
                // Hold only the database writer: checkpoint must release coverage after copying.
                synchronized(db){
                    var worker=new java.util.concurrent.atomic.AtomicReference<Thread>();
                    checkpoint=pool.submit(()->{worker.set(Thread.currentThread());writing.checkpoint(()->{});});
                    long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                    while((worker.get()==null||worker.get().getState()!=Thread.State.BLOCKED)&&System.nanoTime()<until)Thread.sleep(1);
                    check(worker.get()!=null&&worker.get().getState()==Thread.State.BLOCKED,"snapshot waits for database write");
                    writing.beginWrite(0,0,0,1);writing.received(0,0,0,21,1,false);
                }
                checkpoint.get(5,TimeUnit.SECONDS);
                byte[] guard=guard(0);
                check(db.get(guard)[0]==1,"changed snapshot cannot clear unsafe guard");
                long node=CoverageStore.node(0,0,0,0);writing.awaitingSave(node);
                writing.checkpoint(()->{throw new AssertionError("pending page must not be flushed");});
                check(writing.saved(node,writing.meshGeneration(node)),"current save acknowledged");
                try{writing.checkpoint(()->{throw new IllegalStateException("injected flush failure");});throw new AssertionError("flush failure hidden");}
                catch(IllegalStateException expected){check(expected.getMessage().equals("injected flush failure"),"expected failure");}
                check(db.get(guard)[0]==1,"failed flush leaves unsafe guard");
                writing.checkpoint(()->{});check(db.get(guard)[0]==0,"unchanged saved page committed");
            }finally{CoverageStore.closeDatabase(path.resolveSibling("coverage.rocksdb"));}
            coverage.closeUnconfirmed();coverage=new CoverageStore(path);coverage.remote(0,1,64);
            check(coverage.directory(0,0,false).column(0).equals(new CoverageStore.Stamp(21,1)),"directory matches durable page");
            check(coverage.column(0,0,0,1).equals(new CoverageStore.Stamp(21,1)),"latest durable coverage reopens");

            coverage.remote(-1,1,64);
            coverage.beginWrite(0,0,-1,1);
            for(int y=-1;y<=0;y++)coverage.received(0,y,0,22,4,false);
            var refining=coverage;var dbPath=path.resolveSibling("coverage.rocksdb");
            db=CoverageStore.openDatabase(dbPath).join();
            try{
                // No received() here: only beginWrite() can invalidate the two snapshots.
                refining.checkpoint(()->refining.beginWrite(0,0,-1,1));
                for(int py=-1;py<=0;py++)check(db.get(guard(py))[0]==1,"beginWrite must invalidate both page snapshots");
                refining.checkpoint(()->{});
                for(long version:new long[]{22,21}){
                    refining.restrict(0,0,-1,1,version);
                    for(int py=-1;py<=0;py++)check(db.get(guard(py))[0]==0,"non-authoritative no-op restrict set a guard");
                    refining.checkpoint(()->{throw new AssertionError("no-op restrict queued a page for checkpoint");});
                }
                check(refining.column(0,0,-1,1).equals(new CoverageStore.Stamp(22,4)),"coarse coverage remains committed");
                var unsafeField=Unsafe.class.getDeclaredField("theUnsafe");unsafeField.setAccessible(true);
                var world=(World)((Unsafe)unsafeField.get(null)).allocateInstance(World.class);
                world.db=db;world.guard=guard(0);world.setCoverage(refining);
                var source=VoxelizedSection.createEmpty().setPosition(0,0,0);
                Arrays.fill(source.section,Mapper.composeMappingId((byte)15,1,0));source.lvl0NonAirCount=4096;
                var batch=new RemoteLodWorld.Batch(world);
                try{
                    synchronized(refining){RemoteLodWorld.insertSparse(world,source,0,22,false,batch);}
                    check(refining.column(0,0,0,1).equals(new CoverageStore.Stamp(22,0)),"same-version fine voxels accepted");
                }finally{batch.abort();}
            }finally{CoverageStore.closeDatabase(dbPath);}
            coverage.closeUnconfirmed();coverage=new CoverageStore(path);coverage.remote(-1,1,64);
            check(coverage.column(0,0,0,1).level()==5,"unconfirmed refinement must invalidate old coarse coverage on reopen");
            check(coverage.column(0,0,-1,0).equals(new CoverageStore.Stamp(22,4)),"untouched vertical page remains committed");
            System.out.println("COVERAGE_CHECKPOINT_PASS concurrent flush/write, stale snapshot across pages, pending save, failure retry, no-op restrict, guarded refinement and reopen");
        }finally{
            pool.shutdownNow();check(pool.awaitTermination(10,TimeUnit.SECONDS),"checkpoint worker stopped");coverage.closeUnconfirmed();
            try(var files=Files.walk(root)){for(var file:files.sorted(java.util.Comparator.reverseOrder()).toList())Files.delete(file);}
        }
    }
}
