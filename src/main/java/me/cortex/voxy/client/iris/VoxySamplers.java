package me.cortex.voxy.client.iris;

import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.common.config.NoxyRenderConfig;

import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.gl.texture.TextureType;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;

import static org.lwjgl.opengl.GL45C.*;

/** Lazy shared samplers owned and destroyed by one Iris pipeline. */
public class VoxySamplers {
    private GlSampler shadowSampler;
    private GlSampler shadowCompareSampler;
    private GlSampler depthSampler;
    private GlTexture emptyDepth;
    private me.cortex.voxy.client.core.gl.GlTexture emptyObject;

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
                        var shadows = data == null || data.thePipeline == null ? null : data.thePipeline.getShadows();
                        return shadows == null ? 0 : shadows.getTexture(cascade);
                    }, sampler, name);
                }
            }
            for (String name : new String[]{"vxDepthTexOpaque", "vxDepthTexTrans"}) {
                if (!samplers.hasSampler(name)) continue;
                if (this.depthSampler == null) this.depthSampler = new GlSampler(false, true, false, false);
                if (this.emptyDepth == null) {
                    this.emptyDepth = new GlTexture().store(GL_DEPTH_COMPONENT32F, 1, 1, 1);
                    glClearTexImage(this.emptyDepth.id, 0, GL_DEPTH_COMPONENT, GL_FLOAT, new float[]{1.0f});
                }
                samplers.addDynamicSampler(TextureType.TEXTURE_2D, () -> {
                    var data = ((IGetIrisVoxyPipelineData) pipeline).voxy$getPipelineData();
                    if (data == null || data.thePipeline == null) return this.emptyDepth.id;
                    var framebuffer = name.equals("vxDepthTexOpaque") ? data.thePipeline.fb : data.thePipeline.fbTranslucent;
                    var depth = framebuffer.getDepthTex(); // May not be allocated on the first frame.
                    return depth == null ? this.emptyDepth.id : depth.id;
                }, this.depthSampler, name);
            }
            for (String name : new String[]{"vxObjectDepthTex", "vxObjectMotionTex"}) {
                if (!samplers.hasSampler(name)) continue;
                if (this.depthSampler == null) this.depthSampler = new GlSampler(false, true, false, false);
                if (this.emptyObject == null) {
                    this.emptyObject = new me.cortex.voxy.client.core.gl.GlTexture().store(org.lwjgl.opengl.GL11C.GL_RGBA8, 1, 1, 1);
                    org.lwjgl.opengl.GL44C.glClearTexImage(this.emptyObject.id, 0, org.lwjgl.opengl.GL11C.GL_RGBA,
                            org.lwjgl.opengl.GL11C.GL_UNSIGNED_BYTE, new int[]{0});
                }
                samplers.addDynamicSampler(TextureType.TEXTURE_2D, () -> {
                    var data = ((IGetIrisVoxyPipelineData) pipeline).voxy$getPipelineData();
                    int texture = data == null || data.thePipeline == null ? 0 : name.equals("vxObjectDepthTex")
                            ? data.thePipeline.objectDepthTexture() : data.thePipeline.objectMotionTexture();
                    return texture == 0 ? this.emptyObject.id : texture;
                }, this.depthSampler, name);
            }
        }
    }

    public void free() {
        if (this.shadowSampler != null) this.shadowSampler.destroy();
        if (this.shadowCompareSampler != null) this.shadowCompareSampler.destroy();
        if (this.depthSampler != null) this.depthSampler.destroy();
        if (this.emptyDepth != null) this.emptyDepth.free();
        if (this.emptyObject != null) this.emptyObject.free();
    }
}
