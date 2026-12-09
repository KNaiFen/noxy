package me.cortex.voxy.common.thread;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.Pair;

import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.function.IntSupplier;

public class Service {
    private final PerThreadContextExecutor executor;
    private final ServiceManager sm;
    final long weight;
    final String name;
    final BooleanSupplier limiter;

    private final Semaphore tasks = new Semaphore(0);
    private volatile boolean isStopping = false;
    private volatile int runningJobs;
    private IntSupplier concurrencyLimit = () -> 0;

    public void setConcurrencyLimit(IntSupplier limit) { this.concurrencyLimit = limit; }

    boolean canRun() {
        int limit = this.concurrencyLimit.getAsInt();
        return (limit == 0 || this.runningJobs < limit) && (this.limiter == null || this.limiter.getAsBoolean());
    }

    Service(Supplier<Pair<Runnable, Runnable>> ctxSupplier, ServiceManager sm, long weight, String name, BooleanSupplier limiter) {
        this.sm = sm;
        this.weight = weight;
        this.name = name;
        this.limiter = limiter;

        this.executor = new PerThreadContextExecutor(ctxSupplier, e->sm.handleException(this, e));
    }

    public synchronized void execute() {
        if (this.isStopping) {
            Logger.error("Tried executing on a dead service");
            return;
        }
        this.tasks.release();
        this.sm.execute();
    }

    boolean runJob() {
        synchronized (this) {
            int limit = this.concurrencyLimit.getAsInt();
            if (this.isStopping || (limit != 0 && this.runningJobs >= limit) || !this.tasks.tryAcquire()) return false;
            this.runningJobs++;
        }
        try {
            return this.executor.run();
        } finally {
            synchronized (this) {
                this.sm.remJobs(1);
                if (--this.runningJobs == 0) this.notifyAll();
            }
        }
    }

    public boolean isLive() {
        return !this.isStopping;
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

    public synchronized int shutdown() {
        if (this.isStopping) throw new IllegalStateException("Service not live");
        this.isStopping = true;
        int remaining = this.drain();
        this.sm.removeService(this);
        boolean interrupted = false;
        while (this.runningJobs != 0) {
            try {
                this.wait();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        this.executor.shutdown();
        return remaining;
    }

    public synchronized boolean steal() {
        if (this.isStopping || !this.tasks.tryAcquire()) {
            return false;
        }
        this.sm.cancelJobs(1);
        return true;
    }

    public synchronized int drain() {
        int tasks = this.tasks.drainPermits();
        if (tasks != 0) {
            this.sm.cancelJobs(tasks);
        }
        return tasks;
    }
}
