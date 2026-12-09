import java.lang.reflect.*;
import java.util.concurrent.atomic.AtomicInteger;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.client.core.rendering.hierachical.*;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicAsyncGeometryManager;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.HierarchicalBitSet;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL46C.*;

/** Real owner thread, GPU transaction admission and reuse of a replaced mesh address. */
public class AsyncUploadCheck {
    static Field field(Class<?> type,String name)throws Exception {var f=type.getDeclaredField(name);f.setAccessible(true);return f;}
    static void awaitResult(AsyncNodeManager nodes)throws Exception {
        long deadline=System.nanoTime()+10_000_000_000L;
        while(field(AsyncNodeManager.class,"results").get(nodes)==null) {
            var failure=(Throwable)field(AsyncNodeManager.class,"uncaughtException").get(nodes);
            if(failure!=null)throw new AssertionError("Owner thread failed",failure);
            if(System.nanoTime()>deadline)throw new AssertionError("Transaction publication timeout");
            Thread.sleep(1);
        }
    }
    static BuiltSection mesh(int value,AtomicInteger consumed) {
        var data=new MemoryBuffer(8);
        MemoryUtil.memPutLong(data.address,0x0101010101010101L*value);
        var mesh=new BuiltSection(0,(byte)0,value,data,new int[8],null);
        mesh.onBuildConsumed(p->consumed.incrementAndGet());return mesh;
    }
    static BuiltSection mesh(long position,int value,int bytes,AtomicInteger consumed) {
        var data=new MemoryBuffer(bytes);MemoryUtil.memSet(data.address,value,bytes);
        var mesh=new BuiltSection(position,(byte)0,value,data,new int[8],null);
        mesh.onBuildConsumed(p->consumed.incrementAndGet());return mesh;
    }
    static void verifyPair(BasicSectionGeometryData geometry,long second,int left,int right) {
        int[] all=new int[1024*8];glGetNamedBufferSubData(geometry.getMetadataBuffer().id,0,all);
        int found=0;
        for(int offset=0;offset<all.length;offset+=8) {
            int x=(all[offset+1]<<4)>>8;
            int y=(all[offset]<<4)>>24;
            int z=(((all[offset]&0xFFFFF)<<4)|(all[offset+1]>>>28))<<8>>8;
            int level=all[offset]>>>28;
            long position=WorldEngine.getWorldSectionId(level,x,y,z);
            if(all[offset+2]!=left&&all[offset+2]!=right)continue;
            int expected=position==0?left:position==second?right:-1;
            if(expected<0||all[offset+2]!=expected)throw new AssertionError("Two-section metadata torn");
            long[] data=new long[1];glGetNamedBufferSubData(geometry.getGeometryBuffer().id,Integer.toUnsignedLong(all[offset+3])*8,data);
            if(data[0]!=0x0101010101010101L*expected)throw new AssertionError("Two-section geometry torn");found++;
        }
        if(found!=2)throw new AssertionError("Two-section count "+found);
    }
    static void twoSections()throws Exception {
        int previousBudget=NoxyRenderConfig.CONFIG.geometryUploadBudgetKiB;
        NoxyRenderConfig.CONFIG.geometryUploadBudgetKiB=64; // Legal production minimum, never zero.
        var backing=new GlBuffer(64L<<20);var geometry=new BasicSectionGeometryData(1024,backing);
        var services=new ServiceManager(i->{});var generation=new RenderGenerationService(null,null,services,false);
        var nodes=new AsyncNodeManager(1024,geometry,generation);nodes.setTLNAddRemoveCallbacks(i->{},i->{});
        var cleaner=new NodeCleaner(nodes);var nodeBuffer=new GlBuffer(1024L*64);
        var submit=AsyncNodeManager.class.getDeclaredMethod("submitGeometryResult",BuiltSection.class);submit.setAccessible(true);
        long second=WorldEngine.getWorldSectionId(0,1,0,0);var consumed=new AtomicInteger();
        nodes.addTopLevel(0);nodes.addTopLevel(second);
        // Queue both before the actual owner starts; their aggregate fits one legal 64KiB budget.
        submit.invoke(nodes,mesh(0,11,8,consumed));submit.invoke(nodes,mesh(second,12,8,consumed));
        nodes.start();awaitResult(nodes);
        // Owner's actual pending-result guard prevents either next member being consumed yet.
        submit.invoke(nodes,mesh(0,21,8,consumed));submit.invoke(nodes,mesh(second,22,8,consumed));
        nodes.tick(nodeBuffer,cleaner);verifyPair(geometry,second,11,12);
        UploadStream.INSTANCE.tick();glFinish();UploadStream.INSTANCE.tick();
        // Block render admission while another complete pair is already in one real SyncResults.
        UploadStream.INSTANCE.rawUploadAddress(64<<20);UploadStream.INSTANCE.commit();
        awaitResult(nodes);
        Object blocked=field(AsyncNodeManager.class,"results").get(nodes);nodes.tick(nodeBuffer,cleaner);
        if(field(AsyncNodeManager.class,"results").get(nodes)!=blocked)throw new AssertionError("Two-section transaction consumed without space");
        verifyPair(geometry,second,11,12);
        // Queue both large members behind the same pending-result guard, using the actual submission path.
        submit.invoke(nodes,mesh(0,31,64<<10,consumed));submit.invoke(nodes,mesh(second,32,64<<10,consumed));
        UploadStream.INSTANCE.tick();glFinish();UploadStream.INSTANCE.tick();nodes.tick(nodeBuffer,cleaner);verifyPair(geometry,second,21,22);
        // Two 64KiB members exceed the legal 64KiB batch budget: old interface splits the intended pair.
        awaitResult(nodes);
        nodes.tick(nodeBuffer,cleaner);verifyPair(geometry,second,31,22);
        awaitResult(nodes);nodes.tick(nodeBuffer,cleaner);verifyPair(geometry,second,31,32);
        nodes.stop();generation.shutdown();services.shutdown();cleaner.free();nodeBuffer.free();geometry.free();backing.free();
        NoxyRenderConfig.CONFIG.geometryUploadBudgetKiB=previousBudget;
        UploadStream.INSTANCE.tick();glFinish();UploadStream.INSTANCE.tick();
        System.out.println("TWO_SECTION_TRANSACTION_PASS space rejection preserves both; one SyncResults replaces both; legal64KiB budget counterexample splits 2x64KiB pair");
    }
    static int verify(BasicSectionGeometryData geometry,int value) {
        glFinish();
        int[] metadata=new int[8];glGetNamedBufferSubData(geometry.getMetadataBuffer().id,0,metadata);
        if(metadata[2]!=value)throw new AssertionError("Metadata generation: "+metadata[2]+" expected "+value);
        long[] data=new long[1];glGetNamedBufferSubData(geometry.getGeometryBuffer().id,Integer.toUnsignedLong(metadata[3])*8,data);
        if(data[0]!=0x0101010101010101L*value)throw new AssertionError("Geometry/metadata transaction torn");
        return metadata[3];
    }
    private static void fragmentedCapacity() {
        var bits = new HierarchicalBitSet(4097);
        for (int i = 0; i < 4097; i++) {
            if (bits.allocateNext() != i) throw new AssertionError("Allocation " + i);
        }
        if (bits.allocateNext() != -1) throw new AssertionError("Bit set limit");
        for (int i = 0; i < 4097; i += 2) bits.free(i);
        if (bits.canAllocateConsecutive(8) || bits.allocateNextConsecutiveCounted(8) != -2
                || bits.getCount() != 2048) throw new AssertionError("Fragmented runs");
        for (int i = 59; i < 67; i += 2) bits.free(i);
        if (!bits.canAllocateConsecutive(8) || bits.allocateNextConsecutiveCounted(8) != 58) {
            throw new AssertionError("Cross-word run");
        }
        var exact = new HierarchicalBitSet(64);
        if (exact.allocateNextConsecutiveCounted(64) != 0 || exact.allocateNext() != -1) {
            throw new AssertionError("Exact 64-bit allocation");
        }

        var heap = new BasicAsyncGeometryManager(8, 4096);
        var consumed = new AtomicInteger();
        int[] ids = new int[4];
        for (int i = 0; i < ids.length; i++) ids[i] = heap.uploadSection(mesh(i, i + 1, 1024, consumed));
        heap.removeSection(ids[0]);
        heap.removeSection(ids[2]);
        var large = mesh(0, 5, 2048, consumed);
        if (heap.canAllocate(large)) throw new AssertionError("Heap admitted a fragmented allocation");
        heap.removeSection(ids[1]);
        if (!heap.canAllocate(large) || heap.getSectionCount() != 1) throw new AssertionError("Heap failed to reuse coalesced space");
        large.free();
        heap.removeSection(ids[3]);
        System.out.println("FRAGMENTATION_PASS exact, cross-word, fragmented bit set and heap");
    }

