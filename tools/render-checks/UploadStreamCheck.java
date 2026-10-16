import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL46C.*;

/** Raw compute inputs must remain live until their own frame fence retires. */
public class UploadStreamCheck {
    public static void main(String[] args) throws Exception {
        if (!GLFW.glfwInit()) throw new AssertionError("GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 6);
        long window = GLFW.glfwCreateWindow(32, 32, "Upload stream", 0, 0);
        GLFW.glfwMakeContextCurrent(window); GL.createCapabilities();
        var stream = new UploadStream(4096);
        var target = new GlBuffer(256);
        var address = UploadStream.class.getDeclaredField("caddr"); address.setAccessible(true);
        if (!stream.canUpload(4096)) throw new AssertionError("Empty stream admission");
        stream.rawUploadAddress(4096);
        stream.commit();
        if (stream.canUpload(64)) throw new AssertionError("In-flight allocation admitted twice");
        stream.tick(); glFinish(); stream.tick();
        if (!stream.canUpload(4096)) throw new AssertionError("Completed frame not reclaimed");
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
        target.free();
        if (glGetError() != GL_NO_ERROR) throw new AssertionError("GL error");
        GLFW.glfwDestroyWindow(window); GLFW.glfwTerminate();
        System.out.println("UPLOAD_STREAM_PASS raw/copy commits, frame ownership and ring reuse");
    }
}
