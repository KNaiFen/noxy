import it.unimi.dsi.fastutil.longs.LongArrayList;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlFence;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL46C.*;

/** Raw compute inputs must remain live until their own frame fence retires. */
public class UploadStreamCheck {
    private static void uncommittedSurvivesPressure(UploadStream stream) throws Exception {
        var tick = UploadStream.class.getDeclaredMethod("tick", boolean.class);
        tick.setAccessible(true);
        var target = new GlBuffer(4096);
        try {
            int slice = UploadStream.BASE_ALLOCATION_ALIGNEMENT;
            int payload = 4096 - slice;
            stream.rawUploadAddress(slice);
            stream.commit();
            long address = stream.upload(target, 0, payload);
            for (int i = 0; i < payload; i++) MemoryUtil.memPutByte(address + i, (byte) i);
            try {
                stream.upload(target, 0, 2L * slice);
                throw new AssertionError("An uncommitted copy was reclaimed to admit the upload");
            } catch (IllegalStateException expected) {
                if (!expected.getMessage().contains("Upload stream has no space")) throw expected;
            }
            tick.invoke(stream, false);
            for (int i = 0; i < payload; i++) {
                if (MemoryUtil.memGetByte(address + i) != (byte) i) throw new AssertionError("Staged byte " + i);
            }
            MemoryUtil.memSet(stream.upload(target, payload, slice), 0x6c, slice);
            stream.commit();
            var data = java.nio.ByteBuffer.allocateDirect(4096);
            glGetNamedBufferSubData(target.id, 0, data);
            for (int i = 0; i < 4096; i++) {
                byte expected = i < payload ? (byte) i : (byte) 0x6c;
                if (data.get(i) != expected) throw new AssertionError("Committed byte " + i);
            }
            stream.tick();
            glFinish();
            stream.tick();
            if (!stream.canUpload(4096)) throw new AssertionError("Committed allocations did not retire");
        } finally {
            target.free();
        }
        System.out.println("UNCOMMITTED_UPLOAD_PASS pressure and tick(false) preserve staged copies");
    }

    @SuppressWarnings("unchecked")
    private static void fillWithCompletedFrame(UploadStream stream, GlBuffer target) throws Exception {
        // Fast drivers can signal the new fence during tick itself. Hold an earlier fence
        // in the queue so tick still creates the real frame and the next operation reclaims it.
        class HeldFence extends GlFence {
            boolean released;
            @Override public boolean signaled() { return this.released && super.signaled(); }
        }
        var held = new HeldFence();
        var framesField = UploadStream.class.getDeclaredField("frames"); framesField.setAccessible(true);
        var frames = (java.util.Deque<Object>) framesField.get(stream);
        var frame = Class.forName(UploadStream.class.getName() + "$UploadFrame").getDeclaredConstructor(GlFence.class, LongArrayList.class);
        frame.setAccessible(true);
        frames.add(frame.newInstance(held, new LongArrayList()));
        MemoryUtil.memSet(stream.upload(target, 0, 4096), 0x29, 4096);
        stream.commit();
        stream.tick();
        glFinish();
        held.released = true;
        if (frames.size() != 2) throw new AssertionError("Fixture needs an unreclaimed completed frame");
    }

    public static void main(String[] args) throws Exception {
        if (!GLFW.glfwInit()) throw new AssertionError("GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 6);
        long window = GLFW.glfwCreateWindow(32, 32, "Upload stream", 0, 0);
        GLFW.glfwMakeContextCurrent(window); GL.createCapabilities();
        var stream = new UploadStream(4096);
        var target = new GlBuffer(4096);
        var address = UploadStream.class.getDeclaredField("caddr"); address.setAccessible(true);
        if (!stream.canUpload(4096)) throw new AssertionError("Empty stream admission");
        stream.rawUploadAddress(4096);
        stream.commit();
        if (stream.canUpload(64)) throw new AssertionError("In-flight allocation admitted twice");
        stream.tick(); glFinish(); stream.tick();
        if (!stream.canUpload(4096)) throw new AssertionError("Completed frame not reclaimed");
        var finishCount = UploadStream.class.getDeclaredField("glFinishCount"); finishCount.setAccessible(true);
        fillWithCompletedFrame(stream, target);
        long finishes = finishCount.getLong(stream);
        if (!stream.canUpload(4096) || stream.hasInFlight() || finishCount.getLong(stream) != finishes)
            throw new AssertionError("Admission did not reclaim a completed frame without waiting");
        fillWithCompletedFrame(stream, target);
        long reclaimed = stream.rawUploadAddress(4096);
        if (finishCount.getLong(stream) != finishes) throw new AssertionError("Pressure called glFinish after reclaiming enough space");
        MemoryUtil.memSet(stream.getBaseAddress() + reclaimed, 0x6c, 4096);
        stream.commit();
        glCopyNamedBufferSubData(stream.getRawBufferId(), target.id, reclaimed, 0, 4096);
        int[] recycled = new int[1024]; glGetNamedBufferSubData(target.id, 0, recycled);
        for (int value : recycled) if (value != 0x6c6c6c6c) throw new AssertionError("Reclaimed upload was corrupted");
        stream.tick(); glFinish(); stream.tick();
        System.out.println("NONBLOCKING_UPLOAD_PASS admission and raw allocation reclaimed completed frames; zero staging glFinish calls");
        for (int frame = 0; frame < 128; frame++) {
            long first = stream.rawUploadAddress(64);
            MemoryUtil.memSet(stream.getBaseAddress() + first, frame, 64);
            stream.commit();
            if (address.getLong(stream) != -1) throw new AssertionError("Raw allocation remains open after commit");
            glCopyNamedBufferSubData(stream.getRawBufferId(), target.id, first, 0, 64);
            long second = stream.upload(target, 64, 64);
            MemoryUtil.memSet(second, frame + 1, 64);
            stream.tick();
            glFinish();
            int[] data = new int[32]; glGetNamedBufferSubData(target.id, 0, data);
            for (int i = 0; i < 32; i++) if (data[i] != (frame + (i / 16)) * 0x01010101)
                throw new AssertionError("Upload overwritten frame=" + frame + " byte=" + i);
            stream.tick();
        }
        uncommittedSurvivesPressure(stream);
        target.free();
        if (glGetError() != GL_NO_ERROR) throw new AssertionError("GL error");
        GLFW.glfwDestroyWindow(window); GLFW.glfwTerminate();
        System.out.println("UPLOAD_STREAM_PASS raw/copy commits, frame ownership and ring reuse");
    }
}
