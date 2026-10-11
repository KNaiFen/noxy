package me.cortex.voxy.client.iris;

import me.cortex.voxy.common.config.NoxyRenderConfig;

import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;

/** Lazy shared samplers owned and destroyed by one Iris pipeline. */
public class VoxySamplers {
    private GlSampler shadowSampler;
    private GlSampler depthSampler;

    public void addSamplers(IrisRenderingPipeline pipeline, SamplerHolder samplers) {
        var patchData = ((IGetVoxyPatchData)pipeline).voxy$getPatchData();
        if (patchData != null) {
            if (NoxyRenderConfig.CONFIG.terrainShadows && patchData.getShadowOptions().lodShadowResolution != 0) {
                for (int i = 0; i < 3; i++) {
                    final int cascade = i;
                    String name = i == 0 ? "vx_lod_shadow_tex" : i == 1 ? "vx_lod_shadow_near_tex" : "vx_lod_shadow_supplement_tex";
                    if (!samplers.hasSampler(name)) continue;
                    if (this.shadowSampler == null) this.shadowSampler = new GlSampler(false, false, false, false);
                    samplers.addDynamicSampler(TextureType.TEXTURE_2D, () -> {
                        var data = ((IGetIrisVoxyPipelineData) pipeline).voxy$getPipelineData();
                        return data == null || data.thePipeline == null ? 0 : data.thePipeline.getShadows().getTexture(cascade);
                    }, this.shadowSampler, name);
                }
            }
            for (String name : new String[]{"vxDepthTexOpaque", "vxDepthTexTrans"}) {
                if (!samplers.hasSampler(name)) continue;
                if (this.depthSampler == null) this.depthSampler = new GlSampler(false, true, false, false);
                samplers.addDynamicSampler(TextureType.TEXTURE_2D, () -> {
                    var data = ((IGetIrisVoxyPipelineData) pipeline).voxy$getPipelineData();
                    if (data == null || data.thePipeline == null) return 0;
                    var framebuffer = name.equals("vxDepthTexOpaque") ? data.thePipeline.fb : data.thePipeline.fbTranslucent;
                    var depth = framebuffer.getDepthTex(); // May not be allocated on the first frame.
                    return depth == null ? 0 : depth.id;
                }, this.depthSampler, name);
            }
        }
    }

    public void free() {
        if (this.shadowSampler != null) this.shadowSampler.destroy();
        if (this.depthSampler != null) this.depthSampler.destroy();
    }
}
