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
        System.out.println("SHADOW_CONTRACT_PASS pack names/defaults/validation, 12 receiver uniforms, no-Iris selection");
    }
}
