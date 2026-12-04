package me.cortex.voxy.client.core;

import com.mojang.blaze3d.systems.RenderSystem;

import me.cortex.voxy.client.TimingStatistics;
import me.cortex.voxy.client.VoxyClient;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.gl.Capabilities;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlStateGuard;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.model.ModelStore;
import me.cortex.voxy.client.core.rendering.ChunkBoundRenderer;
import me.cortex.voxy.client.core.rendering.RenderDistanceTracker;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.ViewportSelector;
import me.cortex.voxy.client.core.rendering.building.RenderGenerationService;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.rendering.section.IUsesMeshlets;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.core.rendering.section.geometry.IGeometryData;
import me.cortex.voxy.client.core.rendering.util.DownloadStream;
import me.cortex.voxy.client.core.rendering.util.PrintfDebugUtil;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.core.util.GPUTiming;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.compat.SableCompat;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL11;

import java.util.Arrays;
import java.util.List;

import static org.lwjgl.opengl.GL11.GL_VIEWPORT;
import static org.lwjgl.opengl.GL11.glFinish;
import static org.lwjgl.opengl.GL11.glGetIntegerv;
import static org.lwjgl.opengl.GL11.glViewport;
import static org.lwjgl.opengl.GL45C.*;

public class VoxyRenderSystem {
    private final WorldEngine worldIn;


    private final ModelBakerySubsystem modelService;
    private final RenderGenerationService renderGen;
    private final IGeometryData geometryData;
    private final AsyncNodeManager nodeManager;
    private final NodeCleaner nodeCleaner;
    private final HierarchicalOcclusionTraverser traversal;


    private final RenderDistanceTracker renderDistanceTracker;
    public final ChunkBoundRenderer chunkBoundRenderer;

    private final ViewportSelector<?> viewportSelector;

    private final AbstractRenderPipeline pipeline;
    private final GlStateGuard glState = new GlStateGuard();
    private final int[] sourceViewport = new int[4];
    private boolean inLevelFrame, opaquePrepared;
    private boolean warnedDefaultFramebuffer;
    private DeferredFrame deferredFrame;

    private record DeferredFrame(Viewport<?> viewport, int sourceFb, int sourceDepth, int width, int height,
                                 int textureWidth, int textureHeight, int format) {}

    public AbstractRenderPipeline getPipeline() { return this.pipeline; }
    private final RenderProperties properties;

    // Fog parameters captured before modification by MixinFogRenderer, for Voxy's own fog pass
    private float capturedFogStart;
    private float capturedFogEnd;
    private final float[] capturedFogColor = new float[4];

    public void setCapturedFog(float fogStart, float fogEnd, float[] fogColor) {
        this.capturedFogStart = fogStart;
        this.capturedFogEnd = fogEnd;
        System.arraycopy(fogColor, 0, this.capturedFogColor, 0, 4);
    }

    public float getCapturedFogStart() { return this.capturedFogStart; }
    public float getCapturedFogEnd()   { return this.capturedFogEnd; }
    public float[] getCapturedFogColor() { return this.capturedFogColor; }

    private static AbstractSectionRenderer.Factory<?,? extends IGeometryData> getRenderBackendFactory() {
        //TODO: need todo a thing where selects optimal section render based on if supports the pipeline and geometry data type
        return MDICSectionRenderer.FACTORY;
    }

