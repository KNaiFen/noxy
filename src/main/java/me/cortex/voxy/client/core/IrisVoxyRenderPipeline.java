package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlStateGuard;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.beacon.SeenBeacons;
import me.cortex.voxy.client.core.rendering.shadow.LodShadowRenderer;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.util.DepthFramebuffer;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL30;

import java.util.List;
import java.util.function.BooleanSupplier;

import static org.lwjgl.opengl.GL11.GL_DEPTH_BUFFER_BIT;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL31.GL_UNIFORM_BUFFER;
import static org.lwjgl.opengl.GL45C.*;
import static me.cortex.voxy.client.core.rendering.post.DepthSnapshot.DEPTH_SAMPLER;

public class IrisVoxyRenderPipeline extends AbstractRenderPipeline {
    private final IrisVoxyRenderPipelineData data;
    @Override public int objectColourOutputs() { return this.data.opaqueDrawTargets.length; }
    private final LodShadowRenderer shadows;
    private final HierarchicalOcclusionTraverser shadowTraversal;

    public LodShadowRenderer getShadows() { return this.shadows; }
    public boolean needsAccurateCurvatureShadows(Viewport<?> viewport) {
        return this.worldCurvature().enabled()&&this.shadows!=null&&this.shadows.needsCurvatureRefresh(viewport);
    }
    private final FullscreenBlit depthBlit;
    public final DepthFramebuffer fbTranslucent = new DepthFramebuffer(this.fb.getFormat());

    private FullscreenBlit depthFar;
    private FullscreenBlit clearOverriddenSourceDepth;
    private GlTexture stencilView;
    private int stencilViewSource;
    private boolean pendingTranslucents;

    private final GlBuffer shaderUniforms;
    private NormalBeaconCore beaconCore;
    private boolean beaconDisabled;
    private int beaconSource;
    private static final int UNIFORM_BINDING_POINT = 7;
    private final GlStateGuard beaconState = new GlStateGuard();
    private final boolean beacons;
    public boolean hasBeacons(){return this.beacons;}
    boolean usesViewportDimensions() { return this.data.useViewportDims; }

    public IrisVoxyRenderPipeline(RenderProperties properties, IrisVoxyRenderPipelineData data, AsyncNodeManager nodeManager, NodeCleaner nodeCleaner, HierarchicalOcclusionTraverser traversal, BooleanSupplier frexSupplier) {
        super(properties, nodeManager, nodeCleaner, traversal, frexSupplier, data.shouldDeferTranslucency()||
                SeenBeacons.enabled()&&data.beaconCore, effectiveCurvature(data));
        var rollback=new java.util.ArrayDeque<Runnable>();
        rollback.push(super::free0);rollback.push(this.fbTranslucent::free);
        try {
        this.data = data;
        this.beacons=SeenBeacons.enabled()&&data.beaconCore;
        var curvature=this.worldCurvature();
        if(curvature.enabled())this.data.worldCurvatureUniform.set(curvature.protectedRadiusBlocks(),curvature.inverseTwoRadius(),1,0);
        if (this.data.thePipeline != null) {
            throw new IllegalStateException("Pipeline data already bound");
        }

        //Bind the drawbuffers
        var oDT = this.data.opaqueDrawTargets;
        int[] binding = new int[oDT.length];
        for (int i = 0; i < oDT.length; i++) {
            binding[i] = GL30.GL_COLOR_ATTACHMENT0+i;
            glNamedFramebufferTexture(this.fb.framebuffer.id, GL30.GL_COLOR_ATTACHMENT0+i, oDT[i], 0);
        }
        glNamedFramebufferDrawBuffers(this.fb.framebuffer.id, binding);

        var tDT = this.data.translucentDrawTargets;
        binding = new int[tDT.length];
        for (int i = 0; i < tDT.length; i++) {
            binding[i] = GL30.GL_COLOR_ATTACHMENT0+i;
            glNamedFramebufferTexture(this.fbTranslucent.framebuffer.id, GL30.GL_COLOR_ATTACHMENT0+i, tDT[i], 0);
        }
        glNamedFramebufferDrawBuffers(this.fbTranslucent.framebuffer.id, binding);

        this.fb.framebuffer.verify();
        this.fbTranslucent.framebuffer.verify();

        if (data.getUniforms() != null) {
            this.shaderUniforms = new GlBuffer(data.getUniforms().size());
            rollback.push(this.shaderUniforms::free);
        } else {
            this.shaderUniforms = null;
        }

        if (!this.data.skipShaderDepthHackFix) {
            this.depthFar = new FullscreenBlit(properties, "voxy:post/depth_far.frag");
            rollback.push(this.depthFar::delete);
        }

        this.depthBlit = new FullscreenBlit(properties, "voxy:post/blit_texture_depth_cutout.frag");
        rollback.push(this.depthBlit::delete);
        this.shadowTraversal = traversal;
        this.shadows = NoxyRenderConfig.CONFIG.terrainShadows && data.shadowOptions.lodShadowResolution != 0
                ? new LodShadowRenderer(data.shadowOptions,this.worldCurvature()) : null;
        this.data.thePipeline = this;
        }catch(RuntimeException | Error failure){
            while(!rollback.isEmpty())try{rollback.pop().run();}catch(RuntimeException | Error cleanup){failure.addSuppressed(cleanup);}
            throw failure;
        }
    }

