import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL46C.*;

/** Compile the merged traversal and check the Java/std140 shadow offsets on the real driver. */
public class ShadowTraversalCheck {
    public static void main(String[] args) {
        if (!GLFW.glfwInit()) throw new AssertionError("GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 6);
        long window = GLFW.glfwCreateWindow(32,32,"Offline traversal",0,0);
        if (window == 0) throw new AssertionError("GL context");
        GLFW.glfwMakeContextCurrent(window); GL.createCapabilities();
        String defines = "#define MAX_ITERATIONS 5\n#define LOCAL_SIZE_BITS 5\n#define MAX_REQUEST_QUEUE_SIZE 1024\n";
        String[] bindings = {"HIZ_BINDING", "SCENE_UNIFORM_BINDING", "REQUEST_QUEUE_BINDING", "RENDER_QUEUE_BINDING", "NODE_DATA_BINDING", "NODE_QUEUE_INDEX_BINDING", "NODE_QUEUE_META_BINDING", "NODE_QUEUE_SOURCE_BINDING", "NODE_QUEUE_SINK_BINDING", "RENDER_TRACKER_BINDING"};
        for(int i=0;i<bindings.length;i++) defines += "#define "+bindings[i]+" "+i+"\n";
        for(boolean enabled:new boolean[]{false,true}) {
            String src=ShaderLoader.parse("voxy:lod/hierarchical/traversal_dev.comp");
            src=me.cortex.voxy.client.core.rendering.util.PrintfDebugUtil.PRINTF_processor.process(
                    me.cortex.voxy.client.core.gl.shader.ShaderType.COMPUTE,src);
            src=src.replaceFirst("#version 460 core", "#version 460 core\n"+defines+(enabled?"#define LOD_SHADOW_TRAVERSAL\n":""));
            int shader=glCreateShader(GL_COMPUTE_SHADER);glShaderSource(shader,src);glCompileShader(shader);
            if(glGetShaderi(shader,GL_COMPILE_STATUS)==0)throw new AssertionError(glGetShaderInfoLog(shader));
            int program=glCreateProgram();glAttachShader(program,shader);glLinkProgram(program);glDeleteShader(shader);
            if(glGetProgrami(program,GL_LINK_STATUS)==0)throw new AssertionError(glGetProgramInfoLog(program));
            if(enabled) {
                String[] names={"renderDistance","shadowLod","shadowBands","shadowMaxLod"};
                int[] offsets={204,208,224,240};
                for(int i=0;i<names.length;i++) {
                    int index=glGetUniformIndices(program,names[i]);
                    if(glGetActiveUniformsi(program,index,GL_UNIFORM_OFFSET)!=offsets[i])throw new AssertionError(names[i]+" layout");
                }
            }
            glDeleteProgram(program);
        }
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");
        GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("SHADOW_TRAVERSAL_PASS camera/shadow compilation and std140 offsets 204/208/224/240");
    }
}