    public VoxyRenderSystem(WorldEngine world, ServiceManager sm) {
        //Keep the world loaded, NOTE: this is done FIRST, to keep and ensure that even if the rest of loading takes more
        // than timeout, we keep the world acquired
        world.acquireRef();
        Logger.info("Creating Voxy render system");
        var rollback = new java.util.ArrayDeque<Runnable>();
        rollback.push(world::releaseRef);
        boolean capturedState = false;

        try {
            if (Minecraft.getInstance().options.renderDistance().get()<3) {
                String msg = "Voxy: Having a vanilla render distance of 2 can cause rare culling near the edge of your screen issues, please use 3 or more";
                Logger.warn(msg);
                Minecraft.getInstance().getChatListener().handleSystemMessage(Component.literal(msg), false);
            }

            this.glState.capture();
            capturedState = true;

            //wait for opengl to be finished, this should hopefully ensure all memory allocations are free
            glFinish();
            glFinish();

            this.worldIn = world;

            this.properties = RenderProperties.getRenderProperties();
            var backendFactory = getRenderBackendFactory();
            {
                this.modelService = new ModelBakerySubsystem(world.getMapper());
                rollback.push(this.modelService::shutdown);
                this.renderGen = new RenderGenerationService(world, this.modelService, sm, IUsesMeshlets.class.isAssignableFrom(backendFactory.clz()));
                rollback.push(this.renderGen::shutdown);

                var geometryBuffer = RenderResourceReuse.getOrCreateGeometryBuffer();
                rollback.push(() -> RenderResourceReuse.giveBackGeometryBuffer(geometryBuffer));
                this.geometryData = new BasicSectionGeometryData(1<<20, geometryBuffer);
                rollback.push(this.geometryData::free);

                this.nodeManager = new AsyncNodeManager(1 << 21, this.geometryData, this.renderGen);
                rollback.push(this.nodeManager::stop);
                this.nodeCleaner = new NodeCleaner(this.nodeManager);
                rollback.push(this.nodeCleaner::free);
                this.traversal = new HierarchicalOcclusionTraverser(this.nodeManager, this.nodeCleaner, this.renderGen);
                rollback.push(this.traversal::free);
            }

            this.pipeline = RenderPipelineFactory.createPipeline(this.properties, this.nodeManager, this.nodeCleaner, this.traversal, this::frexStillHasWork);
            rollback.push(this.pipeline::free);
            this.pipeline.setupExtraModelBakeryData(this.modelService);//Configure the model service

            //Late stage traversal compile for shaders with taa
            this.traversal.lateStageCompile(this.pipeline);


            var sectionRenderer = backendFactory.create(this.pipeline, this.modelService.getStore(), this.geometryData);
            this.pipeline.setSectionRenderer(sectionRenderer);
            this.viewportSelector = new ViewportSelector<>(sectionRenderer::createViewport);
            rollback.push(this.viewportSelector::free);

            {
                int minSec = Minecraft.getInstance().level.getMinSection() >> 5;
                int maxSec = (Minecraft.getInstance().level.getMaxSection() - 1) >> 5;

                //Do some very cheeky stuff for MiB
                if (VoxyCommon.IS_MINE_IN_ABYSS) {//TODO: make this somehow configurable
                    minSec = -8;
                    maxSec = 7;
                }

                this.renderDistanceTracker = new RenderDistanceTracker(40,
                        minSec,
                        maxSec,
                        this.nodeManager::addTopLevel,
                        this.nodeManager::removeTopLevel);

                this.setRenderDistance(VoxyConfig.CONFIG.sectionRenderDistance);
            }

            this.chunkBoundRenderer = new ChunkBoundRenderer(this.pipeline);
            rollback.push(this.chunkBoundRenderer::free);
            var sodium = net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer.instanceNullable();
            if (sodium != null) {
                var manager = ((me.cortex.voxy.client.mixin.sodium.AccessorSodiumWorldRenderer) sodium).getRenderSectionManager();
                if (manager != null) {
                    var sections = (me.cortex.voxy.client.mixin.sodium.AccessorRenderSectionManager) manager;
                    // During world transitions the old Sodium manager can still be attached.
                    if (sections.voxy$getLevel() == Minecraft.getInstance().level) {
                        this.chunkBoundRenderer.restoreSections(sections.voxy$getLevel(), sections.getSections().values());
                    }
                }
            }

            // Publish callbacks and start traversal only after all shaders are ready.
            var mapper = world.getMapper();
            rollback.push(() -> {
                world.setDirtyCallback(null);
                mapper.setBiomeCallback(null);
                mapper.setStateCallback(null);
            });
            mapper.setBiomeCallback(this.modelService::addBiome);
            mapper.setStateCallback(this.modelService::addState);
            world.setDirtyCallback(this.nodeManager::worldEvent);
            Arrays.stream(mapper.getBiomeEntries()).forEach(this.modelService::addBiome);
            Arrays.stream(mapper.getStateEntries()).forEach(this.modelService::addState);
            Logger.info("Voxy render system created with " + this.geometryData.getMaxCapacity() + " geometry capacity, using pipeline '" + this.pipeline.getClass().getSimpleName() + "' with renderer '" + sectionRenderer.getClass().getSimpleName() + "'");
            me.cortex.voxy.common.DiagnosticLog.event("noxy","RENDER created pipeline={} renderer={} geometry_capacity_bytes={} gpu_vendor={} gpu_renderer={} gl_version={}",this.pipeline.getClass().getSimpleName(),sectionRenderer.getClass().getSimpleName(),this.geometryData.getMaxCapacity(),org.lwjgl.opengl.GL11.glGetString(org.lwjgl.opengl.GL11.GL_VENDOR),org.lwjgl.opengl.GL11.glGetString(org.lwjgl.opengl.GL11.GL_RENDERER),org.lwjgl.opengl.GL11.glGetString(org.lwjgl.opengl.GL11.GL_VERSION));
            this.modelService.start();
            this.nodeManager.start();
        } catch (RuntimeException | Error e) {
            while(!rollback.isEmpty())try{rollback.pop().run();}catch(RuntimeException | Error cleanup){e.addSuppressed(cleanup);}
            throw e;
        } finally {
            if (capturedState) this.glState.close();
        }
    }


