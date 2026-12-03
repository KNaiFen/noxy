import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import me.cortex.voxy.client.core.gl.GlStateGuard;
import me.cortex.voxy.common.platform.PlatformUtilImpl;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.irisshaders.iris.gl.IrisRenderSystem;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryStack;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.opengl.GL46C.*;

/** Run the actual Mojang/Oculus/Iris caches and sample a real texture after a raw overwrite. */
public final class GlStateRestoreCheck {
    private static final List<Integer> IRIS_TARGETS = List.of(GL_TEXTURE_2D, GL_TEXTURE_2D, GL_TEXTURE_2D,
            GL_TEXTURE_2D, GL_TEXTURE_2D, GL_TEXTURE_2D, GL_TEXTURE_2D, GL_TEXTURE_3D);
    private static final int[] INTEGERS = {GL_CURRENT_PROGRAM, GL_VERTEX_ARRAY_BINDING, GL_ELEMENT_ARRAY_BUFFER_BINDING,
            GL_ARRAY_BUFFER_BINDING, GL_DRAW_FRAMEBUFFER_BINDING, GL_READ_FRAMEBUFFER_BINDING, GL_ACTIVE_TEXTURE,
            GL_SHADER_STORAGE_BUFFER_BINDING, GL_UNIFORM_BUFFER_BINDING, GL_DEPTH_WRITEMASK, GL_DEPTH_FUNC,
            GL_STENCIL_FUNC, GL_STENCIL_REF, GL_STENCIL_VALUE_MASK, GL_STENCIL_WRITEMASK,
            GL_STENCIL_FAIL, GL_STENCIL_PASS_DEPTH_FAIL, GL_STENCIL_PASS_DEPTH_PASS,
            GL_STENCIL_BACK_FUNC, GL_STENCIL_BACK_REF, GL_STENCIL_BACK_VALUE_MASK, GL_STENCIL_BACK_WRITEMASK,
            GL_STENCIL_BACK_FAIL, GL_STENCIL_BACK_PASS_DEPTH_FAIL, GL_STENCIL_BACK_PASS_DEPTH_PASS,
            GL_CULL_FACE_MODE, GL_FRONT_FACE, GL_DRAW_INDIRECT_BUFFER_BINDING, GL_DISPATCH_INDIRECT_BUFFER_BINDING,
            GL_PARAMETER_BUFFER_BINDING};
    private static final int[] UNPACK = {GL_UNPACK_ALIGNMENT, GL_UNPACK_ROW_LENGTH, GL_UNPACK_IMAGE_HEIGHT,
            GL_UNPACK_SKIP_PIXELS, GL_UNPACK_SKIP_ROWS, GL_UNPACK_SKIP_IMAGES};
    private static final int[] SWITCHES = {GL_DEPTH_TEST, GL_STENCIL_TEST, GL_CULL_FACE};
    private static final int[] BLENDING = {GL_BLEND_SRC_RGB, GL_BLEND_DST_RGB, GL_BLEND_SRC_ALPHA, GL_BLEND_DST_ALPHA,
            GL_BLEND_EQUATION_RGB, GL_BLEND_EQUATION_ALPHA};
    private static final int[] IMAGE = {GL_IMAGE_BINDING_NAME, GL_IMAGE_BINDING_LEVEL, GL_IMAGE_BINDING_LAYERED,
            GL_IMAGE_BINDING_LAYER, GL_IMAGE_BINDING_ACCESS, GL_IMAGE_BINDING_FORMAT};

