import me.cortex.voxy.common.config.NoxyRenderConfig;
import java.nio.file.*;
import java.util.*;
import me.cortex.voxy.client.core.RenderProperties;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.opengl.GL46C.*;

/** Compares every mip from the native raster Hi-Z, including resize and reverse depth. */
public class HiZCheck {
    static void enabled(boolean b){me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.streamlineHiZBarriers = b;}
    static int source(int width,int height,boolean reverse){
        int tex=glCreateTextures(GL_TEXTURE_2D);glTextureStorage2D(tex,1,GL_DEPTH_COMPONENT32F,width,height);
        var data=MemoryUtil.memAllocFloat(width*height);
        for(int y=0;y<height;y++)for(int x=0;x<width;x++){
            float depth=((x*31+y*17)%997)/997f;if((x+y)%71==0)depth=1;data.put(y*width+x,reverse?1-depth:depth);
        }
        glTextureSubImage2D(tex,0,0,0,width,height,GL_DEPTH_COMPONENT,GL_FLOAT,data);MemoryUtil.memFree(data);return tex;
    }
    static List<int[]> read(int texture,int width,int height){
        width=Integer.highestOneBit(width);height=Integer.highestOneBit(height);
        int levels=Math.max(1,32-Integer.numberOfLeadingZeros(Math.max(width,height)-1));var all=new ArrayList<int[]>();
        for(int i=0;i<levels;i++){
            int n=Math.max(width>>i,1)*Math.max(height>>i,1);var data=MemoryUtil.memAllocFloat(n);
            glGetTextureImage(texture,i,GL_DEPTH_COMPONENT,GL_FLOAT,data);var bits=new int[n];
            for(int j=0;j<n;j++)bits[j]=Float.floatToRawIntBits(data.get(j));MemoryUtil.memFree(data);all.add(bits);
        }return all;
    }
    public static void main(String[] args)throws Exception {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(32,32,"Offline Hi-Z",0,0);if(window==0)throw new AssertionError("GL context");GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();
        System.out.println(glGetString(GL_RENDERER)+" / "+glGetString(GL_VERSION));
        var type = me.cortex.voxy.client.core.rendering.util.HiZBuffer.class;var build=type.getMethod("buildMipChain",int.class,int.class,int.class);var get=type.getMethod("getHizTextureId");
        int cases=0;
        for(int format:new int[]{GL_DEPTH24_STENCIL8,GL_DEPTH_COMPONENT32F})for(boolean reverse:new boolean[]{false,true}){
            Object baseline=type.getConstructor(RenderProperties.class,int.class).newInstance(new RenderProperties(true,reverse,false),format);
            Object optimized=type.getConstructor(RenderProperties.class,int.class).newInstance(new RenderProperties(true,reverse,false),format);
            for(var size:new int[][]{{1,1},{1,8},{8,1},{16,16},{17,9},{256,128},{1920,1080},{2560,1440},{16,16},{1,1}}){
                int src=source(size[0],size[1],reverse);enabled(false);build.invoke(baseline,src,size[0],size[1]);var before=read((int)get.invoke(baseline),size[0],size[1]);
                enabled(true);build.invoke(optimized,src,size[0],size[1]);var after=read((int)get.invoke(optimized),size[0],size[1]);
                for(int i=0;i<before.size();i++)if(!Arrays.equals(before.get(i),after.get(i)))throw new AssertionError("Mip differs "+i);
                if(!type.getMethod("getPackedLevels").invoke(baseline).equals(type.getMethod("getPackedLevels").invoke(optimized)))throw new AssertionError("Packed size");
                glDeleteTextures(src);cases++;
            }
            type.getMethod("free").invoke(baseline);type.getMethod("free").invoke(optimized);
        }
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");
        GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("HIZ_PASS D24S8/D32F all mip bits, packed sizes, resize/free, forward/reverse cases="+cases);
    }
}
