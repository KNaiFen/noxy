import com.google.gson.Gson;
import me.cortex.voxy.client.core.rendering.shadow.ShadowOptions;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.iris.VoxyUniforms;
import me.cortex.voxy.client.mixin.ClientVoxyMixinPlugin;
import net.irisshaders.iris.gl.uniform.UniformHolder;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Set;

/** Verify pack JSON inheritance, receiver names and the no-Iris selection boundary. */
public class ShadowContractCheck {
    public static void main(String[] args) throws Exception {
        var config=me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG;
        if(!config.terrainShadows||!config.shadowGpuTiming)throw new AssertionError("Shadow defaults");
        String saved=java.nio.file.Files.readString(me.cortex.voxy.commonImpl.VoxyCommon.getPlatformUtil().getConfigDir().resolve("noxy-render.json"));
        if(!saved.contains("features.terrainShadows")||!saved.contains("diagnostics.shadowGpuTiming"))throw new AssertionError("New settings not persisted");
        Class<?> patch=Class.forName(IrisShaderPatch.class.getName()+"$PatchGson");
        var gson=new Gson();
        var options=(ShadowOptions)gson.fromJson("{\"lodShadowResolution\":1024,\"lodShadowNearResolution\":512,\"lodShadowDistance\":256}",patch);
        if(options.validateShadows()!=null||options.nearResolution()!=512||options.lodShadowInterval!=4
                ||options.lodShadowQuality!=1||options.lodShadowNearVoxel!=4||options.lodShadowFarVoxel!=16||options.lodShadowNearPadding!=64)
            throw new AssertionError("Pack options/defaults lost");
        options.lodShadowResolution=1000;if(options.validateShadows()==null)throw new AssertionError("Invalid pack accepted");
        options.lodShadowResolution=0;if(options.validateShadows()!=null)throw new AssertionError("Disabled pack rejected");
        var directory=net.irisshaders.iris.shaderpack.include.AbsolutePackPath.fromAbsolutePath("/program");
        var parsed=IrisShaderPatch.makePatch(null,directory,path->path.equals(directory.resolve("voxy.json"))
                ?"{\"version\":1,\"uniforms\":[],\"opaquePatchData\":\"void fixture(){}\",\"opaqueDrawBuffers\":[1],\"translucentDrawBuffers\":[13],\"worldCurvature\":{\"contract\":1,\"enabled\":true,\"radiusBlocks\":4096,\"protectedRadiusBlocks\":256}}":null);
        if(parsed==null)throw new AssertionError("True pack parser fixture failed");
        var curvature=parsed.getWorldCurvature();
        if(!curvature.enabled()||curvature.contract()!=1||curvature.radiusBlocks()!=4096f||curvature.protectedRadiusBlocks()!=256f)
            throw new AssertionError("World curvature contract parsed incorrectly: "+curvature);
        var defaultCurvature=IrisShaderPatch.makePatch(null,directory,path->path.equals(directory.resolve("voxy.json"))
                ?"{\"version\":1,\"uniforms\":[],\"opaquePatchData\":\"void fixture(){}\",\"opaqueDrawBuffers\":[1],\"translucentDrawBuffers\":[13]}":null);
        if(defaultCurvature==null||!defaultCurvature.getWorldCurvature().equals(IrisShaderPatch.WorldCurvature.OFF))
            throw new AssertionError("Omitted worldCurvature must default to OFF");
        for (String bad : java.util.List.of("{", "{\"version\":2}", "{\"version\":1,\"blending\":{\"0\":\"off\"}}")) {
            if (IrisShaderPatch.makePatch(null,directory,path->path.equals(directory.resolve("voxy.json")) ? bad : null) != null)
                throw new AssertionError("Invalid Noxy patch must fall back to no patch: " + bad);
        }
        if (IrisShaderPatch.makePatch(null,directory,path->{throw new me.cortex.voxy.client.iris.ShaderLoadError("injected");}) != null)
            throw new AssertionError("Patch read failure must fall back to no patch");
        System.out.println("CURVATURE_CONTRACT_PASS enabled contract=1 radius=4096 protected=256 and omitted defaults to OFF");
        var names=new HashSet<String>();
        UniformHolder uniforms=(UniformHolder)Proxy.newProxyInstance(UniformHolder.class.getClassLoader(),new Class[]{UniformHolder.class},
                (proxy,method,values)->{if(values!=null)for(Object value:values)if(value instanceof String name)names.add(name);return proxy;});
        VoxyUniforms.addUniforms(uniforms);
        if(!names.containsAll(Set.of("vx_lod_scene_from_clip","vx_lod_previous_clip_from_scene","vx_lod_previous_scene_from_clip",
                "vx_lod_history_valid","vx_lod_shadow_generation","vx_lod_shadow_voxel_sizes","vx_lod_shadow_matrix",
                "vx_lod_shadow_params","vx_lod_shadow_bands","vx_lod_shadow_near_matrix","vx_lod_shadow_near_params","vx_lod_shadow_near_bands")))
            throw new AssertionError("Receiver contract changed "+names);
        var plugin=new ClientVoxyMixinPlugin();plugin.onLoad("me.cortex.voxy.client.mixin");
        if(plugin.shouldApplyMixin("net.irisshaders.iris.Iris","me.cortex.voxy.client.mixin.iris.MixinIris"))throw new AssertionError("Missing Iris accepted");
        if(!plugin.shouldApplyMixin("Minecraft","me.cortex.voxy.client.mixin.minecraft.MixinMinecraft"))throw new AssertionError("Core mixin disabled");
        verifyPipelineUniformSet(directory);
        System.out.println("SHADOW_CONTRACT_PASS pack names/defaults/validation, 12 receiver uniforms, pipeline UBO set, no-Iris selection");
    }

