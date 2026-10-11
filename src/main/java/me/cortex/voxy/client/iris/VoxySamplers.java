package me.cortex.voxy.client.iris;

import me.cortex.voxy.common.config.NoxyRenderConfig;

import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;

/** Lazy shared samplers owned and destroyed by one Iris pipeline. */
public class VoxySamplers {
    private GlSampler shadowSampler;
    private GlSampler shadowCompareSampler;
    private GlSampler depthSampler;

    public void addSamplers(IrisRenderingPipeline pipeline, SamplerHolder samplers) {
        var patchData = ((IGetVoxyPatchData)pipeline).voxy$getPatchData();
        if (patchData != null) {
            if (NoxyRenderConfig.CONFIG.terrainShadows && patchData.getShadowOptions().lodShadowResolution != 0) {
                for (int i = 0; i < 6; i++) {
                    final int cascade = i % 3;
                    boolean compare = i >= 3;
                    String prefix = cascade == 0 ? "vx_lod_shadow" : cascade == 1 ? "vx_lod_shadow_near" : "vx_lod_shadow_supplement";
                    String name = prefix + (compare ? "_compare" : "_tex");
                    if (!samplers.hasSampler(name)) continue;
                    GlSampler sampler;
                    if (compare) {
                        if (this.shadowCompareSampler == null) this.shadowCompareSampler = new GlSampler(true, false, true, true);
                        sampler = this.shadowCompareSampler;
                    } else {
                        if (this.shadowSampler == null) this.shadowSampler = new GlSampler(false, false, false, false);
                        sampler = this.shadowSampler;
                    }
                    samplers.addDynamicSampler(TextureType.TEXTURE_2D, () -> {
                        var data = ((IGetIrisVoxyPipelineData) pipeline).voxy$getPipelineData();
                        return data == null || data.thePipeline == null ? 0 : data.thePipeline.getShadows().getTexture(cascade);
                    }, sampler, name);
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
        if (this.shadowCompareSampler != null) this.shadowCompareSampler.destroy();
        if (this.depthSampler != null) this.depthSampler.destroy();
    }
}
