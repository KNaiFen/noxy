import java.lang.reflect.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.client.core.model.*;
import me.cortex.voxy.common.thread.*;
import me.cortex.voxy.common.world.*;
import sun.misc.Unsafe;

/** Updates arriving during a running build merge into exactly one subsequent build. */
public class MeshSingleFlightCheck {
    static Field field(Class<?> c,String n)throws Exception {var f=c.getDeclaredField(n);f.setAccessible(true);return f;}
    public static class World extends WorldEngine {
        WorldSection section;
        World(){super(null);}
        @Override public WorldSection acquireIfExists(long key){if(section!=null)section.acquire();return section;}
    }
    public static class Mesh extends RenderDataFactory {
        CountDownLatch entered,release;
        AtomicInteger calls;
        Mesh(){super(null,null,false);}
        @Override public BuiltSection generateMesh(WorldSection section){
            calls.incrementAndGet();entered.countDown();
            try{if(!release.await(10,TimeUnit.SECONDS))throw new AssertionError("Build not released");}
            catch(InterruptedException e){throw new RuntimeException(e);}
            return BuiltSection.empty(section.key);
        }
    }
    public static void main(String[] args)throws Exception {
        var u=(Unsafe)field(Unsafe.class,"theUnsafe").get(null);
        var world=(World)u.allocateInstance(World.class);
        world.section=WorldSection._createRawUntrackedUnsafeSection(0,0,0,0);world.section.acquire();
        var models=(ModelFactory)u.allocateInstance(ModelFactory.class);
        field(ModelFactory.class,"appearance").set(models,new ModelFactory.Appearance(0,null));
        var bakery=(ModelBakerySubsystem)u.allocateInstance(ModelBakerySubsystem.class);
        field(ModelBakerySubsystem.class,"factory").set(bakery,models);
        var manager=new ServiceManager(i->{});var renderer=new RenderGenerationService(world,bakery,manager,false);
        var service=(Service)field(RenderGenerationService.class,"service").get(renderer);
        var process=RenderGenerationService.class.getDeclaredMethod("processJob",RenderDataFactory.class,IntOpenHashSet.class);process.setAccessible(true);
        var mesh=(Mesh)u.allocateInstance(Mesh.class);mesh.calls=new AtomicInteger();
        var outputs=new AtomicInteger();renderer.setResultConsumer(m->{outputs.incrementAndGet();m.free();});
        var worker=Executors.newSingleThreadExecutor();
        try{
            for(int round=0;round<100;round++){
                mesh.entered=new CountDownLatch(1);mesh.release=new CountDownLatch(1);
                renderer.enqueueTask(0);if(!service.steal())throw new AssertionError("Initial permit");
                var job=worker.submit(()->{try{process.invoke(renderer,mesh,new IntOpenHashSet());}catch(Exception e){throw new RuntimeException(e);}});
                if(!mesh.entered.await(10,TimeUnit.SECONDS))throw new AssertionError("Build not started");
                for(int i=0;i<1000;i++)renderer.enqueueTask(0);
                if(service.numJobs()!=0||renderer.getTaskCount()!=0)throw new AssertionError("Concurrent duplicate build queued");
                mesh.release.countDown();job.get();
                if(service.numJobs()!=1||renderer.getTaskCount()!=1)throw new AssertionError("Updates lost or duplicated");
                if(!service.steal())throw new AssertionError("Merged permit");process.invoke(renderer,mesh,new IntOpenHashSet());
                if(renderer.getTaskCount()!=0||service.numJobs()!=0||world.section.getRefCount()!=1)throw new AssertionError("Completion accounting");
            }
            if(mesh.calls.get()!=200||outputs.get()!=200)throw new AssertionError("Unexpected build count");
            world.section.release();world.section=null;
            renderer.enqueueTask(0);if(!service.steal())throw new AssertionError("Empty permit");process.invoke(renderer,mesh,new IntOpenHashSet());
            if(outputs.get()!=201||renderer.getTaskCount()!=0)throw new AssertionError("Empty lookup lost");
            var queued=new AtomicReference<BuiltSection>();
            renderer.setResultConsumer(queued::set,true);
            for(int round=0;round<100;round++){
                renderer.enqueueTask(0);if(!service.steal())throw new AssertionError("Queued result permit");
                process.invoke(renderer,mesh,new IntOpenHashSet());
                for(int i=0;i<1000;i++)renderer.enqueueTask(0);
                if(renderer.getTaskCount()!=0||service.numJobs()!=0)throw new AssertionError("Build overtook unconsumed result");
                queued.getAndSet(null).buildConsumed();
                if(renderer.getTaskCount()!=1||!service.steal())throw new AssertionError("Consumption lost update");
                process.invoke(renderer,mesh,new IntOpenHashSet());
                queued.getAndSet(null).buildConsumed();
                if(renderer.getTaskCount()!=0||service.numJobs()!=0)throw new AssertionError("Consumption duplicated update");
            }
            renderer.setResultConsumer(m->{m.free();m.buildConsumed();},true);
            world.section=WorldSection._createRawUntrackedUnsafeSection(0,0,0,0);world.section.acquire();
            mesh.entered=new CountDownLatch(1);mesh.release=new CountDownLatch(1);
            renderer.enqueueTask(0);if(!service.steal())throw new AssertionError("Shutdown initial permit");
            var last=worker.submit(()->{try{process.invoke(renderer,mesh,new IntOpenHashSet());}catch(Exception e){throw new RuntimeException(e);}});
            if(!mesh.entered.await(10,TimeUnit.SECONDS))throw new AssertionError("Shutdown build not started");
            renderer.enqueueTask(0);mesh.release.countDown();last.get();
            renderer.shutdown();
            if(renderer.getTaskCount()!=0||world.section.getRefCount()!=1)throw new AssertionError("Merged shutdown leak");
            world.section.release();
        }finally{worker.shutdownNow();}
        System.out.println("MESH_SINGLE_FLIGHT_PASS 100000 concurrent updates merged to 100 follow-ups; references, permits and empty lookup");
    }
}
