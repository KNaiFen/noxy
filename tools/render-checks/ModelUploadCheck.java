import me.cortex.voxy.common.config.NoxyRenderConfig;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import it.unimi.dsi.fastutil.ints.*;
import me.cortex.voxy.client.core.gl.*;
import me.cortex.voxy.client.core.model.ModelStore;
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
        field(type,"uploadedBatches").set(factory,new ConcurrentLinkedDeque<>());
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
            ids[model]=model;track.invoke(factory,model);queue.add(entry);
        }
        ids[9]=1;track.invoke(factory,9);
        AtomicInteger woke=new AtomicInteger();AtomicReference<Thread> wakeThread=new AtomicReference<>();
        factory.awaitModel(1,true,()->{woke.incrementAndGet();wakeThread.set(Thread.currentThread());});
        if(woke.get()!=0||factory._unsafeRawAccess()[1]!=-1)throw new AssertionError("Model visible before upload");
        var worker=Executors.newSingleThreadExecutor(r->new Thread(r,"Model publication test"));
        for(int done=1;done<=4;done++){
            factory.processUploads(0);
            if(queue.size()!=4-done)throw new AssertionError("Budget did not split FIFO");
            if(factory._unsafeRawAccess()[done]!=-1)throw new AssertionError("Render thread published mappings");
            worker.submit(()->{try{publish.invoke(factory);}catch(ReflectiveOperationException e){throw new RuntimeException(e);}}).get();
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
        // Complete the old-stride models and relocation together; defer the new-stride tail.
        Class<?> biomeType=loader.loadClass(name+"$BiomeUploadResult");var biomeCtor=biomeType.getDeclaredConstructor(int.class,int.class);biomeCtor.setAccessible(true);
        Object biome=biomeCtor.newInstance(2,1);MemoryBuffer biomeColours=(MemoryBuffer)field(biomeType,"biomeColourBuffer").get(biome);
        MemoryUtil.memPutInt(biomeColours.address,0xFF112233);MemoryUtil.memPutInt(biomeColours.address+4,0xFF445566);
        MemoryBuffer pairs=(MemoryBuffer)field(biomeType,"modelBiomeIndexPairs").get(biome);MemoryUtil.memPutLong(pairs.address,1);
        Object before=ctor.newInstance();field(entryType,"modelId").set(before,11);queue.add(before);
        ((AtomicInteger)field(type,"biomeUploads").get(factory)).incrementAndGet();queue.add(biome);
        for(int m=5;m<=6;m++){Object e=ctor.newInstance();field(entryType,"modelId").set(e,m);queue.add(e);}factory.processUploads(0);
        worker.submit(()->{try{publish.invoke(factory);}catch(ReflectiveOperationException e){throw new RuntimeException(e);}}).get();worker.shutdown();
        if(queue.size()!=2)throw new AssertionError("Relocation failed to respect the tail budget");
        var colourRead=MemoryUtil.memAlloc(8);glGetNamedBufferSubData(colours.id,0,colourRead);
        if(colourRead.getInt(0)!=0xFF112233||colourRead.getInt(4)!=0xFF445566)throw new AssertionError("Relocated biome colours");MemoryUtil.memFree(colourRead);
        factory.processUploads(0);if(queue.size()!=1)throw new AssertionError("New-stride tail did not resume");
        factory.processUploads(0);if(!queue.isEmpty())throw new AssertionError("New-stride tail did not finish");
        // Disabled budget drains all entries and keeps original public mappings.
        me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.waitForModels = true;me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.budgetModelUploads = false;
        for(int m=7;m<=10;m++){Object e=ctor.newInstance();field(entryType,"modelId").set(e,m);queue.add(e);}factory.processUploads(0);
        if(!queue.isEmpty())throw new AssertionError("Disabled path did not drain");
        models.free();colours.free();atlas.free();if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");
        GLFW.glfwDestroyWindow(w);GLFW.glfwTerminate();
        System.out.println("MODEL_UPLOAD_PASS budget/FIFO, pre-upload hidden mappings, duplicate before/after upload, one wake, metadata and four mips, atomic biome relocation with budgeted tail, disabled drain");
    }
}
