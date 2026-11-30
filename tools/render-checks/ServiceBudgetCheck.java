import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.util.Pair;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Real shared-pool selection: capped jobs leave other services runnable and drain on shutdown. */
public class ServiceBudgetCheck {
    public static void main(String[] args) throws Exception {
        var manager = new ServiceManager(i -> {});
        var active = new AtomicInteger(); var maximum = new AtomicInteger(); var completed = new AtomicInteger();
        var budget = new AtomicInteger(2); var admitted = new AtomicBoolean(true);
        var release = new CountDownLatch(1); var entered = new CountDownLatch(2);
        Service service = manager.createService(() -> new Pair<>(() -> {
            int running = active.incrementAndGet(); maximum.accumulateAndGet(running, Math::max); entered.countDown();
            try { if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Release timeout"); }
            catch (InterruptedException e) { throw new RuntimeException(e); }
            finally { active.decrementAndGet(); }
            completed.incrementAndGet();
        }, () -> {}), 10, "limited mesh", admitted::get);
        service.setConcurrencyLimit(budget::get);
        for (int i=0;i<100;i++) service.execute();
        var pool = Executors.newFixedThreadPool(8);
        var futures = new java.util.ArrayList<Future<?>>();
        for (int i=0;i<8;i++) futures.add(pool.submit(() -> manager.tryRunAJob()));
        if (!entered.await(10,TimeUnit.SECONDS) || active.get()!=2) throw new AssertionError("Concurrency cap");
        var other = new AtomicInteger();
        var otherService = manager.createServiceNoCleanup(() -> other::incrementAndGet, 1, "other");
        otherService.execute();
        if(manager.tryRunAJob()!=0 || other.get()!=1) throw new AssertionError("Other service starved");
        admitted.set(false); release.countDown();
        for(var future:futures) future.get(10,TimeUnit.SECONDS);
        if(maximum.get()!=2 || manager.tryRunAJob()!=3) throw new AssertionError("Budget not enforced");
        admitted.set(true); budget.set(1);
        while(service.numJobs()!=0) manager.tryRunAJob();
        if(completed.get()!=100) throw new AssertionError("Lost queued jobs");
        service.shutdown(); otherService.shutdown(); manager.shutdown(); pool.shutdown();

        var failedManager = new ServiceManager(i -> {});
        var broken = failedManager.createServiceNoCleanup(() -> { throw new AssertionError("context creation failure"); }, 1);
        broken.execute();
        try {
            failedManager.tryRunAJob();
            throw new AssertionError("Context creation failure lost");
        } catch (AssertionError e) {
            if (!"context creation failure".equals(e.getMessage())) throw e;
        }
        var stopped = new FutureTask<>(() -> { broken.shutdown(); failedManager.shutdown(); return null; });
        Thread.ofPlatform().daemon().start(stopped);
        stopped.get(5, TimeUnit.SECONDS);

        var publishing = new CountDownLatch(1);
        var finishPublish = new CountDownLatch(1);
        var racingManager = new ServiceManager(i -> {
            publishing.countDown();
            try { if (!finishPublish.await(5, TimeUnit.SECONDS)) throw new AssertionError("Publish timeout"); }
            catch (InterruptedException e) { throw new RuntimeException(e); }
        });
        var racing = racingManager.createServiceNoCleanup(() -> () -> {}, 1);
        var submit = new FutureTask<>(racing::execute, null);
        Thread.ofPlatform().daemon().start(submit);
        if (!publishing.await(5, TimeUnit.SECONDS)) throw new AssertionError("No job published");
        var stop = new FutureTask<>(() -> { int drained = racing.shutdown(); racingManager.shutdown(); return drained; });
        var stopper = Thread.ofPlatform().daemon().start(stop);
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (stopper.getState() != Thread.State.BLOCKED && !stop.isDone() && System.nanoTime() < deadline) Thread.yield();
            if (stop.isDone() || !racing.isLive()) throw new AssertionError("Shutdown raced past publication");
        } finally {
            finishPublish.countDown();
        }
        submit.get(5, TimeUnit.SECONDS);
        if (stop.get(5, TimeUnit.SECONDS) != 1) throw new AssertionError("Pending job not drained");
        System.out.println("SERVICE_BUDGET_PASS concurrent cap, pressure pause, unrelated work, resume and shutdown");
    }
}
