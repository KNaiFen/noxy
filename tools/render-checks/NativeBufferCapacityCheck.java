import me.cortex.voxy.client.core.RenderResourceReuse;
import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlPersistentMappedBuffer;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.common.util.MemoryBuffer;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.ARBSparseBuffer.*;
import static org.lwjgl.opengl.GL46C.*;

public class NativeBufferCapacityCheck {
    private static void noError(String step) {
        int error = glGetError();
        if (error != GL_NO_ERROR) throw new AssertionError(step + ": GL error " + error);
    }

    private static void allocations() {
        int count = MemoryBuffer.getCount();
        long bytes = MemoryBuffer.getTotalSize();
        try {
            new MemoryBuffer(-1);
            throw new AssertionError("Negative allocation accepted");
        } catch (IllegalArgumentException expected) {
            if (!expected.getMessage().contains("-1")) throw expected;
        }
        try {
            new MemoryBuffer(Long.MAX_VALUE);
            throw new AssertionError("Impossible allocation accepted");
        } catch (OutOfMemoryError expected) {
            if (!expected.getMessage().contains(Long.toString(Long.MAX_VALUE))) throw expected;
        }
        new MemoryBuffer(0).free();
        if (MemoryBuffer.getCount() != count || MemoryBuffer.getTotalSize() != bytes) {
            throw new AssertionError("Failed allocation changed accounting");
        }

        // Storage creation succeeds; the combination only fails during mapping.
        try {
            new GlPersistentMappedBuffer(4096, GL_MAP_READ_BIT | GL_MAP_UNSYNCHRONIZED_BIT);
            throw new AssertionError("Invalid mapping accepted");
        } catch (IllegalStateException expected) {
            if (!expected.getMessage().contains("4096") || !expected.getMessage().contains(Integer.toString(GL_INVALID_OPERATION))) {
                throw expected;
            }
        }
        noError("Failed map");
        var mapped = new GlPersistentMappedBuffer(4096, GL_MAP_WRITE_BIT | GL_MAP_COHERENT_BIT);
        var destination = new GlBuffer(8);
        try {
            if ((glGetNamedBufferParameteri(mapped.id, GL_BUFFER_ACCESS_FLAGS) & GL_MAP_COHERENT_BIT) == 0) {
                throw new AssertionError("Mapping lost coherent flag");
            }
            MemoryUtil.memPutLong(mapped.addr(), 0x123456789abcdef0L);
            glCopyNamedBufferSubData(mapped.id, destination.id, 0, 0, 8);
            long[] data = new long[1];
            glGetNamedBufferSubData(destination.id, 0, data);
            if (data[0] != 0x123456789abcdef0L) throw new AssertionError("Coherent copy");
        } finally {
            destination.free();
            mapped.free();
        }
        noError("Coherent map and free");
        System.out.println("NATIVE_ALLOCATION_PASS negative, OOM, zero, invalid map, coherent upload");
    }

    private static void geometry() throws Exception {
        var caps = Capabilities.INSTANCE;
        long page = Math.max(65536L, caps.sparseBufferPageSize);
        var size = RenderResourceReuse.class.getDeclaredMethod("getGeometryBufferSize");
        size.setAccessible(true);
        try {
            System.clearProperty("voxy.geometryBufferSizeOverrideMB");
            long autoCapacity = (long) size.invoke(null);
            if (autoCapacity % page != 0 || autoCapacity % 8 != 0 || autoCapacity < 512L << 20
                    || autoCapacity > (1L << 32) - page) throw new AssertionError("Unaligned default capacity " + autoCapacity);
            for (long override : new long[]{0, 16, 613, 4096}) {
                System.setProperty("voxy.geometryBufferSizeOverrideMB", Long.toString(override));
                long capacity = (long) size.invoke(null);
                if (capacity % page != 0 || capacity % 8 != 0 || capacity < page
                        || capacity > (1L << 32) - page) throw new AssertionError("Unaligned capacity " + capacity);
                if (override == 16 && capacity != Math.max(page, (16L << 20) / page * page)) {
                    throw new AssertionError("Small override was ignored: " + capacity);
                }
                if (override == 613 && capacity != (613L << 20) / page * page) {
                    throw new AssertionError("Valid override was ignored: " + capacity);
                }
            }
        } finally {
            System.clearProperty("voxy.geometryBufferSizeOverrideMB");
        }
        var dense = new GlBuffer(128);
        var denseGeometry = new BasicSectionGeometryData(1, dense);
        try {
            if (!denseGeometry.ensureAccessable(16) || denseGeometry.ensureAccessable(17)) {
                throw new AssertionError("Dense buffer limit");
            }
        } finally {
            denseGeometry.free();
            dense.free();
        }
        if (!caps.sparseBuffer) throw new AssertionError("GL_ARB_sparse_buffer unavailable");
        long actualPage = glGetInteger(GL_SPARSE_BUFFER_PAGE_SIZE_ARB);
        if (actualPage != caps.sparseBufferPageSize) throw new AssertionError("Driver page size not recorded");
        long bytes = 3 * actualPage;
        var sparse = new GlBuffer(bytes, GL_SPARSE_STORAGE_BIT_ARB);
        var geometry = new BasicSectionGeometryData(1, sparse);
        var commitment = BasicSectionGeometryData.class.getDeclaredField("sparseCommitment");
        commitment.setAccessible(true);
        try {
            if (geometry.ensureAccessable((int) (bytes / 8 + 1)) || commitment.getLong(geometry) != 0) {
                throw new AssertionError("Out of range committed");
            }
            if (!geometry.ensureAccessable((int) (bytes / 8 - 1)) || commitment.getLong(geometry) != bytes) {
                throw new AssertionError("Commitment did not clamp to buffer end");
            }
            int input = glCreateBuffers(), output = glCreateBuffers();
            try {
                glNamedBufferData(input, new long[]{0x4a5b6c7d8e9f0a1bL}, GL_STATIC_DRAW);
                glNamedBufferData(output, new long[]{0}, GL_STATIC_DRAW);
                glCopyNamedBufferSubData(input, sparse.id, 0, bytes - 8, 8);
                glCopyNamedBufferSubData(sparse.id, output, bytes - 8, 0, 8);
                long[] data = new long[1];
                glGetNamedBufferSubData(output, 0, data);
                if (data[0] != 0x4a5b6c7d8e9f0a1bL) throw new AssertionError("Last sparse page not writable");
            } finally {
                glDeleteBuffers(output);
                glDeleteBuffers(input);
            }
            noError("Commitment");
        } finally {
            geometry.free();
            sparse.free();
        }
        if (commitment.getLong(geometry) != 0) throw new AssertionError("Commitment bookkeeping not reset");
        noError("Sparse uncommit");
        System.out.println("SPARSE_CAPACITY_PASS driver page size " + actualPage + ", final page writable, uncommit succeeds");
    }

    public static void main(String[] args) throws Exception {
        if (!GLFW.glfwInit()) throw new AssertionError("GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 6);
        long window = GLFW.glfwCreateWindow(32, 32, "Native buffer capacity", 0, 0);
        if (window == 0) throw new AssertionError("GL context");
        GLFW.glfwMakeContextCurrent(window);
        GL.createCapabilities();
        try {
            allocations();
            geometry();
        } finally {
            GLFW.glfwDestroyWindow(window);
            GLFW.glfwTerminate();
        }
    }
}