    public static void main(String[] args) throws Exception {
        require(GLFW.glfwInit(), "GLFW initialization");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 6);
        GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_CORE_PROFILE);
        int width = 32, height = 32;
        long window = GLFW.glfwCreateWindow(width, height, "Noxy GL state regression", 0, 0);
        require(window != 0, "OpenGL 4.6 window");
        try {
            GLFW.glfwMakeContextCurrent(window);
            GL.createCapabilities();
            RenderSystem.initRenderThread();
            var platform = VoxyCommon.class.getDeclaredField("PLATFORM_UTIL");
            platform.setAccessible(true);
            platform.set(null, new PlatformUtilImpl() {
                @Override public boolean isModLoaded(String id) { return id.equals(RunRegression.neoForge() ? "iris" : "oculus"); }
            });
            IrisRenderSystem.initRenderer();
            checkRestoration();
            checkSplitTextureSelectors();
            checkDefaultVao();
        } finally {
            GLFW.glfwDestroyWindow(window);
            GLFW.glfwTerminate();
        }
        System.out.println("GL_STATE_RESTORE_PASS pixels=00ff00ff, textures=0..13 + 3D, SSBO=0..16, UBO=0..7, split FBOs, indexed scissor, unpack, VAO 0 EBO, normal + exceptional exits");
    }

    private static void checkSplitTextureSelectors() {
        GlStateManager._activeTexture(GL_TEXTURE3);
        glActiveTexture(GL_TEXTURE1);
        try (var ignored = new GlStateGuard().capture()) {
            GlStateManager._activeTexture(GL_TEXTURE2);
            glActiveTexture(GL_TEXTURE0);
        }
        require(GlStateManager._getActiveTexture() == GL_TEXTURE3, "Mojang selector lost while restoring raw unit 1");
        require(glGetInteger(GL_ACTIVE_TEXTURE) == GL_TEXTURE1, "raw texture selector lost");
        GlStateManager._activeTexture(GL_TEXTURE0);
        assertNoError("restoring split texture selectors");
    }

    private static void checkRestoration() {
        int texA = glCreateTextures(GL_TEXTURE_2D), texB = glCreateTextures(GL_TEXTURE_2D);
        glTextureStorage2D(texA, 1, GL_RGBA8, 1, 1);
        glTextureStorage2D(texB, 1, GL_RGBA8, 1, 1);
        try (var stack = MemoryStack.stackPush()) {
            glTextureSubImage2D(texA, 0, 0, 0, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE,
                    stack.bytes((byte) 0, (byte) 255, (byte) 0, (byte) 255));
        }
        int volume = glCreateTextures(GL_TEXTURE_3D);
        glTextureStorage3D(volume, 2, GL_RGBA8, 8, 8, 8);
        int samplerA = glCreateSamplers(), samplerB = glCreateSamplers();
        glSamplerParameteri(samplerA, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glSamplerParameteri(samplerA, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        GlStateManager._activeTexture(GL_TEXTURE0);
        GlStateManager._bindTexture(texA);
        for (int i = 1; i < 14; i++) glBindTextureUnit(i, texA);
        glBindTextureUnit(0, volume);
        glBindTextureUnit(1, volume);
        glBindTextureUnit(13, volume);
        for (int i = 0; i < 14; i++) IrisRenderSystem.bindSamplerToUnit(i, i == 1 ? samplerB : samplerA);
        glBindSampler(1, samplerA); // A deliberately stale Iris cache, in addition to the cache-hit case on unit 0.
        GlStateManager._activeTexture(GL_TEXTURE3);

        int a = glCreateBuffers(), b = glCreateBuffers();
        int ssboOffset = glGetInteger(GL_SHADER_STORAGE_BUFFER_OFFSET_ALIGNMENT);
        int uboOffset = glGetInteger(GL_UNIFORM_BUFFER_OFFSET_ALIGNMENT);
        glNamedBufferData(a, Math.max(ssboOffset, uboOffset) + 32L, GL_STATIC_DRAW);
        glNamedBufferData(b, 32L, GL_STATIC_DRAW);
        for (int i = 0; i < 17; i++) glBindBufferRange(GL_SHADER_STORAGE_BUFFER, i, a, ssboOffset, 16);
        for (int i = 0; i < 8; i++) glBindBufferRange(GL_UNIFORM_BUFFER, i, a, uboOffset, 16);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, b);
        glBindBuffer(GL_UNIFORM_BUFFER, b);
        for (int target : new int[]{GL_ARRAY_BUFFER, GL_DRAW_INDIRECT_BUFFER, GL_DISPATCH_INDIRECT_BUFFER, GL_PARAMETER_BUFFER}) {
            glBindBuffer(target, a);
        }

        int draw = glCreateFramebuffers(), read = glCreateFramebuffers();
        int output = glCreateTextures(GL_TEXTURE_2D), depthStencil = glCreateTextures(GL_TEXTURE_2D);
        glTextureStorage2D(output, 1, GL_RGBA8, 8, 8);
        glTextureStorage2D(depthStencil, 1, GL_DEPTH24_STENCIL8, 8, 8);
        glNamedFramebufferTexture(draw, GL_COLOR_ATTACHMENT0, output, 0);
        glNamedFramebufferTexture(draw, GL_DEPTH_STENCIL_ATTACHMENT, depthStencil, 0);
        glNamedFramebufferTexture(read, GL_COLOR_ATTACHMENT0, output, 0);
        require(glCheckNamedFramebufferStatus(draw, GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE, "draw framebuffer");
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
        glViewport(1, 2, 7, 6);
        int vao = glCreateVertexArrays(), otherVao = glCreateVertexArrays(), program = makeProgram();
        glBindVertexArray(vao);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, a);
        glUseProgram(program);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(GL_GREATER);
        glDepthMask(false);
        glEnable(GL_STENCIL_TEST);
        glStencilFuncSeparate(GL_FRONT, GL_EQUAL, 3, 0x5a);
        glStencilFuncSeparate(GL_BACK, GL_GEQUAL, 4, 0x6b);
        glStencilMaskSeparate(GL_FRONT, 0x3c);
        glStencilMaskSeparate(GL_BACK, 0xc3);
        glStencilOpSeparate(GL_FRONT, GL_REPLACE, GL_INCR, GL_DECR);
        glStencilOpSeparate(GL_BACK, GL_ZERO, GL_DECR_WRAP, GL_INCR_WRAP);
        glEnable(GL_CULL_FACE);
        glCullFace(GL_FRONT);
        glFrontFace(GL_CW);
        glPolygonMode(GL_FRONT_AND_BACK, GL_LINE);
        glEnablei(GL_SCISSOR_TEST, 0);
        glScissorIndexed(0, 2, 3, 5, 4);
        glScissorIndexed(1, 3, 2, 4, 5);
        for (int i = 0; i < glGetInteger(GL_MAX_DRAW_BUFFERS); i++) {
            if (i % 2 == 0) glEnablei(GL_BLEND, i);
            glBlendFuncSeparatei(i, GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_DST_ALPHA);
            glBlendEquationSeparatei(i, GL_FUNC_REVERSE_SUBTRACT, GL_MAX);
            glColorMaski(i, i % 2 == 0, true, false, false);
        }
        glBindImageTexture(0, volume, 1, true, 1, GL_READ_WRITE, GL_RGBA8);
        int[] unpack = {8, 20, 18, 3, 4, 5};
        for (int i = 0; i < UNPACK.length; i++) glPixelStorei(UNPACK[i], unpack[i]);
        assertNoError("preparing external GL state");

        var guard = new GlStateGuard();
        for (boolean exceptional : new boolean[]{false, true}) {
            if (exceptional) {
                glActiveTexture(GL_TEXTURE14); // Raw selector outside both the snapshot and Mojang's table.
                glDisablei(GL_SCISSOR_TEST, 0);
                glEnablei(GL_SCISSOR_TEST, 1);
            }
            var before = snapshot();
            try (var ignored = guard.capture(IRIS_TARGETS, 7)) {
                for (int i = 0; i < 14; i++) {
                    glBindTextureUnit(i, 0);
                    if (i % 2 == 0) glBindTextureUnit(i, texB);
                    glBindSampler(i, samplerB);
                }
                glBindTexture(GL_TEXTURE_2D, texB);
                for (int i = 0; i < 17; i++) glBindBufferBase(GL_SHADER_STORAGE_BUFFER, i, b);
                for (int i = 0; i < 8; i++) glBindBufferBase(GL_UNIFORM_BUFFER, i, b);
                for (int target : new int[]{GL_ARRAY_BUFFER, GL_DRAW_INDIRECT_BUFFER, GL_DISPATCH_INDIRECT_BUFFER,
                        GL_PARAMETER_BUFFER, GL_SHADER_STORAGE_BUFFER, GL_UNIFORM_BUFFER}) glBindBuffer(target, 0);
                glBindVertexArray(otherVao);
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, b);
                glUseProgram(0);
                glBindFramebuffer(GL_FRAMEBUFFER, 0);
                glViewport(0, 0, 1, 1);
                glDisable(GL_DEPTH_TEST);
                glDepthFunc(GL_LESS);
                glDepthMask(true);
                glDisable(GL_STENCIL_TEST);
                glStencilFunc(GL_ALWAYS, 0, 0);
                glStencilMask(0);
                glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
                glDisable(GL_CULL_FACE);
                glCullFace(GL_BACK);
                glFrontFace(GL_CCW);
                glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
                if (exceptional) glEnablei(GL_SCISSOR_TEST, 0); else glDisablei(GL_SCISSOR_TEST, 0);
                glScissorIndexed(0, 0, 0, 1, 1);
                glDisable(GL_BLEND);
                glBlendFuncSeparate(GL_ONE, GL_ZERO, GL_ZERO, GL_ONE);
                glBlendEquation(GL_FUNC_ADD);
                glColorMask(true, true, true, true);
                glBindImageTexture(0, texB, 0, false, 0, GL_WRITE_ONLY, GL_RGBA8);
                for (int name : UNPACK) glPixelStorei(name, name == GL_UNPACK_ALIGNMENT ? 4 : 0);
                glActiveTexture(GL_TEXTURE1);
                assertNoError("overwriting GL state");
                if (exceptional) throw new PassFailure();
            } catch (PassFailure e) {
                require(exceptional, "unexpected failure path");
            }
            assertNoError("restoring GL state");
            var after = snapshot();
            before.forEach((key, value) -> require(value.equals(after.get(key)), key + ": " + value + " -> " + after.get(key)));
        }

        glBindSampler(1, samplerB);
        IrisRenderSystem.bindSamplerToUnit(1, samplerA);
        require(glGetIntegeri(GL_SAMPLER_BINDING, 1) == samplerB, "Iris has cached restored sampler A");
        glBindSampler(1, samplerA);
        GlStateManager._activeTexture(GL_TEXTURE0);
        GlStateManager._bindTexture(texA); // The identical cached ID must still sample green.
        require(glGetInteger(GL_TEXTURE_BINDING_2D) == texA, "cached Mojang bind refers to original texture");
        glViewport(0, 0, 8, 8);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_STENCIL_TEST);
        glDisable(GL_CULL_FACE);
        glDisable(GL_SCISSOR_TEST);
        glDisable(GL_BLEND);
        glColorMask(true, true, true, true);
        glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        try (var stack = MemoryStack.stackPush()) {
            var pixel = stack.malloc(4);
            glReadPixels(4, 4, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, pixel);
            require(pixel.get(0) == 0 && (pixel.get(1) & 255) == 255 && pixel.get(2) == 0 && (pixel.get(3) & 255) == 255,
                    "same-ID bind did not sample opaque green");
        }
        assertNoError("pixel readback");
    }

    private static void checkDefaultVao() {
        // A compatibility context permits an element buffer on the default VAO.
        GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_COMPAT_PROFILE);
        long window = GLFW.glfwCreateWindow(32, 32, "Noxy default VAO regression", 0, 0);
        require(window != 0, "OpenGL 4.6 compatibility window");
        try {
            GLFW.glfwMakeContextCurrent(window);
            GL.createCapabilities();
            int element = glCreateBuffers();
            glBindVertexArray(0);
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, element);
            assertNoError("binding default VAO element buffer");
            try (var ignored = new GlStateGuard().capture()) {
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0);
                glBindVertexArray(glCreateVertexArrays());
            }
            require(glGetInteger(GL_VERTEX_ARRAY_BINDING) == 0 && glGetInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING) == element,
                    "default VAO element buffer was not restored");
            assertNoError("restoring default VAO element buffer");
        } finally {
            GLFW.glfwDestroyWindow(window);
        }
    }

    private static Map<String, Object> snapshot() {
        var state = new LinkedHashMap<String, Object>();
        for (int name : INTEGERS) state.put("GL 0x" + Integer.toHexString(name), glGetInteger(name));
        for (int name : SWITCHES) state.put("enabled 0x" + Integer.toHexString(name), glIsEnabled(name));
        for (int name : UNPACK) state.put("unpack 0x" + Integer.toHexString(name), glGetInteger(name));
        for (int i = 0; i < 2; i++) {
            int[] box = new int[4];
            glGetIntegeri_v(GL_SCISSOR_BOX, i, box);
            state.put("scissor " + i, List.of(glIsEnabledi(GL_SCISSOR_TEST, i), Arrays.toString(box)));
        }
        state.put("Mojang active texture", GlStateManager._getActiveTexture());
        for (int name : new int[]{GL_VIEWPORT, GL_POLYGON_MODE}) {
            int[] data = new int[name == GL_POLYGON_MODE ? 2 : 4];
            glGetIntegerv(name, data);
            state.put("GL 0x" + Integer.toHexString(name), Arrays.toString(data));
        }
        int active = glGetInteger(GL_ACTIVE_TEXTURE);
        for (int i = 0; i <= 14; i++) {
            glActiveTexture(GL_TEXTURE0 + i);
            state.put("texture unit " + i, List.of(glGetInteger(GL_TEXTURE_BINDING_2D),
                    glGetInteger(GL_TEXTURE_BINDING_3D), glGetIntegeri(GL_SAMPLER_BINDING, i)));
        }
        glActiveTexture(active);
        for (int i = 0; i < 17; i++) state.put("SSBO " + i, List.of(glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, i),
                glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START, i), glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE, i)));
        for (int i = 0; i < 8; i++) state.put("UBO " + i, List.of(glGetIntegeri(GL_UNIFORM_BUFFER_BINDING, i),
                glGetInteger64i(GL_UNIFORM_BUFFER_START, i), glGetInteger64i(GL_UNIFORM_BUFFER_SIZE, i)));
        try (var stack = MemoryStack.stackPush()) {
            var mask = stack.malloc(4);
            for (int i = 0; i < glGetInteger(GL_MAX_DRAW_BUFFERS); i++) {
                state.put("blend enabled " + i, glIsEnabledi(GL_BLEND, i));
                for (int name : BLENDING) state.put("blend " + Integer.toHexString(name) + " / " + i, glGetIntegeri(name, i));
                glGetBooleani_v(GL_COLOR_WRITEMASK, i, mask);
                state.put("color mask " + i, List.of(mask.get(0), mask.get(1), mask.get(2), mask.get(3)));
            }
        }
        for (int name : IMAGE) state.put("image unit 0 / " + Integer.toHexString(name), glGetIntegeri(name, 0));
        return state;
    }

    private static int makeProgram() {
        int vs = glCreateShader(GL_VERTEX_SHADER), fs = glCreateShader(GL_FRAGMENT_SHADER);
        glShaderSource(vs, "#version 460 core\nvoid main(){ vec2 p=vec2((gl_VertexID<<1)&2,gl_VertexID&2);gl_Position=vec4(p*2-1,0,1); }");
        glShaderSource(fs, "#version 460 core\nlayout(binding=0) uniform sampler2D atlas;out vec4 colour;void main(){colour=texture(atlas,vec2(.5));}");
        glCompileShader(vs);
        glCompileShader(fs);
        require(glGetShaderi(vs, GL_COMPILE_STATUS) == GL_TRUE, glGetShaderInfoLog(vs));
        require(glGetShaderi(fs, GL_COMPILE_STATUS) == GL_TRUE, glGetShaderInfoLog(fs));
        int program = glCreateProgram();
        glAttachShader(program, vs);
        glAttachShader(program, fs);
        glLinkProgram(program);
        require(glGetProgrami(program, GL_LINK_STATUS) == GL_TRUE, glGetProgramInfoLog(program));
        glDeleteShader(vs);
        glDeleteShader(fs);
        return program;
    }

    private static void assertNoError(String where) {
        int error = glGetError();
        require(error == GL_NO_ERROR, where + ": GL error 0x" + Integer.toHexString(error));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class PassFailure extends RuntimeException {}
}
