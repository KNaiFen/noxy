package me.cortex.voxy.client.core.gl;

import com.mojang.blaze3d.platform.GlStateManager;
import me.cortex.voxy.client.core.util.IrisUtil;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryStack;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.List;

import static org.lwjgl.opengl.GL46C.*;
import static org.lwjgl.opengl.NVRepresentativeFragmentTest.GL_REPRESENTATIVE_FRAGMENT_TEST_NV;

/** Render-thread snapshot of the external state a Noxy pass can overwrite. */
public final class GlStateGuard implements AutoCloseable {
    public static final int IRIS_TEXTURE_BASE = 6, IRIS_SSBO_BASE = 10;
    // Both supported Minecraft versions allocate exactly twelve TextureState entries.
    private static final int MOJANG_TEXTURE_UNITS = 12;
    private static final int[] NONE = {};
    private static final int[] TEXTURE_TARGETS = {
            GL_TEXTURE_1D, GL_TEXTURE_3D, GL_TEXTURE_RECTANGLE, GL_TEXTURE_CUBE_MAP,
            GL_TEXTURE_1D_ARRAY, GL_TEXTURE_2D_ARRAY, GL_TEXTURE_BUFFER, GL_TEXTURE_CUBE_MAP_ARRAY,
            GL_TEXTURE_2D_MULTISAMPLE, GL_TEXTURE_2D_MULTISAMPLE_ARRAY
    };
    private static final int[] TEXTURE_BINDINGS = {
            GL_TEXTURE_BINDING_1D, GL_TEXTURE_BINDING_3D, GL_TEXTURE_BINDING_RECTANGLE, GL_TEXTURE_BINDING_CUBE_MAP,
            GL_TEXTURE_BINDING_1D_ARRAY, GL_TEXTURE_BINDING_2D_ARRAY, GL_TEXTURE_BINDING_BUFFER, GL_TEXTURE_BINDING_CUBE_MAP_ARRAY,
            GL_TEXTURE_BINDING_2D_MULTISAMPLE, GL_TEXTURE_BINDING_2D_MULTISAMPLE_ARRAY
    };
    private static final int[] BLEND_STATE = {GL_BLEND_SRC_RGB, GL_BLEND_DST_RGB, GL_BLEND_SRC_ALPHA,
            GL_BLEND_DST_ALPHA, GL_BLEND_EQUATION_RGB, GL_BLEND_EQUATION_ALPHA};
    private static final int[] UNPACK_STATE = {GL_UNPACK_ALIGNMENT, GL_UNPACK_ROW_LENGTH, GL_UNPACK_IMAGE_HEIGHT,
            GL_UNPACK_SKIP_PIXELS, GL_UNPACK_SKIP_ROWS, GL_UNPACK_SKIP_IMAGES};

    private final IndexedBuffers ssbos = new IndexedBuffers(GL_SHADER_STORAGE_BUFFER, GL_SHADER_STORAGE_BUFFER_BINDING,
            GL_SHADER_STORAGE_BUFFER_START, GL_SHADER_STORAGE_BUFFER_SIZE);
    private final IndexedBuffers ubos = new IndexedBuffers(GL_UNIFORM_BUFFER, GL_UNIFORM_BUFFER_BINDING,
            GL_UNIFORM_BUFFER_START, GL_UNIFORM_BUFFER_SIZE);
    private final int[] viewport = new int[4], scissorBox = new int[4], unpack = new int[UNPACK_STATE.length];
    private final int[] stencilFront = new int[7], stencilBack = new int[7];
    // Internal DSA zero binds in the terrain, beacon and SSAO passes can clear all targets on units 0–5.
    private final int[][] lowTextures = new int[IRIS_TEXTURE_BASE][TEXTURE_TARGETS.length];
    private int[] textures = NONE, samplers = NONE, irisTextures = NONE;
    private List<Integer> irisTargets;
    private int[][] blend = new int[0][];
    private boolean capsInitialized, depthBlitOnly;
    private int maxCombinedTextureUnits, maxDrawBuffers, ssboLimit, uboLimit;
    private int textureCount, drawBufferCount, activeTexture, mojangActiveTexture, extraActiveBinding;
    private int drawFramebuffer, readFramebuffer, program, vao, element, array, drawIndirect, dispatchIndirect, parameter;
    private int depthFunc, cullFace, frontFace, polygonMode, provokingVertex;
    private boolean depthTest, depthWrite, stencilTest, cull, scissor, indirectParameters;
    private boolean representativeFragments, representativeFragmentTest;
    private int image, imageLevel, imageLayer, imageAccess, imageFormat;
    private boolean imageLayered;

