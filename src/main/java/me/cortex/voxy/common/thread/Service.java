package me.cortex.voxy.common.thread;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.Pair;

import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.IntSupplier;
import java.util.concurrent.atomic.AtomicInteger;

public class Service {
    private final PerThreadContextExecutor executor;
    private final ServiceManager sm;
    final long weight;
    final String name;
    final BooleanSupplier limiter;

    private final Semaphore tasks = new Semaphore(0);
    private volatile boolean isLive = true;
    private volatile boolean isStopping = false;
    private final AtomicInteger runningJobs = new AtomicInteger();
    private IntSupplier concurrencyLimit = () -> 0;

    public void setConcurrencyLimit(IntSupplier limit) { this.concurrencyLimit = limit; }

    boolean canRun() {
        int limit = this.concurrencyLimit.getAsInt();
        return (limit == 0 || this.runningJobs.get() < limit) && (this.limiter == null || this.limiter.getAsBoolean());
    }

    Service(Supplier<Pair<Runnable, Runnable>> ctxSupplier, ServiceManager sm, long weight, String name, BooleanSupplier limiter) {
        this.sm = sm;
        this.weight = weight;
        this.name = name;
        this.limiter = limiter;

        this.executor = new PerThreadContextExecutor(ctxSupplier, e->sm.handleException(this, e));
    }

    public void execute() {
        if (this.isStopping) {
            Logger.error("Tried executing on a dead service");
            return;
        }
        this.tasks.release();
        this.sm.execute(this);
    }

    boolean runJob() {
        if (this.isStopping||!this.isLive) {
            return false;
        }
        int active;
        do {
            active = this.runningJobs.get();
            int limit = this.concurrencyLimit.getAsInt();
            if (limit != 0 && active >= limit) return false;
        } while (!this.runningJobs.compareAndSet(active, active + 1));
        try {
            if (!this.tasks.tryAcquire()) {
                return false;
            }
            if (!this.executor.run()) {
                throw new IllegalStateException("Executor failed to run");
            }
            return true;
        } finally {
            this.runningJobs.decrementAndGet();
        }
    }

    public boolean isLive() {
        return this.isLive&&!this.isStopping;
    }

    public int numJobs() {
        return this.tasks.availablePermits();
    }

    public void blockTillEmpty() {
        while (this.isLive() && this.numJobs() != 0) {
            Thread.yield();
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
    }

    public int shutdown() {
        if (this.isStopping) {
            throw new IllegalStateException("Service not live");
        }
        this.isStopping = true;//First mark the service as stopping
        this.sm.removeService(this);//Remove the service this is so that new jobs are never executed
        this.executor.shutdown();//Await shutdown of all running jobs
        int remaining = this.tasks.drainPermits();//Drain the remaining tasks to 0
        this.isLive = false;//Mark the service as dead
        this.sm.remJobs(remaining);
        return remaining;
    }

    public boolean steal() {
        if (!this.tasks.tryAcquire()) {
            return false;
        }
        this.sm.remJobs(1);
        return true;
    }

    public int drain() {
        int tasks = this.tasks.drainPermits();
        if (tasks != 0) {
            this.sm.remJobs(tasks);
        }
        return tasks;
    }
}
