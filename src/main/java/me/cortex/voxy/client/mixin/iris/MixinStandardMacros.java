package me.cortex.voxy.client.mixin.iris;

import com.google.common.collect.ImmutableList;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.client.compat.sr.FullDepth;
import net.irisshaders.iris.gl.shader.StandardMacros;
import net.irisshaders.iris.helpers.StringPair;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Collection;
import java.util.List;

@Mixin(value = StandardMacros.class, remap = false)
public abstract class MixinStandardMacros {

    @Shadow
    private static void define(List<StringPair> defines, String key){}

    @Shadow
    private static  void define(List<StringPair> defines, String key, String value){}

    @WrapOperation(method = "createStandardEnvironmentDefines", at = @At(value = "INVOKE", target = "Lcom/google/common/collect/ImmutableList;copyOf(Ljava/util/Collection;)Lcom/google/common/collect/ImmutableList;"))
    private static ImmutableList<StringPair> voxy$injectVoxyDefine(Collection<StringPair> list, Operation<ImmutableList<StringPair>> original) {
        if (VoxyConfig.CONFIG.isRenderingEnabled() && IrisUtil.SHADER_SUPPORT) {
            define((List<StringPair>) list, "VOXY", Integer.toString(IrisShaderPatch.SHADER_DEFINE_VERSION));
            define((List<StringPair>) list, "NOXY", "1");
            define((List<StringPair>) list, "NOXY_WORLD_POSITION");
            define((List<StringPair>) list, "NOXY_WORLD_CURVATURE_SUPPORT");
            define((List<StringPair>) list, "NOXY_OBJECT_MOTION", "1");
            define((List<StringPair>) list, "VOXY_SHADOWS_WORLD_POSITION");
            if (FullDepth.available() && NoxyRenderConfig.CONFIG.fullDistanceDepth) {
                define((List<StringPair>) list, "NOXY_SR_FULL_DEPTH", "1");
                define((List<StringPair>) list, "VOXYSR_FULL_DEPTH", "1");
            }
            if (NoxyRenderConfig.CONFIG.terrainShadows) {
                define((List<StringPair>) list, "NOXY_TERRAIN_SHADOWS");
                define((List<StringPair>) list, "NOXY_SHADOWS_PARTITIONED");
                define((List<StringPair>) list, "NOXY_SHADOWS_COMPARE");
                define((List<StringPair>) list, "NOXY_SHADOWS_TEMPORAL");
                define((List<StringPair>) list, "NOXY_SHADOWS_SETTINGS");
                // Existing shader packs still consume the original interface names.
                define((List<StringPair>) list, "VOXY_SHADOWS", "1");
                define((List<StringPair>) list, "VOXY_SHADOWS_PARTITIONED");
                define((List<StringPair>) list, "VOXY_SHADOWS_COMPARE");
                define((List<StringPair>) list, "VOXY_SHADOWS_TEMPORAL");
                define((List<StringPair>) list, "VOXY_SHADOWS_SETTINGS");
                define((List<StringPair>) list, "VOXY_LOD_SHADOWS_CASCADED");
            }
            /*
            if (IrisShaderPatch.IMPERSONATE_DISTANT_HORIZONS) {
                define((List<StringPair>) list, "DISTANT_HORIZONS");
            }*/
        }
        return ImmutableList.copyOf(list);
    }
}
