import com.google.common.collect.ImmutableList;
import me.cortex.voxy.client.compat.sr.FullDepth;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import net.irisshaders.iris.helpers.StringPair;
import net.irisshaders.iris.shaderpack.include.*;
import net.irisshaders.iris.shaderpack.option.ShaderPackOptions;
import org.joml.*;
import org.lwjgl.opengl.GL;

import java.nio.file.*;
import java.util.*;
import java.lang.Math;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL46.*;

/** Actual Photon SR output and Noxy adoption hook, near/LOD/sky, with fixed inputs. */
public class SrPhotonDepthCheck {
    public static void main(String[] args) throws Exception {
        net.minecraftforge.fml.loading.FMLPaths.loadAbsolutePaths(Path.of("photon-game").toAbsolutePath());
        var platform = me.cortex.voxy.commonImpl.VoxyCommon.class.getDeclaredField("PLATFORM_UTIL");
        platform.setAccessible(true);
        var originalPlatform = platform.get(null);
        var platformType = me.cortex.voxy.common.platform.PlatformUtil.class;
        platform.set(null, java.lang.reflect.Proxy.newProxyInstance(platformType.getClassLoader(), new Class<?>[]{platformType},
                (proxy, method, values) -> method.getName().equals("isModLoaded") ? values[0].equals("oculus") : method.invoke(originalPlatform, values)));
        var available = FullDepth.class.getDeclaredField("available"); available.setAccessible(true); available.setBoolean(null, true);
        SrIntegrationCheck.setActivePack(true);
        var irisConfig = net.irisshaders.iris.Iris.class.getDeclaredField("irisConfig"); irisConfig.setAccessible(true);
        irisConfig.set(null, new net.irisshaders.iris.config.IrisConfig(Path.of("unused-test-config.properties")));
        if (!glfwInit()) throw new AssertionError("GLFW"); glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4); glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 6);
        glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_COMPAT_PROFILE);
        long window = glfwCreateWindow(193,109,"Noxy SR depth",0,0); if (window==0) throw new AssertionError("GL context");
        glfwMakeContextCurrent(window); GL.createCapabilities(); com.mojang.blaze3d.systems.RenderSystem.initRenderThread();
        var graph = new IncludeGraph(Path.of(args[0]).resolve("shaders"), ImmutableList.of(
                AbsolutePackPath.fromAbsolutePath("/world0/composite3.vsh"), AbsolutePackPath.fromAbsolutePath("/world0/composite3.fsh"),
                AbsolutePackPath.fromAbsolutePath("/world-1/composite3.vsh"), AbsolutePackPath.fromAbsolutePath("/world-1/composite3.fsh"),
                AbsolutePackPath.fromAbsolutePath("/world1/composite3.vsh"), AbsolutePackPath.fromAbsolutePath("/world1/composite3.fsh")));
        if (!graph.getFailures().isEmpty()) throw new AssertionError(graph.getFailures());
        var includes = new IncludeProcessor(new ShaderPackOptions(graph, Map.of("LOD_SHADOW","false")).getIncludes());
        var hookType = Class.forName("me.cortex.voxy.client.mixin.sr.MixinDepthUniform");
        var hook = hookType.getDeclaredMethods()[0]; hook.setAccessible(true); var hookInstance = hookType.getConstructor().newInstance();
        var programConstructor = net.irisshaders.iris.gl.program.Program.class.getDeclaredConstructors()[0]; programConstructor.setAccessible(true);
        int depth = SrColorHistoryCheck.filled(GL_R32F,193,109,GL_RED,1), lodDepth = SrColorHistoryCheck.filled(GL_R32F,193,109,GL_RED,1);
        int motion = SrColorHistoryCheck.filled(GL_RG32F,193,109,GL_RG,0,0), output = SrColorHistoryCheck.filled(GL_R32F,193,109,GL_RED,0);
        int fbo = SrColorHistoryCheck.target(motion,output); glBindFramebuffer(GL_FRAMEBUFFER,fbo);
        int samples = 0, links = 0; double maximum = 0; var referenceMotion = new ArrayList<float[]>();
        for (String mode : List.of("base","native","legacy","other-algorithm")) {
            SrIntegrationCheck.setCurrentPipeline(null);
            var values = new LinkedHashMap<String,String>();
            for (var value : SrColorHistoryCheck.environment(true)) values.put(value.key(),value.value());
            values.put("VOXY","1"); values.put("NOXY","1"); values.put("NOXY_WORLD_POSITION","1");
            values.put("SR_ALGO_DLSS","1"); values.put("SR_USING_ALGO",mode.equals("other-algorithm")?"2":"1");
            if (mode.equals("legacy")) values.put("VOXYSR_FULL_DEPTH","1");
            else if (!mode.equals("base")) values.put("NOXY_SR_FULL_DEPTH","1");
            var env = values.entrySet().stream().map(e -> new StringPair(e.getKey(),e.getValue())).collect(ImmutableList.toImmutableList());
            boolean full = mode.equals("native") || mode.equals("legacy"); int program = 0;
            for (String dimension : List.of("world0","world-1","world1")) {
                String fragment = SuperResolutionCheck.source(includes,"/"+dimension+"/composite3.fsh",env);
                int linked = SuperResolutionCheck.link(SuperResolutionCheck.source(includes,"/"+dimension+"/composite3.vsh",env),fragment); links++;
                if (dimension.equals("world0")) program = linked; else glDeleteProgram(linked);
            }
            Object irisProgram = programConstructor.newInstance(program,null,null,null);
            var callback = new org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<>("build",false,irisProgram);
            if (full) {
                NoxyRenderConfig.CONFIG.fullDistanceDepth = false;
                hook.invoke(hookInstance, callback);
                if (FullDepth.active()) throw new AssertionError("Disabled setting still adopted depth");
            }
            NoxyRenderConfig.CONFIG.fullDistanceDepth = true;
            var pipeline = FullDepth.trackCompilation(() -> {
                try {
                    hook.invoke(hookInstance, callback);
                    return (net.irisshaders.iris.pipeline.IrisRenderingPipeline) SrIntegrationCheck.unsafe()
                            .allocateInstance(net.irisshaders.iris.pipeline.IrisRenderingPipeline.class);
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
            });
            SrIntegrationCheck.setCurrentPipeline(pipeline);
            if (FullDepth.active()!=full) throw new AssertionError("Wrong adoption " + mode);
            if (full && glGetUniformf(program,glGetUniformLocation(program,"vxSrDepthNear"))!=.05f) throw new AssertionError("Near uniform not registered");
            int caseIndex = 0;
            for (float scale : new float[]{1,.75f,2f/3f,.5f}) for (float jitter : new float[]{0,.37f}) {
                int rw=(int)(193*scale),rh=(int)(109*scale),x=rw/2,y=rh/2;
                var projection = new Matrix4f().perspective(1,193f/109,.05f,1024).translate(.02f,-.01f,.03f).rotateX(.02f);
                var lodProjection = new Matrix4f().perspective(1,193f/109,16,32768);
                SuperResolutionCheck.sceneUniforms(program,projection,new Matrix4f(),193,109,rw,rh,jitter,-jitter);
                for (String name : List.of("gbufferPreviousProjection")) SuperResolutionCheck.matrix(program,name,projection.get(new float[16]));
                SuperResolutionCheck.matrix(program,"gbufferPreviousModelView",new Matrix4f().get(new float[16]));
                SuperResolutionCheck.matrix(program,"vxProj",lodProjection.get(new float[16]));
                SuperResolutionCheck.matrix(program,"vxProjPrev",lodProjection.get(new float[16]));
                SuperResolutionCheck.matrix(program,"vxProjInv",new Matrix4f(lodProjection).invert().get(new float[16]));
                SuperResolutionCheck.matrix(program,"vx_lod_scene_from_clip",new Matrix4f(lodProjection).invert().get(new float[16]));
                glUniform3f(glGetUniformLocation(program,"cameraPosition"),0,0,0); glUniform3f(glGetUniformLocation(program,"previousCameraPosition"),0,0,0);
                SrColorHistoryCheck.bind(program,"depthtex0",0,depth); SrColorHistoryCheck.bind(program,"vxDepthTexTrans",1,lodDepth);
                // Production vertex code scales the quad into the render region of the output viewport.
                glViewport(0,0,193,109);
                for (float distance : new float[]{4,512,2048,16384,Float.POSITIVE_INFINITY}) {
                    boolean sky = Float.isInfinite(distance), lod = distance>=512 && !sky;
                    var p = lod ? lodProjection : projection;
                    float d = 1;
                    if (!sky) { var clip=p.transform(new Vector4f(0,0,-distance,1)); d=clip.z/clip.w*.5f+.5f; }
                    glClearTexImage(depth,0,GL_RED,GL_FLOAT,new float[]{lod?1:d}); glClearTexImage(lodDepth,0,GL_RED,GL_FLOAT,new float[]{lod?d:1});
                    SuperResolutionCheck.quad(); float[] actual=new float[1],mv=new float[2];
                    glReadBuffer(GL_COLOR_ATTACHMENT1); glReadPixels(x,y,1,1,GL_RED,GL_FLOAT,actual);
                    glReadBuffer(GL_COLOR_ATTACHMENT0); glReadPixels(x,y,1,1,GL_RG,GL_FLOAT,mv);
                    if (mode.equals("base")) referenceMotion.add(mv); else if (!Arrays.equals(mv,referenceMotion.get(caseIndex))) throw new AssertionError("Depth changed motion " + mode);
                    double expected;
                    if (sky) expected=full?0:1;
                    else {
                        var position=new Matrix4f(p).invert().transform(new Vector4f(2*(x+.5f-jitter)/rw-1,2*(y+.5f+jitter)/rh-1,2*d-1,1)); position.div(position.w);
                        var clip=projection.transform(position);
                        expected=full?.05/clip.w:lod?Math.min(clip.z/clip.w*.5+.5,Float.intBitsToFloat(0x3f7fffff)):d;
                    }
                    double error=Math.abs(actual[0]-expected); maximum=Math.max(maximum,error);
                    if (error>Math.max(2e-6,Math.abs(expected)*.002)) {
                        float[] source = new float[193*109]; glGetTextureImage(depth,0,GL_RED,GL_FLOAT,source);
                        throw new AssertionError("Depth " + mode + " scale=" + scale + " distance=" + distance + " expected=" + expected + " actual=" + actual[0] + " texture=" + source[y*193+x] + " uniform=" + glGetUniformi(program,glGetUniformLocation(program,"depthtex0")) + " attachment=" + glGetFragDataLocation(program,"sr_depth") + " error=" + glGetError());
                    }
                    samples++; caseIndex++;
                }
            }
            glDeleteProgram(program);
            FullDepth.clear(pipeline);
        }
        glDeleteTextures(new int[]{depth,lodDepth,motion,output}); glDeleteFramebuffers(fbo);
        if (glGetError()!=GL_NO_ERROR) throw new AssertionError("GL error"); glfwDestroyWindow(window); glfwTerminate();
        System.out.printf(Locale.ROOT,"SR_PHOTON_DEPTH_PASS links=%d samples=%d native/legacy/base/non-DLSS, shadows off, odd sizes, 4 scales, jitter, bob, near/16384 LOD/sky, motion identical, max error=%.9g%n",links,samples,maximum);
    }
}
