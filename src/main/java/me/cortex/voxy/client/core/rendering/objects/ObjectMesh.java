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
    public final int parts;

    public ObjectMesh(FloatBuffer data) {
        this(data, 8, 0, 0);
    }

    /** Part-local vertices append a float part index; radius encloses the caller's animated palette. */
    public ObjectMesh(FloatBuffer data, int partCount, float radius) {
        this(data, 9, partCount, radius);
    }

    private ObjectMesh(FloatBuffer data, int stride, int partCount, float radius) {
        if (stride == 9 && (partCount < 1 || partCount > 16 || !Float.isFinite(radius) || radius <= 0))
            throw new IllegalArgumentException("Object palette requires 1..16 parts and a positive envelope radius");
        if (data.remaining() == 0 || data.remaining() % (stride * 3) != 0) {
            throw new IllegalArgumentException("Object mesh requires triangles of position/normal/UV vertices");
        }
        this.vertices = data.remaining() / stride;
        this.parts = partCount;
        float radiusSquared = 0;
        for (int i = data.position(); i < data.limit(); i += stride) {
            float x = data.get(i), y = data.get(i + 1), z = data.get(i + 2);
            radiusSquared = Math.max(radiusSquared, x*x + y*y + z*z);
            if (partCount != 0) {
                float part = data.get(i + 8);
                if (part < 0 || part >= partCount || part != (int)part)
                    throw new IllegalArgumentException("Object vertex part index is outside its palette");
            }
        }
        this.radius = partCount == 0 ? (float)Math.sqrt(radiusSquared) : radius;
        this.buffer = glCreateBuffers();
        glNamedBufferStorage(this.buffer, data, 0);
        this.vao = glCreateVertexArrays();
        glVertexArrayVertexBuffer(this.vao, 0, this.buffer, 0, stride * Float.BYTES);
        for (int i = 0; i < (partCount == 0 ? 3 : 4); i++) {
            glEnableVertexArrayAttrib(this.vao, i);
            glVertexArrayAttribBinding(this.vao, i, 0);
        }
        glVertexArrayAttribFormat(this.vao, 0, 3, GL_FLOAT, false, 0);
        glVertexArrayAttribFormat(this.vao, 1, 3, GL_FLOAT, false, 3 * Float.BYTES);
        glVertexArrayAttribFormat(this.vao, 2, 2, GL_FLOAT, false, 6 * Float.BYTES);
        if (partCount != 0) glVertexArrayAttribFormat(this.vao, 3, 1, GL_FLOAT, false, 8 * Float.BYTES);
    }

    @Override
    public void free() {
        super.free0();
        glDeleteVertexArrays(this.vao);
        glDeleteBuffers(this.buffer);
    }
}
