package me.cortex.voxy.common.world.remote;

import me.cortex.voxy.common.DiagnosticLog;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/** Opt-in counters for the native receive pipeline, configured by its caller. */
public final class RemoteLodDiagnostics {
    private static volatile boolean enabled,verbose,mesh;
    private static volatile int interval=5;
    public enum Metric {
        CLIENT_MESH_ACCEPT,CLIENT_MESH_REJECT,CLIENT_MESH_REBUILD,CLIENT_MESH_RECOVERED,
        CLIENT_COVERAGE_MESH_LOAD,CLIENT_COVERAGE_DISK_PAGE,CLIENT_COVERAGE_NEW_PAGE,
        CLIENT_STORAGE_SAVE,CLIENT_STORAGE_FLUSH,CLIENT_COVERAGE_CHECKPOINT;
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
    public static void log(String message,Object... values){DiagnosticLog.event("noxy",message,values);}
    public static synchronized void timings(){
        var metrics=new LinkedHashMap<String,Object>();
        for(var metric:Metric.values()){
            long count=metric.count.sum();if(count==metric.reportedCount)continue;
            long nanos=metric.nanos.sum(),delta=count-metric.reportedCount,elapsed=nanos-metric.reportedNanos;
            metrics.put(metric.name(),Map.of("count",count,"total_ms",millis(nanos),"max_ms",millis(metric.maximum.get()),"interval_count",delta,"interval_total_ms",millis(elapsed),"interval_avg_ms",millis(elapsed)/delta));
            metric.reportedCount=count;metric.reportedNanos=nanos;
        }
        if(!metrics.isEmpty())log("CLIENT native_timings metrics={}",metrics);
    }
    private RemoteLodDiagnostics(){}
}
