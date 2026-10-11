import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.remote.*;
import sun.misc.Unsafe;

/** Times real batch publication. Empty octants are its worst-case scan, sparse and dense are controls. */
public class LocalWorkBenchmark {
    static Field field(Class<?> c,String n)throws Exception {var f=c.getDeclaredField(n);f.setAccessible(true);return f;}
    public static class World extends WorldEngine {
        long checksum;
        World(){super(null);}
        @Override public void markDirty(WorldSection s,int flags,int neighbors){checksum+=s.getNonEmptyChildren()&255;}
        @Override public boolean saveSection(WorldSection s,boolean nonBlocking,boolean acquired){return true;}
    }
    public static void main(String[] args)throws Exception {
        var u=(Unsafe)field(Unsafe.class,"theUnsafe").get(null);var world=(World)u.allocateInstance(World.class);
        var coverage=new CoverageStore(Path.of("local-work-coverage"));world.setCoverage(coverage);
        var section=WorldSection._createRawUntrackedUnsafeSection(1,0,0,0);section.acquire();
        var batch=new RemoteLodWorld.Batch(world);Method add;boolean old;
        try{add=batch.getClass().getDeclaredMethod("add",WorldSection.class,int.class,int.class);old=false;}
        catch(NoSuchMethodException e){add=batch.getClass().getDeclaredMethod("add",WorldSection.class,int.class,int.class,boolean.class);old=true;}
        add.setAccessible(true);int calls=3000;long stone=Mapper.composeMappingId((byte)15,1,0);
        for(String scene:List.of("air","sparse","solid")){
            Arrays.fill(section._unsafeGetRawDataArray(),scene.equals("solid")?stone:Mapper.AIR);
            if(scene.equals("sparse"))section._unsafeGetRawDataArray()[32767]=stone;
            RemoteLodWorld.occupancy(section);int expected=section.getNonEmptyChildren()&255;
            long[] times=new long[7];
            for(int round=-3;round<times.length;round++){
                long start=System.nanoTime();
                for(int i=0;i<calls;i++){if(old)add.invoke(batch,section,0,0,true);else add.invoke(batch,section,0,1);batch.finish();}
                if(round>=0)times[round]=System.nanoTime()-start;
                if((section.getNonEmptyChildren()&255)!=expected)throw new AssertionError("Occupancy changed");
            }
            Arrays.sort(times);System.out.println("old="+old+" scene="+scene+" ns_per_batch="+times[3]/calls+" child_scans="+(old?8:1));
        }
        if(section.getRefCount()!=1)throw new AssertionError("Reference leak");section.release();coverage.closeUnconfirmed();System.out.println("checksum="+world.checksum);
    }
}
