import me.cortex.voxy.common.config.NoxyRenderConfig;
import java.nio.file.*;
import java.util.*;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL46C.*;

/** Uses the native ShaderLoader and the real queue import on a hidden GL context. */
public class TraversalCheck {
    public static void main(String[] args) throws Exception {
        var parse = me.cortex.voxy.client.core.gl.shader.ShaderLoader.class.getMethod("parse", String.class);
        if (!GLFW.glfwInit()) throw new AssertionError("GLFW init failed");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 6);
        long window = GLFW.glfwCreateWindow(32,32,"Offline traversal",0,0);
        if (window == 0) throw new AssertionError("OpenGL 4.6 unavailable");
        GLFW.glfwMakeContextCurrent(window); GL.createCapabilities();
        System.out.println(glGetString(GL_RENDERER)+" / "+glGetString(GL_VERSION));
        int scenarios = 0;
        for (boolean enabled : new boolean[]{false,true}) {
            me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.compactTraversal = enabled;
            String queue = (String) parse.invoke(null,"voxy:lod/hierarchical/queue.glsl");
            boolean patched = queue.contains("#define NOXY_COMPACT_TRAVERSAL");
            if (patched != enabled) throw new AssertionError("Real loader switch mismatch");
            for (int children : new int[]{1,4,8}) {
                int parents=4096;
                String source = "#version 460 core\n#define LOCAL_SIZE 32\n#define LOCAL_SIZE_BITS 5\n#define MAX_ITERATIONS 5\n"
                        +"#define NODE_QUEUE_INDEX_BINDING 0\n#define NODE_QUEUE_META_BINDING 0\n#define NODE_QUEUE_SOURCE_BINDING 1\n#define NODE_QUEUE_SINK_BINDING 2\n"
                        +queue.substring(queue.indexOf('\n')+1)
                        +"\nlayout(local_size_x=32) in; void main(){if(gl_GlobalInvocationID.x>=4096) return; pushNodesInit("+children+"u);"
                        +"for(uint i=0;i<"+children+"u;i++) pushNode(gl_GlobalInvocationID.x*8+i);}";
                int shader=glCreateShader(GL_COMPUTE_SHADER); glShaderSource(shader,source);glCompileShader(shader);
                if(glGetShaderi(shader,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(shader));
                int program=glCreateProgram();glAttachShader(program,shader);glLinkProgram(program);glDeleteShader(shader);
                if(glGetProgrami(program,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(program));
                int meta=glCreateBuffers();glNamedBufferData(meta,new int[20],GL_DYNAMIC_DRAW);
                int sink=glCreateBuffers();glNamedBufferData(sink,4096*8*4L,GL_DYNAMIC_DRAW);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER,0,meta);glBindBufferBase(GL_SHADER_STORAGE_BUFFER,2,sink);
                glUseProgram(program);glUniform1ui(0,0);glDispatchCompute(parents/32,1,1);glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
                int[] metadata=new int[20];glGetNamedBufferSubData(meta,0,metadata);
                int expected=enabled?(parents*children+31)/32:parents;
                if(metadata[4]!=expected || metadata[7]!=parents*children)throw new AssertionError(Arrays.toString(metadata));
                int[] nodes=new int[parents*children];glGetNamedBufferSubData(sink,0,nodes);Arrays.sort(nodes);
                int k=0;for(int p=0;p<parents;p++)for(int i=0;i<children;i++)if(nodes[k++]!=p*8+i)throw new AssertionError("Lost node");
                glDeleteBuffers(meta);glDeleteBuffers(sink);glDeleteProgram(program);scenarios++;
                System.out.println("queue enabled="+enabled+" children="+children+" groups="+metadata[4]+" nodes="+metadata[7]);
            }
        }
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");
        GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("TRAVERSAL_GPU_PASS scenarios="+scenarios+" node sets identical");
    }
}
