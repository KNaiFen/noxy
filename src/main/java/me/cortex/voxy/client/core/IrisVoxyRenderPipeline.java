package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.beacon.SeenBeacons;
import me.cortex.voxy.client.core.rendering.shadow.LodShadowRenderer;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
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
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL30;

import java.util.List;
import java.util.function.BooleanSupplier;

import static org.lwjgl.opengl.GL11.GL_DEPTH_BUFFER_BIT;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL31.GL_UNIFORM_BUFFER;
import static org.lwjgl.opengl.GL45C.*;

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

    private final FullscreenBlit shaderDepthHackFixTransformBlit;

    private final GlBuffer shaderUniforms;
    private NormalBeaconCore beaconCore;
    private int beaconSource;
    private int beaconActiveTexture, beaconGenericUniform;
    private static final int UNIFORM_BINDING_POINT = 7;
    private final int[] beaconViewport = new int[4];
    private final int[] beaconUniformSlots = {0, UNIFORM_BINDING_POINT};
    private final int[] beaconUniformBindings = new int[2];
    private final long[] beaconUniformStarts = new long[2], beaconUniformSizes = new long[2];
    private final int[] beaconBindings = new int[16];
    private final int[][] beaconBlend;
    private final boolean beacons;
    public boolean hasBeacons(){return this.beacons;}

    public IrisVoxyRenderPipeline(RenderProperties properties, IrisVoxyRenderPipelineData data, AsyncNodeManager nodeManager, NodeCleaner nodeCleaner, HierarchicalOcclusionTraverser traversal, BooleanSupplier frexSupplier) {
        super(properties, nodeManager, nodeCleaner, traversal, frexSupplier, data.shouldDeferTranslucency()||
                SeenBeacons.enabled()&&data.beaconCore, effectiveCurvature(data));
        var rollback=new java.util.ArrayDeque<Runnable>();
        rollback.push(super::free0);rollback.push(this.fbTranslucent::free);
        try {
        this.data = data;
        this.beacons=SeenBeacons.enabled()&&data.beaconCore;
        this.beaconBlend = new int[this.beacons ? glGetInteger(GL_MAX_DRAW_BUFFERS) : 0][5];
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
            this.shaderDepthHackFixTransformBlit = new FullscreenBlit(properties, "voxy:post/fullscreen2.vert", "voxy:post/noop.frag");
            rollback.push(this.shaderDepthHackFixTransformBlit::delete);
        } else {
            this.shaderDepthHackFixTransformBlit = null;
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
    public void free() {
        if(this.beaconCore!=null)this.beaconCore.free();
        if (this.shadows != null) this.shadows.free();
        if (this.data.thePipeline != this) {
            throw new IllegalStateException();
        }
        this.data.thePipeline = null;

        this.depthBlit.delete();
        this.fbTranslucent.free();

        if (this.shaderDepthHackFixTransformBlit != null) {
            this.shaderDepthHackFixTransformBlit.delete();
        }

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
        this.fb.resize(viewport.width, viewport.height);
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
        this.initDepthStencil(sourceFramebuffer, this.fb.framebuffer.id, srcWidth, srcHeight, viewport.width, viewport.height);
        return this.fb.getDepthTex().id;
    }

    @Override
    protected void postOpaquePreTranslucent(Viewport<?> viewport, int sourceFrameBuffer) {
        if (this.shaderDepthHackFixTransformBlit != null) {
            this.fb.bind();
            glEnable(GL_DEPTH_TEST);
            glColorMask(false, false, false, false);
            glDepthFunc(GL_ALWAYS);
            glStencilFunc(GL_EQUAL, 0, 0xFF);//set the depth to 1 where the mask is 0
            this.shaderDepthHackFixTransformBlit.blit();
            glStencilFunc(GL_EQUAL, 1, 0xFF);//revert the mask test
            glDepthFunc(this.properties.closerEqualDepthCompare());
            glColorMask(true, true, true, true);
        }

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

    @Override
    protected void finish(Viewport<?> viewport, int sourceFrameBuffer, int srcWidth, int srcHeight) {
        if (this.shadows != null) {
            this.shadows.render(viewport, this.shadowTraversal,
                    (BasicSectionGeometryData) this.sectionRenderer.getGeometryManager(), this.sectionRenderer.getModelStore());
        }
        if (this.data.renderToVanillaDepth && srcWidth == viewport.width  && srcHeight == viewport.height) {//We can only depthblit out if destination size is the same
            glColorMask(false, false, false, false);
            AbstractRenderPipeline.transformBlitDepth(this.depthBlit,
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
        if(!this.beacons)return;
        this.captureBeaconState();
        try {
            int source=glGetNamedFramebufferAttachmentParameteri(this.beaconSource,GL_DEPTH_ATTACHMENT,GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
            glViewport(0,0,viewport.width,viewport.height);
            if(this.beaconCore==null)this.beaconCore=new NormalBeaconCore(this.properties,this);
            this.doBindings();
            this.beaconCore.render(viewport,this.data.opaqueDrawTargets[0],this.fb.getDepthTex().id,source,0,partial);
            this.beaconCore.merge(this.fb.framebuffer.id);
            this.beaconCore.merge(this.fbTranslucent.framebuffer.id);
            this.beaconCore.bridgeSource(viewport,this.beaconSource);
        } finally {
            this.restoreBeaconState();
        }
    }

    public void renderBeaconTranslucents(Viewport<?> viewport){
        if(!this.beacons)return;
        this.captureBeaconState();
        try {
            glEnable(GL_STENCIL_TEST);glStencilFunc(GL_EQUAL,1,255);glStencilOp(GL_KEEP,GL_KEEP,GL_KEEP);
            ((AbstractSectionRenderer)this.sectionRenderer).renderTranslucent(viewport);
        } finally {
            this.restoreBeaconState();
        }
    }

    private void captureBeaconState() {
        this.beaconActiveTexture = glGetInteger(GL_ACTIVE_TEXTURE);
        glGetIntegerv(GL_VIEWPORT, this.beaconViewport);
        for (int i = 0; i < this.beaconBindings.length; i++) this.beaconBindings[i] = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, i);
        this.beaconGenericUniform = glGetInteger(GL_UNIFORM_BUFFER_BINDING);
        for (int i = 0; i < this.beaconUniformSlots.length; i++) {
            int slot = this.beaconUniformSlots[i];
            this.beaconUniformBindings[i] = glGetIntegeri(GL_UNIFORM_BUFFER_BINDING, slot);
            this.beaconUniformStarts[i] = glGetInteger64i(GL_UNIFORM_BUFFER_START, slot);
            this.beaconUniformSizes[i] = glGetInteger64i(GL_UNIFORM_BUFFER_SIZE, slot);
        }
        for (int i = 0; i < this.beaconBlend.length; i++) {
            int[] state = this.beaconBlend[i];
            state[0] = glIsEnabledi(GL_BLEND, i) ? 1 : 0;
            state[1] = glGetIntegeri(GL_BLEND_SRC_RGB, i);
            state[2] = glGetIntegeri(GL_BLEND_DST_RGB, i);
            state[3] = glGetIntegeri(GL_BLEND_SRC_ALPHA, i);
            state[4] = glGetIntegeri(GL_BLEND_DST_ALPHA, i);
        }
    }

    private void restoreBeaconState(){
        glBindFramebuffer(GL_FRAMEBUFFER,this.beaconSource);glUseProgram(0);glEnable(GL_DEPTH_TEST);glDisable(GL_STENCIL_TEST);
        com.mojang.blaze3d.platform.GlStateManager._glBindVertexArray(0);
        glViewport(this.beaconViewport[0], this.beaconViewport[1], this.beaconViewport[2], this.beaconViewport[3]);
        for(int i=0;i<12;i++){glBindTextureUnit(i,0);glBindSampler(i,0);}
        com.mojang.blaze3d.platform.GlStateManager._activeTexture(this.beaconActiveTexture);
        glActiveTexture(this.beaconActiveTexture);
        for(int i=0;i<this.beaconBindings.length;i++)glBindBufferBase(GL_SHADER_STORAGE_BUFFER,i,this.beaconBindings[i]);
        for (int i = 0; i < this.beaconUniformSlots.length; i++) {
            int slot = this.beaconUniformSlots[i], buffer = this.beaconUniformBindings[i];
            if (buffer != 0 && this.beaconUniformSizes[i] > 0) {
                glBindBufferRange(GL_UNIFORM_BUFFER, slot, buffer, this.beaconUniformStarts[i], this.beaconUniformSizes[i]);
            } else {
                glBindBufferBase(GL_UNIFORM_BUFFER, slot, buffer);
            }
        }
        glBindBuffer(GL_UNIFORM_BUFFER, this.beaconGenericUniform);
        for (int i = 0; i < this.beaconBlend.length; i++) {
            int[] state = this.beaconBlend[i];
            if (state[0] != 0) glEnablei(GL_BLEND, i); else glDisablei(GL_BLEND, i);
            glBlendFuncSeparatei(i, state[1], state[2], state[3], state[4]);
        }
        glDepthFunc(GL_LEQUAL);glEnable(GL_CULL_FACE);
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
            this.data.getSsboSet().bindingFunction().accept(10);
        }
        if (this.data.getImageSet() != null) {
            this.data.getImageSet().bindingFunction().accept(6);
        }
    }
    @Override
    public void setupAndBindOpaque(Viewport<?> viewport) {
        this.fb.bind();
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
    public boolean supportsObjects() { return this.data.objectFragPatch() != null; }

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