    public int drawFramebuffer() { return this.drawFramebuffer; }
    public int viewportWidth() { return this.viewport[2]; }
    public int viewportHeight() { return this.viewport[3]; }

    private void ensureCaps() {
        if (this.capsInitialized) return;
        this.maxCombinedTextureUnits = glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS);
        this.maxDrawBuffers = glGetInteger(GL_MAX_DRAW_BUFFERS);
        this.ssboLimit = glGetInteger(GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS);
        this.uboLimit = glGetInteger(GL_MAX_UNIFORM_BUFFER_BINDINGS);
        var caps = GL.getCapabilities();
        this.representativeFragments = caps.GL_NV_representative_fragment_test;
        this.indirectParameters = caps.OpenGL46 || caps.GL_ARB_indirect_parameters;
        this.capsInitialized = true;
    }

    private static int getInt(int pname, IntBuffer buf) {
        glGetIntegerv(pname, buf);
        return buf.get(0);
    }

    private static int getInti(int target, int index, IntBuffer buf) {
        glGetIntegeri_v(target, index, buf);
        return buf.get(0);
    }

    private static long getLongi(int target, int index, LongBuffer buf) {
        glGetInteger64i_v(target, index, buf);
        return buf.get(0);
    }

    public GlStateGuard capture() { return this.capture(List.of(), 0); }

    /** Capture only the GL state modified by {@code DepthSnapshot.capture} and {@code FullscreenBlit.blit}. */
    public GlStateGuard captureDepthBlit() {
        this.ensureCaps();
        this.depthBlitOnly = true;
        if (this.textures.length < 1) {
            this.textures = new int[1];
            this.samplers = new int[1];
        }
        this.drawBufferCount = this.maxDrawBuffers;
        if (this.blend.length < this.drawBufferCount) this.blend = new int[this.drawBufferCount][8];
        try (var stack = MemoryStack.stackPush()) {
            var iv = stack.mallocInt(4);
            var bv = stack.malloc(4);

            this.drawFramebuffer = getInt(GL_DRAW_FRAMEBUFFER_BINDING, iv);
            this.readFramebuffer = getInt(GL_READ_FRAMEBUFFER_BINDING, iv);
            glGetIntegerv(GL_VIEWPORT, iv);
            iv.get(0, this.viewport);
            this.program = getInt(GL_CURRENT_PROGRAM, iv);
            this.vao = getInt(GL_VERTEX_ARRAY_BINDING, iv);
            if (this.vao == 0) this.element = getInt(GL_ELEMENT_ARRAY_BUFFER_BINDING, iv);
            this.scissor = glIsEnabled(GL_SCISSOR_TEST);
            this.depthTest = glIsEnabled(GL_DEPTH_TEST);
            this.stencilTest = glIsEnabled(GL_STENCIL_TEST);
            this.cull = glIsEnabled(GL_CULL_FACE);
            glGetIntegerv(GL_POLYGON_MODE, iv);
            this.polygonMode = iv.get(0);
            for (int i = 0; i < this.drawBufferCount; i++) {
                var state = this.blend[i];
                state[6] = glIsEnabledi(GL_BLEND, i) ? 1 : 0;
                glGetBooleani_v(GL_COLOR_WRITEMASK, i, bv);
                state[7] = (bv.get(0) != 0 ? 1 : 0) | ((bv.get(1) != 0 ? 1 : 0) << 1)
                        | ((bv.get(2) != 0 ? 1 : 0) << 2) | ((bv.get(3) != 0 ? 1 : 0) << 3);
            }
            this.activeTexture = getInt(GL_ACTIVE_TEXTURE, iv);
            this.mojangActiveTexture = GlStateManager._getActiveTexture();
            if (this.activeTexture != GL_TEXTURE0) glActiveTexture(GL_TEXTURE0);
            try {
                this.textures[0] = getInt(GL_TEXTURE_BINDING_2D, iv);
            } finally {
                if (this.activeTexture != GL_TEXTURE0) glActiveTexture(this.activeTexture);
            }
            this.samplers[0] = getInti(GL_SAMPLER_BINDING, 0, iv);
        }
        return this;
    }

    /** irisTargets is the stable list of sampler targets, beginning at unit 6. */
    public GlStateGuard capture(List<Integer> irisTargets, int irisSsboCount) {
        this.ensureCaps();
        this.depthBlitOnly = false;
        this.irisTargets = irisTargets;
        this.textureCount = Math.min(this.maxCombinedTextureUnits,
                Math.max(MOJANG_TEXTURE_UNITS, IRIS_TEXTURE_BASE + irisTargets.size()));
        if (this.textures.length < this.textureCount) {
            this.textures = new int[this.textureCount];
            this.samplers = new int[this.textureCount];
            this.irisTextures = new int[Math.max(0, this.textureCount - IRIS_TEXTURE_BASE)];
        } else if (this.irisTextures.length < this.textureCount - IRIS_TEXTURE_BASE) {
            this.irisTextures = new int[this.textureCount - IRIS_TEXTURE_BASE];
        }
        this.drawBufferCount = this.maxDrawBuffers;
        if (this.blend.length < this.drawBufferCount) this.blend = new int[this.drawBufferCount][8];
        try (var stack = MemoryStack.stackPush()) {
            var iv = stack.mallocInt(4);
            var lv = stack.mallocLong(1);
            var bv = stack.malloc(4);

            this.activeTexture = getInt(GL_ACTIVE_TEXTURE, iv);
            this.mojangActiveTexture = GlStateManager._getActiveTexture();
            if (this.activeTexture - GL_TEXTURE0 >= this.textureCount) {
                this.extraActiveBinding = getInt(GL_TEXTURE_BINDING_2D, iv);
            }
            try {
                for (int unit = 0; unit < this.textureCount; unit++) {
                    glActiveTexture(GL_TEXTURE0 + unit);
                    this.textures[unit] = getInt(GL_TEXTURE_BINDING_2D, iv);
                    this.samplers[unit] = getInti(GL_SAMPLER_BINDING, unit, iv);
                    if (unit < IRIS_TEXTURE_BASE) {
                        for (int i = 0; i < TEXTURE_BINDINGS.length; i++) {
                            this.lowTextures[unit][i] = getInt(TEXTURE_BINDINGS[i], iv);
                        }
                    } else if (unit - IRIS_TEXTURE_BASE < irisTargets.size()) {
                        int slot = unit - IRIS_TEXTURE_BASE;
                        int target = irisTargets.get(slot);
                        if (target != GL_TEXTURE_2D) {
                            this.irisTextures[slot] = getInt(TEXTURE_BINDINGS[textureTargetIndex(target)], iv);
                        }
                    }
                }
            } finally {
                glActiveTexture(this.activeTexture);
            }
            this.ssbos.capture(Math.min(Math.max(16, IRIS_SSBO_BASE + irisSsboCount), this.ssboLimit), iv, lv);
            this.ubos.capture(Math.min(8, this.uboLimit), iv, lv);
            for (int i = 0; i < this.drawBufferCount; i++) {
                var state = this.blend[i];
                for (int j = 0; j < BLEND_STATE.length; j++) state[j] = getInti(BLEND_STATE[j], i, iv);
                state[6] = glIsEnabledi(GL_BLEND, i) ? 1 : 0;
                glGetBooleani_v(GL_COLOR_WRITEMASK, i, bv);
                state[7] = (bv.get(0) != 0 ? 1 : 0) | ((bv.get(1) != 0 ? 1 : 0) << 1)
                        | ((bv.get(2) != 0 ? 1 : 0) << 2) | ((bv.get(3) != 0 ? 1 : 0) << 3);
            }
            glGetIntegerv(GL_POLYGON_MODE, iv);
            this.polygonMode = iv.get(0);
            this.drawFramebuffer = getInt(GL_DRAW_FRAMEBUFFER_BINDING, iv);
            this.readFramebuffer = getInt(GL_READ_FRAMEBUFFER_BINDING, iv);
            glGetIntegerv(GL_VIEWPORT, iv);
            iv.get(0, this.viewport);
            this.program = getInt(GL_CURRENT_PROGRAM, iv);
            this.vao = getInt(GL_VERTEX_ARRAY_BINDING, iv);
            if (this.vao == 0) this.element = getInt(GL_ELEMENT_ARRAY_BUFFER_BINDING, iv);
            this.array = getInt(GL_ARRAY_BUFFER_BINDING, iv);
            this.depthTest = glIsEnabled(GL_DEPTH_TEST);
            glGetBooleanv(GL_DEPTH_WRITEMASK, bv);
            this.depthWrite = bv.get(0) != 0;
            this.depthFunc = getInt(GL_DEPTH_FUNC, iv);
            this.stencilTest = glIsEnabled(GL_STENCIL_TEST);
            captureStencil(this.stencilFront, GL_STENCIL_FUNC, GL_STENCIL_REF, GL_STENCIL_VALUE_MASK,
                    GL_STENCIL_WRITEMASK, GL_STENCIL_FAIL, GL_STENCIL_PASS_DEPTH_FAIL, GL_STENCIL_PASS_DEPTH_PASS, iv);
            captureStencil(this.stencilBack, GL_STENCIL_BACK_FUNC, GL_STENCIL_BACK_REF, GL_STENCIL_BACK_VALUE_MASK,
                    GL_STENCIL_BACK_WRITEMASK, GL_STENCIL_BACK_FAIL, GL_STENCIL_BACK_PASS_DEPTH_FAIL, GL_STENCIL_BACK_PASS_DEPTH_PASS, iv);
            this.cull = glIsEnabled(GL_CULL_FACE);
            this.cullFace = getInt(GL_CULL_FACE_MODE, iv);
            this.frontFace = getInt(GL_FRONT_FACE, iv);
            this.provokingVertex = getInt(GL_PROVOKING_VERTEX, iv);
            this.scissor = glIsEnabled(GL_SCISSOR_TEST);
            glGetIntegerv(GL_SCISSOR_BOX, iv);
            iv.get(0, this.scissorBox);
            this.drawIndirect = getInt(GL_DRAW_INDIRECT_BUFFER_BINDING, iv);
            this.dispatchIndirect = getInt(GL_DISPATCH_INDIRECT_BUFFER_BINDING, iv);
            if (this.representativeFragments) this.representativeFragmentTest = glIsEnabled(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
            if (this.indirectParameters) this.parameter = getInt(GL_PARAMETER_BUFFER_BINDING, iv);
            this.image = getInti(GL_IMAGE_BINDING_NAME, 0, iv);
            this.imageLevel = getInti(GL_IMAGE_BINDING_LEVEL, 0, iv);
            this.imageLayered = getInti(GL_IMAGE_BINDING_LAYERED, 0, iv) != 0;
            this.imageLayer = getInti(GL_IMAGE_BINDING_LAYER, 0, iv);
            this.imageAccess = getInti(GL_IMAGE_BINDING_ACCESS, 0, iv);
            this.imageFormat = getInti(GL_IMAGE_BINDING_FORMAT, 0, iv);
            for (int i = 0; i < UNPACK_STATE.length; i++) this.unpack[i] = getInt(UNPACK_STATE[i], iv);
        }
        return this;
    }

    @Override
    public void close() {
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, this.drawFramebuffer);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, this.readFramebuffer);
        glViewport(this.viewport[0], this.viewport[1], this.viewport[2], this.viewport[3]);
        glUseProgram(this.program);
        // On both versions this wrapper always performs the raw bind (there is no VAO cache).
        GlStateManager._glBindVertexArray(this.vao);
        if (this.vao == 0 && glGetInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING) != this.element) {
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, this.element);
        }
        if (this.depthBlitOnly) {
            setEnabled(GL_DEPTH_TEST, this.depthTest);
            setEnabled(GL_STENCIL_TEST, this.stencilTest);
            setEnabled(GL_CULL_FACE, this.cull);
            glPolygonMode(GL_FRONT_AND_BACK, this.polygonMode);
            if (this.scissor) glEnablei(GL_SCISSOR_TEST, 0); else glDisablei(GL_SCISSOR_TEST, 0);
            for (int i = 0; i < this.drawBufferCount; i++) {
                var state = this.blend[i];
                if (state[6] != 0) glEnablei(GL_BLEND, i); else glDisablei(GL_BLEND, i);
                int mask = state[7];
                glColorMaski(i, (mask & 1) != 0, (mask & 2) != 0, (mask & 4) != 0, (mask & 8) != 0);
            }
            GlStateManager._activeTexture(GL_TEXTURE0);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, this.textures[0]);
            GlStateManager._bindTexture(this.textures[0]);
            glBindSampler(0, this.samplers[0]);
            GlStateManager._activeTexture(this.mojangActiveTexture);
            glActiveTexture(this.activeTexture);
            IrisUtil.syncSamplerCache(this.samplers, 1);
            return;
        }
        glBindBuffer(GL_ARRAY_BUFFER, this.array);
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER, this.drawIndirect);
        glBindBuffer(GL_DISPATCH_INDIRECT_BUFFER, this.dispatchIndirect);
        if (this.indirectParameters) glBindBuffer(GL_PARAMETER_BUFFER, this.parameter);
        this.ssbos.restore();
        this.ubos.restore();
        // Raw writes leave Mojang's fixed-function cache and Iris's deferred locks alone.
        setEnabled(GL_DEPTH_TEST, this.depthTest);
        glDepthMask(this.depthWrite);
        glDepthFunc(this.depthFunc);
        setEnabled(GL_STENCIL_TEST, this.stencilTest);
        restoreStencil(GL_FRONT, this.stencilFront);
        restoreStencil(GL_BACK, this.stencilBack);
        setEnabled(GL_CULL_FACE, this.cull);
        glCullFace(this.cullFace);
        glFrontFace(this.frontFace);
        glProvokingVertex(this.provokingVertex);
        if (this.representativeFragments) setEnabled(GL_REPRESENTATIVE_FRAGMENT_TEST_NV, this.representativeFragmentTest);
        glPolygonMode(GL_FRONT_AND_BACK, this.polygonMode);
        if (this.scissor) glEnablei(GL_SCISSOR_TEST, 0); else glDisablei(GL_SCISSOR_TEST, 0);
        glScissorIndexed(0, this.scissorBox[0], this.scissorBox[1], this.scissorBox[2], this.scissorBox[3]);
        for (int i = 0; i < this.drawBufferCount; i++) {
            var state = this.blend[i];
            glBlendFuncSeparatei(i, state[0], state[1], state[2], state[3]);
            glBlendEquationSeparatei(i, state[4], state[5]);
            if (state[6] != 0) glEnablei(GL_BLEND, i); else glDisablei(GL_BLEND, i);
            int mask = state[7];
            glColorMaski(i, (mask & 1) != 0, (mask & 2) != 0, (mask & 4) != 0, (mask & 8) != 0);
        }
        glBindImageTexture(0, this.image, this.imageLevel, this.imageLayered, this.imageLayer, this.imageAccess, this.imageFormat);
        for (int i = 0; i < UNPACK_STATE.length; i++) glPixelStorei(UNPACK_STATE[i], this.unpack[i]);
        for (int unit = 0; unit < this.textureCount; unit++) {
            int active = GL_TEXTURE0 + unit;
            if (unit < MOJANG_TEXTURE_UNITS) GlStateManager._activeTexture(active);
            glActiveTexture(active);
            // A cache hit in _bindTexture may skip the actual bind; restore both independently.
            glBindTexture(GL_TEXTURE_2D, this.textures[unit]);
            if (unit < MOJANG_TEXTURE_UNITS) GlStateManager._bindTexture(this.textures[unit]);
            if (unit < IRIS_TEXTURE_BASE) {
                for (int i = 0; i < TEXTURE_TARGETS.length; i++) {
                    int texture = this.lowTextures[unit][i];
                    if (texture != 0) glBindTexture(TEXTURE_TARGETS[i], texture);
                }
            } else if (unit - IRIS_TEXTURE_BASE < this.irisTargets.size()) {
                int slot = unit - IRIS_TEXTURE_BASE;
                int target = this.irisTargets.get(slot);
                if (target != GL_TEXTURE_2D) glBindTexture(target, this.irisTextures[slot]);
            }
            glBindSampler(unit, this.samplers[unit]);
        }
        GlStateManager._activeTexture(this.mojangActiveTexture);
        glActiveTexture(this.activeTexture);
        if (this.activeTexture - GL_TEXTURE0 >= this.textureCount) glBindTexture(GL_TEXTURE_2D, this.extraActiveBinding);
        IrisUtil.syncSamplerCache(this.samplers, this.textureCount);
    }

    private static int textureTargetIndex(int target) {
        for (int i = 0; i < TEXTURE_TARGETS.length; i++) if (TEXTURE_TARGETS[i] == target) return i;
        throw new IllegalArgumentException("Unsupported texture target: " + target);
    }

    private static void setEnabled(int state, boolean enabled) {
        if (enabled) glEnable(state); else glDisable(state);
    }

    private static void captureStencil(int[] state, int func, int ref, int mask, int write, int fail, int depthFail, int pass, IntBuffer buf) {
        state[0] = getInt(func, buf);
        state[1] = getInt(ref, buf);
        state[2] = getInt(mask, buf);
        state[3] = getInt(write, buf);
        state[4] = getInt(fail, buf);
        state[5] = getInt(depthFail, buf);
        state[6] = getInt(pass, buf);
    }

    private static void restoreStencil(int face, int[] state) {
        glStencilFuncSeparate(face, state[0], state[1], state[2]);
        glStencilMaskSeparate(face, state[3]);
        glStencilOpSeparate(face, state[4], state[5], state[6]);
    }

    private static final class IndexedBuffers {
        private final int target, binding, start, size;
        private int[] buffers = NONE;
        private long[] starts = new long[0], sizes = new long[0];
        private int count, generic;

        IndexedBuffers(int target, int binding, int start, int size) {
            this.target = target;
            this.binding = binding;
            this.start = start;
            this.size = size;
        }

        void capture(int count, IntBuffer iv, LongBuffer lv) {
            this.count = count;
            if (this.buffers.length < this.count) {
                this.buffers = new int[this.count];
                this.starts = new long[this.count];
                this.sizes = new long[this.count];
            }
            this.generic = getInt(this.binding, iv);
            for (int i = 0; i < this.count; i++) {
                int buffer = this.buffers[i] = getInti(this.binding, i, iv);
                if (buffer != 0) {
                    this.starts[i] = getLongi(this.start, i, lv);
                    this.sizes[i] = getLongi(this.size, i, lv);
                }
            }
        }

        void restore() {
            for (int i = 0; i < this.count; i++) {
                if (this.buffers[i] != 0 && this.sizes[i] > 0) {
                    glBindBufferRange(this.target, i, this.buffers[i], this.starts[i], this.sizes[i]);
                } else {
                    glBindBufferBase(this.target, i, this.buffers[i]);
                }
            }
            glBindBuffer(this.target, this.generic);
        }
    }
}
