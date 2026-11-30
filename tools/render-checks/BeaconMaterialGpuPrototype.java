import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.lwjgl.opengl.GL;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL46C.*;

/** Hidden-GL shader experiment: controlled source injection only, never a production capability. */
public final class BeaconMaterialGpuPrototype {
    static int checks;
    static String replace(String source, String oldText, String newText) {
        if (source.indexOf(oldText) < 0 || source.indexOf(oldText) != source.lastIndexOf(oldText))
            throw new AssertionError("source contract changed: " + oldText);
        return source.replace(oldText, newText);
    }
    static int program(String fragment, String vertex) {
        int program = glCreateProgram();
        for (int type : new int[]{GL_VERTEX_SHADER, GL_FRAGMENT_SHADER}) {
            int shader = glCreateShader(type);
            glShaderSource(shader, type == GL_VERTEX_SHADER ? vertex : fragment);
            glCompileShader(shader);
            if (glGetShaderi(shader, GL_COMPILE_STATUS) == 0) throw new AssertionError(glGetShaderInfoLog(shader));
            glAttachShader(program, shader); glDeleteShader(shader);
        }
        glLinkProgram(program);
        if (glGetProgrami(program, GL_LINK_STATUS) == 0) throw new AssertionError(glGetProgramInfoLog(program));
        return program;
    }
    static int texture(int format, float[] rgba) {
        int texture = glCreateTextures(GL_TEXTURE_2D);
        glTextureStorage2D(texture, 1, format, 1, 1);
        glTextureParameteri(texture, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTextureParameteri(texture, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        if (rgba != null) glTextureSubImage2D(texture, 0, 0, 0, 1, 1, GL_RGBA, GL_FLOAT, rgba);
        return texture;
    }
    static float[] draw(int program, int framebuffer, int material, float alpha) {
        glUseProgram(program);
        glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
        glViewport(0, 0, 1, 1);
        glClearNamedFramebufferfv(framebuffer, GL_COLOR, 0, new float[]{0, 0, 0, 0});
        glUniform4f(18, .8f, .4f, .2f, alpha);
        glUniform2f(19, 0, 0);
        glUniform1ui(20, material);
        glUniform2f(16, 1, 1); glUniform2f(17, 1, 1);
        glUniform1f(22, 1);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        float[] result = new float[4];
        glReadPixels(0, 0, 1, 1, GL_RGBA, GL_FLOAT, result);
        return result;
    }
    static void expect(float[] actual, float[] expected, float tolerance, String name) {
        for (int i = 0; i < 4; i++) if (Math.abs(actual[i] - expected[i]) > tolerance)
            throw new AssertionError(name + " actual=" + Arrays.toString(actual) + " expected=" + Arrays.toString(expected));
        checks++;
    }
    public static void main(String[] args) throws Exception {
        Path root = RunRegression.projectPath("src/main/resources/assets/voxy/shaders");
        Path photon = Path.of(System.getenv("PHOTON_ROOT")).resolve("shaders");
        String real = Files.readString(root.resolve("objects/object.frag"));
        // Keep the exact fragment body; provide only its imported depth comparison for clear-depth input.
        real = replace(real, "#import <voxy:util/depthutils.glsl>", "#define DEPTH_SCALAR_COMPARE_EQUAL(a,b) ((a)<=(b))");
        String vertex = """
                #version 450 core
                layout(location=0) out vec3 worldNormal;
                layout(location=1) out vec2 objectUv;
                layout(location=2) out flat vec2 objectJitter;
                void main(){vec2 p=vec2((gl_VertexID<<1)&2,gl_VertexID&2);gl_Position=vec4(p*2-1,0,1);
                worldNormal=vec3(0,-1,0);objectUv=vec2(.5);objectJitter=vec2(0);}
                """;
        String core = replace(real, "if (colour.a <= 0.1) discard;", "if (colour.a < (objectMaterial == 1u ? 0.5 : 0.100001)) discard;");
        core = replace(core, "outColour = vec4(colour.rgb * shade * light, 1.0);",
                "outColour = vec4(objectMaterial == 1u ? colour.rgb : colour.rgb * shade * light, 1.0);");
        String objectEmit = Files.readString(photon.resolve("program/voxy_object.glsl"));
        objectEmit = objectEmit.substring(objectEmit.indexOf("layout(location = 0)"));
        String encoding = Files.readString(photon.resolve("include/utility/encoding.glsl"));
        String normalEncoding = encoding.substring(encoding.indexOf("vec2 sign_non_zero"), encoding.indexOf("vec3 decode_unit_vector"));
        String pack = encoding.substring(encoding.indexOf("float pack_unorm_2x8"), encoding.indexOf("vec2 unpack_unorm_2x8"));
        String patched = replace(real, "#version 450 core", "#version 450 core\n#define OBJECT_PATCH");
        patched = replace(patched, "if (colour.a <= 0.1) discard;", "if (colour.a < 0.5) discard;");
        patched = replace(patched, "NoxyObjectFragmentParameters(colour, normal, objectLight, objectMaterial)",
                "NoxyObjectFragmentParameters(colour, normal, objectLight, objectMaterial == 1u ? 10032u : objectMaterial)");
        patched += "\nfloat clamp01(float v){return clamp(v,0,1);}\nfloat rcp(float v){return 1.0/v;}\n" + normalEncoding + pack + objectEmit;

        if (!glfwInit()) throw new AssertionError("GLFW");
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4); glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 6);
        long window = glfwCreateWindow(32, 32, "Beacon material prototype", 0, 0);
        if (window == 0) throw new AssertionError("hidden GL context");
        glfwMakeContextCurrent(window); GL.createCapabilities();
        int vao = glCreateVertexArrays(); glBindVertexArray(vao);
        int white = texture(GL_RGBA32F, new float[]{1, 1, 1, 1});
        int depth = texture(GL_DEPTH_COMPONENT32F, null);
        glClearTexImage(depth, 0, GL_DEPTH_COMPONENT, GL_FLOAT, new float[]{1});
        glBindTextureUnit(0, white); glBindTextureUnit(1, depth); glBindTextureUnit(2, depth);
        int output = texture(GL_RGBA32F, null), framebuffer = glCreateFramebuffers();
        glNamedFramebufferTexture(framebuffer, GL_COLOR_ATTACHMENT0, output, 0);
        glNamedFramebufferDrawBuffer(framebuffer, GL_COLOR_ATTACHMENT0);
        if (glCheckNamedFramebufferStatus(framebuffer, GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE) throw new AssertionError("FBO");
        int baseline = program(real, vertex), candidate = program(core, vertex), photonProgram = program(patched, vertex);
        expect(draw(baseline, framebuffer, 1, 1), new float[]{.072f, .036f, .018f, 1}, 1e-6f, "real ordinary shader dims would-be core");
        expect(draw(candidate, framebuffer, 1, 1), new float[]{.8f, .4f, .2f, 1}, 1e-6f, "candidate full bright core");
        expect(draw(candidate, framebuffer, 0, 1), new float[]{.072f, .036f, .018f, 1}, 1e-6f, "ordinary material unchanged");
        expect(draw(candidate, framebuffer, 1, .49f), new float[4], 1e-6f, "core alpha below cutoff");
        expect(draw(candidate, framebuffer, 1, .5f), new float[]{.8f, .4f, .2f, 1}, 1e-6f, "core alpha exactly cutoff");
        expect(draw(candidate, framebuffer, 1, .125f), new float[4], 1e-6f, "outer halo intentionally excluded");
        expect(draw(baseline, framebuffer, 1, .125f), new float[]{.072f, .036f, .018f, 1}, 1e-6f, "baseline would make halo opaque");
        float[] packed = draw(photonProgram, framebuffer, 1, .5f);
        int redGreen = Math.round(packed[0] * 65535), blueMask = Math.round(packed[1] * 65535);
        if ((redGreen & 255) != 204 || (redGreen >>> 8) != 102 || (blueMask & 255) != 51 || (blueMask >>> 8) != 32)
            throw new AssertionError("real Photon gbuffer mapping " + Arrays.toString(packed));
        checks++;
        expect(draw(photonProgram, framebuffer, 1, .49f), new float[4], 1e-6f, "Photon core cutoff");
        String materials = Files.readString(photon.resolve("include/surface/material.glsl"));
        String expression = materials.substring(materials.indexOf("material.emission = 1.00 * albedo_sqrt"));
        expression = expression.substring(0, expression.indexOf(';') + 1);
        for (boolean hardcoded : new boolean[]{false, true}) {
            String emission = "#version 450 core\n" + (hardcoded ? "#define HARDCODED_EMISSION\n" : "") + """
                    layout(location=0) out vec4 outColour;
                    struct Material {vec3 emission;};
                    float cube(float x){return x*x*x;}
                    void main(){Material material;material.emission=vec3(0);vec3 albedo_sqrt=vec3(.8,.4,.2);vec3 hsl=vec3(0,0,.75);
                    #ifdef HARDCODED_EMISSION
                    """ + expression + "\n#endif\noutColour=vec4(material.emission,1);}";
            int emissionProgram = program(emission, vertex);
            glUseProgram(emissionProgram); glClearNamedFramebufferfv(framebuffer, GL_COLOR, 0, new float[4]);
            glDrawArrays(GL_TRIANGLES, 0, 3);
            float[] result = new float[4]; glReadPixels(0, 0, 1, 1, GL_RGBA, GL_FLOAT, result);
            float factor = hardcoded ? .1f + .9f * .75f * .75f * .75f : 0;
            expect(result, new float[]{.8f * factor, .4f * factor, .2f * factor, 1}, 1e-6f, "Photon hardcoded emission=" + hardcoded);
            glDeleteProgram(emissionProgram);
        }
        // GPU boundary check for two real-height segments: first=4, final scanned=2 but visual=1024.
        String beamVertex = """
                #version 450 core
                uniform float startY;uniform float height;
                void main(){vec2 p=vec2(gl_VertexID&1,(gl_VertexID>>1)&1);float y=startY+p.y*height;
                gl_Position=vec4(p.x*2-1,y/1030.0*2-1,0,1);}
                """;
        int beam = program("#version 450 core\nlayout(location=0)out vec4 color;uniform vec4 c;void main(){color=c;}", beamVertex);
        int tall = glCreateTextures(GL_TEXTURE_2D); glTextureStorage2D(tall, 1, GL_RGBA32F, 1, 1030);
        glNamedFramebufferTexture(framebuffer, GL_COLOR_ATTACHMENT0, tall, 0); glViewport(0, 0, 1, 1030);
        glClearNamedFramebufferfv(framebuffer, GL_COLOR, 0, new float[4]); glUseProgram(beam);
        for (int section = 0; section < 2; section++) {
            glUniform1f(glGetUniformLocation(beam, "startY"), section == 0 ? 0 : 4);
            glUniform1f(glGetUniformLocation(beam, "height"), section == 0 ? 4 : 1024);
            glUniform4f(glGetUniformLocation(beam, "c"), section == 0 ? 1 : 0, section == 0 ? 0 : 1, 0, 1);
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        }
        for (int y : new int[]{3, 4, 1027, 1028}) {
            float[] pixel = new float[4]; glReadPixels(0, y, 1, 1, GL_RGBA, GL_FLOAT, pixel);
            expect(pixel, y == 3 ? new float[]{1, 0, 0, 1} : y < 1028 ? new float[]{0, 1, 0, 1} : new float[4], 1e-6f, "visual height y=" + y);
        }
        if (glGetError() != GL_NO_ERROR) throw new AssertionError("GL error");
        System.out.println("BEACON_GPU_PASS checks=" + checks + " real baseline=0.09 shade; injected core full-bright/cutoff0.5; Photon mask32 and emission on/off; visual terminal1024 boundary");
        System.out.println("GPU=" + glGetString(GL_RENDERER) + "; controlled shader injection only; production and owner handoff unverified");
        glDeleteProgram(beam); glDeleteProgram(baseline); glDeleteProgram(candidate); glDeleteProgram(photonProgram);
        glDeleteFramebuffers(framebuffer); glDeleteTextures(new int[]{white, depth, output, tall}); glDeleteVertexArrays(vao);
        glfwDestroyWindow(window); glfwTerminate();
    }
}