    private static void fullGeometryResumes() throws Exception {
        var backing = new GlBuffer(2048);
        var allowAccess = new java.util.concurrent.atomic.AtomicBoolean();
        var geometry = new BasicSectionGeometryData(8, backing) {
            @Override public boolean ensureAccessable(int maxElementAccess) {
                return allowAccess.get() && super.ensureAccessable(maxElementAccess);
            }
        };
        var services = new ServiceManager(i -> {});
        var generation = new RenderGenerationService(null, null, services, false);
        var nodes = new AsyncNodeManager(64, geometry, generation);
        var added = new AtomicInteger();
        nodes.setTLNAddRemoveCallbacks(i -> added.incrementAndGet(), i -> {});
        var cleaner = new NodeCleaner(nodes);
        var nodeBuffer = new GlBuffer(64L * 64);
        var submit = AsyncNodeManager.class.getDeclaredMethod("submitGeometryResult", BuiltSection.class);
        submit.setAccessible(true);
        var consumed = new AtomicInteger();
        long parent = WorldEngine.getWorldSectionId(1, 0, 0, 0);
        long child = WorldEngine.getWorldSectionId(0, 0, 0, 0);
        long pending = WorldEngine.getWorldSectionId(1, 1, 0, 0);
        try {
            var parentData = new MemoryBuffer(1024);
            MemoryUtil.memSet(parentData.address, 11, 1024);
            nodes.addTopLevel(parent);
            nodes.addTopLevel(pending);
            submit.invoke(nodes, new BuiltSection(parent, (byte) 1, 11, parentData, new int[8], null));
            nodes.start();
            awaitResult(nodes);
            var publishedField = field(AsyncNodeManager.class, "results");
            Object published = publishedField.get(nodes);
            nodes.tick(nodeBuffer, cleaner);
            if (publishedField.get(nodes) != published || added.get() != 0 || geometry.getSectionCount() != 0) {
                throw new AssertionError("Geometry access failure consumed a published transaction");
            }
            long[] untouched = new long[1];
            glGetNamedBufferSubData(backing.id, 0, untouched);
            if (untouched[0] != 0) throw new AssertionError("Geometry was copied before admission");
            allowAccess.set(true);
            nodes.tick(nodeBuffer, cleaner);
            verify(geometry, 11);
            if (added.get() != 1) throw new AssertionError("Top-level delta did not resume with geometry");

            var submitRequest = AsyncNodeManager.class.getDeclaredMethod("submitRequestBatch", int.class, MemoryBuffer.class);
            submitRequest.setAccessible(true);
            var request = new MemoryBuffer(8).zero();
            MemoryUtil.memPutInt(request.address, (int) (parent >>> 32));
            MemoryUtil.memPutInt(request.address + 4, (int) parent);
            submitRequest.invoke(nodes, 1, request);
            awaitResult(nodes);
            nodes.tick(nodeBuffer, cleaner);
            submit.invoke(nodes, mesh(child, 12, 1024, consumed));
            awaitResult(nodes);
            nodes.tick(nodeBuffer, cleaner);
            if (geometry.getSectionCount() != 2 || nodes.getUsedGeometryCapacity() != 2048) {
                throw new AssertionError("Fixture did not fill geometry");
            }

            submit.invoke(nodes, mesh(pending, 21, 1024, consumed));
            long deadline = System.nanoTime() + 10_000_000_000L;
            while (!nodes.isGeometryAllocationBlocked()) {
                if (System.nanoTime() > deadline) throw new AssertionError("Geometry did not enter backoff");
                Thread.sleep(1);
            }
            if (consumed.get() != 1) throw new AssertionError("Blocked mesh consumed");
            // Same format as the GPU cleaner: a position and unused -1 entries.
            var remove = new MemoryBuffer(256 * 8L);
            MemoryUtil.memSet(remove.address, 0xff, remove.size);
            MemoryUtil.memPutInt(remove.address, (int) (child >>> 32));
            MemoryUtil.memPutInt(remove.address + 4, (int) child);
            nodes.submitRemoveBatch(remove);
            awaitResult(nodes);
            nodes.tick(nodeBuffer, cleaner);
            if (geometry.getSectionCount() != 1) throw new AssertionError("Cleanup did not make space");
            awaitResult(nodes);
            nodes.tick(nodeBuffer, cleaner);
            long[] data = new long[1];
            glGetNamedBufferSubData(backing.id, 1024, data);
            if (geometry.getSectionCount() != 2 || consumed.get() != 2 || nodes.isGeometryAllocationBlocked()
                    || data[0] != 0x1515151515151515L) throw new AssertionError("Queued geometry did not resume");
        } finally {
            nodes.stop();
            generation.shutdown();
            services.shutdown();
            cleaner.free();
            nodeBuffer.free();
            geometry.free();
            backing.free();
        }
        UploadStream.INSTANCE.tick();
        glFinish();
        UploadStream.INSTANCE.tick();
        System.out.println("GEOMETRY_CAPACITY_PASS full heap preserves pending work until cleaner frees its slot");
    }

