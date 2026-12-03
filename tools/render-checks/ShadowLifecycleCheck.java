import me.cortex.voxy.client.core.rendering.shadow.*;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import java.util.*;
import java.nio.file.*;
import me.cortex.voxy.client.core.gl.*;
import me.cortex.voxy.client.core.model.ModelStore;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.objects.DistantObjectRenderer;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature;
import org.joml.Matrix3f;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3d;
import org.joml.Vector3f;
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
                    new LodShadowRenderer(options,WorldCurvature.OFF);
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
            var curvature = timing ? new WorldCurvature(1, true, 1024, 64) : WorldCurvature.OFF;
            var renderer = new LodShadowRenderer(options, curvature);
            var queries = (int[])field(LodShadowRenderer.class,"timerQueries").get(renderer);
            if(queries.length!=(timing?8:0))throw new AssertionError("Timer allocation");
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
            if (timing) checkTimersAndAlignment(renderer, queries, cascades, curvature);
            renderer.free();for(int q:queries)if(glIsQuery(q))throw new AssertionError("Query leak");
            if(GlBuffer.getCount()!=buffers||GlBuffer.getTotalSize()!=bytes||GlTexture.getCount()!=textures)throw new AssertionError("Shadow resource leak");
        }
        checkNormalMatrices();
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");GLFW.glfwDestroyWindow(w);GLFW.glfwTerminate();
        System.out.println("SHADOW_LIFECYCLE_PASS nested elapsed/timestamps, exceptional stages, curved texel alignment, normal matrices, initialized depth, 65 publish cycles, history reset, cancellation, resource release");
    }

    private static void checkTimersAndAlignment(LodShadowRenderer renderer, int[] queries, Object[] cascades,
                                                WorldCurvature curvature) throws Exception {
        var type = LodShadowRenderer.class;
        var viewport = (LodShadowRenderer.ShadowViewport)field(type, "viewport").get(renderer);
        viewport.setCamera(5643.25, 75.5, -951.5);
        float distance = 800, nearRadius = 380, halfHeight = 192, centerY = 55;
        field(type, "refreshDistance").setFloat(renderer, distance);
        field(type, "refreshNearRadius").setFloat(renderer, nearRadius);
        field(type, "refreshHalfHeight").setFloat(renderer, halfHeight);
        field(type, "refreshCenterY").setFloat(renderer, centerY);
        var light = ((Matrix4f)field(type, "refreshLightView").get(renderer)).rotateZ(0.63f).rotateX(0.47f);
        var lightOrigin = new Matrix4d(light).transformPosition(new Vector3d(viewport.cameraX, viewport.cameraY, viewport.cameraZ));
        var renderStage = type.getDeclaredMethod("renderStage", int.class, HierarchicalOcclusionTraverser.class,
                BasicSectionGeometryData.class, ModelStore.class);
        renderStage.setAccessible(true);
        var pending = (boolean[])field(type, "timerPending").get(renderer);
        var slots = (int[])field(type, "timerIndex").get(renderer);
        var millis = (double[])field(type, "stageMillis").get(renderer);
        int outer = glGenQueries();
        glBeginQuery(GL_TIME_ELAPSED, outer);
        for (int stage = 0; stage < 2; stage++) {
            double previous = 0;
            for (int pass = 0; pass < 3; pass++) {
                try {
                    // Stop at traversal: cascade setup has run, and the timer must still close on failure.
                    renderStage.invoke(renderer, stage, null, null, null);
                    throw new AssertionError("Expected traversal failure");
                } catch (java.lang.reflect.InvocationTargetException failure) {
                    if (!(failure.getCause() instanceof NullPointerException npe)
                            || !npe.getMessage().contains("doTraversal")) throw failure;
                }
                if (glGetError() != GL_NO_ERROR || glGetQueryi(GL_TIME_ELAPSED, GL_CURRENT_QUERY) != outer)
                    throw new AssertionError("Shadow timer interfered with outer query");
                int slot = stage * 2 + (pass & 1);
                if (slots[stage] != ((pass + 1) & 1) || !pending[slot])
                    throw new AssertionError("Exceptional shadow stage did not commit its timer pair");
                glFinish();
                long start = glGetQueryObjectui64(queries[slot * 2], GL_QUERY_RESULT);
                long end = glGetQueryObjectui64(queries[slot * 2 + 1], GL_QUERY_RESULT);
                if (end < start) throw new AssertionError("Negative shadow elapsed time");
                if (pass == 0) previous = (end - start) * 1e-6;
                if (pass == 2 && millis[stage] != previous) throw new AssertionError("Shadow timer did not read previous slot");
            }
            var cascade = cascades[stage];
            var matrix = (Matrix4f)field(cascade.getClass(), "matrix").get(cascade);
            int resolution = stage == 0 ? 32 : 16;
            float radius = stage == 0 ? distance : nearRadius;
            float extent = (float)Math.hypot(radius, halfHeight) + (stage == 0 ? 32 : 16);
            float drop = (radius - curvature.protectedRadiusBlocks()) * (radius - curvature.protectedRadiusBlocks()) * curvature.inverseTwoRadius();
            float extentX = extent + drop * Math.abs(light.m10()), extentY = extent + drop * Math.abs(light.m11());
            float texelX = 2 * extentX / resolution, texelY = 2 * extentY / resolution;
            if (Math.abs(extentX * viewport.projection.m00() - 1) > 1e-6f
                    || Math.abs(extentY * viewport.projection.m11() - 1) > 1e-6f)
                throw new AssertionError("Projection does not enclose the curved receiver");
            double expectedX = Math.rint((lightOrigin.x + light.m10() * centerY) / texelX);
            double expectedY = Math.rint((lightOrigin.y + light.m11() * centerY) / texelY);
            if (Math.abs((lightOrigin.x - matrix.m30() * extentX) / texelX - expectedX) > 1e-5
                    || Math.abs((lightOrigin.y - matrix.m31() * extentY) / texelY - expectedY) > 1e-5
                    || ((Vector3f)field(cascade.getClass(), "parameters").get(cascade)).x != Math.max(texelX, texelY))
                throw new AssertionError("Cascade " + stage + " matrix and parameters use different texel grids");
        }
        glEndQuery(GL_TIME_ELAPSED);
        if (glGetError() != GL_NO_ERROR || glGetQueryObjectui64(outer, GL_QUERY_RESULT) < 0)
            throw new AssertionError("Outer elapsed query failed");
        glDeleteQueries(outer);
    }

    private static void checkNormalMatrices() throws Exception {
        var normal = DistantObjectRenderer.class.getDeclaredMethod("safeNormalMatrix", Matrix4fc.class, Matrix3f.class);
        normal.setAccessible(true);
        var dest = new Matrix3f();
        for (var transform : List.of(new Matrix4f(), new Matrix4f().scaling(0, 1, 1),
                new Matrix4f().m00(Float.NaN), new Matrix4f().scaling(1e-39f, 1, 1))) {
            dest.scaling(2);
            if (normal.invoke(null, transform, dest) != dest || !dest.equals(new Matrix3f()))
                throw new AssertionError("Identity/degenerate normal matrix: " + transform);
        }
        normal.invoke(null, new Matrix4f().scaling(1e-8f, 2e-8f, 4e-8f), dest);
        if (!dest.isFinite() || Math.abs(dest.m00() / 1e8f - 1) > 1e-6f
                || Math.abs(dest.m11() / 5e7f - 1) > 1e-6f || Math.abs(dest.m22() / 2.5e7f - 1) > 1e-6f)
            throw new AssertionError("Finite tiny scale was discarded");
    }
}
