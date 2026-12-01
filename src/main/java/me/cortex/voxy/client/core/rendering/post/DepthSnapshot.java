package me.cortex.voxy.client.core.rendering.post;

import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gl.GlFramebuffer;
import me.cortex.voxy.client.core.gl.GlTexture;

import static org.lwjgl.opengl.GL45C.*;

/** Copies the depth sample as a float without re-quantizing it to another depth format. */
public final class DepthSnapshot {
    public static final int DEPTH_SAMPLER = glCreateSamplers();
    static {
        glSamplerParameteri(DEPTH_SAMPLER, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glSamplerParameteri(DEPTH_SAMPLER, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glSamplerParameteri(DEPTH_SAMPLER, GL_TEXTURE_COMPARE_MODE, GL_NONE);
    }

    private final FullscreenBlit copy;
    private final GlFramebuffer framebuffer;
    private GlTexture texture;

    public DepthSnapshot(RenderProperties properties) {
        this.copy = new FullscreenBlit(properties, "voxy:post/copy_depth_r32f.frag");
        this.framebuffer = new GlFramebuffer();
    }

    // The caller holds a GlStateGuard while capturing.
    public void capture(int sourceDepth, int width, int height) {
        if (this.texture == null || this.texture.getWidth() != width || this.texture.getHeight() != height) {
            if (this.texture != null) this.texture.free();
            this.texture = new GlTexture().store(GL_R32F, 1, width, height);
            glTextureParameteri(this.texture.id, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTextureParameteri(this.texture.id, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            this.framebuffer.bind(GL_COLOR_ATTACHMENT0, this.texture).verify();
        }
        glBindFramebuffer(GL_FRAMEBUFFER, this.framebuffer.id);
        glViewport(0, 0, width, height);
        glDisable(GL_SCISSOR_TEST);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_STENCIL_TEST);
        glDisable(GL_BLEND);
        glDisable(GL_CULL_FACE);
        glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
        glColorMask(true, true, true, true);
        glBindTextureUnit(0, sourceDepth);
        glBindSampler(0, DEPTH_SAMPLER);
        this.copy.blit();
    }

    public int texture() { return this.texture.id; }

    public void free() {
        this.framebuffer.free();
        if (this.texture != null) this.texture.free();
        this.copy.delete();
    }
}