    public Viewport<?> setupViewport(Matrix4fc vanillaProjection, Matrix4fc modelView, double cameraX, double cameraY, double cameraZ) {
        var viewport = this.getViewport();
        if (viewport == null) {
            return null;
        }

        //Do some very cheeky stuff for MiB
        if (VoxyCommon.IS_MINE_IN_ABYSS) {
            int sector = (((int)Math.floor(cameraX)>>4)+512)>>10;
            cameraX -= sector<<14;//10+4
            cameraY += (16+(256-32-sector*30))*16;
        }

        //cameraY += 100;
        var voxyProjection = computeProjectionMat(this.properties, vanillaProjection);

        int[] dims = new int[4];
        glGetIntegerv(GL_VIEWPORT, dims);

        int width = dims[2];
        int height = dims[3];

        {//Apply render scaling factor
            var factor = this.pipeline.getRenderScalingFactor();
            if (factor != null) {
                width = (int) (width*factor[0]);
                height = (int) (height*factor[1]);
            }
        }
        if (width == 0 || height == 0) {
            Logger.error("Viewport width or height was zero, this is bad bad bad");
            return null;
        }

        viewport
                .setVanillaProjection(vanillaProjection)
                .setProjection(voxyProjection)
                .setModelView(new Matrix4f(modelView))
                .setCamera(cameraX, cameraY, cameraZ)
                .setScreenSize(width, height)
                .update();

        if (VoxyClient.getOcclusionDebugState()==0) {
            viewport.frameId++;
        }

        return viewport;
    }

    public boolean isInLevelFrame() { return this.inLevelFrame; }

    public void beginLevelFrame() {
        this.inLevelFrame = true;
        this.opaquePrepared = false;
        if (this.deferredFrame != null) this.discardDeferredFrame();
        if (this.pipeline instanceof IrisVoxyRenderPipeline iris) iris.clearDeferredTranslucents();
        if (this.pipeline instanceof NormalRenderPipeline normal) normal.clearLateBeacons();
    }

    public void prepareOpaque(Viewport<?> viewport) {
        this.opaquePrepared = true;
    }

    public void discardDeferredFrame() {
        this.deferredFrame = null;
    }

    public void endLevelFrame() {
        this.inLevelFrame = false;
        if (this.deferredFrame != null) this.discardDeferredFrame();
    }

