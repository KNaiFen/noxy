import me.cortex.voxy.common.world.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** A failed disk read releases every competing reader and allows a later load. */
public final class LoadFailureCheck {
    public static void main(String[] args) throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var reads = new AtomicInteger(); var failure = new IllegalStateException("expected storage read failure");
        var tracker = new ActiveSectionTracker(1, section -> {
            if (reads.incrementAndGet() == 1) {
                entered.countDown();
                try { if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("gate timeout"); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
                throw failure;
            }
            return 1;
        }, 2);
        var errors = new ConcurrentLinkedQueue<Throwable>(); var threads = new ArrayList<Thread>();
        Runnable load = () -> { try { tracker.acquire(0,0,0,0,false).release(); }
            catch (Throwable e) { errors.add(e); } };
        var owner = new Thread(load); owner.start();
        if (!entered.await(5,TimeUnit.SECONDS)) throw new AssertionError("loader not entered");
        for(int i=0;i<8;i++){var t=new Thread(load);threads.add(t);t.start();}
        try {
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(threads.stream().anyMatch(t->t.getState()!=Thread.State.WAITING)&&System.nanoTime()<until)Thread.sleep(1);
            if(threads.stream().anyMatch(t->t.getState()!=Thread.State.WAITING))throw new AssertionError("readers did not park");
            threads.getFirst().interrupt();
        } finally { release.countDown(); }
        threads.add(owner);
        for(var t:threads){t.join(5000);if(t.isAlive())throw new AssertionError("reader stuck");}
        if(errors.size()!=9||errors.stream().anyMatch(e->e!=failure)||tracker.getLoadedCacheCount()!=0)
            throw new AssertionError("failure propagation or loaded count");
        if(!threads.getFirst().isInterrupted())throw new AssertionError("interrupt lost");
        var loaded=tracker.acquire(0,0,0,0,false);
        var hit=tracker.acquire(0,0,0,0,false);
        if(loaded!=hit||reads.get()!=2)throw new AssertionError("reload/cache hit");
        hit.release();loaded.release();
        if(tracker.getLoadedCacheCount()!=0)throw new AssertionError("reference leak");
        System.out.println("LOAD_FAILURE_PASS parked waiters, original failure, interrupt, retry, cache hit, balanced references");
    }
}