    private static me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature effectiveCurvature(IrisVoxyRenderPipelineData data) {
        var requested=data.worldCurvature;
        if(!requested.enabled())return me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature.OFF;
        String reason=null;
        if(requested.contract()!=1||requested.radiusBlocks()!=32768||requested.protectedRadiusBlocks()!=256)
            reason="unsupported contract; requires contract1, radius32768, protection base256 / 不支持的合同，要求合同1、半径32768、基础保护范围256";
        else if(me.cortex.voxy.client.config.VoxyConfig.CONFIG.sectionRenderDistance>4)
            reason="LOD render distance exceeds2048 blocks / LOD渲染距离超过2048格";
        else if(data.resolutionScale[0]!=1||data.resolutionScale[1]!=1)
            reason="requires native resolution / 需要原生分辨率";
        if(reason!=null){
            me.cortex.voxy.common.Logger.warn("World curvature disabled / 世界曲率已关闭: "+reason);
            return me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature.OFF;
        }
        float protection=Math.max(256,16*(net.minecraft.client.Minecraft.getInstance().options.getEffectiveRenderDistance()+2));
        return new me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature(1,true,32768,protection);
    }

    @Override
    public void setupExtraModelBakeryData(ModelBakerySubsystem modelService) {
        modelService.factory.setCustomBlockStateMapping(WorldRenderingSettings.INSTANCE.getBlockStateIds());
    }

    @Override
    public int blockMaterialId(BlockState state) {
        if (state == null) return 0;
        var ids = WorldRenderingSettings.INSTANCE.getBlockStateIds();
        if (ids == null || !ids.containsKey(state)) return 0;
        int id = ids.getInt(state);
        return id > 0 ? id : 0;
    }

    @Override
    public void free() {
        this.clearDeferredTranslucents();
        if(this.beaconCore!=null)this.beaconCore.free();
        if (this.shadows != null) this.shadows.free();
        if (this.data.thePipeline != this) {
            throw new IllegalStateException();
        }
        this.data.thePipeline = null;

        this.depthBlit.delete();
        this.fbTranslucent.free();

        if (this.depthFar != null) this.depthFar.delete();
        if (this.clearOverriddenSourceDepth != null) this.clearOverriddenSourceDepth.delete();
        if (this.stencilView != null) this.stencilView.free();

        if (this.shaderUniforms != null) {
            this.shaderUniforms.free();
        }

        super.free0();
    }

    @Override
    public void preSetup(Viewport<?> viewport) {
        super.preSetup(viewport);
        if (this.shaderUniforms != null) {
            //Update the uniforms
            long ptr = UploadStream.INSTANCE.uploadTo(this.shaderUniforms);
            this.data.getUniforms().updater().accept(ptr);
            UploadStream.INSTANCE.commit();
        }
    }

