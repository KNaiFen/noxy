import me.cortex.voxy.client.core.gl.shader.*;
import me.cortex.voxy.client.core.model.ModelStore;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL46C.*;

/** Native ordinary/patched fragments must tint marked coloured pixels, not grey neighbours. */
public class ModelTintGpuCheck {
    public static void main(String[] args){
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(32,32,"Tint masks",0,0);GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();
        int atlas=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(atlas,1,GL_RGBA8,48,32);
        int[] pixels=new int[48*32];java.util.Arrays.fill(pixels,0xFF996633);glTextureSubImage2D(atlas,0,0,0,48,32,GL_RGBA,GL_UNSIGNED_BYTE,pixels);
        glTextureParameteri(atlas,GL_TEXTURE_MIN_FILTER,GL_NEAREST);glTextureParameteri(atlas,GL_TEXTURE_MAG_FILTER,GL_NEAREST);glBindTextureUnit(0,atlas);
        int buffer=glCreateBuffers();int[] data=new int[ModelStore.MODEL_SIZE/4];data[16]=1;glNamedBufferData(buffer,data,GL_STATIC_DRAW);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,3,buffer);
        int image=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(image,1,GL_RGBA8,2,1);int fb=glCreateFramebuffers();glNamedFramebufferTexture(fb,GL_COLOR_ATTACHMENT0,image,0);glBindFramebuffer(GL_FRAMEBUFFER,fb);glViewport(0,0,2,1);
        int vao=glCreateVertexArrays();glBindVertexArray(vao);
        String vertex="""
            #version 460 core
            layout(location=0) out flat uvec4 interData;
            layout(location=1) out vec2 uv;
            layout(location=2) out flat uint distantLevel;
            layout(location=3) out vec2 distantXZ;
            void main(){vec2 p=vec2((gl_VertexID<<1)&2,gl_VertexID&2);gl_Position=vec4(p*2-1,0,1);
                uv=vec2(0);distantLevel=1u;distantXZ=vec2(0);interData=uvec4(4u,0xFFFFFFFFu,0xFF80FFFFu,0u);}
            """;
        for(boolean patched:new boolean[]{false,true}){
            String fragment=ShaderLoader.parse("voxy:lod/gl46/quads.frag");
            // Keep the production fragment main; only replace UV with two known atlas pixels.
            fragment=fragment.replace("vec2 texPos = uv2 + getBaseUV();","vec2 texPos = vec2(gl_FragCoord.x, 0.5) / vec2(textureSize(blockModelAtlas,0));");
            if(patched)fragment+="\nlayout(location=0) out vec4 result; void voxy_emitFragment(VoxyFragmentParameters p){result=p.sampledColour*p.tinting;}\n";
            var shader=Shader.make().defineIf("PATCHED_SHADER",patched).addSource(ShaderType.VERTEX,vertex).addSource(ShaderType.FRAGMENT,fragment).compile();
            shader.bind();glDrawArrays(GL_TRIANGLES,0,3);int[] read=new int[2];glGetTextureImage(image,0,GL_RGBA,GL_UNSIGNED_BYTE,read);
            // interData tint is RGBA(128,255,255,255); only first pixel is marked.
            if((read[0]&0xFFFFFF)!=0x99661A||(read[1]&0xFFFFFF)!=0x996633)throw new AssertionError("Tint mismatch patched="+patched+" "+java.util.Arrays.toString(read));
            shader.free();
        }
        glDeleteVertexArrays(vao);glDeleteFramebuffers(fb);glDeleteTextures(image);glDeleteTextures(atlas);glDeleteBuffers(buffer);
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("MODEL_TINT_GPU_PASS ordinary/patched fragments preserve nonwhite RGB and apply partial biome tint once");
    }
}