    // Called only from the standard Sodium CUTOUT pass.
    public boolean tryDeferOpaque(Viewport<?> viewport) {
        if (!this.isInLevelFrame() || IrisUtil.irisShadowActive() || VoxyClient.disableSodiumChunkRender()
                || !SableCompat.hasLoadedSubLevels(Minecraft.getInstance().level)
                || viewport == null || viewport.width <= 0 || viewport.height <= 0) return false;

        int sourceFb = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        if (sourceFb == 0 || glGetNamedFramebufferAttachmentParameteri(sourceFb, GL_DEPTH_ATTACHMENT,
                GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE) != GL_TEXTURE) return false;
        int depth = glGetNamedFramebufferAttachmentParameteri(sourceFb, GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
        if (depth == 0 || !glIsTexture(depth) || glGetTextureParameteri(depth, GL_TEXTURE_TARGET) != GL_TEXTURE_2D
                || glGetNamedFramebufferAttachmentParameteri(sourceFb, GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LEVEL) != 0) return false;
        int format = glGetTextureLevelParameteri(depth, 0, GL_TEXTURE_INTERNAL_FORMAT);
        if (format == 0) return false;
        glGetIntegerv(GL_VIEWPORT, this.sourceViewport);
        if (this.sourceViewport[0] != 0 || this.sourceViewport[1] != 0) return false;
        int width = this.sourceViewport[2], height = this.sourceViewport[3];
        int textureWidth = glGetTextureLevelParameteri(depth, 0, GL_TEXTURE_WIDTH);
        int textureHeight = glGetTextureLevelParameteri(depth, 0, GL_TEXTURE_HEIGHT);
        boolean fullViewport = viewport.width == textureWidth && viewport.height == textureHeight;
        boolean fullGlViewport = width == textureWidth && height == textureHeight;
        boolean sameRaster = this.pipeline instanceof IrisVoxyRenderPipeline iris
                ? (iris.usesViewportDimensions() ? fullGlViewport && viewport.width <= textureWidth && viewport.height <= textureHeight : fullViewport)
                : fullViewport && fullGlViewport;
        if (!sameRaster) return false;

        if (!this.opaquePrepared) this.prepareOpaque(viewport);
        try (var ignored = this.glState.capture()) {
            this.pipeline.captureTerrainDepth(depth, viewport.width, viewport.height);
        }
        this.deferredFrame = new DeferredFrame(viewport, sourceFb, depth, width, height, textureWidth, textureHeight, format);
        return true;
    }

    public void renderDeferredOpaque() {
        var pending = this.deferredFrame;
        if (pending == null) return;
        this.deferredFrame = null;
        int fb = pending.sourceFb(), depth = pending.sourceDepth();
        if (!glIsFramebuffer(fb) || glCheckNamedFramebufferStatus(fb, GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE
                || glGetNamedFramebufferAttachmentParameteri(fb, GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE) != GL_TEXTURE
                || glGetNamedFramebufferAttachmentParameteri(fb, GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME) != depth
                || glGetNamedFramebufferAttachmentParameteri(fb, GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LEVEL) != 0
                || !glIsTexture(depth) || glGetTextureParameteri(depth, GL_TEXTURE_TARGET) != GL_TEXTURE_2D
                || glGetTextureLevelParameteri(depth, 0, GL_TEXTURE_WIDTH) != pending.textureWidth()
                || glGetTextureLevelParameteri(depth, 0, GL_TEXTURE_HEIGHT) != pending.textureHeight()
                || glGetTextureLevelParameteri(depth, 0, GL_TEXTURE_INTERNAL_FORMAT) != pending.format()) {
            this.discardDeferredFrame();
            return;
        }
        this.renderOpaque(pending.viewport(), pending);
    }

    public void renderOpaque(Viewport<?> viewport) {
        this.renderOpaque(viewport, null);
    }

    private void renderOpaque(Viewport<?> viewport, DeferredFrame pending) {
        if (viewport == null) {
            return;
        }
        if (viewport.width <= 0 || viewport.height <= 0) {
            Logger.error("Viewport width or height was zero, this is bad bad bad, exiting frame");
            return;//Only render on valid viewport
        }

        try (var state = this.pipeline instanceof IrisVoxyRenderPipeline iris
                ? iris.captureState(this.glState) : this.glState.capture()) {
            int boundFB = pending == null ? state.drawFramebuffer() : pending.sourceFb();
            if (boundFB == 0) {
                if (!this.warnedDefaultFramebuffer) {
                    this.warnedDefaultFramebuffer = true;
                    Logger.warn("Skipping Noxy opaque render: cannot source depth from the default framebuffer");
                }
                return;
            }
            if (pending == null && (!this.inLevelFrame || !this.opaquePrepared)) this.prepareOpaque(viewport);
            TimingStatistics.resetSamplers();
            TimingStatistics.all.start();
            GPUTiming.INSTANCE.marker();//Start marker
            TimingStatistics.main.start();

            glViewport(0, 0, viewport.width, viewport.height);

            this.pipeline.preSetup(viewport);
            TimingStatistics.E.start();
            if (!VoxyClient.disableSodiumChunkRender() && !IrisUtil.irisShadowActive()) {
                this.chunkBoundRenderer.render(viewport);
            } else {
                viewport.depthBoundingBuffer.clear(this.properties.inverseClearDepth());
            }
            TimingStatistics.E.stop();

            GPUTiming.INSTANCE.marker();
            if (pending == null) {
                this.pipeline.runPipeline(viewport, boundFB, state.viewportWidth(), state.viewportHeight());
            } else {
                this.pipeline.runDeferredPipeline(viewport, boundFB, pending.width(), pending.height());
            }
            GPUTiming.INSTANCE.marker();

            TimingStatistics.main.stop();
            TimingStatistics.postDynamic.start();
            PrintfDebugUtil.tick();
            UploadStream.INSTANCE.tick();

            while (this.renderDistanceTracker.setCenterAndProcess(viewport.cameraX, viewport.cameraZ) && VoxyClient.isFrexActive());//While FF is active, run until everything is processed
            TimingStatistics.H.start();
            do { this.modelService.tick(me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.modelUploadBudgetMicros * 1000L); } while (VoxyClient.isFrexActive() && !this.modelService.areQueuesEmpty());
            TimingStatistics.H.stop();
            GPUTiming.INSTANCE.marker();
            TimingStatistics.postDynamic.stop();
            GPUTiming.INSTANCE.tick();
        }
        TimingStatistics.all.stop();

        //TimingStatistics.I.start();
        //glFlush();
        //TimingStatistics.I.stop();

        /*
        TimingStatistics.F.start();
        this.postProcessing.setup(viewport.width, viewport.height, boundFB);
        TimingStatistics.F.stop();

        this.renderer.renderFarAwayOpaque(viewport, this.chunkBoundRenderer.getDepthBoundTexture());


        TimingStatistics.F.start();
        //Compute the SSAO of the rendered terrain, TODO: fix it breaking depth or breaking _something_ am not sure what
        this.postProcessing.computeSSAO(viewport.MVP);
        TimingStatistics.F.stop();

        TimingStatistics.G.start();
        //We can render the translucent directly after as it is the furthest translucent objects
        this.renderer.renderFarAwayTranslucent(viewport, this.chunkBoundRenderer.getDepthBoundTexture());
        TimingStatistics.G.stop();


        TimingStatistics.F.start();
        this.postProcessing.renderPost(viewport, matrices.projection(), boundFB);
        TimingStatistics.F.stop();
         */
    }



    private void autoBalanceSubDivSize() {
        //only increase quality while there are very few mesh queues, this stops,
        // e.g. while flying and is rendering alot of low quality chunks
        boolean canDecreaseSize = this.renderGen.getTaskCount() < 300;
        int MIN_FPS = 55;
        int MAX_FPS = 65;
        float INCREASE_PER_SECOND = 60;
        float DECREASE_PER_SECOND = 30;
        //Auto fps targeting
        if (Minecraft.getInstance().getFps() < MIN_FPS) {
            VoxyConfig.CONFIG.subDivisionSize = Math.min(VoxyConfig.CONFIG.subDivisionSize + INCREASE_PER_SECOND / Math.max(1f, Minecraft.getInstance().getFps()), 256);
        }

        if (MAX_FPS < Minecraft.getInstance().getFps() && canDecreaseSize) {
            VoxyConfig.CONFIG.subDivisionSize = Math.max(VoxyConfig.CONFIG.subDivisionSize - DECREASE_PER_SECOND / Math.max(1f, Minecraft.getInstance().getFps()), 28);
        }
    }

    public static float getRenderDistance() {
        return Minecraft.getInstance().options.getEffectiveRenderDistance()*16;
    }

    /*
    private static float getGameFoV() {
        var client = Minecraft.getInstance();
        var gameRenderer = client.gameRenderer;
        return gameRenderer.getMainCamera().getFov();
    }

    private static Matrix4f makeProjectionMatrix(float near, float far) {
        //TODO: use the existing projection matrix use mulLocal by the inverse of the projection and then mulLocal our projection

        var projection = new Matrix4f();
        var client = Minecraft.getInstance();
        projection.setPerspective(getGameFoV() * 0.01745329238474369f,
                (float) client.getWindow().getWidth() / (float)client.getWindow().getHeight(),
                near, far);
        return projection;
    }

    //TODO: Make a reverse z buffer
    private static Matrix4f computeProjectionMat(Matrix4fc base) {
        //THis is a wild and insane problem to have
        // at short render distances the vanilla terrain doesnt end up covering the 16f near plane voxy uses
        // meaning that it explodes (due to near plane clipping).. _badly_ with the rastered culling being wrong in rare cases for the immediate
        // sections rendered after the vanilla render distance
        float nearVoxy = getRenderDistance()<=32.0f?8f:16f;
        nearVoxy = VoxyClient.disableSodiumChunkRender()?0.1f:nearVoxy;

        return base.mulLocal(
                Minecraft.getInstance().gameRenderer.getGameRenderState().levelRenderState.cameraRenderState.projectionMatrix.invert(new Matrix4f()),
                new Matrix4f()
        ).mulLocal(makeProjectionMatrix(nearVoxy, 16*3000));
    }*/

    private static Matrix4f computeProjectionMat(RenderProperties properties, Matrix4fc base) {

        //this jank is to capture the extra crap they inject like viewbobbing
        var rawMCProj = RenderSystem.getProjectionMatrix();
        var extraProjection = rawMCProj.invert(new Matrix4f()).mul(base);

        float near = getRenderDistance()<=32.0f?8f:16f;
        near = VoxyClient.disableSodiumChunkRender()?0.1f:near;

        float far = 16*3000;

        /* jank way of just modifying the base raw
        if (true) {
            return new Matrix4f(base)
                    .m22((far + near) / (near - far))
                    .m32((far+far) * near / (near - far));
        }*/

        //Flip near and far on reverse depth
        if (properties.isReverseZ()) {
            float tmp = near;
            near = far;
            far = tmp;
        }

        return extraProjection.mulLocal(
                new Matrix4f(rawMCProj)
                .m22((properties.isZero2One()?far:(far+near)) / (near - far))
                .m32((properties.isZero2One()?far:(far+far)) * near / (near - far))
        );
    }

    private boolean frexStillHasWork() {
        if (!VoxyClient.isFrexActive()) {
            return false;
        }
        //If frex is running we must tick everything to ensure correctness
        UploadStream.INSTANCE.tick();
        //Done here as is allows less gl state resetup
        this.modelService.tick(100_000_000);
        GL11.glFinish();
        return this.nodeManager.hasWork() || this.renderGen.getTaskCount()!=0 || !this.modelService.areQueuesEmpty();
    }

    public void setRenderDistance(float renderDistance) {
        this.renderDistanceTracker.setRenderDistance((int) Math.ceil(renderDistance+1));//the +1 is to cover the outer ring of chunks when rendering a circle
    }

    public Viewport<?> getViewport() {
        if (IrisUtil.irisShadowActive()) {
            return null;
        }
        return this.viewportSelector.getViewport();
    }

    public void addDebugInfo(List<String> debug) {
        debug.add("Buf/Tex [#/Mb]: [" + GlBuffer.getCount() + "/" + (GlBuffer.getTotalSize()/1_000_000) + "],[" + GlTexture.getCount() + "/" + (GlTexture.getEstimatedTotalSize()/1_000_000)+"]");
        {
            this.modelService.addDebugData(debug);
            this.renderGen.addDebugData(debug);
            this.nodeManager.addDebug(debug);
            this.pipeline.addDebug(debug);
        }
        {
            TimingStatistics.update();
            debug.add("Voxy frame runtime (millis): " + TimingStatistics.dynamic.pVal() + ", " + TimingStatistics.main.pVal()+ ", " + TimingStatistics.postDynamic.pVal()+ ", " + TimingStatistics.all.pVal());
            debug.add("Extra time: " + TimingStatistics.A.pVal() + ", " + TimingStatistics.B.pVal() + ", " + TimingStatistics.C.pVal() + ", " + TimingStatistics.D.pVal());
            debug.add("Extra 2 time: " + TimingStatistics.E.pVal() + ", " + TimingStatistics.F.pVal() + ", " + TimingStatistics.G.pVal() + ", " + TimingStatistics.H.pVal() + ", " + TimingStatistics.I.pVal());
        }
        debug.add(GPUTiming.INSTANCE.getDebug());
        PrintfDebugUtil.addToOut(debug);
    }

    public void shutdown() {
        if (this.deferredFrame != null) this.discardDeferredFrame();
        Throwable failure = null;
        try {
            Logger.info("Flushing download stream");
            DownloadStream.INSTANCE.flushWaitClear();
        } catch (RuntimeException | Error e) {
            failure = e;
        }
        try {
            this.shutdownComponents();
        } catch (RuntimeException | Error e) {
            if (failure == null) failure = e;
            else if (failure != e) failure.addSuppressed(e);
        }
        try {
            Logger.info("Flushing download stream");
            DownloadStream.INSTANCE.flushWaitClear();
        } catch (RuntimeException | Error e) {
            if (failure == null) failure = e;
            else if (failure != e) failure.addSuppressed(e);
        } finally {
            this.worldIn.releaseRef();
        }
        if (failure instanceof RuntimeException e) throw e;
        if (failure instanceof Error e) throw e;
        Logger.info("Render shutdown completed");
    }

    private void shutdownComponents() {
        Logger.info("Shutting down rendering");
        try {
            //Cleanup callbacks
            this.worldIn.setDirtyCallback(null);
            this.worldIn.getMapper().setBiomeCallback(null);
            this.worldIn.getMapper().setStateCallback(null);

            this.nodeManager.stop();

            this.renderGen.shutdown();
            this.modelService.shutdown();
            this.traversal.free();
            this.nodeCleaner.free();
            this.geometryData.free();
            if (((BasicSectionGeometryData)this.geometryData).isExternalGeometryBuffer) {
                RenderResourceReuse.giveBackGeometryBuffer(((BasicSectionGeometryData)this.geometryData).getGeometryBuffer());
            }

            this.chunkBoundRenderer.free();

            this.viewportSelector.free();
        } catch (Exception e) {Logger.error("Error shutting down renderer components", e);}
        Logger.info("Shutting down render pipeline");
        try {this.pipeline.free();} catch (Exception e){Logger.error("Error releasing render pipeline", e);}
    }

    public void refreshSeason() {
        var snapshot = me.cortex.voxy.client.compat.SeasonalSnow.capture(this.worldIn.getMapper());
        if (snapshot == null) return;
        this.modelService.refreshSeason(snapshot);
        this.nodeManager.refreshAppearance();
        if (me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.rebuildDiagnostics) {
            Logger.info("Noxy seasonal refresh queued; preserving active meshes");
        }
    }

    public WorldEngine getEngine() {
        return this.worldIn;
    }
}
