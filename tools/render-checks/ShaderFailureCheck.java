import java.nio.file.*;
import me.cortex.voxy.client.core.gl.shader.*;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL46C.*;

/** Fail real shader compilation/linking repeatedly, then compile successfully. */
public final class ShaderFailureCheck {
    public static void main(String[] args)throws Exception {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(32,32,"Shader rollback",0,0);GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();
        String vertex="#version 460 core\nout vec3 varyingValue;void main(){varyingValue=vec3(1);gl_Position=vec4(0);}";
        String fragment="#version 460 core\nin vec4 varyingValue;out vec4 colour;void main(){colour=varyingValue;}";
        for(int round=0;round<20;round++){
            var builder=Shader.make().addSource(ShaderType.VERTEX,vertex);
            builder.addSource(ShaderType.FRAGMENT,round%2==0?"#version 460 core\ninvalid syntax":fragment);
            try{builder.compile();throw new AssertionError("invalid shader accepted");}
            catch(RuntimeException expected){if(!expected.getMessage().contains("Shader"))throw expected;}
            var shader=Shader.make().addSource(ShaderType.COMPUTE,"#version 460 core\nlayout(local_size_x=1)in;void main(){}").compile();
            int id=shader.id();shader.free();if(glIsProgram(id))throw new AssertionError("program remains live");
        }
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");
        Files.deleteIfExists(Path.of("SHADER_DUMP.txt"));GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("SHADER_FAILURE_PASS 20 compile/link failures followed by successful compile/delete");
    }
}