    @Override
    protected int setup(Viewport<?> viewport, int sourceFramebuffer, int srcWidth, int srcHeight) {
        if(this.beaconCore!=null)this.beaconCore.beginFrame();
        if (this.fb.resize(viewport.width, viewport.height) && this.stencilView != null) {
            this.stencilView.free();
            this.stencilView = null;
        }
        this.fbTranslucent.resize(viewport.width, viewport.height);

        if (false) {//TODO: only do this if shader specifies
            //Clear the colour component
            glBindFramebuffer(GL_FRAMEBUFFER, this.fb.framebuffer.id);
            glClearColor(0, 0, 0, 0);
            glClear(GL_COLOR_BUFFER_BIT);
        }

        if (!this.data.useViewportDims) {
            srcWidth = viewport.width;
            srcHeight = viewport.height;
        }
        this.initDepthStencil(viewport, sourceFramebuffer, this.fb.framebuffer.id, srcWidth, srcHeight);
        return this.fb.getDepthTex().id;
    }

    @Override
    protected void postOpaquePreTranslucent(Viewport<?> viewport, int sourceFrameBuffer) {
        boolean sable = this.sableDeferredFrame();
        if (sable) {
            if (this.depthFar == null) this.depthFar = new FullscreenBlit(this.properties, "voxy:post/depth_far.frag");
            if (this.data.skipShaderDepthHackFix) this.writeStencilDepth(this.depthFar, 2, 0xFF);
            else this.writeStencilDepth(this.depthFar, 0, 0x01);
        } else if (this.depthFar != null && !this.data.skipShaderDepthHackFix) {
            this.fb.bind();
            glEnable(GL_DEPTH_TEST);
            glColorMask(false, false, false, false);
            glDepthFunc(GL_ALWAYS);
            glDepthMask(true);
            glStencilFunc(GL_EQUAL, 0, 0xFF);
            this.depthFar.blit();
            glStencilFunc(GL_EQUAL, 1, 0xFF);
            glDepthFunc(this.properties.closerEqualDepthCompare());
            glColorMask(true, true, true, true);
        }

        if (sable && !this.data.renderToVanillaDepth) this.clearOverriddenSourceDepth(viewport, sourceFrameBuffer);

        glTextureBarrier();

        if (this.hasObjectInstances()) this.renderObjects(viewport, sourceFrameBuffer, this.fb.framebuffer.id, this.data.opaqueDrawTargets);

        int msk = GL_DEPTH_BUFFER_BIT|GL_STENCIL_BUFFER_BIT;
        if (true) {//TODO: make shader specified
            if (false) {//TODO: only do this if shader specifies
                glBindFramebuffer(GL_FRAMEBUFFER, this.fbTranslucent.framebuffer.id);
                glClearColor(0, 0, 0, 0);
                glClear(GL_COLOR_BUFFER_BIT);
            }
        } else {
            msk |= GL_COLOR_BUFFER_BIT;
        }
        glBlitNamedFramebuffer(this.fb.framebuffer.id, this.fbTranslucent.framebuffer.id, 0,0, viewport.width, viewport.height, 0,0, viewport.width, viewport.height, msk, GL_NEAREST);
    }

    private void clearOverriddenSourceDepth(Viewport<?> viewport, int sourceFramebuffer) {
        var depth = this.fb.getDepthTex();
        if (this.stencilView == null || this.stencilViewSource != depth.id) {
            if (this.stencilView != null) this.stencilView.free();
            this.stencilView = depth.createView();
            this.stencilViewSource = depth.id;
            glTextureParameteri(this.stencilView.id, GL_DEPTH_STENCIL_TEXTURE_MODE, GL_STENCIL_INDEX);
        }
        if (this.clearOverriddenSourceDepth == null) {
            this.clearOverriddenSourceDepth = new FullscreenBlit(this.properties, "voxy:post/clear_sable_overridden_depth.frag");
        }

        glBindFramebuffer(GL_FRAMEBUFFER, sourceFramebuffer);
        glViewport(0, 0, viewport.width, viewport.height);
        glEnable(GL_SCISSOR_TEST);
        glScissor(0, 0, viewport.width, viewport.height);
        glDisable(GL_STENCIL_TEST);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(GL_ALWAYS);
        glDepthMask(true);
        glColorMask(false, false, false, false);
        // The view aliases the stencil attachment written by the opaque pass.
        glTextureBarrier();
        glBindTextureUnit(0, this.stencilView.id);
        glBindSampler(0, DEPTH_SAMPLER);
        this.clearOverriddenSourceDepth.bind();
        glUniform1f(0, sourceClearDepth(viewport));
        this.clearOverriddenSourceDepth.blit();
        glDisable(GL_SCISSOR_TEST);
        this.fb.bind();
        glColorMask(true, true, true, true);
        glDepthFunc(this.properties.closerEqualDepthCompare());
    }

