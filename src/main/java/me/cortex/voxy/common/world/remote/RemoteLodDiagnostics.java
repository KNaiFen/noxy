package me.cortex.voxy.common.world.remote;

import com.mojang.logging.LogUtils;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/** Opt-in counters for the native receive pipeline, configured by its caller. */
public final class RemoteLodDiagnostics {
    private static final org.slf4j.Logger LOG=LogUtils.getLogger();
    private static volatile boolean enabled,verbose,mesh;
    private static volatile int interval=5;
    public enum Metric {
        CLIENT_MESH_ACCEPT,CLIENT_MESH_REJECT,CLIENT_MESH_REBUILD,CLIENT_MESH_RECOVERED,
        CLIENT_COVERAGE_MESH_LOAD,CLIENT_COVERAGE_DISK_PAGE,CLIENT_COVERAGE_NEW_PAGE,
        CLIENT_STORAGE_SAVE,CLIENT_STORAGE_FLUSH;
        final LongAdder count=new LongAdder(),nanos=new LongAdder();
        final AtomicLong maximum=new AtomicLong();
        long reportedCount,reportedNanos;
    }
    public static void configure(boolean active,boolean detail,boolean meshes,int seconds){enabled=active;verbose=detail;mesh=meshes;interval=seconds;}
    public static boolean enabled(){return enabled;}
    public static boolean verbose(){return enabled&&verbose;}
    public static boolean mesh(){return enabled&&mesh;}
    public static int interval(){return interval;}
    public static long start(){return enabled?System.nanoTime():0;}
    public static void count(Metric metric){if(enabled)metric.count.increment();}
    public static long end(Metric metric,long start){
        if(start==0)return 0;
        long elapsed=System.nanoTime()-start;metric.count.increment();metric.nanos.add(elapsed);metric.maximum.accumulateAndGet(elapsed,Math::max);return elapsed;
    }
    public static double millis(long nanos){return nanos/1e6;}
    public static void log(String message,Object... values){LOG.info("[VD_DEBUG] "+message+" epoch_ms="+System.currentTimeMillis(),values);}
    public static synchronized void timings(){
        for(var metric:Metric.values()){
            long count=metric.count.sum();if(count==0)continue;
            long nanos=metric.nanos.sum(),delta=count-metric.reportedCount,elapsed=nanos-metric.reportedNanos;
            log(String.format(Locale.ROOT,"%s count=%d total_ms=%.3f max_ms=%.3f interval_count=%d interval_total_ms=%.3f interval_avg_ms=%.3f",metric,count,millis(nanos),millis(metric.maximum.get()),delta,millis(elapsed),delta==0?0:millis(elapsed)/delta));
            metric.reportedCount=count;metric.reportedNanos=nanos;
        }
    }
    private RemoteLodDiagnostics(){}
}
