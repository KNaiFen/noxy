package me.cortex.voxy.client.core;

import com.mojang.blaze3d.systems.RenderSystem;
import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.client.TimingStatistics;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.core.rendering.post.DepthSnapshot;
import me.cortex.voxy.client.core.rendering.objects.DistantObjectRenderer;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.util.DepthFramebuffer;
import me.cortex.voxy.client.core.rendering.util.DownloadStream;
import me.cortex.voxy.client.core.util.GPUTiming;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.TrackedObject;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.util.List;
import java.util.function.BooleanSupplier;

import static me.cortex.voxy.client.core.rendering.post.DepthSnapshot.DEPTH_SAMPLER;
import static org.lwjgl.opengl.GL11C.GL_ALWAYS;
import static org.lwjgl.opengl.GL11C.GL_DEPTH_TEST;
import static org.lwjgl.opengl.GL11C.GL_EQUAL;
import static org.lwjgl.opengl.GL11C.GL_KEEP;
import static org.lwjgl.opengl.GL11C.GL_REPLACE;
import static org.lwjgl.opengl.GL11C.GL_STENCIL_TEST;
import static org.lwjgl.opengl.GL11C.glColorMask;
import static org.lwjgl.opengl.GL11C.glDisable;
import static org.lwjgl.opengl.GL11C.glEnable;
import static org.lwjgl.opengl.GL11C.glStencilFunc;
import static org.lwjgl.opengl.GL11C.glStencilMask;
import static org.lwjgl.opengl.GL11C.glStencilOp;
import static org.lwjgl.opengl.GL30C.GL_DEPTH24_STENCIL8;
import static org.lwjgl.opengl.GL30C.GL_FRAMEBUFFER;
import static org.lwjgl.opengl.GL30C.glBindFramebuffer;
import static org.lwjgl.opengl.GL42.GL_LEQUAL;
import static org.lwjgl.opengl.GL42.GL_NOTEQUAL;
import static org.lwjgl.opengl.GL42.glDepthFunc;
import static org.lwjgl.opengl.GL42.*;
import static org.lwjgl.opengl.GL45.glClearNamedFramebufferfi;
import static org.lwjgl.opengl.GL45.glGetNamedFramebufferAttachmentParameteri;
import static org.lwjgl.opengl.GL45C.glBindTextureUnit;
import static org.lwjgl.opengl.GL45C.GL_CLIP_DEPTH_MODE;
import static org.lwjgl.opengl.GL45C.GL_ZERO_TO_ONE;

public abstract class AbstractRenderPipeline extends TrackedObject {
    public final RenderProperties properties;
    private final me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature worldCurvature;
    public final me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature worldCurvature(){return this.worldCurvature;}
    private final BooleanSupplier frexStillHasWork;

    private final AsyncNodeManager nodeManager;
    private final NodeCleaner nodeCleaner;
    private final HierarchicalOcclusionTraverser traversal;

    protected AbstractSectionRenderer<?,?> sectionRenderer;
    private DistantObjectRenderer objectRenderer;
    private boolean objectsDisabled;
    private float objectSourceU, objectSourceV;

    private final FullscreenBlit depthStencilSetup;
    private DepthSnapshot terrainSnapshot;
    private FullscreenBlit sableVanillaMask, sableDepth;
    private int vanillaTerrainDepth;

    public final DepthFramebuffer fb = new DepthFramebuffer(GL_DEPTH24_STENCIL8);

    protected final boolean deferTranslucency;

    protected AbstractRenderPipeline(RenderProperties properties, AsyncNodeManager nodeManager, NodeCleaner nodeCleaner, HierarchicalOcclusionTraverser traversal, BooleanSupplier frexSupplier, boolean deferTranslucency, me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature worldCurvature) {
        this.properties = properties;
        this.worldCurvature = worldCurvature;
        this.frexStillHasWork = frexSupplier;
        this.nodeManager = nodeManager;
        this.nodeCleaner = nodeCleaner;
        this.traversal = traversal;
        this.deferTranslucency = deferTranslucency;

        try {this.depthStencilSetup = new FullscreenBlit(properties, "voxy:post/fullscreen2.vert", "voxy:post/setup_stencil_depth.frag");}
        catch(RuntimeException | Error failure){this.fb.free();super.free0();throw failure;}
    }