    public static void main(String[] args)throws Exception {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(32,32,"Async upload",0,0);
        if(window==0)throw new AssertionError("GL context");GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();
        var backing=new GlBuffer(64L<<20);
        var geometry=new BasicSectionGeometryData(1024,backing);
        // No workers: enqueue bookkeeping is real, while the test injects completed meshes.
        var services=new ServiceManager(i->{});
        var generation=new RenderGenerationService(null,null,services,false);
        var nodes=new AsyncNodeManager(1024,geometry,generation);
        nodes.setTLNAddRemoveCallbacks(i->{},i->{});
        var cleaner=new NodeCleaner(nodes);var nodeBuffer=new GlBuffer(1024L*64);
        var submit=AsyncNodeManager.class.getDeclaredMethod("submitGeometryResult",BuiltSection.class);submit.setAccessible(true);
        // A refresh request itself counts as outstanding work before the owner runs.
        nodes.refreshAppearance();if(!nodes.hasWork())throw new AssertionError("Queued appearance refresh reported idle");
        field(AsyncNodeManager.class,"refreshingAppearance").setBoolean(nodes,true);
        ((java.util.concurrent.atomic.AtomicBoolean)field(AsyncNodeManager.class,"appearanceRefresh").get(nodes)).set(false);
        if(!nodes.hasWork())throw new AssertionError("Active appearance scan reported idle");
        field(AsyncNodeManager.class,"refreshingAppearance").setBoolean(nodes,false);
        nodes.addTopLevel(0);nodes.start();awaitResult(nodes);nodes.tick(nodeBuffer,cleaner);
        var consumed=new AtomicInteger();
        submit.invoke(nodes,mesh(1,consumed));awaitResult(nodes);nodes.tick(nodeBuffer,cleaner);int firstAddress=verify(geometry,1);
        UploadStream.INSTANCE.tick();glFinish();UploadStream.INSTANCE.tick();
        twoSections();
        fragmentedCapacity();
        fullGeometryResumes();
        // Retain all stream space without retiring its frame: admission must leave the
        // complete published transaction and old GPU generation untouched.
        UploadStream.INSTANCE.rawUploadAddress(64<<20);UploadStream.INSTANCE.commit();
        submit.invoke(nodes,mesh(2,consumed));awaitResult(nodes);
        Object blocked=field(AsyncNodeManager.class,"results").get(nodes);
        nodes.tick(nodeBuffer,cleaner);
        if(field(AsyncNodeManager.class,"results").get(nodes)!=blocked)throw new AssertionError("Blocked transaction consumed");
        verify(geometry,1);
        submit.invoke(nodes,mesh(3,consumed));
        // Explicit wake exercises the owner's pending-result guard without relying on timing.
        java.util.concurrent.locks.LockSupport.unpark((Thread)field(AsyncNodeManager.class,"thread").get(nodes));
        if(consumed.get()!=2)throw new AssertionError("Next geometry consumed before prior submission");
        UploadStream.INSTANCE.tick();glFinish();UploadStream.INSTANCE.tick();
        nodes.tick(nodeBuffer,cleaner);int secondAddress=verify(geometry,2);
        awaitResult(nodes);nodes.tick(nodeBuffer,cleaner);int thirdAddress=verify(geometry,3);
        if(firstAddress!=secondAddress||secondAddress!=thirdAddress)throw new AssertionError("Replacement did not exercise address reuse");
        submit.invoke(nodes,mesh(4,consumed));awaitResult(nodes);
        Thread main=Thread.currentThread();
        var watchdog=new Thread(()->{try{Thread.sleep(10_000);main.interrupt();}catch(InterruptedException finished){return;}});
        watchdog.setDaemon(true);watchdog.start();
        try {nodes.stop();} finally {watchdog.interrupt();}
        if(((Thread)field(AsyncNodeManager.class,"thread").get(nodes)).isAlive())throw new AssertionError("Owner survived stop");
        generation.shutdown();services.shutdown();cleaner.free();nodeBuffer.free();geometry.free();backing.free();
        UploadStream.INSTANCE.tick();glFinish();UploadStream.INSTANCE.tick();
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");
        GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("ASYNC_UPLOAD_PASS blocked admission preserves old geometry/metadata, ordered complete transactions, address reuse, pending stop, appearance work visibility");
    }
}
