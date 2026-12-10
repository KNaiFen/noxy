import me.cortex.voxy.common.config.NoxyRenderConfig;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import it.unimi.dsi.fastutil.ints.*;
import me.cortex.voxy.client.core.gl.*;
import me.cortex.voxy.client.core.model.ModelStore;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.common.util.MemoryBuffer;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import sun.misc.Unsafe;
import static org.lwjgl.opengl.GL46C.*;

/** Runs native processUploads with real model upload entries and OpenGL storage. */
public class ModelUploadCheck {
    static final Unsafe U;
    static {try{var f=Unsafe.class.getDeclaredField("theUnsafe");f.setAccessible(true);U=(Unsafe)f.get(null);}catch(ReflectiveOperationException e){throw new ExceptionInInitializerError(e);}}
    static Field field(Class<?> c,String n)throws Exception {var f=c.getDeclaredField(n);f.setAccessible(true);return f;}
    public static void main(String[] args)throws Exception {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long w=GLFW.glfwCreateWindow(32,32,"Offline uploads",0,0);if(w==0)throw new AssertionError("GL context");GLFW.glfwMakeContextCurrent(w);GL.createCapabilities();
        String name="me.cortex.voxy.client.core.model.ModelFactory";
        var loader=ModelUploadCheck.class.getClassLoader();
        Class<?> type=loader.loadClass(name);
        var factory=(me.cortex.voxy.client.core.model.ModelFactory)U.allocateInstance(type);
        int[] ids=new int[64],fluids=new int[64];Arrays.fill(ids,-1);Arrays.fill(fluids,-1);
        field(type,"idMappings").set(factory,ids);field(type,"fluidStateLUT").set(factory,fluids);
        field(type,"renderMappings").set(factory,ids.clone());
        var queue=new ConcurrentLinkedDeque<>();field(type,"uploadResults").set(factory,queue);
        var uploadedBatches=new ConcurrentLinkedDeque<IntArrayList>();field(type,"uploadedBatches").set(factory,uploadedBatches);
        var publish=type.getDeclaredMethod("publishUploadedModels");publish.setAccessible(true);
        field(type,"pendingMappings").set(factory,new Int2ObjectOpenHashMap<IntArrayList>());
        field(type,"uploadedModels").set(factory,new boolean[1<<16]);
        field(type,"waiting").set(factory,new HashMap<Integer,List<Runnable>>());
        field(type,"biomeUploads").set(factory,new AtomicInteger());
        Class<?> storeType=loader.loadClass("me.cortex.voxy.client.core.model.ModelStore");Object store=U.allocateInstance(storeType);
        GlBuffer models=new GlBuffer(64*32),colours=new GlBuffer(4096);
        GlTexture atlas=new GlTexture().store(GL_RGBA8,4,48*32,32);
        field(storeType,"modelBuffer").set(store,models);field(storeType,"modelColourBuffer").set(store,colours);field(storeType,"textures").set(store,atlas);field(type,"storage").set(factory,store);
        Class<?> entryType=loader.loadClass(name+"$ModelBakeResultUpload");var ctor=entryType.getDeclaredConstructor();ctor.setAccessible(true);
        var track=type.getDeclaredMethod("trackModelMapping",int.class);track.setAccessible(true);
        me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.waitForModels = true;me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.budgetModelUploads = true;
        for(int model=1;model<=4;model++){
            Object entry=ctor.newInstance();field(entryType,"modelId").set(entry,model);
            MemoryBuffer data=(MemoryBuffer)field(entryType,"model").get(entry);MemoryUtil.memSet(data.address,model,data.size);
            MemoryBuffer texture=(MemoryBuffer)field(entryType,"texture").get(entry);MemoryUtil.memSet(texture.address,model*10,texture.size);
            if(model==1){var geometry=new MemoryBuffer(128);MemoryUtil.memSet(geometry.address,77,geometry.size);field(entryType,"geometry").set(entry,geometry);field(entryType,"geometryStart").setInt(entry,24);}
            ids[model]=model;track.invoke(factory,model);queue.add(entry);
        }
        ids[9]=1;track.invoke(factory,9);
        AtomicInteger woke=new AtomicInteger();AtomicReference<Thread> wakeThread=new AtomicReference<>();
        factory.awaitModel(1,true,()->{woke.incrementAndGet();wakeThread.set(Thread.currentThread());});
        if(woke.get()!=0||factory._unsafeRawAccess()[1]!=-1)throw new AssertionError("Model visible before upload");
        var stream=UploadStream.INSTANCE;
        int capacity=(int)stream.capacity(), modelBytes=UploadStream.alignUpAlloc(ModelStore.MODEL_SIZE);
        var deferredHead=field(type,"deferredHead");
        var caddr=field(UploadStream.class,"caddr");
        Object head=queue.peek();
        stream.rawUploadAddress(capacity-modelBytes);stream.commit();
        long uncommitted=stream.rawUploadAddress(modelBytes);
        if(!stream.hasInFlight()||stream.canUpload(modelBytes))throw new AssertionError("Fixture staging is not blocked by committed allocations");
        if(factory.processUploads(0)||queue.peek()!=head||!uploadedBatches.isEmpty()||factory._unsafeRawAccess()[1]!=-1
                ||woke.get()!=0||caddr.getLong(stream)!=uncommitted||deferredHead.get(factory)!=head)
            throw new AssertionError("Blocked first item must stay queued without a commit or publication");
        stream.tick();glFinish();stream.tick();
        if(!stream.canUpload(capacity))throw new AssertionError("Fixture staging did not retire");
        var worker=Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("Model publication test").factory());
        for(int done=1;done<=4;done++){
            if(!factory.processUploads(0)||deferredHead.get(factory)!=null)throw new AssertionError("Admitted model did not submit or clear deferral");
            if(queue.size()!=4-done)throw new AssertionError("Budget did not split FIFO");
            if(factory._unsafeRawAccess()[done]!=-1)throw new AssertionError("Render thread published mappings");
            worker.submit(()->{try{publish.invoke(factory);}catch(ReflectiveOperationException e){throw new RuntimeException(e);}}).get();
            if(done==1){var geometry=MemoryUtil.memAlloc(128);glGetNamedBufferSubData(models.id,24*64L,geometry);for(int i=0;i<128;i++)if(geometry.get(i)!=77)throw new AssertionError("Geometry missing at mapping publication");MemoryUtil.memFree(geometry);}
            for(int m=1;m<=4;m++)if(factory._unsafeRawAccess()[m]!=(m<=done?m:-1))throw new AssertionError("Premature model mapping");
        }
        if(wakeThread.get()==Thread.currentThread()||!wakeThread.get().getName().equals("Model publication test"))throw new AssertionError("Render thread woke mesh workers");
        if(woke.get()!=1||factory._unsafeRawAccess()[9]!=1)throw new AssertionError("Duplicate/wakeup mismatch");
        ids[10]=1;track.invoke(factory,10);
        if(factory.getModelId(10)!=1)throw new AssertionError("Uploaded duplicate not published");
        var bytes=MemoryUtil.memAlloc(64*32);glGetNamedBufferSubData(models.id,0,bytes);
        for(int m=1;m<=4;m++)for(int i=0;i<64;i++)if(bytes.get(m*64+i)!=(byte)m)throw new AssertionError("Metadata upload differs");MemoryUtil.memFree(bytes);
        for(int level=0;level<4;level++){
            var pixels=MemoryUtil.memAlloc((48*32>>level)*(32>>level)*4);glGetTextureImage(atlas.id,level,GL_RGBA,GL_UNSIGNED_BYTE,pixels);
            int stride=(48*32>>level)*4;
            for(int m=1;m<=4;m++)if(pixels.get((m*48>>level)*4)!=(byte)(m*10))throw new AssertionError("Mip upload differs");MemoryUtil.memFree(pixels);
        }
        for(boolean allowDeferFirst:new boolean[]{true,false}){
            int model=allowDeferFirst?22:23;
            stream.tick();glFinish();stream.tick();
            stream.rawUploadAddress(capacity);stream.commit();
            Object entry=ctor.newInstance();field(entryType,"modelId").set(entry,model);queue.add(entry);
            if(!stream.hasInFlight()||stream.canUpload(modelBytes))throw new AssertionError("Fixture staging is not full");
            if(allowDeferFirst&&(factory.processUploads(0)||queue.peek()!=entry||!uploadedBatches.isEmpty()
                    ||deferredHead.get(factory)!=entry||!stream.hasInFlight()||stream.canUpload(modelBytes)))
                throw new AssertionError("First pressure attempt must defer without freeing staging");
            if(!factory.processUploads(0,allowDeferFirst)||!queue.isEmpty()||deferredHead.get(factory)!=null
                    ||uploadedBatches.size()!=1||!uploadedBatches.peek().equals(IntList.of(model)))
                throw new AssertionError(allowDeferFirst?"Repeatedly blocked head did not advance":"Non-deferring mode stalled on first item");
            worker.submit(()->{try{publish.invoke(factory);}catch(ReflectiveOperationException e){throw new RuntimeException(e);}}).get();
        }
        System.out.println("MODEL_ADMISSION_PASS first defer without commit/publication, released staging readback, repeated pressure progress, non-deferring mode");
        // Complete the old-stride models and relocation together; defer the new-stride tail.
        Class<?> biomeType=loader.loadClass(name+"$BiomeUploadResult");var biomeCtor=biomeType.getDeclaredConstructor(int.class,int.class);biomeCtor.setAccessible(true);
        Object biome=biomeCtor.newInstance(2,1);MemoryBuffer biomeColours=(MemoryBuffer)field(biomeType,"biomeColourBuffer").get(biome);
        MemoryUtil.memPutInt(biomeColours.address,0xFF112233);MemoryUtil.memPutInt(biomeColours.address+4,0xFF445566);
        MemoryBuffer pairs=(MemoryBuffer)field(biomeType,"modelBiomeIndexPairs").get(biome);MemoryUtil.memPutLong(pairs.address,1);
        Object before=ctor.newInstance();field(entryType,"modelId").set(before,11);queue.add(before);
        ((AtomicInteger)field(type,"biomeUploads").get(factory)).incrementAndGet();queue.add(biome);
        for(int m=5;m<=6;m++){Object e=ctor.newInstance();field(entryType,"modelId").set(e,m);queue.add(e);}
        Object laterBiome=biomeCtor.newInstance(3,1);
        var laterColours=(MemoryBuffer)field(biomeType,"biomeColourBuffer").get(laterBiome);
        for(int b=0;b<3;b++)MemoryUtil.memPutInt(laterColours.address+b*4L,0xFF667788+b);
        var laterPairs=(MemoryBuffer)field(biomeType,"modelBiomeIndexPairs").get(laterBiome);MemoryUtil.memPutLong(laterPairs.address,1);
        ((AtomicInteger)field(type,"biomeUploads").get(factory)).incrementAndGet();queue.add(laterBiome);
        stream.tick();glFinish();stream.tick();
        stream.rawUploadAddress(capacity-modelBytes);stream.commit();
        if(!stream.canUpload(modelBytes)||stream.canUpload(modelBytes+UploadStream.BASE_ALLOCATION_ALIGNEMENT))
            throw new AssertionError("Fixture must leave space for the model but not its relocation");
        factory.processUploads(0);
        worker.submit(()->{try{publish.invoke(factory);}catch(ReflectiveOperationException e){throw new RuntimeException(e);}}).get();worker.shutdown();
        if(queue.size()!=3||((AtomicInteger)field(type,"biomeUploads").get(factory)).get()!=1)throw new AssertionError("Later relocation forced the first transaction past its budget");
        var colourRead=MemoryUtil.memAlloc(8);glGetNamedBufferSubData(colours.id,0,colourRead);
        if(colourRead.getInt(0)!=0xFF112233||colourRead.getInt(4)!=0xFF445566)throw new AssertionError("Relocated biome colours");MemoryUtil.memFree(colourRead);
        factory.processUploads(0);if(!queue.isEmpty())throw new AssertionError("Second old-stride prefix and relocation did not finish together");
        var laterRead=MemoryUtil.memAlloc(12);glGetNamedBufferSubData(colours.id,0,laterRead);
        for(int b=0;b<3;b++)if(laterRead.getInt(b*4)!=0xFF667788+b)throw new AssertionError("Second relocation colours");MemoryUtil.memFree(laterRead);
        // Disabled budget drains all entries and keeps original public mappings.
        me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.waitForModels = true;me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.budgetModelUploads = false;
        for(int m=7;m<=10;m++){Object e=ctor.newInstance();field(entryType,"modelId").set(e,m);queue.add(e);}factory.processUploads(0);
        if(!queue.isEmpty())throw new AssertionError("Disabled path did not drain");
        // Tool-only finite envelope: actual private ResultUploader objects and actual UploadStream.
        // This does not add a safe producer handoff/reservation API to production ModelFactory.
        var envelope=new ArrayList<Object>();
        long streamBytes=0;
        for(int model=12;model<=13;model++){
            Object e=ctor.newInstance();field(entryType,"modelId").set(e,model);
            var data=(MemoryBuffer)field(entryType,"model").get(e);data.zero();MemoryUtil.memPutInt(data.address+28,(model-12)*2);
            var pixels=(MemoryBuffer)field(entryType,"texture").get(e);pixels.zero();
            field(entryType,"biomeUploadIndex").set(e,(model-12)*2);
            var tint=new MemoryBuffer(8).zero();field(entryType,"biomeUpload").set(e,tint);
            envelope.add(e);ids[model]=model;track.invoke(factory,model);
            streamBytes+=me.cortex.voxy.client.core.rendering.util.UploadStream.alignUpAlloc(64)+me.cortex.voxy.client.core.rendering.util.UploadStream.alignUpAlloc(8);
        }
        Object relocation=biomeCtor.newInstance(3,2);
        var relocationColors=(MemoryBuffer)field(biomeType,"biomeColourBuffer").get(relocation);
        var relocationPairs=(MemoryBuffer)field(biomeType,"modelBiomeIndexPairs").get(relocation);
        for(int i=0;i<6;i++)MemoryUtil.memPutInt(relocationColors.address+i*4L,0xFF000020+i);
        MemoryUtil.memPutLong(relocationPairs.address,12L);MemoryUtil.memPutLong(relocationPairs.address+8,13L|(3L<<32));
        envelope.add(relocation);var frozen=List.copyOf(envelope);envelope.clear();
        streamBytes+=me.cortex.voxy.client.core.rendering.util.UploadStream.alignUpAlloc(24)+2L*me.cortex.voxy.client.core.rendering.util.UploadStream.alignUpAlloc(4);
        stream.commit();
        if(!stream.canUpload(streamBytes))throw new AssertionError("Fixture finite transaction unavailable");
        boolean oversized=false;try{stream.canUpload((1L<<26)+1);}catch(IllegalArgumentException expected){oversized=true;}
        if(!oversized)throw new AssertionError("Oversized transaction did not fail fast");
        long offsetBefore=field(stream.getClass(),"offset").getLong(stream);
        var appendStarted=new CountDownLatch(1);var appendDone=new CountDownLatch(1);var appendFailure=new AtomicReference<Throwable>();
        Thread producer=new Thread(()->{try{
            appendStarted.await();
            for(int model=14;model<=21;model++){Object e=ctor.newInstance();field(entryType,"modelId").set(e,model);queue.add(e);}
        }catch(Throwable error){appendFailure.set(error);}finally{appendDone.countDown();}},"Frozen upload producer");
        producer.start();appendStarted.countDown();appendDone.await();producer.join();
        if(appendFailure.get()!=null)throw new AssertionError(appendFailure.get());
        var uploader=loader.loadClass(name+"$ResultUploader");var upload=uploader.getDeclaredMethod("upload",ModelStore.class);upload.setAccessible(true);var free=uploader.getDeclaredMethod("free");free.setAccessible(true);
        var completed=new IntArrayList(new int[]{12,13});
        for(Object item:frozen){upload.invoke(item,store);free.invoke(item);}
        long actualAligned=field(stream.getClass(),"offset").getLong(stream)-offsetBefore;
        if(actualAligned!=streamBytes||frozen.size()!=3||queue.size()!=8)throw new AssertionError("Actual uploader bytes/frozen prefix changed: "+actualAligned+" / "+streamBytes);
        if(factory._unsafeRawAccess()[12]!=-1||factory._unsafeRawAccess()[13]!=-1)throw new AssertionError("Envelope published before commit");
        stream.commit();
        ((ConcurrentLinkedDeque<IntArrayList>)field(type,"uploadedBatches").get(factory)).add(completed);publish.invoke(factory);
        if(factory._unsafeRawAccess()[12]!=12||factory._unsafeRawAccess()[13]!=13)throw new AssertionError("Envelope post-commit acknowledgement failed");
        var relocationRead=MemoryUtil.memAlloc(24);glGetNamedBufferSubData(colours.id,0,relocationRead);
        for(int i=0;i<6;i++)if(relocationRead.getInt(i*4)!=0xFF000020+i)throw new AssertionError("Finite real color table differs");MemoryUtil.memFree(relocationRead);
        var offsets=MemoryUtil.memAlloc(4);
        for(int model=12;model<=13;model++){glGetNamedBufferSubData(models.id,model*64L+28,offsets);if(offsets.getInt(0)!=(model-12)*3)throw new AssertionError("Old stride survived relocation");}MemoryUtil.memFree(offsets);
        Object pending;while((pending=queue.poll())!=null)free.invoke(pending);
        System.out.println("FINITE_REAL_UPLOAD_PASS prefix=3 concurrent_tail=8 aligned_bytes="+actualAligned+" oversize_rejected commit_then_mapping colors_and_offsets_readback");

