import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import me.cortex.voxy.client.core.rendering.ISectionWatcher;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.client.core.rendering.hierachical.NodeManager;
import me.cortex.voxy.client.core.rendering.section.geometry.IGeometryManager;
import me.cortex.voxy.common.thread.*;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.remote.CoverageStore;
import sun.misc.Unsafe;

/** Hold a completed null lookup while remote ingest publishes a newer generation. */
public class EmptyMeshRaceCheck {
    static final Unsafe U;
    static {try {var f=Unsafe.class.getDeclaredField("theUnsafe");f.setAccessible(true);U=(Unsafe)f.get(null);}catch(Exception e){throw new ExceptionInInitializerError(e);}}
    static Field field(Class<?> c,String name)throws Exception {var f=c.getDeclaredField(name);f.setAccessible(true);return f;}
    public static class AbsentWorld extends WorldEngine {
        CountDownLatch lookedUp, resume;
        AbsentWorld(){super(null);}
        @Override public WorldSection acquireIfExists(long position) {
            lookedUp.countDown();
            try {if(!resume.await(10,TimeUnit.SECONDS))throw new AssertionError("resume timeout");}
            catch(InterruptedException e){throw new RuntimeException(e);}
            return null;
        }
    }
    public static void main(String[] args)throws Exception {
        var coverage=new CoverageStore(Path.of("empty-mesh-coverage"));coverage.remote(0,32,64);
        coverage.meshBegin(0,0,0,1);coverage.meshEnd(0,0,0,1);
        long position=CoverageStore.node(4,0,0,0),before=coverage.meshGeneration(position);
        var world=(AbsentWorld)U.allocateInstance(AbsentWorld.class);world.setCoverage(coverage);
        world.lookedUp=new CountDownLatch(1);world.resume=new CountDownLatch(1);
        var models=(me.cortex.voxy.client.core.model.ModelFactory)U.allocateInstance(me.cortex.voxy.client.core.model.ModelFactory.class);
        field(models.getClass(),"appearance").set(models,new me.cortex.voxy.client.core.model.ModelFactory.Appearance(0,null));
        var bakery=(me.cortex.voxy.client.core.model.ModelBakerySubsystem)U.allocateInstance(me.cortex.voxy.client.core.model.ModelBakerySubsystem.class);
        field(bakery.getClass(),"factory").set(bakery,models);
        var service=new RenderGenerationService(world,bakery,new ServiceManager(i->{}),false);
        var received=new AtomicReference<BuiltSection>();service.setResultConsumer(received::set);service.enqueueTask(position);
        var backing=(Service)field(RenderGenerationService.class,"service").get(service);if(!backing.steal())throw new AssertionError("permit");
        var method=RenderGenerationService.class.getDeclaredMethod("processJob",RenderDataFactory.class,IntOpenHashSet.class);method.setAccessible(true);
        var executor=Executors.newSingleThreadExecutor();
        var factory=(RenderDataFactory)U.allocateInstance(RenderDataFactory.class);
        var running=executor.submit(()->{try{method.invoke(service,factory,new IntOpenHashSet());}catch(Exception e){throw new RuntimeException(e);}});
        try {
            if(!world.lookedUp.await(10,TimeUnit.SECONDS))throw new AssertionError("lookup timeout");
            coverage.meshBegin(0,0,0,1);coverage.meshEnd(0,0,0,1);
            service.enqueueTask(position); // Dirty event coalesces with the lookup already in taskMap.
        } finally {world.resume.countDown();}
        running.get(10,TimeUnit.SECONDS);executor.shutdown();
        var empty=received.get();
        if(empty.generation()!=before||empty.isCurrent())throw new AssertionError("Old null lookup certified as new terrain");
        var watching=new HashMap<Long,Integer>();var rebuilds=new AtomicInteger();
        var watcher=new ISectionWatcher(){
            public boolean watch(long p,int t){int old=get(p);watching.put(p,old|t);if((t&~old&1)!=0){rebuilds.incrementAndGet();service.enqueueTask(p);}return (t&~old)!=0;}
            public boolean unwatch(long p,int t){int v=get(p)&~t;watching.put(p,v);return v==0;}
            public int get(long p){return watching.getOrDefault(p,0);}
        };
        var removed=new AtomicInteger();
        var geometry=new IGeometryManager(){public int uploadSection(BuiltSection s){s.free();return 1;}public int uploadReplaceSection(int old,BuiltSection s){s.free();return old;}public void removeSection(int id){removed.incrementAndGet();}public void downloadAndRemove(int id,Consumer<BuiltSection> callback){}};
        var nodes=new NodeManager(1024,geometry,watcher);nodes.setTLNCallbacks(i->{},i->{});nodes.insertTopLevelNode(position);
        var fresh=new BuiltSection(position,(byte)0,0,new MemoryBuffer(8),new int[8],null);fresh.stamp(coverage,coverage.meshGeneration(position));nodes.processGeometryResult(fresh);
        rebuilds.set(0);nodes.processGeometryResult(empty);
        if(removed.get()!=0||rebuilds.get()!=1||service.getTaskCount()!=1)throw new AssertionError("Stale empty erased terrain or lost rebuild");
        nodes.removeTopLevelNode(position);service.shutdown();coverage.closeUnconfirmed();
        System.out.println("EMPTY_MESH_RACE_PASS old lookup rejected, fresh geometry retained, one rebuild scheduled");
    }
}
