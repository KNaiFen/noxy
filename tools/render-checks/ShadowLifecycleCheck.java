import me.cortex.voxy.client.core.rendering.shadow.*;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import java.util.*;
import java.nio.file.*;
import me.cortex.voxy.client.core.gl.*;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL46C.*;

/** Allocates/releases the real shadow renderer on a hidden GL context, with timer queries on/off. */
public class ShadowLifecycleCheck {
    static java.lang.reflect.Field field(Class<?> type,String name)throws Exception {
        var field=type.getDeclaredField(name);field.setAccessible(true);return field;
    }
    public static void main(String[] args)throws Exception {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long w=GLFW.glfwCreateWindow(32,32,"Offline shadows",0,0);if(w==0)throw new AssertionError("GL context");GLFW.glfwMakeContextCurrent(w);GL.createCapabilities();
        var options=new ShadowOptions();
        options.lodShadowResolution=32;options.lodShadowNearResolution=16;options.lodShadowDistance=256;
        // Initialize the shared VAO/upload stream before measuring renderer-owned resources.
        int shared=GlVertexArray.STATIC_VAO;me.cortex.voxy.client.core.rendering.util.UploadStream.INSTANCE.commit();
        for(boolean timing:new boolean[]{false,true}){
            NoxyRenderConfig.CONFIG.shadowGpuTiming=timing;
            int buffers=GlBuffer.getCount();long bytes=GlBuffer.getTotalSize();int textures=GlTexture.getCount();
            for (String shader : List.of("commands.comp", "depth.frag")) {
                var path = Path.of("assets/voxy/shaders/shadow", shader);
                Files.createDirectories(path.getParent());
                Files.writeString(path, "invalid shader syntax\n");
                try {
                    new LodShadowRenderer(options,me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature.OFF);
                    throw new AssertionError("Invalid shadow shader accepted: " + shader);
                } catch (RuntimeException expected) {
                    if (!expected.getMessage().contains("Shader")) throw expected;
                } finally {
                    Files.delete(path);
                    Files.deleteIfExists(Path.of("SHADER_DUMP.txt"));
                }
                if (GlBuffer.getCount()!=buffers||GlBuffer.getTotalSize()!=bytes||GlTexture.getCount()!=textures)
                    throw new AssertionError("Shadow constructor leaked after " + shader);
            }
            var renderer=new LodShadowRenderer(options,me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature.OFF);var field=LodShadowRenderer.class.getDeclaredField("timerQueries");field.setAccessible(true);var queries=(int[])field.get(renderer);
            if(queries.length!=(timing?4:0))throw new AssertionError("Timer allocation");
            var debug=new ArrayList<String>();renderer.addDebug(debug);if(debug.getFirst().contains("ms update")!=timing)throw new AssertionError("Timer diagnostic");
            int[] previous={renderer.getTexture(0),renderer.getTexture(1),renderer.getTexture(2)};
            for(int tex:previous) {
                var depth=org.lwjgl.system.MemoryUtil.memAllocFloat(32*32);
                glGetTextureImage(tex,0,GL_DEPTH_COMPONENT,GL_FLOAT,depth);
                int size=glGetTextureLevelParameteri(tex,0,GL_TEXTURE_WIDTH);
                for(int p=0;p<size*size;p++)if(depth.get(p)!=1f)throw new AssertionError("Uninitialized shadow depth");
                org.lwjgl.system.MemoryUtil.memFree(depth);
            }
            Object[] cascades=(Object[])field(LodShadowRenderer.class,"cascades").get(renderer);
            Object supplement=field(LodShadowRenderer.class,"supplemental").get(renderer);
            for(int generation=1;generation<=65;generation++) {
                field(LodShadowRenderer.class,"pendingHistoryReset").setBoolean(renderer,generation==1);
                // Far may finish a frame before near. Repeated publish calls must keep the
                // complete old texture/parameter generation and preserve the queued reset.
                field(cascades[0].getClass(),"pending").setBoolean(cascades[0],true);
                ((org.joml.Vector3f)field(cascades[0].getClass(),"parameters").get(cascades[0])).set(generation,256,512);
                for(int boundary=0;boundary<2;boundary++) {
                    renderer.publish();
                    if(renderer.getGeneration()!=((generation-1)&63)||renderer.getParameters().x!=(generation==1?0:generation-1))
                        throw new AssertionError("Partial generation published");
                    for(int i=0;i<3;i++)if(renderer.getTexture(i)!=previous[i])throw new AssertionError("Partial texture published");
                    if(field(LodShadowRenderer.class,"pendingHistoryReset").getBoolean(renderer)!=(generation==1))
                        throw new AssertionError("Partial update consumed history reset");
                }
                for(Object cascade:cascades) {
                    field(cascade.getClass(),"pending").setBoolean(cascade,true);
                    ((org.joml.Vector3f)field(cascade.getClass(),"parameters").get(cascade)).set(generation,256,512);
                }
                field(supplement.getClass(),"pending").setBoolean(supplement,true);
                field(LodShadowRenderer.class,"cameraValid").setBoolean(renderer,true);
                for(int i=0;i<3;i++)if(renderer.getTexture(i)!=previous[i])throw new AssertionError("Published before frame boundary");
                renderer.publish();
                if(renderer.getGeneration()!=(generation&63)||renderer.getParameters().x!=generation)throw new AssertionError("Generation/params");
                if(renderer.isHistoryValid()!=(generation!=1))throw new AssertionError("History reset");
                if(field(LodShadowRenderer.class,"pendingHistoryReset").getBoolean(renderer))throw new AssertionError("Published reset not consumed");
                for(int i=0;i<3;i++) {
                    int next=renderer.getTexture(i);if(next==previous[i])throw new AssertionError("Cascade did not swap");previous[i]=next;
                }
                renderer.publish();
                for(int i=0;i<3;i++)if(renderer.getTexture(i)!=previous[i])throw new AssertionError("Skipped update swapped maps");
            }
            // Resource/sky cancellation discards unfinished writes without swapping the
            // published maps, and the next complete generation must reset history.
            field(cascades[0].getClass(),"pending").setBoolean(cascades[0],true);
            var cancel=LodShadowRenderer.class.getDeclaredMethod("cancelRefresh");cancel.setAccessible(true);cancel.invoke(renderer);
            renderer.publish();
            if(renderer.getGeneration()!=(65&63)||!field(LodShadowRenderer.class,"pendingHistoryReset").getBoolean(renderer))throw new AssertionError("Cancellation history");
            for(int i=0;i<3;i++)if(renderer.getTexture(i)!=previous[i])throw new AssertionError("Cancelled texture published");
            for(int q:queries){glBeginQuery(GL_TIME_ELAPSED,q);glEndQuery(GL_TIME_ELAPSED);}
            renderer.free();for(int q:queries)if(glIsQuery(q))throw new AssertionError("Query leak");
            if(GlBuffer.getCount()!=buffers||GlBuffer.getTotalSize()!=bytes||GlTexture.getCount()!=textures)throw new AssertionError("Shadow resource leak");
        }
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");GLFW.glfwDestroyWindow(w);GLFW.glfwTerminate();
        System.out.println("SHADOW_LIFECYCLE_PASS timer on/off, initialized depth, 65 partial/complete publish cycles, generation wrap/history reset, cancellation, skipped update, resource release");
    }
}
