package me.cortex.voxy.client.core.rendering.objects;

import me.cortex.voxy.common.util.TrackedObject;
import java.nio.FloatBuffer;
import static org.lwjgl.opengl.GL45C.*;

/** Immutable triangle mesh: local position, normal and UV. Created/freed on the render thread. */
public final class ObjectMesh extends TrackedObject {
    final int vao;
    private final int buffer;
    final int vertices;
    final float radius;

    public ObjectMesh(FloatBuffer data) {
        if (data.remaining() == 0 || data.remaining() % 24 != 0) {
            throw new IllegalArgumentException("Object mesh requires triangles of position/normal/UV vertices");
        }
        this.vertices = data.remaining() / 8;
        float radiusSquared = 0;
        for (int i = data.position(); i < data.limit(); i += 8) {
            float x = data.get(i), y = data.get(i + 1), z = data.get(i + 2);
            radiusSquared = Math.max(radiusSquared, x*x + y*y + z*z);
        }
        this.radius = (float)Math.sqrt(radiusSquared);
        this.buffer = glCreateBuffers();
        glNamedBufferStorage(this.buffer, data, 0);
        this.vao = glCreateVertexArrays();
        glVertexArrayVertexBuffer(this.vao, 0, this.buffer, 0, 8 * Float.BYTES);
        for (int i = 0; i < 3; i++) {
            glEnableVertexArrayAttrib(this.vao, i);
            glVertexArrayAttribBinding(this.vao, i, 0);
        }
        glVertexArrayAttribFormat(this.vao, 0, 3, GL_FLOAT, false, 0);
        glVertexArrayAttribFormat(this.vao, 1, 3, GL_FLOAT, false, 3 * Float.BYTES);
        glVertexArrayAttribFormat(this.vao, 2, 2, GL_FLOAT, false, 6 * Float.BYTES);
    }

    @Override
    public void free() {
        super.free0();
        glDeleteVertexArrays(this.vao);
        glDeleteBuffers(this.buffer);
    }
}