    private static void verifyPipelineUniformSet(net.irisshaders.iris.shaderpack.include.AbsolutePackPath directory) throws Exception {
        String customName = "net.irisshaders.iris.uniforms.custom.CustomUniforms";
        String pipelineDataName = "me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData";
        ClassLoader parent = ShadowContractCheck.class.getClassLoader();
        ClassLoader loader = new ClassLoader(parent) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded != null) return loaded;
                    if (name.equals(customName) || name.startsWith(customName + "$")
                            || name.equals(pipelineDataName) || name.startsWith(pipelineDataName + "$")) {
                        try (var in = parent.getResourceAsStream(name.replace('.', '/') + ".class")) {
                            if (in == null) throw new ClassNotFoundException(name);
                            byte[] bytes = in.readAllBytes();
                            if (name.equals(customName)) bytes = addLocationMapAccessor(bytes);
                            Class<?> defined = defineClass(name, bytes, 0, bytes.length);
                            if (resolve) resolveClass(defined);
                            return defined;
                        } catch (Exception e) {
                            throw new ClassNotFoundException(name, e);
                        }
                    }
                    return super.loadClass(name, resolve);
                }
            }
        };
        var required = java.util.List.of(
                "vx_lod_shadow_curvature", "vx_lod_shadow_curvature_center", "vx_lod_scene_from_clip",
                "vx_lod_shadow_matrix", "vx_lod_shadow_params", "vx_lod_shadow_near_matrix",
                "vx_lod_shadow_near_params", "vx_lod_shadow_voxel_sizes", "vx_lod_shadow_bands",
                "vx_lod_shadow_near_bands", "vx_lod_shadow_generation", "vx_lod_history_valid",
                "vxRenderDistance", "endFlashIntensity");
        StringBuilder uniformsJson = new StringBuilder();
        for (int i = 0; i < required.size(); i++) {
            if (i > 0) uniformsJson.append(',');
            uniformsJson.append('"').append(required.get(i)).append('"');
        }
        String patchJson = "{\"version\":1,\"uniforms\":[" + uniformsJson + "],\"opaquePatchData\":\"void fixture(){}\",\"opaqueDrawBuffers\":[1],\"translucentDrawBuffers\":[13]}";
        var patch = IrisShaderPatch.makePatch(null, directory, path -> path.equals(directory.resolve("voxy.json")) ? patchJson : null);
        if (patch == null) throw new AssertionError("Shadow uniform fixture patch failed");
        Class<?> customClass = loader.loadClass(customName);
        Class<?> builderClass = loader.loadClass(customName + "$Builder");
        Object builder = builderClass.getDeclaredConstructor().newInstance();
        java.util.function.Consumer<UniformHolder>[] inputs = new java.util.function.Consumer[]{ (java.util.function.Consumer<UniformHolder>) VoxyUniforms::addUniforms };
        Object customUniforms = builderClass.getMethod("build", java.util.function.Consumer[].class).invoke(builder, (Object) inputs);
        Class<?> dataClass = loader.loadClass(pipelineDataName);
        var createUniformSet = dataClass.getDeclaredMethod("createUniformSet", customClass, IrisShaderPatch.class);
        createUniformSet.setAccessible(true);
        java.util.List<?> holders;
        try {
            holders = (java.util.List<?>) createUniformSet.invoke(null, customUniforms, patch);
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof Exception cause) throw cause;
            throw e;
        }
        if (holders.size() != required.size()) {
            throw new AssertionError("Expected " + required.size() + " uniforms, got " + holders.size());
        }
        var createLayout = dataClass.getDeclaredMethod("createUniformLayoutStructAndUpdater", java.util.List.class);
        createLayout.setAccessible(true);
        Object layout = createLayout.invoke(null, holders);
        if (layout == null) throw new AssertionError("Missing UBO StructLayout");
        String struct = (String) layout.getClass().getMethod("layout").invoke(layout);
        for (String name : required) {
            if (!struct.contains(" " + name + ";")) throw new AssertionError("Missing uniform in UBO layout: " + name);
        }
        int size = (int) layout.getClass().getMethod("size").invoke(layout);
        if (size <= 0 || (size & 15) != 0) throw new AssertionError("Unaligned UBO layout size: " + size);
        var updater = (java.util.function.LongConsumer) layout.getClass().getMethod("updater").invoke(layout);
        var buffer = org.lwjgl.system.MemoryUtil.memAlloc(size);
        try {
            updater.accept(org.lwjgl.system.MemoryUtil.memAddress(buffer));
        } finally {
            org.lwjgl.system.MemoryUtil.memFree(buffer);
        }
    }

    private static byte[] addLocationMapAccessor(byte[] original) {
        var reader = new org.objectweb.asm.ClassReader(original);
        var node = new org.objectweb.asm.tree.ClassNode();
        reader.accept(node, 0);
        String accessor = "me/cortex/voxy/client/mixin/iris/CustomUniformsAccessor";
        if (!node.interfaces.contains(accessor)) node.interfaces.add(accessor);
        var getter = new org.objectweb.asm.tree.MethodNode(
                org.objectweb.asm.Opcodes.ACC_PUBLIC, "getLocationMap", "()Ljava/util/Map;", null, null);
        getter.instructions.add(new org.objectweb.asm.tree.VarInsnNode(org.objectweb.asm.Opcodes.ALOAD, 0));
        getter.instructions.add(new org.objectweb.asm.tree.FieldInsnNode(
                org.objectweb.asm.Opcodes.GETFIELD, node.name, "locationMap", "Ljava/util/Map;"));
        getter.instructions.add(new org.objectweb.asm.tree.InsnNode(org.objectweb.asm.Opcodes.ARETURN));
        getter.maxStack = 1;
        getter.maxLocals = 1;
        node.methods.add(getter);
        var writer = new org.objectweb.asm.ClassWriter(0);
        node.accept(writer);
        return writer.toByteArray();
    }
}
