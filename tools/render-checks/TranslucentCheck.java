import me.cortex.voxy.common.config.NoxyRenderConfig;
import java.nio.file.*;
import java.util.*;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL46C.*;

public class TranslucentCheck {
    static int compile(String source) {
        int s=glCreateShader(GL_COMPUTE_SHADER);glShaderSource(s,source);glCompileShader(s);
        if(glGetShaderi(s,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(s));
        int p=glCreateProgram();glAttachShader(p,s);glLinkProgram(p);glDeleteShader(s);
        if(glGetProgrami(p,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(p));return p;
    }
    public static void main(String[] args) throws Exception {
        var parse = me.cortex.voxy.client.core.gl.shader.ShaderLoader.class.getMethod("parse", String.class);
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long w=GLFW.glfwCreateWindow(32,32,"Offline translucent",0,0);if(w==0)throw new AssertionError("GL context");
        GLFW.glfwMakeContextCurrent(w);GL.createCapabilities();
        int cases=0;
        for(String variant:new String[]{"simple.comp","inital3.comp"})for(int count:new int[]{0,1,127,128,129,4096}) {
            int[][] outputs=new int[2][];
            for(int enabled=0;enabled<2;enabled++) {
                me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.compactTranslucent = enabled==1;
                String prefix=(String)parse.invoke(null,"voxy:util/prefixsum/"+variant);
                if (prefix.contains("#define NOXY_COMPACT_TRANSLUCENT") != (enabled==1)) throw new AssertionError("Shader switch mismatch: "+variant);
                prefix=prefix.replaceFirst("#version 460 core", "#version 460 core\n#define IO_BUFFER 0\n");
                int p=compile(prefix);
                int[] distances=new int[1024+4096];distances[1023]=count;
                for(int i=0;i<count;i++)distances[1024+i]=i;
                int d=glCreateBuffers();glNamedBufferData(d,distances,GL_DYNAMIC_DRAW);
                int[] counts=new int[256];counts[0]=32;counts[1]=1;counts[2]=1;counts[4]=count;
                counts[16]=77;counts[17]=77;counts[18]=77;
                int c=glCreateBuffers();glNamedBufferData(c,counts,GL_DYNAMIC_DRAW);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER,0,d);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,c);
                glUseProgram(p);glDispatchCompute(1,1,1);glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT|GL_COMMAND_BARRIER_BIT);
                glGetNamedBufferSubData(c,0,counts);
                if(enabled==1&&(counts[16]!=(count+127)/128||counts[17]!=1||counts[18]!=1))throw new AssertionError("Dispatch layout "+Arrays.toString(Arrays.copyOf(counts,20)));
                int[] sums=new int[1024];glGetNamedBufferSubData(d,0,sums);
                for(int v:sums)if(v!=0)throw new AssertionError("Prefix sum mismatch");
                glDeleteProgram(p);
                String build=(String)parse.invoke(null,"voxy:lod/gl46/buildtranslucents.comp");
                build=build.replaceFirst("#version 460 core", "#version 460 core\n#define TRANSLUCENT_DISTANCE_BUFFER_BINDING 5\n#define TRANSLUCENT_WRITE_BASE 1024\n#define TRANSLUCENT_OFFSET 0\n");
                p=compile(build);
                int draw=glCreateBuffers();glNamedBufferData(draw,4096*20L,GL_DYNAMIC_DRAW);
                int[] metadata=new int[4096*8];for(int i=0;i<4096;i++){metadata[i*8+3]=i*9;metadata[i*8+4]=3;}
                int meta=glCreateBuffers();glNamedBufferData(meta,metadata,GL_DYNAMIC_DRAW);
                int[] lookup=new int[4097];lookup[0]=4096;for(int i=0;i<4096;i++)lookup[i+1]=i;
                int l=glCreateBuffers();glNamedBufferData(l,lookup,GL_DYNAMIC_DRAW);
                int u=glCreateBuffers();glNamedBufferData(u,new int[24],GL_DYNAMIC_DRAW);
                glBindBufferBase(GL_UNIFORM_BUFFER,0,u);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,1,draw);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER,2,c);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,3,meta);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER,4,l);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,5,d);
                glUseProgram(p);glBindBuffer(GL_DISPATCH_INDIRECT_BUFFER,c);glDispatchComputeIndirect(enabled==1?64:0);
                glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
                int[] result=new int[count*5];glGetNamedBufferSubData(draw,0,result);
                int[] order=new int[count];for(int i=0;i<count;i++)order[i]=result[i*5+4];Arrays.sort(order);
                for(int i=0;i<count;i++)if(order[i]!=i)throw new AssertionError("Missing translucent command");
                for(int i=0;i<count;i++)if(result[i*5]!=18||result[i*5+1]!=1||result[i*5+2]!=0||result[i*5+3]!=result[i*5+4]*36)throw new AssertionError("Command contents");
                outputs[enabled]=order;
                for(int b:new int[]{draw,c,meta,l,u,d})glDeleteBuffers(b);glDeleteProgram(p);
            }
            if(!Arrays.equals(outputs[0],outputs[1]))throw new AssertionError("Output mismatch");cases++;
            System.out.println(variant+" transparent="+count+" groups=32 -> "+(count+127)/128+" identical commands");
        }
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");GLFW.glfwDestroyWindow(w);GLFW.glfwTerminate();
        System.out.println("TRANSLUCENT_GPU_PASS cases="+cases);
    }
}
