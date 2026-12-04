package me.cortex.voxy.client.core;

import com.mojang.blaze3d.systems.RenderSystem;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.gl.GlFramebuffer;
import me.cortex.voxy.client.core.gl.GlStateGuard;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.core.rendering.post.DepthSnapshot;
import me.cortex.voxy.client.core.util.GPUTiming;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;

import java.util.List;
import java.util.function.BooleanSupplier;

import static org.lwjgl.opengl.GL11C.GL_BLEND;
import static org.lwjgl.opengl.GL11C.GL_DEPTH_COMPONENT;
import static org.lwjgl.opengl.GL11C.GL_DEPTH_TEST;
import static org.lwjgl.opengl.GL11C.GL_NEAREST;
import static org.lwjgl.opengl.GL11C.GL_ONE;
import static org.lwjgl.opengl.GL11C.GL_ONE_MINUS_SRC_ALPHA;
import static org.lwjgl.opengl.GL11C.GL_RGBA8;
import static org.lwjgl.opengl.GL11C.GL_STENCIL_TEST;
import static org.lwjgl.opengl.GL11C.GL_TEXTURE_MAG_FILTER;
import static org.lwjgl.opengl.GL11C.GL_TEXTURE_MIN_FILTER;
import static org.lwjgl.opengl.GL11C.glDisable;
import static org.lwjgl.opengl.GL11C.glEnable;
import static org.lwjgl.opengl.GL14C.glBlendFuncSeparate;
import static org.lwjgl.opengl.GL14C.glBlendEquation;
import static org.lwjgl.opengl.GL14C.GL_FUNC_ADD;
import static org.lwjgl.opengl.GL20C.glUniform4f;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL33C.glBindSampler;
import static org.lwjgl.opengl.GL43.GL_DEPTH_STENCIL_TEXTURE_MODE;
import static org.lwjgl.opengl.GL45C.glBindTextureUnit;
import static org.lwjgl.opengl.GL45C.glTextureParameterf;

public class NormalRenderPipeline extends AbstractRenderPipeline {
    private final boolean beacons=me.cortex.voxy.client.core.beacon.SeenBeacons.enabled()
            && !Minecraft.useShaderTransparency() && !IrisUtil.irisShaderPackEnabled();
    public boolean hasBeacons(){return beacons;}
    private GlTexture colourTex;
    private GlTexture colourSSAOTex;
    private final GlFramebuffer fbSSAO = new GlFramebuffer();

    private final boolean useEnvFog;
    private final FullscreenBlit finalBlit;

    private final SSAO ssao;
    private DepthSnapshot earlySourceDepth;
    private FullscreenBlit sableDepthNear;
    private NormalBeaconCore beaconCore;
    private boolean beaconDisabled;
    private int lateSource,lateWidth,lateHeight;
    private boolean lateFinish;
    private final GlStateGuard beaconState = new GlStateGuard();
    private final Matrix4f lateInverse=new Matrix4f();
    private final float[] lateMatrix=new float[16];

    void clearLateBeacons() { this.lateSource = 0; }

