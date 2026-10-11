import me.cortex.voxy.client.core.gl.shader.*;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL46C.*;

/** Execute native shadow command generation, including capacity clamp and 32-bit index range. */
public class ShadowCommandCheck {
    public static void main(String[] args) {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(32,32,"Shadow commands",0,0);
        if(window==0)throw new AssertionError("GL context");GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();
        var shader=Shader.make().add(ShaderType.COMPUTE,"voxy:shadow/commands.comp").compile();
        int[] buffers=new int[7];for(int i=0;i<7;i++)buffers[i]=glCreateBuffers();
        // Count overflows the two-entry list; second entry has no opaque quads.
        glNamedBufferData(buffers[0],new int[]{500,0,1},GL_DYNAMIC_DRAW);
        int[] metadata=new int[16];metadata[3]=100;metadata[4]=(65535<<16)|5;
        metadata[5]=metadata[6]=metadata[7]=-1;
        glNamedBufferData(buffers[1],metadata,GL_DYNAMIC_DRAW);
        for(int i:new int[]{2,4})glNamedBufferData(buffers[i],new int[10],GL_DYNAMIC_DRAW);
        for(int i:new int[]{3,6})glNamedBufferData(buffers[i],new int[1],GL_DYNAMIC_DRAW);
        for(int i:new int[]{0,1,2,3,4,6})glBindBufferBase(GL_SHADER_STORAGE_BUFFER,i,buffers[i]);
        shader.bind();glUniform4f(0,0,0,0,128);glUniform3i(1,0,0,0);glDispatchCompute(4,1,1);
        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
        int[] count=new int[1];glGetNamedBufferSubData(buffers[3],0,count);if(count[0]!=1)throw new AssertionError("Capacity/empty guard");
        glGetNamedBufferSubData(buffers[6],0,count);if(count[0]!=1)throw new AssertionError("Ordinary partition");
        int[] command=new int[5],ordinary=new int[5];glGetNamedBufferSubData(buffers[2],0,command);glGetNamedBufferSubData(buffers[4],0,ordinary);
        if(!java.util.Arrays.equals(command,new int[]{7*65535*6,1,0,105*4,0})||!java.util.Arrays.equals(command,ordinary))throw new AssertionError(java.util.Arrays.toString(command));
        for(int buffer:buffers)glDeleteBuffers(buffer);shader.free();
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("SHADOW_COMMAND_PASS overflow list clamp, empty section skip, seven full face groups, transparent offset and ordinary partition");
    }
}
