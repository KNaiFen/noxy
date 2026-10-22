import java.nio.*;
import java.util.*;
import me.cortex.voxy.client.core.gl.shader.*;
import org.lwjgl.opengl.GL;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL46C.*;

/** Executes the shared setupQuad for both packed representations and single-triangle geometry. */
public class FlatWaterGpuCheck {
    public static void main(String[] args)throws Exception{
        if(!glfwInit())throw new AssertionError("GLFW");glfwWindowHint(GLFW_VISIBLE,GLFW_FALSE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR,4);glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR,6);
        long window=glfwCreateWindow(16,16,"Water geometry check",0,0);glfwMakeContextCurrent(window);GL.createCapabilities();
        String source="""
                #version 460 core
                #extension GL_ARB_gpu_shader_int64 : enable
                #define QUAD_BUFFER_BINDING 1
                #define MODEL_BUFFER_BINDING 3
                #define MODEL_COLOUR_BUFFER_BINDING 4
                #define PATCHED_SHADER
                #import <voxy:lod/quad_format.glsl>
                #import <voxy:lod/block_model.glsl>
                #import <voxy:lod/gl46/bindings.glsl>
                #import <voxy:lod/quad_util.glsl>
                layout(local_size_x=1)in;
                layout(binding=8,std430)writeonly buffer Result {vec4 result[];};
                void main(){uint i=gl_GlobalInvocationID.x;uint level=i/5u;QuadData q;setupQuad(q,quadData[i],uvec2(level<<28,0),false);
                for(uint corner=0u;corner<4u;corner++){vec2 mask=vec2((corner>>1)&1u,corner&1u);
                #ifdef USE_SINGLE_TRI
                mask*=0.5;
                #endif
                vec3 p=q.basePoint+swizzelDataAxis(q.axis,vec3(q.quadSizeAddin*mask*q.lodScale,0));
                result[i*4u+corner]=vec4(p,float(extractStateId(quadData[i])));}}
                """;
        for(String asset:new String[]{"quad_format.glsl","block_model.glsl","gl46/bindings.glsl","quad_util.glsl"})
            source=source.replace("#import <voxy:lod/"+asset+">",ShaderLoader.parse("voxy:lod/"+asset).replace("#version 460 core", ""));
        int input=glCreateBuffers(),model=glCreateBuffers(),output=glCreateBuffers(),uniform=glCreateBuffers();
        int[] modelData=new int[32];for(int face=0;face<6;face++)modelData[16+face]=0xF0F0;modelData[17]|=7<<16;
        glNamedBufferData(model,modelData,GL_STATIC_DRAW);glNamedBufferData(uniform,96,GL_STATIC_DRAW);
        long[] words=new long[25];for(int level=0;level<=4;level++)for(int j=0;j<5;j++){
            int face=j==0?1:j+1,scale=1<<level,h=Math.min(scale,7),x=3,y=2,z=7;
            words[level*5+j]=Long.MIN_VALUE|((long)(scale-h)<<42)|(1L<<26)|(x<<21)|(y<<16)|(z<<11)|face;
        }
        glNamedBufferData(input,words,GL_STATIC_DRAW);glNamedBufferData(output,25*4*16,GL_DYNAMIC_READ);
        glBindBufferBase(GL_UNIFORM_BUFFER,0,uniform);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,input);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,3,model);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,8,output);
        int cases=0;
        for(boolean wide:new boolean[]{false,true})for(boolean single:new boolean[]{false,true}){
            var builder=Shader.make();if(wide)builder.define("QUAD_DATA_USE_64_BIT");if(single)builder.define("USE_SINGLE_TRI");
            var shader=builder.addSource(ShaderType.COMPUTE,source).compile();shader.bind();glDispatchCompute(25,1,1);glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
            float[] values=new float[25*4*4];glGetNamedBufferSubData(output,0,values);
            for(int level=0;level<=4;level++)for(int j=0;j<5;j++){
                float expected=2*(1<<level)+Math.min(1<<level,7)-7f/64,max=-Float.MAX_VALUE;
                for(int corner=0;corner<4;corner++){int at=((level*5+j)*4+corner)*4;max=Math.max(max,values[at+1]);if(values[at+3]!=1)throw new AssertionError("model ID polluted");}
                if(Math.abs(max-expected)>1f/64)throw new AssertionError("Top mismatch "+wide+"/"+single+"/"+level+"/"+j+": "+max+" expected "+expected);
                cases++;
            }
            shader.free();
        }
        glDeleteBuffers(input);glDeleteBuffers(model);glDeleteBuffers(output);glDeleteBuffers(uniform);glfwDestroyWindow(window);glfwTerminate();
        System.out.println("FLAT_WATER_GPU_PASS cases="+cases+" tolerance=1/64");
    }
}
