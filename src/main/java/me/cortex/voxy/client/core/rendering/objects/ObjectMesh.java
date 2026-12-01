package me.cortex.voxy.client.core.rendering.objects;

import me.cortex.voxy.common.util.TrackedObject;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import static org.lwjgl.opengl.GL45C.*;

/** Immutable triangle mesh: local position, normal and UV. Created/freed on the render thread. */
public final class ObjectMesh extends TrackedObject {
    public static final int RICH_STRIDE = 44;
    final int vao;
    private final int buffer;
    final int vertices;
    final float radius;
    public final int parts;
    public final boolean rich;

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
        this.rich = false;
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
        this.vao = this.createVao(stride * Float.BYTES);
    }

    /** Accepts native-order direct triangles with position/normal/UV, RGBA8, light RG8 and a uint material. */
    public static ObjectMesh createRich(ByteBuffer data) {
        if (!data.isDirect() || data.order() != ByteOrder.nativeOrder()
                || data.remaining() == 0 || data.remaining() % (RICH_STRIDE * 3) != 0) {
            throw new IllegalArgumentException("Rich object mesh requires native-order direct triangles");
        }
        double radiusSquared = 0;
        for (int i = data.position(); i < data.limit(); i += RICH_STRIDE) {
            float x = data.getFloat(i), y = data.getFloat(i + 4), z = data.getFloat(i + 8);
            if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
                throw new IllegalArgumentException("Rich object vertex position must be finite");
            }
            radiusSquared = Math.max(radiusSquared, (double)x*x + (double)y*y + (double)z*z);
        }
        return new ObjectMesh(data, (float)Math.sqrt(radiusSquared));
    }

    private ObjectMesh(ByteBuffer data, float radius) {
        this.vertices = data.remaining() / RICH_STRIDE;
        this.parts = 0;
        this.rich = true;
        this.radius = radius;
        this.buffer = glCreateBuffers();
        glNamedBufferStorage(this.buffer, data, 0);
        this.vao = this.createVao(RICH_STRIDE);
    }

    private int createVao(int stride) {
        int vao = glCreateVertexArrays();
        glVertexArrayVertexBuffer(vao, 0, this.buffer, 0, stride);
        for (int i = 0; i < (this.rich ? 7 : this.parts == 0 ? 3 : 4); i++) {
            if (this.rich && i == 3) continue;
            glEnableVertexArrayAttrib(vao, i);
            glVertexArrayAttribBinding(vao, i, 0);
        }
        glVertexArrayAttribFormat(vao, 0, 3, GL_FLOAT, false, 0);
        glVertexArrayAttribFormat(vao, 1, 3, GL_FLOAT, false, 12);
        glVertexArrayAttribFormat(vao, 2, 2, GL_FLOAT, false, 24);
        if (this.parts != 0) glVertexArrayAttribFormat(vao, 3, 1, GL_FLOAT, false, 32);
        if (this.rich) {
            glVertexArrayAttribFormat(vao, 4, 4, GL_UNSIGNED_BYTE, true, 32);
            glVertexArrayAttribFormat(vao, 5, 2, GL_UNSIGNED_BYTE, true, 36);
            glVertexArrayAttribIFormat(vao, 6, 1, GL_UNSIGNED_INT, 40);
        }
        return vao;
    }

    @Override
    public void free() {
        super.free0();
        glDeleteVertexArrays(this.vao);
        glDeleteBuffers(this.buffer);
    }
}