        // After a relocation has submitted, a following oversized relocation waits for the next tick.
        NoxyRenderConfig.CONFIG.budgetModelUploads=true;
        publish.invoke(factory);
        var biomeUploads=(AtomicInteger)field(type,"biomeUploads").get(factory);
        Object first=biomeCtor.newInstance(1,1), large=biomeCtor.newInstance(capacity/4,1);
        MemoryUtil.memPutInt(((MemoryBuffer)field(biomeType,"biomeColourBuffer").get(first)).address,0xFF123456);
        MemoryUtil.memPutLong(((MemoryBuffer)field(biomeType,"modelBiomeIndexPairs").get(first)).address,1);
        var largeColours=((MemoryBuffer)field(biomeType,"biomeColourBuffer").get(large)).zero();
        MemoryUtil.memPutInt(largeColours.address,0xFF234567);
        MemoryUtil.memPutInt(largeColours.address+capacity-4L,0xFF345678);
        MemoryUtil.memPutLong(((MemoryBuffer)field(biomeType,"modelBiomeIndexPairs").get(large)).address,1L|(17L<<32));
        queue.add(first);queue.add(large);biomeUploads.set(2);
        if(!factory.processUploads(TimeUnit.SECONDS.toNanos(30))||queue.size()!=1||queue.peek()!=large||biomeUploads.get()!=1)
            throw new AssertionError("Oversized relocation should defer after submission");
        if(!factory.processUploads(0)||!queue.isEmpty()||biomeUploads.get()!=0)
            throw new AssertionError("Oversized relocation at the head must submit in chunks");
        colours=(GlBuffer)field(storeType,"modelColourBuffer").get(store);
        int[] sample=new int[1];glGetNamedBufferSubData(colours.id,0,sample);
        if(sample[0]!=0xFF234567)throw new AssertionError("First oversized chunk differs");
        glGetNamedBufferSubData(colours.id,capacity-4L,sample);
        if(sample[0]!=0xFF345678)throw new AssertionError("Last oversized chunk differs");
        glGetNamedBufferSubData(models.id,ModelStore.MODEL_SIZE+28L,sample);
        if(sample[0]!=17)throw new AssertionError("Oversized relocation offset differs");
        System.out.println("MODEL_RELOCATION_PRESSURE_PASS atomic old-stride prefix; oversized relocation deferred then completed with GPU readback");
        models.free();colours.free();atlas.free();if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");
        GLFW.glfwDestroyWindow(w);GLFW.glfwTerminate();
        System.out.println("MODEL_UPLOAD_PASS budget/FIFO, pre-upload hidden mappings, duplicate before/after upload, one wake, metadata and four mips, atomic biome relocation with budgeted tail, disabled drain");
    }
}