    public void renderBeaconsAfterBlockEntities(Viewport<?> viewport,float partial) {
        if (this.lateSource == 0) return;
        try (var state = this.beaconState.capture()) {
            if(beaconCore==null&&!beaconDisabled){
                try{beaconCore=new NormalBeaconCore(properties);}
                catch(RuntimeException | LinkageError failure){
                    beaconDisabled=true;
                    Logger.warn("Disabling distant beacons for this render pipeline", failure);
                }
            }
            if(beaconCore!=null){
                int source=org.lwjgl.opengl.GL45C.glGetNamedFramebufferAttachmentParameteri(lateSource,GL_DEPTH_ATTACHMENT,GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
                beaconCore.render(viewport,colourSSAOTex.id,fb.getDepthTex().id,source,earlySourceDepth.texture(),partial);
                beaconCore.merge(fb.framebuffer.id);
            }
            useTranslucentStencil();
            ((me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer)sectionRenderer).renderTranslucent(viewport);
            lateFinish=true;
            finish(viewport,lateSource,lateWidth,lateHeight);
        } finally {
            lateFinish=false;
            this.clearLateBeacons();
        }
    }

    protected NormalRenderPipeline(RenderProperties properties, AsyncNodeManager nodeManager, NodeCleaner nodeCleaner, HierarchicalOcclusionTraverser traversal, BooleanSupplier frexSupplier) {
        super(properties, nodeManager, nodeCleaner, traversal, frexSupplier, false, me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature.OFF);
        var rollback=new java.util.ArrayDeque<Runnable>();
        rollback.push(super::free0);rollback.push(this.fbSSAO::free);
        try {
        this.useEnvFog = VoxyConfig.CONFIG.useEnvironmentalFog;
        this.finalBlit = new FullscreenBlit(properties, "voxy:post/blit_texture_depth_cutout.frag",
                a->a.defineIf("USE_ENV_FOG", this.useEnvFog).define("EMIT_COLOUR").define("OBJECT_DEPTH").defineIf("BEACON_CORE", beacons));
        rollback.push(this.finalBlit::delete);


        this.ssao = SSAO.createSSAO(properties, VoxyConfig.CONFIG.getSSAOMode());
        }catch(RuntimeException | Error failure){
            while(!rollback.isEmpty())try{rollback.pop().run();}catch(RuntimeException | Error cleanup){failure.addSuppressed(cleanup);}
            throw failure;
        }
    }

    @Override
    protected int setup(Viewport<?> viewport, int sourceFB, int srcWidth, int srcHeight) {
        if(beaconCore!=null)beaconCore.beginFrame();
        if (this.colourTex == null || this.colourTex.getHeight() != viewport.height || this.colourTex.getWidth() != viewport.width) {
            if (this.colourTex != null) {
                this.colourTex.free();
                this.colourSSAOTex.free();
            }
            this.fb.resize(viewport.width, viewport.height);

            this.colourTex = new GlTexture().store(GL_RGBA8, 1, viewport.width, viewport.height);
            this.colourSSAOTex = new GlTexture().store(GL_RGBA8, 1, viewport.width, viewport.height);

            this.fb.framebuffer.bind(GL_COLOR_ATTACHMENT0, this.colourTex).verify();
            this.fbSSAO.bind(this.fb.getDepthAttachmentType(), this.fb.getDepthTex()).bind(GL_COLOR_ATTACHMENT0, this.colourSSAOTex).verify();


            glTextureParameterf(this.colourTex.id, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTextureParameterf(this.colourTex.id, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTextureParameterf(this.colourSSAOTex.id, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTextureParameterf(this.colourSSAOTex.id, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTextureParameterf(this.fb.getDepthTex().id, GL_DEPTH_STENCIL_TEXTURE_MODE, GL_DEPTH_COMPONENT);
        }

        this.initDepthStencil(viewport, sourceFB, this.fb.framebuffer.id, viewport.width, viewport.height);

        return this.fb.getDepthTex().id;
    }

    @Override
    protected void postOpaquePreTranslucent(Viewport<?> viewport, int sourceFrameBuffer) {
        if (this.sableDeferredFrame()) {
            if (this.sableDepthNear == null) this.sableDepthNear = new FullscreenBlit(this.properties, "voxy:post/depth0.frag");
            this.writeStencilDepth(this.sableDepthNear, 2, 0xFF);
        }
        GPUTiming.INSTANCE.marker("ao");
        this.ssao.computeSSAO(viewport, this.colourSSAOTex, this.colourTex, this.fb.getDepthTex(), sourceFrameBuffer);
        glBindFramebuffer(GL_FRAMEBUFFER, this.fbSSAO.id);
        if (this.hasObjectInstances()) {
            org.lwjgl.opengl.GL42C.glMemoryBarrier(org.lwjgl.opengl.GL42C.GL_FRAMEBUFFER_BARRIER_BIT);
            this.renderObjects(viewport, sourceFrameBuffer, this.fbSSAO.id, this.colourSSAOTex.id);
        }
    }

    @Override
    protected void finish(Viewport<?> viewport, int sourceFrameBuffer, int srcWidth, int srcHeight) {
        this.finalBlit.bind();
        int objectDepth = this.objectFrameDepth();
        glUniform1i(9, objectDepth != 0 ? 1 : 0);
        int coreDepth=beaconCore==null?0:beaconCore.depthTexture();
        if(beacons){glUniform1i(12,coreDepth!=0?1:0);glBindTextureUnit(5,coreDepth);glBindSampler(5,0);}
        if (objectDepth != 0 || coreDepth != 0) {
            glBindTextureUnit(4, objectDepth);
            glBindSampler(4, 0);
            boolean zeroToOne = glGetInteger(org.lwjgl.opengl.GL45C.GL_CLIP_DEPTH_MODE) == org.lwjgl.opengl.GL45C.GL_ZERO_TO_ONE;
            glUniform2f(10, zeroToOne ? 1 : 2, zeroToOne ? 0 : -1);
            glUniform1f(11, viewport.vanillaProjection.m32() < 0 ? 1 : 0);
        }
        var vrs = IGetVoxyRenderSystem.getNullable();
        float fogStart = vrs != null ? vrs.getCapturedFogStart() : RenderSystem.getShaderFogStart();
        float fogEnd   = vrs != null ? vrs.getCapturedFogEnd()   : RenderSystem.getShaderFogEnd();
        float[] fogColor = vrs != null ? vrs.getCapturedFogColor() : RenderSystem.getShaderFogColor();

        float renderDistance = Minecraft.getInstance().gameRenderer.getRenderDistance();
        boolean fogCoversAllRendering = fogEnd < renderDistance;

        if (this.useEnvFog) {
            if (Math.abs(fogEnd - fogStart) > 1) {
                glUniform2f(4, fogStart, fogEnd);
                glUniform4f(5, fogColor[0], fogColor[1], fogColor[2], 1.0f);
                glUniform1i(6, RenderSystem.getShaderFogShape().getIndex());
                glUniform1f(7, VoxyConfig.CONFIG.fogIntensity);
                glUniform1f(8, VoxyConfig.CONFIG.fogDensity);
            } else {
                glUniform2f(4, 0, 0);
                glUniform4f(5, 0, 0, 0, 0);
                glUniform1i(6, 0);
                glUniform1f(7, 0);
                glUniform1f(8, 0);
            }
        }

        glBindTextureUnit(3, this.colourSSAOTex.id);

        //Do alpha blending
        //Unbelievably jank hack, only blit out to the framebuffer if we are rendering fog
        if (!fogCoversAllRendering) {
            glEnable(GL_BLEND);
            glBlendEquation(GL_FUNC_ADD);
            glBlendFuncSeparate(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
            this.transformBlitDepth(this.finalBlit, this.fb.getDepthTex().id, sourceFrameBuffer, viewport, new Matrix4f(viewport.vanillaProjection).mul(viewport.modelView));
            glDisable(GL_BLEND);
        } else {
            glDisable(GL_STENCIL_TEST);
            glDisable(GL_DEPTH_TEST);
        }
        if(beacons&&!lateFinish) {
            lateSource=sourceFrameBuffer;lateWidth=srcWidth;lateHeight=srcHeight;
            int source=org.lwjgl.opengl.GL45C.glGetNamedFramebufferAttachmentParameteri(sourceFrameBuffer,GL_DEPTH_ATTACHMENT,GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
            try (var ignored = this.beaconState.capture()) {
                if (this.earlySourceDepth == null) this.earlySourceDepth = new DepthSnapshot(this.properties);
                this.earlySourceDepth.capture(source, srcWidth, srcHeight);
            }
        }
        //glBlitNamedFramebuffer(this.fbSSAO.id, sourceFrameBuffer, 0,0, viewport.width, viewport.height, 0,0, viewport.width, viewport.height, GL_COLOR_BUFFER_BIT, GL_NEAREST);
    }

    @Override
    public void setupAndBindOpaque(Viewport<?> viewport) {
        this.fb.bind();
        this.useOpaqueStencil();
    }

    @Override
    public void setupAndBindTranslucent(Viewport<?> viewport) {
        glBindFramebuffer(GL_FRAMEBUFFER, this.fbSSAO.id);
    }

    @Override public String patchTranslucentShader(me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer<?,?> renderer,String input) {
        if(!beacons)return null;
        return input.replace("#version 460 core", "#version 460 core\n#undef PATCHED_SHADER").replace("void main() {", "layout(binding=6) uniform sampler2D beaconLateSource;\nlayout(binding=7) uniform sampler2D beaconEarlySource;\nlayout(location=60) uniform mat4 beaconInverseSource;\nlayout(location=64) uniform mat4 beaconInverseTerrain;\nlayout(location=68) uniform vec2 beaconScreen;\nlayout(location=69) uniform vec2 beaconDepthToNdc;\nvoid main() {\nivec2 beaconPixel=ivec2(gl_FragCoord.xy);float beaconNow=texelFetch(beaconLateSource,beaconPixel,0).r;float beaconOld=texelFetch(beaconEarlySource,beaconPixel,0).r;if(beaconNow!=beaconOld&&beaconNow!=1.){vec2 ndc=gl_FragCoord.xy/beaconScreen*2.-1.;vec4 a=beaconInverseSource*vec4(ndc,beaconNow*beaconDepthToNdc.x+beaconDepthToNdc.y,1.);vec4 b=beaconInverseTerrain*vec4(ndc,gl_FragCoord.z*beaconDepthToNdc.x+beaconDepthToNdc.y,1.);if(b.z/b.w<a.z/a.w)discard;}");
    }

    public void bindLateTranslucent(int program,Viewport<?> view) {
        if(earlySourceDepth==null)return;
        glBindTextureUnit(6,org.lwjgl.opengl.GL45C.glGetNamedFramebufferAttachmentParameteri(lateSource,GL_DEPTH_ATTACHMENT,GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME));glBindTextureUnit(7,earlySourceDepth.texture());glBindSampler(6,0);glBindSampler(7,0);
        org.lwjgl.opengl.GL41C.glProgramUniformMatrix4fv(program,60,false,lateInverse.set(view.vanillaProjection).invert().get(lateMatrix));org.lwjgl.opengl.GL41C.glProgramUniformMatrix4fv(program,64,false,lateInverse.set(view.projection).invert().get(lateMatrix));org.lwjgl.opengl.GL41C.glProgramUniform2f(program,68,view.width,view.height);
        boolean zeroToOne=glGetInteger(org.lwjgl.opengl.GL45C.GL_CLIP_DEPTH_MODE)==org.lwjgl.opengl.GL45C.GL_ZERO_TO_ONE;org.lwjgl.opengl.GL41C.glProgramUniform2f(program,69,zeroToOne?1:2,zeroToOne?0:-1);
    }

    @Override
    public void free() {
        if(beaconCore!=null)beaconCore.free();if(earlySourceDepth!=null)earlySourceDepth.free();
        if (this.sableDepthNear != null) this.sableDepthNear.delete();
        this.finalBlit.delete();
        this.ssao.free();
        this.fbSSAO.free();
        if (this.colourTex != null) {
            this.colourTex.free();
            this.colourSSAOTex.free();
        }
        super.free0();
    }

    @Override
    public void addDebug(List<String> debug) {
        super.addDebug(debug);
        this.ssao.addDebugInfo(debug);
    }
}
