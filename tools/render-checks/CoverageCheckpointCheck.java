import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.concurrent.*;
import me.cortex.voxy.common.world.remote.*;

/** Real RocksDB checkpoints interleaved with receive/save; no game or user cache. */
public final class CoverageCheckpointCheck {
    private static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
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
                byte[] guard=ByteBuffer.allocate(9).put((byte)3).putLong(CoverageStore.node(4,0,0,0)).array();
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
            check(coverage.column(0,0,0,1).equals(new CoverageStore.Stamp(21,1)),"latest durable coverage reopens");
            check(coverage.directory(0,0,false).column(0).equals(new CoverageStore.Stamp(21,1)),"directory matches durable page");
            System.out.println("COVERAGE_CHECKPOINT_PASS concurrent flush/write, stale snapshot, pending save, failure retry, reopen");
        }finally{
            pool.shutdownNow();check(pool.awaitTermination(10,TimeUnit.SECONDS),"checkpoint worker stopped");coverage.closeUnconfirmed();
            try(var files=Files.walk(root)){for(var file:files.sorted(java.util.Comparator.reverseOrder()).toList())Files.delete(file);}
        }
    }
}
