package me.cortex.voxy.client.iris;

import me.cortex.voxy.common.config.NoxyRenderConfig;

import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;

public class VoxySamplers {
    public static void addSamplers(IrisRenderingPipeline pipeline, SamplerHolder samplers) {
        var patchData = ((IGetVoxyPatchData)pipeline).voxy$getPatchData();
        if (patchData != null) {
            if (NoxyRenderConfig.CONFIG.terrainShadows && patchData.getShadowOptions().lodShadowResolution != 0) {
                for (int i = 0; i < 3; i++) {
                    final int cascade = i;
                    samplers.addDynamicSampler(TextureType.TEXTURE_2D, () -> {
                        var data = ((IGetIrisVoxyPipelineData) pipeline).voxy$getPipelineData();
                        return data == null || data.thePipeline == null ? 0 : data.thePipeline.getShadows().getTexture(cascade);
                    }, new GlSampler(false, false, false, false),
                            i == 0 ? "vx_lod_shadow_tex" : i == 1 ? "vx_lod_shadow_near_tex" : "vx_lod_shadow_supplement_tex");
                }
            }
            String[] opaqueNames = new String[]{"vxDepthTexOpaque"};
            String[] translucentNames = new String[]{"vxDepthTexTrans"};
            /*
            if (IrisShaderPatch.IMPERSONATE_DISTANT_HORIZONS) {
                opaqueNames = new String[]{"vxDepthTexOpaque", "dhDepthTex1"};
                translucentNames = new String[]{"vxDepthTexTrans", "dhDepthTex", "dhDepthTex0"};
            }*/

            //TODO replace ()->0 with the actual depth texture id
            samplers.addDynamicSampler(TextureType.TEXTURE_2D, () -> {
                var pipeData = ((IGetIrisVoxyPipelineData)pipeline).voxy$getPipelineData();
                if (pipeData == null) {
                    return 0;
                }
                if (pipeData.thePipeline == null) {
                    return 0;
                }

                //In theory the first frame could be null
                var dt = pipeData.thePipeline.fb.getDepthTex();
                if (dt == null) {
                    return 0;
                }
                return dt.id;
            }, new GlSampler(false, true, false, false), opaqueNames);

            samplers.addDynamicSampler(TextureType.TEXTURE_2D, () -> {
                var pipeData = ((IGetIrisVoxyPipelineData)pipeline).voxy$getPipelineData();
                if (pipeData == null) {
                    return 0;
                }
                if (pipeData.thePipeline == null) {
                    return 0;
                }
                //In theory the first frame could be null
                var dt = pipeData.thePipeline.fbTranslucent.getDepthTex();
                if (dt == null) {
                    return 0;
                }
                return dt.id;
            }, new GlSampler(false, true, false, false), translucentNames);
        }
    }
}
