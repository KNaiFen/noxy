import java.nio.file.Files;
import java.nio.file.Path;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL46C.*;

/** New sidecar contract only; fragment is a test consumer, not a Photon or production shader. */
public final class WaterTintGpuPrototype {
    static int shader(int type, String file) throws Exception {
        int shader=glCreateShader(type);
        glShaderSource(shader,Files.readString(Path.of("../../tools/render-checks/"+file)));
        glCompileShader(shader);
        if(glGetShaderi(shader,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(shader));
        return shader;
    }
    static int rgba(int r,int g,int b) { return r|(g<<8)|(b<<16)|0xFF000000; }
    static float[] draw(int indirect,int texture,boolean reverse) {
        // Elements: count, instance count, first index, base vertex, base instance.
        int[] order=reverse?new int[]{1,0}:new int[]{0,1};
        int[] commands=new int[10];
        for(int i=0;i<2;i++) {
            int section=order[i];
            int start=section==0?5:13;
            commands[i*5]=12;commands[i*5+1]=1;commands[i*5+2]=0;
            commands[i*5+3]=start*4;commands[i*5+4]=section;
        }
        glNamedBufferData(indirect,commands,GL_STREAM_DRAW);
        glClearBufferfv(GL_COLOR,0,new float[]{0,0,0,0});
        glMultiDrawElementsIndirect(GL_TRIANGLES,GL_UNSIGNED_INT,0L,2,0);
        float[] pixels=new float[36*9*4];
        glGetTextureImage(texture,0,GL_RGBA,GL_FLOAT,pixels);
        return pixels;
    }
    public static void main(String[] args) throws Exception {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(36,9,"Water tint sidecar prototype",0,0);
        if(window==0)throw new AssertionError("GL context");
        GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();
        System.out.println(glGetString(GL_RENDERER)+" / "+glGetString(GL_VERSION));
        int vertex=shader(GL_VERTEX_SHADER,"water-tint.vert"),fragment=shader(GL_FRAGMENT_SHADER,"water-tint.frag");
        int program=glCreateProgram();glAttachShader(program,vertex);glAttachShader(program,fragment);glLinkProgram(program);
        if(glGetProgrami(program,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(program));
        glDeleteShader(vertex);glDeleteShader(fragment);glUseProgram(program);
        // Section 0: gradient + nonwater. Section 1: constant green + saddle counterexample.
        int[] colours={rgba(0,0,0),rgba(255,0,0),rgba(255,255,0),rgba(0,255,0),
                0,0,0,0,
                rgba(0,255,0),rgba(0,255,0),rgba(0,255,0),rgba(0,255,0),
                rgba(0,0,0),rgba(255,255,255),rgba(0,0,0),rgba(255,255,255)};
        int colourBuffer=glCreateBuffers(),metadata=glCreateBuffers(),indices=glCreateBuffers(),indirect=glCreateBuffers();
        glNamedBufferData(colourBuffer,colours,GL_STATIC_DRAW);
        glNamedBufferData(metadata,new int[]{0,5,0,0,2,13,2,0},GL_STATIC_DRAW);
        glNamedBufferData(indices,new int[]{0,1,2,0,2,3,4,5,6,4,6,7},GL_STATIC_DRAW);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,0,colourBuffer);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,metadata);
        int vao=glCreateVertexArrays();glVertexArrayElementBuffer(vao,indices);glBindVertexArray(vao);
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER,indirect);
        int texture=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(texture,1,GL_RGBA32F,36,9);
        int framebuffer=glCreateFramebuffers();glNamedFramebufferTexture(framebuffer,GL_COLOR_ATTACHMENT0,texture,0);
        glNamedFramebufferDrawBuffer(framebuffer,GL_COLOR_ATTACHMENT0);
        if(glCheckNamedFramebufferStatus(framebuffer,GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE)throw new AssertionError("FBO");
        glBindFramebuffer(GL_FRAMEBUFFER,framebuffer);glViewport(0,0,36,9);
        glDisable(GL_DEPTH_TEST);glDisable(GL_BLEND);glDisable(GL_CULL_FACE);glDisable(GL_DITHER);
        float[] before=draw(indirect,texture,false),after=draw(indirect,texture,true);
        if(!java.util.Arrays.equals(before,after))throw new AssertionError("draw sorting changed original section/quad addressing");
        double maxError=0;
        for(int tile=0;tile<4;tile++)for(int y=0;y<9;y++)for(int x=0;x<9;x++) {
            double u=(x+.5)/9,v=(y+.5)/9;
            double[] expected=switch(tile) {
                case 0 -> new double[]{u,v,0,.35};
                case 1 -> new double[]{.2,.4,.6,.35};
                case 2 -> new double[]{0,1,0,.35};
                default -> new double[]{Math.abs(u-v),Math.abs(u-v),Math.abs(u-v),.35};
            };
            for(int channel=0;channel<4;channel++) {
                double error=Math.abs(before[(y*36+tile*9+x)*4+channel]-expected[channel]);
                maxError=Math.max(maxError,error);
                if(error>1e-5)throw new AssertionError("triangle reference mismatch tile="+tile+" x="+x+" y="+y+" channel="+channel);
            }
        }
        float center=before[(4*36+4)*4];
        if(Math.abs(center-.5)>1e-5)throw new AssertionError("smooth interpolation missing");
        float saddleCenter=before[(4*36+31)*4];
        if(Math.abs(saddleCenter)>1e-5)throw new AssertionError("saddle triangle diagonal mismatch");
        glBindFramebuffer(GL_FRAMEBUFFER,0);glBindVertexArray(0);glUseProgram(0);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER,0,0);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,0);
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER,0);
        glDeleteFramebuffers(framebuffer);glDeleteTextures(texture);glDeleteVertexArrays(vao);
        for(int buffer:new int[]{colourBuffer,metadata,indices,indirect})glDeleteBuffers(buffer);
        glDeleteProgram(program);
        int error=glGetError();if(error!=GL_NO_ERROR)throw new AssertionError("GL error "+error);
        GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("PASS 16B RGBA8 quad sidecar; real multi-draw baseInstance/originalQuadStart; reversed draw order identical");
        System.out.println("PASS smooth water/nonwater fallback/material alpha; triangle reference max error="+maxError);
        System.out.println("LIMIT saddle center triangle="+saddleCenter+" bilinear=0.5; production/Photon tinting unverified");
    }
}
