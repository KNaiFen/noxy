import me.cortex.voxy.common.config.NoxyRenderConfig;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICViewport;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import org.joml.*;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import sun.misc.Unsafe;
import static org.lwjgl.opengl.GL46C.*;

/** Executes the native private upload with real mapped staging and destination buffers. */
public class SceneUniformCheck {
    static final Unsafe U;
    static {try{var f=Unsafe.class.getDeclaredField("theUnsafe");f.setAccessible(true);U=(Unsafe)f.get(null);}catch(ReflectiveOperationException e){throw new ExceptionInInitializerError(e);}}
    static Field field(Class<?> c,String n)throws Exception {var f=c.getDeclaredField(n);f.setAccessible(true);return f;}
    static MDICViewport viewport()throws Exception {
        var v=(MDICViewport)U.allocateInstance(MDICViewport.class);
        Class<?> c=MDICViewport.class.getSuperclass();
        field(c,"MVP").set(v,new Matrix4f().rotateY(.3f));field(c,"section").set(v,new Vector3i(3,-2,7));
        field(c,"innerTranslation").set(v,new Vector3f(1.25f,3.5f,8));v.frameId=12;return v;
    }
    static int uploads()throws Exception {return ((Collection<?>)field(UploadStream.class,"committedAllocations").get(UploadStream.INSTANCE)).size();}
    public static void main(String[] args)throws Exception {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long w=GLFW.glfwCreateWindow(32,32,"Offline uniforms",0,0);if(w==0)throw new AssertionError("GL context");GLFW.glfwMakeContextCurrent(w);GL.createCapabilities();
        var type = me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICSectionRenderer.class;Object renderer=U.allocateInstance(type);var buffer=new GlBuffer(1024);
        field(type,"uniform").set(renderer,buffer);
        for(var f:type.getDeclaredFields())if(f.getName().startsWith("uniform")){f.setAccessible(true);if(f.getType()==Matrix4f.class)f.set(renderer,new Matrix4f());if(f.getType()==Vector3i.class)f.set(renderer,new Vector3i());if(f.getType()==Vector3f.class)f.set(renderer,new Vector3f());}
        var upload=type.getDeclaredMethod("uploadUniformBuffer",MDICViewport.class);upload.setAccessible(true);
        var v=viewport();me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.reuseSceneUniform = true;
        buffer.fill(0xCDCDCDCD);
        var initial=MemoryUtil.memAlloc(1024);glGetNamedBufferSubData(buffer.id,0,initial);
        int start=uploads();upload.invoke(renderer,v);upload.invoke(renderer,v);
        if(uploads()-start!=1)throw new AssertionError("Duplicate upload");
        var actual=MemoryUtil.memAlloc(1024);glGetNamedBufferSubData(buffer.id,0,actual);
        var expected=MemoryUtil.memAlloc(96);long ptr=MemoryUtil.memAddress(expected);
        new Matrix4f(v.MVP).translate(-v.innerTranslation.x,-v.innerTranslation.y,-v.innerTranslation.z).getToAddress(ptr);
        v.section.getToAddress(ptr+64);MemoryUtil.memPutInt(ptr+76,v.frameId);v.innerTranslation.getToAddress(ptr+80);
        for(int i=0;i<92;i++)if(actual.get(i)!=expected.get(i))throw new AssertionError("Uniform byte "+i);
        for(int i=96;i<1024;i++)if(actual.get(i)!=initial.get(i))throw new AssertionError("Copied unused byte "+i+" value="+actual.get(i)+" before="+initial.get(i));
        v.frameId++;upload.invoke(renderer,v);v.MVP.rotateX(.1f);upload.invoke(renderer,v);v.section.x++;upload.invoke(renderer,v);
        v.innerTranslation.z++;upload.invoke(renderer,v);upload.invoke(renderer,viewport());
        if(uploads()-start!=6)throw new AssertionError("Changed inputs skipped");
        v.frameId=-1;upload.invoke(renderer,v);upload.invoke(renderer,v);
        if(v.frameId!=Integer.MAX_VALUE||uploads()-start!=7)throw new AssertionError("Negative frame normalization");
        me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.reuseSceneUniform = false;
        upload.invoke(renderer,v);upload.invoke(renderer,v);if(uploads()-start!=9)throw new AssertionError("Disabled path");
        MemoryUtil.memFree(initial);MemoryUtil.memFree(actual);MemoryUtil.memFree(expected);buffer.free();
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");GLFW.glfwDestroyWindow(w);GLFW.glfwTerminate();
        System.out.println("SCENE_UNIFORM_PASS bytes0..91 identical, bytes96..1023 untouched, duplicate skipped, frame/matrix/section/translation/viewport changes uploaded, normalized frame, disabled path");
    }
}