    //Allows pipelines to configure model baking system
    public void setupExtraModelBakeryData(ModelBakerySubsystem modelService) {}

    public final void setSectionRenderer(AbstractSectionRenderer<?,?> sectionRenderer) {//Stupid java ordering not allowing something pre super
        if (this.sectionRenderer != null) throw new IllegalStateException();
        this.sectionRenderer = sectionRenderer;
    }

    //Called before the pipeline starts running, used to update uniforms etc
    public void preSetup(Viewport<?> viewport) {

    }

    protected abstract int setup(Viewport<?> viewport, int sourceFramebuffer, int srcWidth, int srcHeight);
    protected abstract void postOpaquePreTranslucent(Viewport<?> viewport, int sourceFrameBuffer);
    protected void finish(Viewport<?> viewport, int sourceFrameBuffer, int srcWidth, int srcHeight) {
        glDisable(GL_STENCIL_TEST);
        glBindFramebuffer(GL_FRAMEBUFFER, sourceFrameBuffer);
    }

    public void runPipeline(Viewport<?> viewport, int sourceFrameBuffer, int srcWidth, int srcHeight) {
        if (this.objectRenderer != null) this.objectRenderer.beginFrame();
        int depthTexture = this.setup(viewport, sourceFrameBuffer, srcWidth, srcHeight);

        var rs = ((AbstractSectionRenderer)this.sectionRenderer);
        GPUTiming.INSTANCE.marker("RO");
        rs.renderOpaque(viewport);
        if (this.sableDeferredFrame()) this.keepOpaqueStencil();
        var occlusionDebug = VoxyClient.getOcclusionDebugState();
        if (occlusionDebug==0) {
            GPUTiming.INSTANCE.marker("I");
            this.innerPrimaryWork(viewport, depthTexture);
            GPUTiming.INSTANCE.marker();
        }

        if (occlusionDebug<=1) {
            TimingStatistics.G.start();
            if (this.sableDeferredFrame()) this.keepOpaqueStencil();
            rs.buildDrawCalls(viewport);
            TimingStatistics.G.stop();
        }

        GPUTiming.INSTANCE.marker("TP");
        rs.renderTemporal(viewport);
        if (this.sableDeferredFrame()) {
            this.keepOpaqueStencil();
            glDepthFunc(this.properties.closerEqualDepthCompare());
        }

        rs.postOpaquePreperation(viewport);

        this.postOpaquePreTranslucent(viewport, sourceFrameBuffer);
        GPUTiming.INSTANCE.marker("RT");

        // Iris must copy the opaque source depth before deferred LOD water writes the translucent targets.
        boolean deferredInIris = this instanceof IrisVoxyRenderPipeline iris && iris.deferFrameTranslucents();
        if (!deferredInIris && !(this instanceof NormalRenderPipeline normal && normal.hasBeacons())) {
            this.renderTranslucent(viewport, this.sableDeferredFrame());
        }
        GPUTiming.INSTANCE.marker();

        this.finish(viewport, sourceFrameBuffer, srcWidth, srcHeight);
        glBindFramebuffer(GL_FRAMEBUFFER, sourceFrameBuffer);
    }

    final void captureTerrainDepth(int sourceDepth, int width, int height) {
        if (this.terrainSnapshot == null) this.terrainSnapshot = new DepthSnapshot(this.properties);
        this.terrainSnapshot.capture(sourceDepth, width, height);
    }

    final void runDeferredPipeline(Viewport<?> viewport, int sourceFramebuffer, int srcWidth, int srcHeight) {
        this.vanillaTerrainDepth = this.terrainSnapshot.texture();
        try {
            this.runPipeline(viewport, sourceFramebuffer, srcWidth, srcHeight);
        } finally {
            this.vanillaTerrainDepth = 0;
        }
    }

