import java.nio.file.*;
import org.lwjgl.opengl.GL;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL46C.*;

/** Executes the actual Photon receiver with controlled caster depths. */
public class ShadowReceiverCheck {
    private static int shader(int type, String source) {
        int id = glCreateShader(type);
        glShaderSource(id, source); glCompileShader(id);
        if (glGetShaderi(id, GL_COMPILE_STATUS) == 0) throw new IllegalStateException(glGetShaderInfoLog(id));
        return id;
    }
    public static void main(String[] args) throws Exception {
        if (!glfwInit()) throw new IllegalStateException("GLFW init failed");
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4); glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 6);
        long window = glfwCreateWindow(16, 16, "Shadow receiver check", 0, 0);
        if (window == 0) throw new IllegalStateException("GL context failed");
        glfwMakeContextCurrent(window); GL.createCapabilities();
        Path receiver = Path.of(args[0]);
        String receiverSource = Files.readString(receiver).replace(
                "#include \"/include/misc/noxy_compat.glsl\"",
                Files.readString(receiver.getParent().getParent().getParent().resolve("misc/noxy_compat.glsl")));
        String source = "#version 460 core\n#define VOXY_LOD_SHADOWS_CASCADED\n#define VOXY_SHADOWS_PARTITIONED\n#define LOD_SHADOW\n#define SHADOW\n#define WORLD_OVERWORLD\n"
                + "#define LOD_SHADOW_BLEND_WIDTH 32.0\n#define LOD_SHADOW_DEBUG 0\n"
                + receiverSource
                + "\nuniform float ordinary; layout(location=0) out vec4 result; void main(){result=vec4(get_lod_shadow(vec3(0),vec3(0),ordinary));}";
        int program = glCreateProgram();
        glAttachShader(program, shader(GL_VERTEX_SHADER, "#version 460 core\nvoid main(){vec2 v=vec2((gl_VertexID<<1)&2,gl_VertexID&2);gl_Position=vec4(v*2-1,0,1);}"));
        glAttachShader(program, shader(GL_FRAGMENT_SHADER, source));
        glLinkProgram(program);
        if (glGetProgrami(program, GL_LINK_STATUS) == 0) throw new IllegalStateException(glGetProgramInfoLog(program));
        glUseProgram(program);
        float[] identity = {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
        for (String prefix : new String[]{"vx_lod_shadow", "vx_lod_shadow_near"}) {
            glUniformMatrix4fv(glGetUniformLocation(program, prefix + "_matrix"), false, identity);
            glUniform3f(glGetUniformLocation(program, prefix + "_params"), 1, 192, 4096);
            glUniform4f(glGetUniformLocation(program, prefix + "_bands"), 160, 512, 2048, 8192);
        }
        int[] maps = new int[3];
        String[] names = {"vx_lod_shadow_tex", "vx_lod_shadow_near_tex", "vx_lod_shadow_supplement_tex"};
        for (int i = 0; i < 3; i++) {
            maps[i] = glCreateTextures(GL_TEXTURE_2D);
            int size = i == 0 ? 512 : 1024;
            glTextureStorage2D(maps[i], 1, GL_R32F, size, size);
            glTextureParameteri(maps[i], GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTextureParameteri(maps[i], GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glBindTextureUnit(i, maps[i]);
            glUniform1i(glGetUniformLocation(program, names[i]), i);
        }
        int color = glCreateTextures(GL_TEXTURE_2D); glTextureStorage2D(color, 1, GL_RGBA32F, 1, 1);
        int fbo = glCreateFramebuffers(); glNamedFramebufferTexture(fbo, GL_COLOR_ATTACHMENT0, color, 0);
        glBindFramebuffer(GL_FRAMEBUFFER, fbo); glViewport(0, 0, 1, 1); glBindVertexArray(glGenVertexArrays());
        // full depth, supplemental depth, ordinary receiver weight, expected visibility
        float[][] cases = {{.25f,1,1,1}, {.25f,1,0,0}, {.25f,.25f,1,0}, {.25f,.25f,0,0}, {.25f,1,.5f,.5f}, {1,1,0,1}, {1,1,1,1}};
        for (float[] test : cases) {
            for (int i = 0; i < 3; i++) glClearTexImage(maps[i], 0, GL_RED, GL_FLOAT, new float[]{i == 2 ? test[1] : test[0]});
            glUniform1f(glGetUniformLocation(program, "ordinary"), test[2]);
            glDrawArrays(GL_TRIANGLES, 0, 3);
            float[] pixel = new float[4]; glReadPixels(0,0,1,1,GL_RGBA,GL_FLOAT,pixel);
            if (Math.abs(pixel[0] - test[3]) > 1e-5) throw new AssertionError(java.util.Arrays.toString(test) + " got " + pixel[0]);
        }
        // New geometry settings must change receiver scale with published bands.
        String scaleSource = "#version 460 core\n#define VOXY_LOD_SHADOWS_CASCADED\n#define VOXY_SHADOWS_PARTITIONED\n#define VOXY_SHADOWS_SETTINGS\n#define LOD_SHADOW\n#define SHADOW\n#define WORLD_OVERWORLD\n"
            + "#define LOD_SHADOW_BLEND_WIDTH 32.0\n#define LOD_SHADOW_DEBUG 0\n"
            + receiverSource
            + "\nuniform float distance_test;layout(location=0)out vec4 result;void main(){result=vec4(lod_shadow_voxel_size(vec3(distance_test,0,0),vx_lod_shadow_voxel_sizes.x));}";
        int scaleProgram = glCreateProgram();
        glAttachShader(scaleProgram, shader(GL_VERTEX_SHADER, "#version 460 core\nvoid main(){vec2 v=vec2((gl_VertexID<<1)&2,gl_VertexID&2);gl_Position=vec4(v*2-1,0,1);}"));
        glAttachShader(scaleProgram, shader(GL_FRAGMENT_SHADER, scaleSource));
        glLinkProgram(scaleProgram);
        if (glGetProgrami(scaleProgram, GL_LINK_STATUS) == 0) throw new IllegalStateException(glGetProgramInfoLog(scaleProgram));
        glUseProgram(scaleProgram);
        for (float quality : new float[]{.5f,1,2}) {
            glUniform4f(glGetUniformLocation(scaleProgram,"vx_lod_shadow_bands"),160*quality,512*quality,2048*quality,8192*quality);
            for (float maxVoxel : new float[]{2,4,8,16}) {
                glUniform2f(glGetUniformLocation(scaleProgram,"vx_lod_shadow_voxel_sizes"),maxVoxel,maxVoxel);
                for (float distance : new float[]{0,159,160,511,512,2047,2048,8191,8192,20000}) {
                    glUniform1f(glGetUniformLocation(scaleProgram,"distance_test"),distance);
                    int level = 0;
                    for (float band : new float[]{160,512,2048,8192}) if (distance >= band*quality) level++;
                    glDrawArrays(GL_TRIANGLES,0,3);
                    float[] pixel = new float[4];glReadPixels(0,0,1,1,GL_RGBA,GL_FLOAT,pixel);
                    if (pixel[0] != Math.min(1<<level,maxVoxel)) throw new AssertionError("Receiver voxel scale mismatch");
                }
            }
        }
        if (glGetError() != GL_NO_ERROR) throw new AssertionError("OpenGL error");
        System.out.println("PASS Photon receiver: mixed 512/1024 map sizes; partitioned receivers; published quality bands and 2/4/8/16 voxel caps");
        glfwDestroyWindow(window); glfwTerminate();
    }
}