    @Override
    protected void finish(Viewport<?> viewport, int sourceFrameBuffer, int srcWidth, int srcHeight) {
        if (this.shadows != null) {
            this.shadows.render(viewport, this.shadowTraversal,
                    (BasicSectionGeometryData) this.sectionRenderer.getGeometryManager(), this.sectionRenderer.getModelStore());
        }
        if (this.data.renderToVanillaDepth && srcWidth == viewport.width  && srcHeight == viewport.height) {//We can only depthblit out if destination size is the same
            glColorMask(false, false, false, false);
            this.transformBlitDepth(this.depthBlit,
                    this.fbTranslucent.getDepthTex().id, sourceFrameBuffer,
                    viewport, new Matrix4f(viewport.vanillaProjection).mul(viewport.modelView));
            glColorMask(true, true, true, true);
        } else {
            // normally disabled by AbstractRenderPipeline but since we are skipping it we do it here
            glDisable(GL_STENCIL_TEST);
            glDisable(GL_DEPTH_TEST);
        }
        if(this.beacons)this.beaconSource=sourceFrameBuffer;
    }

    /** Before Iris copies opaque depth and runs deferred lighting, after native beam ownership is known. */
    public void renderBeaconsBeforeTranslucents(Viewport<?> viewport,float partial){
        if(!this.beacons||this.beaconDisabled)return;
        try (var state = this.captureState(this.beaconState)) {
            if(this.beaconCore==null){
                try{this.beaconCore=new NormalBeaconCore(this.properties,this);}
                catch(RuntimeException | LinkageError failure){
                    this.beaconDisabled=true;
                    Logger.warn("Disabling distant beacons for this Iris render pipeline", failure);
                    return;
                }
            }
            int source=glGetNamedFramebufferAttachmentParameteri(this.beaconSource,GL_DEPTH_ATTACHMENT,GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
            glViewport(0,0,viewport.width,viewport.height);
            this.doBindings();
            this.beaconCore.render(viewport,this.data.opaqueDrawTargets[0],this.fb.getDepthTex().id,source,0,partial);
            this.beaconCore.merge(this.fb.framebuffer.id);
            this.beaconCore.merge(this.fbTranslucent.framebuffer.id);
            this.beaconCore.bridgeSource(viewport,this.beaconSource);
        }
    }

    boolean deferFrameTranslucents() {
        this.pendingTranslucents = this.deferTranslucency || this.sableDeferredFrame() && !this.data.renderToVanillaDepth;
        return this.pendingTranslucents;
    }

    public boolean hasPendingDeferredTranslucents() { return this.pendingTranslucents; }

    void clearDeferredTranslucents() { this.pendingTranslucents = false; }

    public void renderDeferredTranslucents(Viewport<?> viewport) {
        if (!this.pendingTranslucents) return;
        this.clearDeferredTranslucents();
        try (var state = this.captureState(this.beaconState)) {
            glViewport(0, 0, viewport.width, viewport.height);
            glDisable(GL_SCISSOR_TEST);
            glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
            useTranslucentStencil();
            ((AbstractSectionRenderer)this.sectionRenderer).renderTranslucent(viewport);
        }
    }

    GlStateGuard captureState(GlStateGuard state) {
        var images = this.data.getImageSet();
        var ssbos = this.data.getSsboSet();
        return state.capture(images == null ? List.of() : images.targets(), ssbos == null ? 0 : ssbos.count());
    }


    public void prepareAccurateCurvatureShadows(Viewport<?> viewport,Matrix4f currentLight) {
        if(this.shadows!=null)this.shadows.renderAccurate(viewport,this.shadowTraversal,(BasicSectionGeometryData)this.sectionRenderer.getGeometryManager(),this.sectionRenderer.getModelStore(),currentLight);
    }

    @Override
    public void bindUniforms() {
        this.bindUniforms(UNIFORM_BINDING_POINT);
    }

    @Override
    public void bindUniforms(int bindingPoint) {
        if (this.shaderUniforms != null) {
            GL30.glBindBufferBase(GL_UNIFORM_BUFFER, bindingPoint, this.shaderUniforms.id);// todo: dont randomly select this to 5
        }
    }

    private void doBindings() {
        this.bindUniforms();
        if (this.data.getSsboSet() != null) {
            this.data.getSsboSet().bindingFunction().accept(GlStateGuard.IRIS_SSBO_BASE);
        }
        if (this.data.getImageSet() != null) {
            this.data.getImageSet().bindingFunction().accept(GlStateGuard.IRIS_TEXTURE_BASE);
        }
    }
    @Override
    public void setupAndBindOpaque(Viewport<?> viewport) {
        this.fb.bind();
        this.useOpaqueStencil();
        this.doBindings();
    }

    @Override
    public void setupAndBindTranslucent(Viewport<?> viewport) {
        this.fbTranslucent.bind();
        this.doBindings();
        if (this.data.getBlender() != null) {
            this.data.getBlender().run();
        }
    }

    @Override
    public void addDebug(List<String> debug) {
        debug.add("Using: " + this.getClass().getSimpleName());
        super.addDebug(debug);
        if (this.shadows != null) this.shadows.addDebug(debug);
    }


    private StringBuilder buildGenericShaderHeader(AbstractSectionRenderer<?, ?> renderer, String input) {
        StringBuilder builder = new StringBuilder(input).append("\n\n\n");

        if (this.data.getUniforms() != null) {
            builder.append("layout(binding = "+UNIFORM_BINDING_POINT+", std140) uniform ShaderUniformBindings ")
                    .append(this.data.getUniforms().layout())
                    .append(";\n\n");
        }

        if (this.data.getSsboSet() != null) {
            builder.append("#define BUFFER_BINDING_INDEX_BASE 10\n");//TODO: DONT RANDOMLY MAKE THIS 10
            builder.append(this.data.getSsboSet().layout()).append("\n\n");
        }

        if (this.data.getImageSet() != null) {
            builder.append("#define BASE_SAMPLER_BINDING_INDEX 6\n");//TODO: DONT RANDOMLY MAKE THIS 6
            builder.append(this.data.getImageSet().layout()).append("\n\n");
        }

        return builder.append("\n\n");
    }

    @Override
    protected boolean canSupportObjects() { return this.data.objectFragPatch() != null; }

    @Override
    protected void bindObjectUniforms() { this.doBindings(); }

    @Override
    public String patchObjectShader(String input) {
        return this.buildGenericShaderHeader(null, input).append(this.data.objectFragPatch()).toString();
    }



    @Override
    public String patchOpaqueShader(AbstractSectionRenderer<?, ?> renderer, String input) {
        var builder = this.buildGenericShaderHeader(renderer, input);

        builder.append(this.data.opaqueFragPatch());

        return builder.toString();
    }

    @Override
    public String patchTranslucentShader(AbstractSectionRenderer<?, ?> renderer, String input) {
        if (this.data.translucentFragPatch() == null) return null;

        var builder = this.buildGenericShaderHeader(renderer, input);
        builder.append(this.data.translucentFragPatch());
        return builder.toString();
    }

    @Override
    public boolean hasTAA() {
        return this.data.TAA != null;
    }

    @Override
    public String taaFunction(String functionName) {
        return this.taaFunction(UNIFORM_BINDING_POINT, functionName);
    }

    @Override
    public String taaFunction(int uboBindingPoint, String functionName) {
        if (this.data.TAA == null) {
            return null;
        }

        var builder = new StringBuilder();

        if (this.data.getUniforms() != null) {
            builder.append("layout(binding = "+uboBindingPoint+", std140) uniform ShaderUniformBindings ")
                    .append(this.data.getUniforms().layout())
                    .append(";\n\n");
        }

        builder.append("vec2 ").append(functionName).append("()\n");
        builder.append(this.data.TAA);
        builder.append("\n");
        return builder.toString();
    }

    @Override
    public float[] getRenderScalingFactor() {
        return this.data.resolutionScale;
    }
}