    protected final boolean sableDeferredFrame() { return this.vanillaTerrainDepth != 0; }

    protected static float sourceClearDepth(Viewport<?> viewport) {
        return viewport.vanillaProjection.m32() < 0 ? 1.0f : 0.0f;
    }

    protected void initDepthStencil(Viewport<?> viewport, int sourceFrameBuffer, int targetFb, int srcWidth, int srcHeight) {
        glDisable(GL_SCISSOR_TEST);
        glDepthMask(true);
        glStencilMask(0xFF);
        glClearNamedFramebufferfi(targetFb, GL_DEPTH_STENCIL, 0, this.properties.clearDepth(), 1);
        // using blit to copy depth from mismatched depth formats is not portable so instead a full screen pass is performed for a depth copy
        // the mismatched formats in this case is the d32 to d24s8
        glBindFramebuffer(GL30.GL_FRAMEBUFFER, targetFb);

        //If pixel passes, update stencil to 0 and set depth to 0
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(GL_ALWAYS);

        glEnable(GL_STENCIL_TEST);
        glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
        glStencilFunc(GL_ALWAYS, 0, 0xFF);
        glStencilMask(0xFF);


        int depthTexture = glGetNamedFramebufferAttachmentParameteri(sourceFrameBuffer, GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
        glBindSampler(0, DEPTH_SAMPLER);
        this.objectSourceU = (float)viewport.width / srcWidth;
        this.objectSourceV = (float)viewport.height / srcHeight;
        glColorMask(false,false,false,false);
        if (this.sableDeferredFrame()) {
            this.initSableDepth(viewport, depthTexture);
            this.keepOpaqueStencil();
        } else {
            this.depthStencilSetup.bind();
            glBindTextureUnit(0, depthTexture);
            glUniform2f(1, this.objectSourceU, this.objectSourceV);
            this.depthStencilSetup.blit();
            // Make Voxy terrain render only where there isn't vanilla terrain.
            glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
            glStencilFunc(GL_EQUAL, 1, 0xFF);
        }

        glDepthFunc(this.properties.closerEqualDepthCompare());
        glColorMask(true,true,true,true);
    }

    private void initSableDepth(Viewport<?> viewport, int depthTexture) {
        if (this.sableVanillaMask == null) {
            this.sableVanillaMask = new FullscreenBlit(this.properties, "voxy:post/setup_sable_vanilla_mask.frag");
        }
        if (this.sableDepth == null) {
            this.sableDepth = new FullscreenBlit(this.properties, "voxy:post/setup_sable_depth.frag", builder -> {
                if (this.hasTAA()) builder.define("SABLE_TAA").replace("/* SABLE_TAA_FUNCTION */", this.taaFunction("sableTaaShift"));
            });
        }
        glDisable(GL_CULL_FACE);
        glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
        glBindTextureUnit(0, this.vanillaTerrainDepth);
        glBindTextureUnit(1, depthTexture);
        glBindSampler(1, DEPTH_SAMPLER);
        float sourceClear = sourceClearDepth(viewport);
        this.sableVanillaMask.bind();
        glUniform1f(0, sourceClear);
        this.sableVanillaMask.blit();

        glStencilFunc(GL_EQUAL, 1, 0xFF);
        glStencilOp(GL_KEEP, GL_KEEP, GL_INVERT);
        glStencilMask(0x03);
        this.sableDepth.bind();
        boolean zeroToOne = glGetInteger(GL_CLIP_DEPTH_MODE) == GL_ZERO_TO_ONE;
        glUniform1f(0, sourceClear);
        glUniform2f(1, zeroToOne ? 1 : 2, zeroToOne ? 0 : -1);
        glUniform2f(2, viewport.width, viewport.height);
        viewport.vanillaProjection.invert(this.scratchMat).getToAddress(SCRATCH);
        nglUniformMatrix4fv(3, 1, false, SCRATCH);
        viewport.projection.getToAddress(SCRATCH);
        nglUniformMatrix4fv(4, 1, false, SCRATCH);
        if (this.hasTAA()) this.bindUniforms();
        this.sableDepth.blit();
        glBindSampler(1, 0);
    }

    protected final void useOpaqueStencil() {
        if (!this.sableDeferredFrame()) return;
        glEnable(GL_STENCIL_TEST);
        glStencilFunc(GL_LEQUAL, 1, 0xFF);
        glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
        glStencilMask(0x01);
        glDepthFunc(this.properties.closerDepthCompare());
    }

    private void keepOpaqueStencil() {
        glEnable(GL_STENCIL_TEST);
        glStencilFunc(GL_LEQUAL, 1, 0xFF);
        glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
        glStencilMask(0x00);
    }

    protected final void renderTranslucent(Viewport<?> viewport, boolean terrainStencil) {
        if (terrainStencil) {
            glEnable(GL_STENCIL_TEST);
            glStencilFunc(GL_EQUAL, 1, 0x01);
            glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
            glStencilMask(0x00);
        }
        ((AbstractSectionRenderer) this.sectionRenderer).renderTranslucent(viewport);
    }

    protected final void writeStencilDepth(FullscreenBlit shader, int reference, int mask) {
        this.fb.bind();
        glDisable(GL_CULL_FACE);
        glEnable(GL_DEPTH_TEST);
        glEnable(GL_STENCIL_TEST);
        glStencilFunc(GL_EQUAL, reference, mask);
        glStencilOp(GL_KEEP, GL_KEEP, GL_KEEP);
        glStencilMask(0x00);
        glDepthFunc(GL_ALWAYS);
        glDepthMask(true);
        glColorMask(false, false, false, false);
        shader.blit();
        glColorMask(true, true, true, true);
        glDepthFunc(this.properties.closerEqualDepthCompare());
    }

    private static final long SCRATCH = MemoryUtil.nmemAlloc(4*4*4);
    private final Matrix4f scratchMat = new Matrix4f();
    protected void transformBlitDepth(FullscreenBlit blitShader, int srcDepthTex, int dstFB, Viewport<?> viewport, Matrix4f targetTransform) {
        // at this point the dst frame buffer doesn't have a stencil attachment so we don't need to keep the stencil test on for the blit
        // in the worst case the dstFB does have a stencil attachment causing this pass to become 'corrupted'
        glDisable(GL_STENCIL_TEST);
        glBindFramebuffer(GL30.GL_FRAMEBUFFER, dstFB);

        blitShader.bind();
        glBindTextureUnit(0, srcDepthTex);
        glBindSampler(0, DEPTH_SAMPLER);
        viewport.MVP.invert(this.scratchMat).getToAddress(SCRATCH);
        nglUniformMatrix4fv(1, 1, false, SCRATCH);//inverse fromProjection
        targetTransform.getToAddress(SCRATCH);//new Matrix4f(tooProjection).mul(vp.modelView).get(data);
        nglUniformMatrix4fv(2, 1, false, SCRATCH);//tooProjection

        glEnable(GL_DEPTH_TEST);
        glDepthFunc(this.properties.closerEqualDepthCompare());
        glDepthMask(true);
        blitShader.blit();
        glDisable(GL_STENCIL_TEST);
        glDisable(GL_DEPTH_TEST);
    }

    protected void innerPrimaryWork(Viewport<?> viewport, int depthBuffer) {

        //Compute the mip chain
        viewport.hiZBuffer.buildMipChain(depthBuffer, viewport.width, viewport.height);

        do {
            TimingStatistics.main.stop();
            TimingStatistics.dynamic.start();

            TimingStatistics.D.start();
            //Tick download stream
            DownloadStream.INSTANCE.tick();
            TimingStatistics.D.stop();

            this.nodeManager.tick(this.traversal.getNodeBuffer(), this.nodeCleaner);
            //glFlush();

            this.nodeCleaner.tick(this.traversal.getNodeBuffer());//Probably do this here??

            TimingStatistics.dynamic.stop();
            TimingStatistics.main.start();

            glMemoryBarrier(GL_FRAMEBUFFER_BARRIER_BIT | GL_PIXEL_BUFFER_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT);

            TimingStatistics.F.start();
            this.traversal.doTraversal(viewport);
            TimingStatistics.F.stop();
        } while (this.frexStillHasWork.getAsBoolean());
    }

    @Override
    protected void free0() {
        if (this.terrainSnapshot != null) this.terrainSnapshot.free();
        if (this.sableVanillaMask != null) this.sableVanillaMask.delete();
        if (this.sableDepth != null) this.sableDepth.delete();
        if (this.objectRenderer != null) this.objectRenderer.free();
        this.fb.free();
        if(this.sectionRenderer!=null)this.sectionRenderer.free();
        this.depthStencilSetup.delete();
        super.free0();
    }

    public void addDebug(List<String> debug) {
        this.sectionRenderer.addDebug(debug);
        this.traversal.addDebug(debug);
        RenderStatistics.addDebug(debug);
    }

    /** Lazily allocated; consumers must reacquire after renderer/resource reload. */
    public DistantObjectRenderer getObjectRenderer() {
        if (!this.supportsObjects()) throw new IllegalStateException("Noxy object rendering is unavailable");
        return this.objectRenderer;
    }

    protected boolean canSupportObjects() { return true; }

    public final boolean supportsObjects() {
        if (this.objectsDisabled || !this.canSupportObjects()) return false;
        if (this.objectRenderer != null) return true;
        RenderSystem.assertOnRenderThread();
        try {
            this.objectRenderer = new DistantObjectRenderer(this);
            return true;
        } catch (RuntimeException | LinkageError failure) {
            this.objectsDisabled = true;
            Logger.warn("Disabling distant objects for this render pipeline", failure);
            return false;
        }
    }
    public String patchObjectShader(String input) { return null; }
    public int blockMaterialId(net.minecraft.world.level.block.state.BlockState state) { return 0; }
    protected boolean hasObjectInstances() { return this.objectRenderer != null && this.objectRenderer.hasInstances(); }
    protected int objectFrameDepth() { return this.objectRenderer == null ? 0 : this.objectRenderer.frameDepthTexture(); }
    public int objectDepthTexture() { return this.objectFrameDepth(); }
    public int objectMotionTexture() { return this.objectRenderer == null ? 0 : this.objectRenderer.frameMotionTexture(); }
    public int objectColourOutputs() { return 1; }

    protected void renderObjects(Viewport<?> viewport, int sourceFramebuffer, int targetFramebuffer, int... colours) {
        this.bindObjectUniforms();
        this.objectRenderer.render(viewport, sourceFramebuffer, targetFramebuffer, this.fb.getDepthTex().id,
                colours, viewport.vanillaProjection, this.objectSourceU, this.objectSourceV);
    }
    protected void bindObjectUniforms() {}

    //Binds the framebuffer and any other bindings needed for rendering
    public abstract void setupAndBindOpaque(Viewport<?> viewport);
    public abstract void setupAndBindTranslucent(Viewport<?> viewport);


    public void bindUniforms() {
        this.bindUniforms(-1);
    }

    public void bindUniforms(int index) {
    }

    public boolean hasTAA() {
        return false;
    }

    //null means no function, otherwise return the taa injection function
    public String taaFunction(String functionName) {
        return this.taaFunction(-1, functionName);
    }

    public String taaFunction(int uboBindingPoint, String functionName) {
        return null;
    }

    //null means dont transform the shader
    public String patchOpaqueShader(AbstractSectionRenderer<?,?> renderer, String input) {
        return null;
    }

    //Returning null means apply the same patch as the opaque
    public String patchTranslucentShader(AbstractSectionRenderer<?,?> renderer, String input) {
        return null;
    }

    //Null means no scaling factor
    public float[] getRenderScalingFactor() {return null;}

}
