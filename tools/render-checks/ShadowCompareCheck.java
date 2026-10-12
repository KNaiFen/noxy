import java.nio.file.*;
import org.lwjgl.opengl.GL;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL46C.*;

/** Actual Photon volume receiver: compare optional hardware PCF to its fallback. */
public class ShadowCompareCheck {
    static int shader(int type, String source) {
        int shader = glCreateShader(type); glShaderSource(shader, source); glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) == 0) throw new AssertionError(glGetShaderInfoLog(shader));
        return shader;
    }
    static int program(String source, boolean compare) {
        String prefix = "#version 460 core\n#define NOXY\n#define NOXY_TERRAIN_SHADOWS\n#define NOXY_SHADOWS_PARTITIONED\n#define NOXY_SHADOWS_SETTINGS\n#define LOD_SHADOW\n#define SHADOW\n#define WORLD_OVERWORLD\n#define LOD_SHADOW_BIAS\n#define LOD_SHADOW_SLOPE\n#define LOD_SHADOW_FILTER\n#define LOD_SHADOW_BLEND_WIDTH 32.0\n#define LOD_SHADOW_NORMAL_BIAS 0.4\n#define LOD_SHADOW_DEPTH_BIAS 0.25\n#define LOD_SHADOW_DEBUG 0\n#define PROGRAM_COMPOSITE0\n";
        if (compare) prefix += "#define NOXY_SHADOWS_COMPARE\n";
        int p = glCreateProgram();
        int v = shader(GL_VERTEX_SHADER, "#version 460 core\nvoid main(){vec2 v=vec2((gl_VertexID<<1)&2,gl_VertexID&2);gl_Position=vec4(v*2-1,0,1);}");
        int f = shader(GL_FRAGMENT_SHADER, prefix + source + "\nuniform float ordinary;uniform float receiver_y;uniform vec3 normal;layout(location=0)out float result;void main(){vec2 q=gl_FragCoord.xy/vec2(257,129);vec3 pos=vec3((q.x*2-1)*256,receiver_y,(q.y*2-1)*256);result=get_lod_shadow(pos,normal,ordinary);}");
        glAttachShader(p,v); glAttachShader(p,f); glLinkProgram(p); glDeleteShader(v); glDeleteShader(f);
        if(glGetProgrami(p,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(p));
        return p;
    }
    public static void main(String[] args) throws Exception {
        if(!glfwInit())throw new AssertionError("GLFW");glfwWindowHint(GLFW_VISIBLE,GLFW_FALSE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR,4);glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR,6);
        long window=glfwCreateWindow(32,32,"Photon PCF",0,0);if(window==0)throw new AssertionError("GL context");
        glfwMakeContextCurrent(window);GL.createCapabilities();
        Path receiver=Path.of(args[0]);
        String source=Files.readString(receiver).replace("#include \"/include/misc/noxy_compat.glsl\"",
                Files.readString(receiver.getParent().getParent().getParent().resolve("misc/noxy_compat.glsl")));
        int[] programs={program(source,false),program(source,true)};
        int[] maps=new int[3];String[] prefixes={"vx_lod_shadow","vx_lod_shadow_near","vx_lod_shadow_supplement"};
        int sampler=glGenSamplers();glSamplerParameteri(sampler,GL_TEXTURE_MIN_FILTER,GL_LINEAR);glSamplerParameteri(sampler,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
        glSamplerParameteri(sampler,GL_TEXTURE_COMPARE_MODE,GL_COMPARE_REF_TO_TEXTURE);glSamplerParameteri(sampler,GL_TEXTURE_COMPARE_FUNC,GL_LEQUAL);
        glSamplerParameteri(sampler,GL_TEXTURE_WRAP_S,GL_CLAMP_TO_EDGE);glSamplerParameteri(sampler,GL_TEXTURE_WRAP_T,GL_CLAMP_TO_EDGE);
        for(int i=0;i<3;i++) {
            int size=i==0?32:64;maps[i]=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(maps[i],1,GL_DEPTH_COMPONENT32F,size,size);
            glTextureParameteri(maps[i],GL_TEXTURE_MIN_FILTER,GL_NEAREST);glTextureParameteri(maps[i],GL_TEXTURE_MAG_FILTER,GL_NEAREST);
            float[] depths=new float[size*size];for(int j=0;j<depths.length;j++)depths[j]=((j*31+i*13)%101)/100f;
            glTextureSubImage2D(maps[i],0,0,0,size,size,GL_DEPTH_COMPONENT,GL_FLOAT,depths);
            glBindTextureUnit(i,maps[i]);glBindTextureUnit(i+3,maps[i]);glBindSampler(i+3,sampler);
        }
        int color=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(color,1,GL_R32F,257,129);
        int fb=glCreateFramebuffers();glNamedFramebufferTexture(fb,GL_COLOR_ATTACHMENT0,color,0);glBindFramebuffer(GL_FRAMEBUFFER,fb);
        glViewport(0,0,257,129);int vao=glGenVertexArrays();glBindVertexArray(vao);
        for(int p:programs) {
            glUseProgram(p);
            for(int i=0;i<3;i++) {
                glUniform1i(glGetUniformLocation(p,prefixes[i]+"_tex"),i);
                glUniform1i(glGetUniformLocation(p,prefixes[i]+"_compare"),i+3);
            }
            for(int i=0;i<2;i++) {
                float scale=i==0?256:192;
                float[] matrix={1/scale,0,0,0, 0,0,1/512f,0, 0,1/scale,0,0, 0,0,0,1};
                glUniformMatrix4fv(glGetUniformLocation(p,prefixes[i]+"_matrix"),false,matrix);
                glUniform3f(glGetUniformLocation(p,prefixes[i]+"_params"),1,scale,512);
                glUniform4f(glGetUniformLocation(p,prefixes[i]+"_bands"),128,512,2048,8192);
            }
            glUniform2f(glGetUniformLocation(p,"vx_lod_shadow_voxel_sizes"),16,4);
        }
        float maximum=0;int cases=0;
        for(float ordinary:new float[]{0,.5f,1})for(float y:new float[]{-512,-256,0,256,512})for(boolean surface:new boolean[]{false,true}) {
            float[][] results=new float[2][257*129];
            for(int i=0;i<2;i++) {
                int p=programs[i];glUseProgram(p);glUniform1f(glGetUniformLocation(p,"ordinary"),ordinary);
                glUniform1f(glGetUniformLocation(p,"receiver_y"),y);glUniform3f(glGetUniformLocation(p,"normal"),0,surface?1:0,0);
                glDrawArrays(GL_TRIANGLES,0,3);glReadPixels(0,0,257,129,GL_RED,GL_FLOAT,results[i]);
            }
            for(int j=0;j<results[0].length;j++) {
                float difference=Math.abs(results[0][j]-results[1][j]);maximum=Math.max(maximum,difference);
                // Hardware bilinear weights may use fixed point; surfaces stay exact.
                if(!Float.isFinite(results[1][j])||difference>(surface?0:1f/128))throw new AssertionError("PCF difference="+difference+" surface="+surface+" pixel="+j);
            }
            cases++;
        }
        for(int p:programs)glDeleteProgram(p);glDeleteTextures(maps);glDeleteTextures(color);glDeleteFramebuffers(fb);glDeleteSamplers(sampler);glDeleteVertexArrays(vao);
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");glfwDestroyWindow(window);glfwTerminate();
        System.out.println("SHADOW_COMPARE_PASS cases="+cases+" samples="+(cases*257*129)+" maxDifference="+maximum+" surfaces exact; volume PCF weight tolerance 1/128");
    }
}
