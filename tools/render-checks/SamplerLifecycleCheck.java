import com.google.common.collect.ImmutableSet;
import com.google.gson.Gson;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import me.cortex.voxy.client.iris.*;
import net.irisshaders.iris.gl.image.ImageHolder;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.gl.sampler.*;
import net.irisshaders.iris.gl.texture.TextureType;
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
    public static class ImageSetPipeline extends Pipeline {
        int realTex;
        @Override
        public void addGbufferOrShadowSamplers(SamplerHolder samplers, ImageHolder images,
                                               Supplier<ImmutableSet<Integer>> flipped,
                                               boolean isShadowPass, boolean hasTexture,
                                               boolean hasLightmap, boolean hasOverlay) {
            samplers.addDynamicSampler(TextureType.TEXTURE_2D, () -> this.realTex, null, "colortex4");
            samplers.addExternalSampler(0, "tex", "texture", "gtexture");
            samplers.addExternalSampler(1, "iris_overlay");
        }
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
            pipeline.samplers=new VoxySamplers();var captured=new HashMap<String,GlSampler>();boolean[] uniforms={false};int[] objectFallback={0},depthFallback={0};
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
                    } else if (name.startsWith("vxDepthTex")) {
                        if (!glIsTexture(texture) || glGetTextureLevelParameteri(texture, 0, GL_TEXTURE_WIDTH) != 1
                                || glGetTextureLevelParameteri(texture, 0, GL_TEXTURE_HEIGHT) != 1
                                || glGetTextureLevelParameteri(texture, 0, GL_TEXTURE_INTERNAL_FORMAT) != GL_DEPTH_COMPONENT32F)
                            throw new AssertionError("Expected 1x1 depth fallback");
                        if (depthFallback[0] != 0 && depthFallback[0] != texture) throw new AssertionError("Depth fallback is not shared");
                        depthFallback[0] = texture;
                        float[] pixel = new float[1];
                        glGetTextureImage(texture, 0, GL_DEPTH_COMPONENT, GL_FLOAT, pixel);
                        if (pixel[0] != 1.0f) throw new AssertionError("Depth fallback was not cleared to far");
                    } else if(texture!=0)throw new AssertionError("Pre-render shadow texture");
                    return accepts;
                }
                throw new AssertionError(method);
            });
            pipeline.samplers.addSamplers(pipeline,holder);
            if(!captured.isEmpty()||field(VoxySamplers.class,"shadowSampler").get(pipeline.samplers)!=null||field(VoxySamplers.class,"shadowCompareSampler").get(pipeline.samplers)!=null||field(VoxySamplers.class,"depthSampler").get(pipeline.samplers)!=null)throw new AssertionError("Unused uniforms allocated samplers");
            if (field(VoxySamplers.class, "emptyDepth").get(pipeline.samplers) != null) throw new AssertionError("Unused depth fallback allocated");
            uniforms[0]=true;for(int program=0;program<20;program++)pipeline.samplers.addSamplers(pipeline,holder);
            var unique=new HashSet<>(captured.values());if(captured.size()!=10||unique.size()!=3)throw new AssertionError("Expected three shared sampler states");
            for(var entry:captured.entrySet()) {
                boolean compare=entry.getKey().endsWith("_compare");int id=entry.getValue().getId();
                if(glGetSamplerParameteri(id,GL_TEXTURE_COMPARE_MODE)!=(compare?GL_COMPARE_REF_TO_TEXTURE:GL_NONE))throw new AssertionError("Comparison mode");
                if(compare&&(glGetSamplerParameteri(id,GL_TEXTURE_COMPARE_FUNC)!=GL_LEQUAL||glGetSamplerParameteri(id,GL_TEXTURE_MIN_FILTER)!=GL_LINEAR||glGetSamplerParameteri(id,GL_TEXTURE_WRAP_S)!=GL_CLAMP_TO_EDGE))throw new AssertionError("PCF state");
            }
            int[] ids=unique.stream().mapToInt(GlSampler::getId).toArray();for(int id:ids)if(!glIsSampler(id))throw new AssertionError("Missing sampler");
            checkDepthSample(depthFallback[0], captured.get("vxDepthTexOpaque").getId());
            pipeline.samplers.free();for(int id:ids)if(glIsSampler(id))throw new AssertionError("Sampler leaked on destroy");
            if(glIsTexture(objectFallback[0]))throw new AssertionError("Object fallback leaked on destroy");
            if(glIsTexture(depthFallback[0]))throw new AssertionError("Depth fallback leaked on destroy");
        }
        checkImageSetExternalAndDefaultSamplers();
        if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("SAMPLER_LIFECYCLE_PASS unused=0, 20 programs share 3 states, PCF modes, depth fallback samples 1.0, external/default samplers safe, accepted/rejected resources released");
    }

    private static void checkImageSetExternalAndDefaultSamplers() throws Exception {
        int realTex = glCreateTextures(GL_TEXTURE_2D);
        glTextureStorage2D(realTex, 1, GL_RGBA8, 1, 1);
        int staleSampler = glCreateSamplers();
        try {
            var createImageSet = IrisVoxyRenderPipelineData.class.getDeclaredMethod("createImageSet", IrisRenderingPipeline.class, IrisShaderPatch.class);
            createImageSet.setAccessible(true);
            var optionsType = Class.forName(IrisShaderPatch.class.getName() + "$PatchGson");
            var deserializerCtor = Class.forName(IrisShaderPatch.class.getName() + "$SamplerDeserializer").getDeclaredConstructor();
            deserializerCtor.setAccessible(true);
            var gson = new com.google.gson.GsonBuilder()
                    .registerTypeAdapter(it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap.class, deserializerCtor.newInstance())
                    .create();

            // 1. Verify mapped external sampler ("tex") is accepted while unmapped ("iris_overlay") is rejected without binding unit 1 as a texture ID.
            var layoutPatch = (IrisShaderPatch) U.allocateInstance(IrisShaderPatch.class);
            field(IrisShaderPatch.class, "patchData").set(layoutPatch,
                    gson.fromJson("{\"samplers\":[\"colortex4\",\"tex\",\"iris_overlay\"]}", optionsType));
            var layoutPipe = (ImageSetPipeline) U.allocateInstance(ImageSetPipeline.class);
            layoutPipe.realTex = realTex;
            var layoutSet = (IrisVoxyRenderPipelineData.ImageSet) createImageSet.invoke(null, layoutPipe, layoutPatch);
            if (layoutSet == null || layoutSet.count() != 2
                    || !layoutSet.layout().contains(" colortex4;")
                    || !layoutSet.layout().contains(" tex;")
                    || layoutSet.layout().contains(" iris_overlay;")) {
                throw new AssertionError("Unexpected external sampler layout: " + (layoutSet == null ? null : layoutSet.layout()));
            }

            // 2. Verify null dynamic sampler unbinds stale sampler object on unit 6 and unmapped external unit is never bound.
            var bindPatch = (IrisShaderPatch) U.allocateInstance(IrisShaderPatch.class);
            field(IrisShaderPatch.class, "patchData").set(bindPatch,
                    gson.fromJson("{\"samplers\":[\"colortex4\",\"iris_overlay\"]}", optionsType));
            var bindSet = (IrisVoxyRenderPipelineData.ImageSet) createImageSet.invoke(null, layoutPipe, bindPatch);
            if (bindSet == null || bindSet.count() != 1 || bindSet.layout().contains(" iris_overlay;")) {
                throw new AssertionError("Unmapped external sampler should not enter ImageSet");
            }
            glBindSampler(6, staleSampler);
            glBindTextureUnit(7, 0);
            bindSet.bindingFunction().accept(6);
            glActiveTexture(GL_TEXTURE6);
            if (glGetInteger(GL_TEXTURE_BINDING_2D) != realTex) throw new AssertionError("Dynamic texture was not bound to unit 6");
            if (glGetIntegeri(GL_SAMPLER_BINDING, 6) != 0) throw new AssertionError("Null sampler did not unbind stale sampler on unit 6");
            glActiveTexture(GL_TEXTURE7);
            if (glGetInteger(GL_TEXTURE_BINDING_2D) != 0) throw new AssertionError("Unmapped external sampler touched unit 7");
            glActiveTexture(GL_TEXTURE0);
        } finally {
            glDeleteSamplers(staleSampler);
            glDeleteTextures(realTex);
        }
    }

    private static void checkDepthSample(int texture, int sampler) {
        int shader = glCreateShader(GL_COMPUTE_SHADER);
        glShaderSource(shader, """
                #version 460 core
                layout(local_size_x=1) in;
                layout(binding=0) uniform sampler2D depth;
                layout(std430, binding=0) buffer Result { float value; };
                void main() { value = textureLod(depth, vec2(0.5), 0.0).r; }
                """);
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) != GL_TRUE) throw new AssertionError(glGetShaderInfoLog(shader));
        int program = glCreateProgram(), buffer = glCreateBuffers();
        glAttachShader(program, shader);
        glLinkProgram(program);
        glDeleteShader(shader);
        if (glGetProgrami(program, GL_LINK_STATUS) != GL_TRUE) throw new AssertionError(glGetProgramInfoLog(program));
        glNamedBufferData(buffer, new float[]{0}, GL_DYNAMIC_READ);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, buffer);
        glBindTextureUnit(0, texture);
        glBindSampler(0, sampler);
        glUseProgram(program);
        glDispatchCompute(1, 1, 1);
        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
        float[] sample = new float[1];
        glGetNamedBufferSubData(buffer, 0, sample);
        if (sample[0] != 1.0f) throw new AssertionError("Ordinary depth sample was " + sample[0]);
        glUseProgram(0);
        glDeleteProgram(program);
        glDeleteBuffers(buffer);
    }
}
