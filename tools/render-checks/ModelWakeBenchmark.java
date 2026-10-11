import java.lang.reflect.*;
import java.lang.management.ManagementFactory;
import java.util.*;
import me.cortex.voxy.client.core.model.ModelFactory;
import sun.misc.Unsafe;

/** Isolates the CPU cost of publishing N different model dependencies, old or new implementation. */
public class ModelWakeBenchmark {
    static Field field(Class<?> type,String name)throws Exception {var f=type.getDeclaredField(name);f.setAccessible(true);return f;}
    public static void main(String[] args)throws Exception {
        var u=(Unsafe)field(Unsafe.class,"theUnsafe").get(null);
        var factory=(ModelFactory)u.allocateInstance(ModelFactory.class);
        int count=Integer.parseInt(args[0]);int[] ids=new int[count];
        field(ModelFactory.class,"renderMappings").set(factory,ids);
        var waiting=new HashMap<Integer,List<Runnable>>();field(ModelFactory.class,"waiting").set(factory,waiting);
        Method wake;boolean targeted;
        try{wake=ModelFactory.class.getDeclaredMethod("modelChanged",int.class,boolean.class);targeted=true;}
        catch(NoSuchMethodException oldVersion){wake=ModelFactory.class.getDeclaredMethod("modelsChanged");targeted=false;}
        wake.setAccessible(true);long[] times=new long[9],wall=new long[9];int[] callbacks={0};Runnable callback=()->callbacks[0]++;
        var cpu=ManagementFactory.getThreadMXBean();
        for(int round=-4;round<times.length;round++) {
            Arrays.fill(ids,-1);for(int i=0;i<count;i++)waiting.put((i<<1)|1,new ArrayList<>(List.of(callback)));
            long start=cpu.getCurrentThreadCpuTime(),wallStart=System.nanoTime();
            for(int i=0;i<count;i++){ids[i]=1;if(targeted)wake.invoke(factory,i,true);else wake.invoke(factory);}
            long elapsed=cpu.getCurrentThreadCpuTime()-start;if(round>=0){times[round]=elapsed;wall[round]=System.nanoTime()-wallStart;}
            if(!waiting.isEmpty())throw new AssertionError("Unreleased dependencies");
        }
        if(callbacks[0]!=count*13)throw new AssertionError("Duplicate/missing callbacks");
        Arrays.sort(times);Arrays.sort(wall);System.out.println("targeted="+targeted+" dependencies="+count+" median_cpu_ns="+times[4]+" median_wall_ns="+wall[4]+" callbacks="+callbacks[0]);
    }
}
