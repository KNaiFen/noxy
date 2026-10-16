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
        System.out.println("SERVICE_BUDGET_PASS concurrent cap, pressure pause, unrelated work, resume and shutdown");
    }
}
