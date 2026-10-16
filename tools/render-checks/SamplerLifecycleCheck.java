import com.google.gson.Gson;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.IntSupplier;
import me.cortex.voxy.client.iris.*;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.gl.sampler.*;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL46C.*;
import sun.misc.Unsafe;

/** Real GL sampler lifetime: unused uniforms, multiple programs, rejection and rebuild. */
public class SamplerLifecycleCheck {
    static final Unsafe U;
    static {try {var f=Unsafe.class.getDeclaredField("theUnsafe");f.setAccessible(true);U=(Unsafe)f.get(null);}catch(Exception e){throw new ExceptionInInitializerError(e);}}
    static Field field(Class<?> c,String name)throws Exception {var f=c.getDeclaredField(name);f.setAccessible(true);return f;}
    public static class Pipeline extends IrisRenderingPipeline implements IGetVoxyPatchData,IGetIrisVoxyPipelineData {
        IrisShaderPatch patch;VoxySamplers samplers;
        Pipeline(){super(null);}
        public IrisShaderPatch voxy$getPatchData(){return patch;}
        public IrisVoxyRenderPipelineData voxy$getPipelineData(){return null;}
        public VoxySamplers voxy$getSamplers(){return samplers;}
    }
    public static void main(String[] args)throws Exception {
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(32,32,"Sampler lifecycle",0,0);if(window==0)throw new AssertionError("context");
        GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();com.mojang.blaze3d.systems.RenderSystem.initRenderThread();
        var patch=(IrisShaderPatch)U.allocateInstance(IrisShaderPatch.class);
        var optionsType=Class.forName(IrisShaderPatch.class.getName()+"$PatchGson");
        field(IrisShaderPatch.class,"patchData").set(patch,new Gson().fromJson("{\"lodShadowResolution\":1024}",optionsType));
        var pipeline=(Pipeline)U.allocateInstance(Pipeline.class);pipeline.patch=patch;
        for(boolean accepts:new boolean[]{false,true}) {
            pipeline.samplers=new VoxySamplers();var captured=new HashMap<String,GlSampler>();boolean[] uniforms={false};int[] objectFallback={0};
            var holder=(SamplerHolder)Proxy.newProxyInstance(SamplerHolder.class.getClassLoader(),new Class[]{SamplerHolder.class},(proxy,method,values)->{
                if(method.getName().equals("hasSampler"))return uniforms[0];
                if(method.getName().equals("addDynamicSampler")) {
                    String name=((String[])values[values.length-1])[0];GlSampler sampler=(GlSampler)values[2];
                    var previous=captured.put(name,sampler);if(previous!=null&&previous!=sampler)throw new AssertionError("Per-program sampler allocation");
                    int texture=((IntSupplier)values[1]).getAsInt();
                    if(name.startsWith("vxObject")) {
                        if(!glIsTexture(texture))throw new AssertionError("Missing object fallback");
                        if(objectFallback[0]!=0&&objectFallback[0]!=texture)throw new AssertionError("Per-program object fallback allocation");
                        objectFallback[0]=texture;
                        float[] pixel=new float[4];glGetTextureImage(texture,0,GL_RGBA,GL_FLOAT,pixel);
                        for(float component:pixel)if(component!=0)throw new AssertionError("Object fallback contains coverage");
                    } else if(texture!=0)throw new AssertionError("Pre-render texture");
                    return accepts;
                }
                throw new AssertionError(method);
            });
            pipeline.samplers.addSamplers(pipeline,holder);
            if(!captured.isEmpty()||field(VoxySamplers.class,"shadowSampler").get(pipeline.samplers)!=null||field(VoxySamplers.class,"shadowCompareSampler").get(pipeline.samplers)!=null||field(VoxySamplers.class,"depthSampler").get(pipeline.samplers)!=null)throw new AssertionError("Unused uniforms allocated samplers");
            uniforms[0]=true;for(int program=0;program<20;program++)pipeline.samplers.addSamplers(pipeline,holder);
            var unique=new HashSet<>(captured.values());if(captured.size()!=10||unique.size()!=3)throw new AssertionError("Expected three shared sampler states");
            for(var entry:captured.entrySet()) {
                boolean compare=entry.getKey().endsWith("_compare");int id=entry.getValue().getId();
                if(glGetSamplerParameteri(id,GL_TEXTURE_COMPARE_MODE)!=(compare?GL_COMPARE_REF_TO_TEXTURE:GL_NONE))throw new AssertionError("Comparison mode");
                if(compare&&(glGetSamplerParameteri(id,GL_TEXTURE_COMPARE_FUNC)!=GL_LEQUAL||glGetSamplerParameteri(id,GL_TEXTURE_MIN_FILTER)!=GL_LINEAR||glGetSamplerParameteri(id,GL_TEXTURE_WRAP_S)!=GL_CLAMP_TO_EDGE))throw new AssertionError("PCF state");
            }
            int[] ids=unique.stream().mapToInt(GlSampler::getId).toArray();for(int id:ids)if(!glIsSampler(id))throw new AssertionError("Missing sampler");
            pipeline.samplers.free();for(int id:ids)if(glIsSampler(id))throw new AssertionError("Sampler leaked on destroy");
            if(glIsTexture(objectFallback[0]))throw new AssertionError("Object fallback leaked on destroy");
        }
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("SAMPLER_LIFECYCLE_PASS unused=0, 20 programs share 3 states, PCF modes, accepted/rejected samplers released, rebuilt owner independent");
    }
}
