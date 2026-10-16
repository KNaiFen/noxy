import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.common.thread.*;
import me.cortex.voxy.common.world.*;
import sun.misc.Unsafe;

/** Exercises native task accounting, model wakeups and shutdown. */
public class MeshWaitCheck {
    static final Unsafe U;
    static { try { var f=Unsafe.class.getDeclaredField("theUnsafe");f.setAccessible(true);U=(Unsafe)f.get(null); }
        catch(ReflectiveOperationException e){throw new ExceptionInInitializerError(e);} }
    public static class Mesh extends RenderDataFactory {
        public boolean ready;
        public boolean block=true;
        public int calls;
        public Mesh(){super(null,null,false);}
        @Override public BuiltSection generateMesh(WorldSection section) {
            calls++;
            if(!ready)throw new me.cortex.voxy.client.core.model.IdNotYetComputedException(7,block);
            return BuiltSection.emptyWithChildren(section.key,section.getNonEmptyChildren());
        }
    }
    static Field field(Class<?> type,String name)throws Exception {var f=type.getDeclaredField(name);f.setAccessible(true);return f;}
    public static void main(String[] args)throws Exception {
        me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.waitForModels = true;me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.budgetModelUploads = false;
        var loader = MeshWaitCheck.class.getClassLoader();
        Class<?> model=loader.loadClass("me.cortex.voxy.client.core.model.ModelFactory");
        Object factory=U.allocateInstance(model);
        field(model,"appearance").set(factory,new me.cortex.voxy.client.core.model.ModelFactory.Appearance(0,null));
        int[] ids=new int[32],fluids=new int[32];Arrays.fill(ids,-1);Arrays.fill(fluids,-1);
        field(model,"idMappings").set(factory,ids);field(model,"fluidStateLUT").set(factory,fluids);
        field(model,"renderMappings").set(factory,ids);
        Field waiting=Arrays.stream(model.getDeclaredFields()).filter(f->Map.class.isAssignableFrom(f.getType())&&f.getName().contains("waiting")).findFirst().orElseThrow();waiting.setAccessible(true);waiting.set(factory,new HashMap<>());
        field(model,"bakeQueue").set(factory,new ConcurrentLinkedDeque<>());
        Class<?> bakery=loader.loadClass("me.cortex.voxy.client.core.model.ModelBakerySubsystem");Object serviceModels=U.allocateInstance(bakery);
        field(bakery,"factory").set(serviceModels,factory);
        Class<?> render=loader.loadClass("me.cortex.voxy.client.core.rendering.building.RenderGenerationService");
        var manager=new ServiceManager(i->{});
        Object renderer=render.getConstructor(WorldEngine.class,bakery,ServiceManager.class,boolean.class).newInstance(null,serviceModels,manager,false);
        Class<?> taskType=loader.loadClass(render.getName()+"$BuildTask");var taskCtor=taskType.getDeclaredConstructor(long.class);taskCtor.setAccessible(true);
        var sectionCtor=WorldSection.class.getDeclaredConstructor(int.class,int.class,int.class,int.class,ActiveSectionTracker.class);sectionCtor.setAccessible(true);
        WorldSection section=sectionCtor.newInstance(0,0,0,0,null);section.acquire();section.acquire();
        Object task=taskCtor.newInstance(section.key);field(taskType,"section").set(task,section);
        field(taskType,"hasDoneModelRequestInner").set(task,true);field(taskType,"hasDoneModelRequestOuter").set(task,true);
        var q=(PriorityBlockingQueue<Object>)field(render,"taskQueue").get(renderer);
        var taskMap=(it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Object>)field(render,"taskMap").get(renderer);
        q.add(task);taskMap.put(section.key,task);((AtomicInteger)field(render,"taskQueueCount").get(renderer)).set(1);((AtomicInteger)field(render,"holdingSectionCount").get(renderer)).set(1);
        // Pretend it is already requested: avoid starting a real model bakery.
        var seen=new IntOpenHashSet();seen.add(7);
        AtomicInteger accepted=new AtomicInteger();render.getMethod("setResultConsumer",Consumer.class).invoke(renderer,(Consumer<BuiltSection>)m->accepted.incrementAndGet());
        var mesh=(Mesh)U.allocateInstance(Mesh.class);mesh.block=true;
        var process=render.getDeclaredMethod("processJob",RenderDataFactory.class,IntOpenHashSet.class);process.setAccessible(true);
        process.invoke(renderer,mesh,seen);
        if(!q.isEmpty()||(int)render.getMethod("getTaskCount").invoke(renderer)!=1||mesh.calls!=1||section.getRefCount()!=2)throw new AssertionError("Task did not park");
        render.getMethod("enqueueTask",long.class).invoke(renderer,section.key);
        if(!q.isEmpty()||(int)render.getMethod("getTaskCount").invoke(renderer)!=1)throw new AssertionError("Parked update not merged");
        var poll=model.getDeclaredMethod("modelChanged",int.class,boolean.class);poll.setAccessible(true);poll.invoke(factory,7,mesh.block);
        if(!q.isEmpty())throw new AssertionError("Missing model woke task");
        AtomicInteger unrelated=new AtomicInteger();ids[8]=3;
        ((Map<Integer,List<Runnable>>)waiting.get(factory)).put(17,new ArrayList<>(List.of(unrelated::incrementAndGet)));
        ids[7]=2;mesh.ready=true;poll.invoke(factory,7,mesh.block);
        if(unrelated.get()!=0)throw new AssertionError("Scanned unrelated ready model");
        poll.invoke(factory,8,true);if(unrelated.get()!=1)throw new AssertionError("Targeted wake missing");
        if(q.size()!=1)throw new AssertionError("Ready model did not wake task");
        var service=(Service)field(render,"service").get(renderer);if(!service.steal())throw new AssertionError("Missing permit");
        process.invoke(renderer,mesh,seen);
        if(mesh.calls!=2||accepted.get()!=1||(int)render.getMethod("getTaskCount").invoke(renderer)!=0||section.getRefCount()!=1)throw new AssertionError("Task accounting or reference mismatch");
        // A client-fluid dependency follows its own LUT and cannot wake from a block-ID change.
        mesh.block=false;mesh.ready=false;section.acquire();Object fluidTask=taskCtor.newInstance(section.key);
        field(taskType,"section").set(fluidTask,section);field(taskType,"hasDoneModelRequestInner").set(fluidTask,true);field(taskType,"hasDoneModelRequestOuter").set(fluidTask,true);
        q.add(fluidTask);taskMap.put(section.key,fluidTask);((AtomicInteger)field(render,"taskQueueCount").get(renderer)).set(1);((AtomicInteger)field(render,"holdingSectionCount").get(renderer)).set(1);
        process.invoke(renderer,mesh,seen);poll.invoke(factory,7,mesh.block);if(!q.isEmpty())throw new AssertionError("Fluid woke from block mapping");
        fluids[7]=2;mesh.ready=true;poll.invoke(factory,7,mesh.block);if(q.size()!=1||!service.steal())throw new AssertionError("Fluid not woken");
        process.invoke(renderer,mesh,seen);if(mesh.calls!=4||accepted.get()!=2||section.getRefCount()!=1)throw new AssertionError("Fluid accounting");
        // A second parked task must be reclaimed by the original shutdown path.
        ids[7]=-1;mesh.block=true;mesh.ready=false;section.acquire();
        Object pending=taskCtor.newInstance(section.key);field(taskType,"section").set(pending,section);
        field(taskType,"hasDoneModelRequestInner").set(pending,true);field(taskType,"hasDoneModelRequestOuter").set(pending,true);
        q.add(pending);taskMap.put(section.key,pending);((AtomicInteger)field(render,"taskQueueCount").get(renderer)).set(1);((AtomicInteger)field(render,"holdingSectionCount").get(renderer)).set(1);
        process.invoke(renderer,mesh,seen);render.getMethod("shutdown").invoke(renderer);
        if(!q.isEmpty()||!taskMap.isEmpty()||section.getRefCount()!=1)throw new AssertionError("Parked shutdown leak");
        ids[7]=2;poll.invoke(factory,7,mesh.block);if(!q.isEmpty())throw new AssertionError("Wake after shutdown");section.release();
        // Four mesh workers park distinct real tasks; a model thread releases them together.
        ids[7]=-1;Object concurrent=render.getConstructor(WorldEngine.class,bakery,ServiceManager.class,boolean.class).newInstance(null,serviceModels,manager,false);
        var cq=(PriorityBlockingQueue<Object>)field(render,"taskQueue").get(concurrent);var cm=(it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Object>)field(render,"taskMap").get(concurrent);
        var sections=new ArrayList<WorldSection>();for(int i=0;i<128;i++){
            var s=sectionCtor.newInstance(0,i,0,0,null);s.acquire();s.acquire();sections.add(s);Object t=taskCtor.newInstance(s.key);
            field(taskType,"section").set(t,s);field(taskType,"hasDoneModelRequestInner").set(t,true);field(taskType,"hasDoneModelRequestOuter").set(t,true);cq.add(t);cm.put(s.key,t);
        }
        ((AtomicInteger)field(render,"taskQueueCount").get(concurrent)).set(128);((AtomicInteger)field(render,"holdingSectionCount").get(concurrent)).set(128);
        AtomicInteger outputs=new AtomicInteger();render.getMethod("setResultConsumer",Consumer.class).invoke(concurrent,(Consumer<BuiltSection>)m->outputs.incrementAndGet());
        var workers=Executors.newFixedThreadPool(4);var jobs=new ArrayList<Future<?>>();
        for(int i=0;i<128;i++)jobs.add(workers.submit(()->{try{var f=(Mesh)U.allocateInstance(Mesh.class);f.block=true;process.invoke(concurrent,f,new IntOpenHashSet(new int[]{7}));}catch(Exception e){throw new RuntimeException(e);}}));for(var job:jobs)job.get();jobs.clear();
        if(!cq.isEmpty()||(int)render.getMethod("getTaskCount").invoke(concurrent)!=128)throw new AssertionError("Concurrent park");
        for(var s:sections)render.getMethod("enqueueTask",long.class).invoke(concurrent,s.key);
        ids[7]=2;poll.invoke(factory,7,mesh.block);var cs=(Service)field(render,"service").get(concurrent);
        if(cq.size()!=128||cs.numJobs()!=128)throw new AssertionError("Concurrent wake");
        for(int i=0;i<128;i++){if(!cs.steal())throw new AssertionError("Concurrent permit");jobs.add(workers.submit(()->{try{var f=(Mesh)U.allocateInstance(Mesh.class);f.block=true;f.ready=true;process.invoke(concurrent,f,new IntOpenHashSet());}catch(Exception e){throw new RuntimeException(e);}}));}for(var job:jobs)job.get();workers.shutdown();
        render.getMethod("shutdown").invoke(concurrent);if(outputs.get()!=128||!cm.isEmpty()||(int)render.getMethod("getTaskCount").invoke(concurrent)!=0)throw new AssertionError("Concurrent completion");
        for(var s:sections){if(s.getRefCount()!=1)throw new AssertionError("Concurrent section leak");s.release();}
        // The default immediate-retry mode shares the same single running task.
        me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.waitForModels=false;
        ids[7]=-1;Object immediate=render.getConstructor(WorldEngine.class,bakery,ServiceManager.class,boolean.class).newInstance(null,serviceModels,manager,false);
        var iq=(PriorityBlockingQueue<Object>)field(render,"taskQueue").get(immediate);var im=(it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Object>)field(render,"taskMap").get(immediate);
        var is=(Service)field(render,"service").get(immediate);
        var section2=sectionCtor.newInstance(0,0,0,0,null);section2.acquire();section2.acquire();Object t=taskCtor.newInstance(section2.key);
        field(taskType,"section").set(t,section2);field(taskType,"hasDoneModelRequestInner").set(t,true);field(taskType,"hasDoneModelRequestOuter").set(t,true);
        iq.add(t);im.put(section2.key,t);((AtomicInteger)field(render,"taskQueueCount").get(immediate)).set(1);((AtomicInteger)field(render,"holdingSectionCount").get(immediate)).set(1);
        mesh.ready=false;process.invoke(immediate,mesh,seen);
        for(int i=0;i<100;i++)render.getMethod("enqueueTask",long.class).invoke(immediate,section2.key);
        if(iq.size()!=1||is.numJobs()!=1)throw new AssertionError("Immediate retry duplicated");
        mesh.ready=true;if(!is.steal())throw new AssertionError("Immediate retry permit");process.invoke(immediate,mesh,seen);
        render.getMethod("shutdown").invoke(immediate);if(!im.isEmpty()||section2.getRefCount()!=1)throw new AssertionError("Immediate retry leak");section2.release();
        System.out.println("MESH_WAIT_PASS real processJob: park, merged update, not-ready, block/fluid wake, exact accounting/refcount, shutdown, late wake");
        System.out.println("MESH_WAIT_CONCURRENT_PASS 4 workers, 128 parked/merged/woken/completed tasks, exact permits/results/references");
    }
}
