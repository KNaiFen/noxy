package me.cortex.voxy.client.core.rendering.shadow;

import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.mixin.sodium.AccessorSodiumWorldRenderer;
import me.cortex.voxy.client.mixin.sodium.AccessorRenderSectionManager;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.common.Logger;
import org.joml.Vector4f;
import org.joml.Vector3i;
import java.nio.IntBuffer;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlVertexArray;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.model.ModelStore;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.section.geometry.BasicSectionGeometryData;
import me.cortex.voxy.client.core.rendering.util.DepthFramebuffer;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.uniforms.CameraUniforms;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import org.joml.Matrix4f;
import org.joml.Matrix4d;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.joml.Vector2f;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayDeque;
import java.util.List;

import static org.lwjgl.opengl.GL45C.*;
import static org.lwjgl.opengl.ARBIndirectParameters.*;

/** Two receiver ranges, sharing the live Voxy tree and meshes and full caster reach. */
public final class LodShadowRenderer {
    private final boolean worldCurvatureEnabled;
    private final me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature curvature;
    private static final int MAX_SECTIONS = HierarchicalOcclusionTraverser.MAX_QUEUE_SIZE;
    // Shadow commands combine all seven non-translucent 16-bit face counts.
    private static final int MAX_QUADS = 7 * 65535;
    public static final class ShadowViewport extends Viewport<ShadowViewport> {
        public int shadowLod;
        public int shadowMaxLod;
        public float shadowDistance;
        public final Vector4f bands = new Vector4f();
        private final GlBuffer list = new GlBuffer(4L * (MAX_SECTIONS + 1));
        private ShadowViewport() { super(new RenderProperties(false, false, false)); }
        @Override public ShadowViewport update() {
            // Shadow traversal has no camera HiZ; cascades own the depth targets.
            this.projection.mul(this.modelView, this.MVP);
            this.frustum.set(this.MVP, false);
            int sx = Mth.floor(this.cameraX) >> 5;
            int sy = Mth.floor(this.cameraY) >> 5;
            int sz = Mth.floor(this.cameraZ) >> 5;
            this.section.set(sx, sy, sz);
            this.innerTranslation.set((float)(this.cameraX - (sx << 5)),
                    (float)(this.cameraY - (sy << 5)), (float)(this.cameraZ - (sz << 5)));
            return this;
        }
        @Override public GlBuffer getRenderList() { return this.list; }
        @Override protected void delete0() { this.list.free(); super.delete0(); }
    }
    private static final class Cascade {
        private final int resolution;
        private final DepthFramebuffer[] maps = new DepthFramebuffer[2];
        private final Matrix4f matrix = new Matrix4f();
        private final Matrix4f publishedMatrix = new Matrix4f();
        // Largest XY texel footprint, receiver radius, light-space depth half extent.
        private final Vector3f parameters = new Vector3f();
        private final Vector3f publishedParameters = new Vector3f();
        private final Vector3d origin = new Vector3d();
        private final Vector3d publishedOrigin = new Vector3d();
        private final Vector4f bands = new Vector4f();
        private final Vector4f publishedBands = new Vector4f();
        private int readIndex;
        private boolean pending;

        private Cascade(int resolution, ArrayDeque<Runnable> rollback) {
            this.resolution = resolution;
            for (int i = 0; i < this.maps.length; i++) {
                var map = this.maps[i] = new DepthFramebuffer(GL_DEPTH_COMPONENT32F);
                rollback.push(map::free);
                map.resize(resolution, resolution);
                glNamedFramebufferDrawBuffer(map.framebuffer.id, GL_NONE);
                glNamedFramebufferReadBuffer(map.framebuffer.id, GL_NONE);
                glTextureParameteri(map.getDepthTex().id, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glTextureParameteri(map.getDepthTex().id, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                glTextureParameteri(map.getDepthTex().id, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTextureParameteri(map.getDepthTex().id, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                glClearTexImage(map.getDepthTex().id, 0, GL_DEPTH_COMPONENT, GL_FLOAT, new float[]{1});
            }
        }
    }
    private final ShadowViewport viewport;
    private final Cascade[] cascades;
    private final Cascade supplemental;
    private GlBuffer builtMask;
    private IntBuffer builtBits;
    private long builtRevision = -1;
    private int builtMinX, builtMinZ, builtWidth;
    private final GlBuffer maskUniform, commands, count, ordinaryCommands, ordinaryCount, indices;
    private final GlVertexArray vao;
    private float ordinaryRadius;
    private int builtSectionCount;
    private final GlBuffer uniform;
    private final Shader commandShader, depthShader;
    private final float requestedDistance;
    private final int interval;
    private final float quality;
    private final int nearPadding;
    private final Vector2f voxelSizes;
    private final Vector3f lastLight = new Vector3f();
    // Only refresh inputs survive a frame boundary; traversal lists are consumed immediately.
    private final Matrix4f refreshLightView = new Matrix4f();
    private final Vector3d refreshOrigin = new Vector3d();
    private final Vector4f refreshBands = new Vector4f();
    private float refreshDistance, refreshNearRadius, refreshNativeRadius, refreshOrdinaryRadius, refreshHalfHeight, refreshCenterY;
    private String refreshReason;
    private long nextDiagnostic;
    private boolean diagnosticRefresh;
    private int frame;
    private boolean valid;
    private int generation;
    private boolean pendingHistoryReset;
    private boolean historyReset = true;
    private boolean cameraValid;
    private boolean previousCameraValid;
    private final Matrix4f cameraMatrix = new Matrix4f();
    private final Matrix4f previousCameraMatrix = new Matrix4f();
    private final Vector3d cameraOrigin = new Vector3d();
    private final Vector3d previousCameraOrigin = new Vector3d();
    private final int[] timerQueries;
    private final boolean[] timerPending = new boolean[4];
    private final int[] timerIndex = new int[2];
    private final double[] stageMillis = new double[2];

    public LodShadowRenderer(ShadowOptions options, me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature curvature) {
        this.curvature=curvature;this.worldCurvatureEnabled=curvature.enabled();
        this.requestedDistance = options.lodShadowDistance;
        this.interval = options.lodShadowInterval;
        this.quality = options.lodShadowQuality;
        this.nearPadding = options.lodShadowNearPadding;
        this.voxelSizes = new Vector2f(options.lodShadowFarVoxel, options.lodShadowNearVoxel);
        var rollback = new ArrayDeque<Runnable>();
        try {
            this.viewport = new ShadowViewport();
            rollback.push(this.viewport::delete);
            this.maskUniform = new GlBuffer(48);
            rollback.push(this.maskUniform::free);
            this.commands = new GlBuffer(20L * MAX_SECTIONS);
            rollback.push(this.commands::free);
            this.count = new GlBuffer(4);
            rollback.push(this.count::free);
            this.ordinaryCommands = new GlBuffer(20L * MAX_SECTIONS);
            rollback.push(this.ordinaryCommands::free);
            this.ordinaryCount = new GlBuffer(4);
            rollback.push(this.ordinaryCount::free);
            this.indices = new GlBuffer(MAX_QUADS * 6L * 4, false);
            rollback.push(this.indices::free);
            this.vao = new GlVertexArray();
            rollback.push(this.vao::free);
            this.vao.bindElementBuffer(this.indices.id);
            this.uniform = new GlBuffer(96);
            rollback.push(this.uniform::free);
            this.commandShader = Shader.make().add(ShaderType.COMPUTE, "voxy:shadow/commands.comp").compile();
            rollback.push(this.commandShader::free);
            this.depthShader = Shader.make().defineIf("CURVATURE_WORLD", this.worldCurvatureEnabled)
                    .add(ShaderType.VERTEX, "voxy:shadow/depth.vert").add(ShaderType.FRAGMENT, "voxy:shadow/depth.frag").compile();
            rollback.push(this.depthShader::free);
            this.cascades = new Cascade[]{new Cascade(options.lodShadowResolution, rollback),
                    new Cascade(options.nearResolution(), rollback)};
            this.supplemental = new Cascade(options.nearResolution(), rollback);
            this.timerQueries = new int[NoxyRenderConfig.CONFIG.shadowGpuTiming ? 4 : 0];
            for (int i = 0; i < this.timerQueries.length; i++) {
                int query = this.timerQueries[i] = glGenQueries();
                rollback.push(() -> glDeleteQueries(query));
            }
            long ptr = UploadStream.INSTANCE.upload(this.indices, 0, this.indices.size());
            int[] corners = {0, 1, 2, 2, 1, 3};
            for (int quad = 0; quad < MAX_QUADS; quad++) {
                for (int corner : corners) {
                    MemoryUtil.memPutInt(ptr, quad * 4 + corner);
                    ptr += 4;
                }
            }
            UploadStream.INSTANCE.commit();
        } catch (RuntimeException | Error failure) {
            while (!rollback.isEmpty()) {
                try {
                    rollback.pop().run();
                } catch (RuntimeException | Error cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    // Called before Iris updates any per-frame uniforms. All passes see one map/matrix pair.
    public void publish() {
        this.previousCameraMatrix.set(this.cameraMatrix);
        this.previousCameraOrigin.set(this.cameraOrigin);
        this.previousCameraValid = this.cameraValid;
        this.cameraValid = false;
        this.historyReset = false;
        this.publishMaps();
    }
    private void publishMaps() {
        if (this.cascades[0].pending && this.cascades[1].pending && this.supplemental.pending) {
            this.generation = (this.generation + 1) & 63;
            this.historyReset = this.pendingHistoryReset;
            this.pendingHistoryReset = false;
            for (var cascade : this.cascades) {
                cascade.readIndex ^= 1;
                cascade.publishedMatrix.set(cascade.matrix);
                cascade.publishedParameters.set(cascade.parameters);
                cascade.publishedOrigin.set(cascade.origin);
                cascade.publishedBands.set(cascade.bands);
                cascade.pending = false;
            }
            this.supplemental.readIndex ^= 1;
            this.supplemental.pending = false;
        }
        this.valid = this.cascades[0].publishedParameters.x > 0;
    }

    public Matrix4f getMatrix() { return this.getMatrix(0); }

    public int getGeneration() { return this.generation; }
    public boolean isHistoryValid() { return this.previousCameraValid && !this.historyReset; }
    public boolean needsCurvatureRefresh(Viewport<?> camera) {
        return Minecraft.getInstance().level.dimensionType().hasSkyLight()
                && (!this.valid || this.cascades[0].publishedOrigin.distanceSquared(camera.cameraX,camera.cameraY,camera.cameraZ)>=64*64);
    }

    public Matrix4f getPreviousClipFromScene() {
        var camera = CameraUniforms.getUnshiftedCameraPosition();
        return new Matrix4f(this.previousCameraMatrix).translate(
                (float) (camera.x - this.previousCameraOrigin.x),
                (float) (camera.y - this.previousCameraOrigin.y),
                (float) (camera.z - this.previousCameraOrigin.z));
    }

    public Matrix4f getMatrix(int cascade) {
        var camera = CameraUniforms.getUnshiftedCameraPosition();
        var origin = this.cascades[cascade].publishedOrigin;
        return new Matrix4f(this.cascades[cascade].publishedMatrix).translate(
                (float) (camera.x - origin.x),
                (float) (camera.y - origin.y),
                (float) (camera.z - origin.z));
    }

    public Vector3f getParameters() { return this.getParameters(0); }

    public Vector3f getParameters(int cascade) {
        return this.valid ? new Vector3f(this.cascades[cascade].publishedParameters) : new Vector3f();
    }

    public int getTexture() { return this.getTexture(0); }

    public Vector4f getBands(int cascade) { return new Vector4f(this.cascades[cascade].publishedBands); }
    public Vector2f getVoxelSizes() { return new Vector2f(this.voxelSizes); }
    public Vector3f getCurvatureCenterFromCamera() {
        var camera=CameraUniforms.getUnshiftedCameraPosition();var origin=this.cascades[0].publishedOrigin;
        return new Vector3f((float)(origin.x-camera.x),(float)(origin.y-camera.y),(float)(origin.z-camera.z));
    }
    public int getTexture(int cascade) {
        var data = cascade == 2 ? this.supplemental : this.cascades[cascade];
        return data.maps[data.readIndex].getDepthTex().id;
    }

    public void render(Viewport<?> camera, HierarchicalOcclusionTraverser traversal, BasicSectionGeometryData geometry, ModelStore models) {
        this.render(camera,traversal,geometry,models,null);
    }
    /** Reference capture: produce every map from this frame's camera/light before Iris uniforms. */
    public void renderAccurate(Viewport<?> camera,HierarchicalOcclusionTraverser traversal,BasicSectionGeometryData geometry,ModelStore models,Matrix4f lightView) {
        int program=glGetInteger(GL_CURRENT_PROGRAM),vao=glGetInteger(GL_VERTEX_ARRAY_BINDING),array=glGetInteger(GL_ARRAY_BUFFER_BINDING);
        int indirect=glGetInteger(GL_DRAW_INDIRECT_BUFFER_BINDING),dispatch=glGetInteger(GL_DISPATCH_INDIRECT_BUFFER_BINDING),parameter=glGetInteger(GL_PARAMETER_BUFFER_BINDING_ARB);
        boolean depth=glIsEnabled(GL_DEPTH_TEST),stencil=glIsEnabled(GL_STENCIL_TEST),cull=glIsEnabled(GL_CULL_FACE);
        int depthFunction=glGetInteger(GL_DEPTH_FUNC),active=glGetInteger(GL_ACTIVE_TEXTURE);boolean depthWrite=glGetBoolean(GL_DEPTH_WRITEMASK);
        int readFramebuffer=glGetInteger(GL_READ_FRAMEBUFFER_BINDING),genericSsbo=glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING),genericUbo=glGetInteger(GL_UNIFORM_BUFFER_BINDING);
        int[] ssbo=new int[16],ubo=new int[8];
        long[] ssboStart=new long[16],ssboSize=new long[16],uboStart=new long[8],uboSize=new long[8];
        for(int i=0;i<ssbo.length;i++){ssbo[i]=glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING,i);ssboStart[i]=glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START,i);ssboSize[i]=glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE,i);}
        for(int i=0;i<ubo.length;i++){ubo[i]=glGetIntegeri(GL_UNIFORM_BUFFER_BINDING,i);uboStart[i]=glGetInteger64i(GL_UNIFORM_BUFFER_START,i);uboSize[i]=glGetInteger64i(GL_UNIFORM_BUFFER_SIZE,i);}
        glActiveTexture(GL_TEXTURE0);int texture=glGetInteger(GL_TEXTURE_BINDING_2D),sampler=glGetIntegeri(GL_SAMPLER_BINDING,0);
        try {
            this.cancelRefresh();this.previousCameraMatrix.set(this.cameraMatrix);this.previousCameraOrigin.set(this.cameraOrigin);this.previousCameraValid=this.cameraValid;this.historyReset=false;
            this.render(camera,traversal,geometry,models,lightView);this.publishMaps();
        } finally {
        glUseProgram(program);glBindVertexArray(vao);glBindBuffer(GL_ARRAY_BUFFER,array);glBindBuffer(GL_DRAW_INDIRECT_BUFFER,indirect);glBindBuffer(GL_DISPATCH_INDIRECT_BUFFER,dispatch);glBindBuffer(GL_PARAMETER_BUFFER_ARB,parameter);
        for(int i=0;i<ssbo.length;i++){if(ssbo[i]!=0&&ssboSize[i]>0)glBindBufferRange(GL_SHADER_STORAGE_BUFFER,i,ssbo[i],ssboStart[i],ssboSize[i]);else glBindBufferBase(GL_SHADER_STORAGE_BUFFER,i,ssbo[i]);}
        for(int i=0;i<ubo.length;i++){if(ubo[i]!=0&&uboSize[i]>0)glBindBufferRange(GL_UNIFORM_BUFFER,i,ubo[i],uboStart[i],uboSize[i]);else glBindBufferBase(GL_UNIFORM_BUFFER,i,ubo[i]);}
        glBindBuffer(GL_SHADER_STORAGE_BUFFER,genericSsbo);glBindBuffer(GL_UNIFORM_BUFFER,genericUbo);glBindFramebuffer(GL_READ_FRAMEBUFFER,readFramebuffer);
        glBindTexture(GL_TEXTURE_2D,texture);glBindSampler(0,sampler);glActiveTexture(active);glDepthFunc(depthFunction);glDepthMask(depthWrite);
        if(depth)glEnable(GL_DEPTH_TEST);else glDisable(GL_DEPTH_TEST);if(stencil)glEnable(GL_STENCIL_TEST);else glDisable(GL_STENCIL_TEST);if(cull)glEnable(GL_CULL_FACE);else glDisable(GL_CULL_FACE);
        }
    }
    private void render(Viewport<?> camera,HierarchicalOcclusionTraverser traversal,BasicSectionGeometryData geometry,ModelStore models,Matrix4f accurateLight) {
        this.cameraMatrix.set(camera.MVP);
        this.cameraOrigin.set(camera.cameraX, camera.cameraY, camera.cameraZ);
        this.cameraValid = true;
        if ((accurateLight==null&&ShadowRenderer.MODELVIEW == null) || !Minecraft.getInstance().level.dimensionType().hasSkyLight()) {
            this.cancelRefresh();
            return;
        }
        float distance = VoxyConfig.CONFIG.sectionRenderDistance * 512;
        if (this.requestedDistance > 0) distance = Math.min(this.requestedDistance, distance);
        Matrix4f lightView = new Matrix4f(accurateLight==null?ShadowRenderer.MODELVIEW:accurateLight).setTranslation(0, 0, 0);
        Vector3f light = lightView.positiveZ(new Vector3f());
        float nativeRadius = Minecraft.getInstance().options.getEffectiveRenderDistance() * 16;
        float nearRadius = Math.min(distance, nativeRadius + this.nearPadding);
        float firstBand = nativeRadius + 32;
        var bands = new Vector4f(firstBand, Math.max(512, firstBand * 2),
                Math.max(2048, firstBand * 4), Math.max(8192, firstBand * 8)).mul(this.quality);
        double movement = this.cascades[0].publishedOrigin.distance(camera.cameraX, camera.cameraY, camera.cameraZ);
        boolean intervalDue = ++this.frame % this.interval == 0;
        boolean pending = this.cascades[0].pending;
        float lightDot = this.lastLight.dot(light);
        boolean jump = pending && (lightDot < 0.995f ||
                this.refreshOrigin.distance(camera.cameraX, camera.cameraY, camera.cameraZ) >= 64 ||
                distance != this.refreshDistance || nearRadius != this.refreshNearRadius || bands.x != this.refreshBands.x);
        if (jump) this.cancelRefresh();
        if (!this.cascades[0].pending) {
            String reason = accurateLight!=null?"accurate":!this.valid ? "initial" : jump ? "jump" : distance != this.cascades[0].publishedParameters.y ||
                    nearRadius != this.cascades[1].publishedParameters.y || bands.x != this.cascades[0].publishedBands.x ? "range" :
                    lightDot <= 0.9999f ? "light" : movement >= 8 ? "movement" : intervalDue ? "interval" : null;
            if (reason == null) return;
            this.pendingHistoryReset |= !this.valid || jump || lightDot < 0.995f || movement >= 64 || reason.equals("range");
            this.refreshLightView.set(lightView);
            this.refreshOrigin.set(camera.cameraX, camera.cameraY, camera.cameraZ);
            this.refreshBands.set(bands);
            this.refreshDistance = distance;
            this.refreshNearRadius = nearRadius;
            this.refreshNativeRadius = nativeRadius;
            this.refreshOrdinaryRadius = Math.max(0, Math.min(nativeRadius, ShadowRenderer.renderDistance * 16) - 16);
            var level = Minecraft.getInstance().level;
            this.refreshHalfHeight = (level.getMaxBuildHeight() - level.getMinBuildHeight()) * 0.5f;
            this.refreshCenterY = (float)((level.getMaxBuildHeight() + level.getMinBuildHeight()) * 0.5 - camera.cameraY);
            this.refreshReason = reason;
            this.lastLight.set(light);
            long now = System.nanoTime();
            this.diagnosticRefresh = NoxyRenderConfig.CONFIG.rebuildDiagnostics && now >= this.nextDiagnostic;
            if (this.diagnosticRefresh) this.nextDiagnostic = now + 1_000_000_000L;
        }
        this.viewport.bands.set(this.refreshBands);

        int oldFramebuffer = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int[] oldViewport = new int[4];
        glGetIntegerv(GL_VIEWPORT, oldViewport);
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        int indirect = glGetInteger(GL_DRAW_INDIRECT_BUFFER_BINDING);
        int parameter = glGetInteger(GL_PARAMETER_BUFFER_BINDING_ARB);
        int depthFunction = glGetInteger(GL_DEPTH_FUNC);
        int genericUbo = glGetInteger(GL_UNIFORM_BUFFER_BINDING);
        int[] ubo = new int[2];
        long[] uboStart = new long[2], uboSize = new long[2];
        for (int i = 0; i < ubo.length; i++) {
            ubo[i] = glGetIntegeri(GL_UNIFORM_BUFFER_BINDING, i);
            uboStart[i] = glGetInteger64i(GL_UNIFORM_BUFFER_START, i);
            uboSize[i] = glGetInteger64i(GL_UNIFORM_BUFFER_SIZE, i);
        }
        glDisable(GL_SCISSOR_TEST);
        glDisable(GL_STENCIL_TEST);
        glDisable(GL_CULL_FACE);

        try {
        int firstStage = this.cascades[0].pending ? 1 : 0;
        for (int stage = firstStage; stage < 2; stage++) {
            // The near mask tracks live ordinary meshes, but uses this generation's fixed origin.
            this.viewport.setCamera(this.refreshOrigin.x, this.refreshOrigin.y, this.refreshOrigin.z);
            this.uploadBuiltSections(this.viewport, this.refreshNativeRadius, this.refreshOrdinaryRadius);
            int slot = stage * 2 + this.timerIndex[stage];
            int query = this.timerQueries.length == 0 ? 0 : this.timerQueries[slot];
            if (query != 0 && this.timerPending[slot] && glGetQueryObjecti(query, GL_QUERY_RESULT_AVAILABLE) != 0) {
                this.stageMillis[stage] = glGetQueryObjectui64(query, GL_QUERY_RESULT) * 1e-6;
                this.timerPending[slot] = false;
            }
            boolean measure = query != 0 && !this.timerPending[slot];
            if (measure) glBeginQuery(GL_TIME_ELAPSED, query);
            try {
                this.renderCascade(stage, this.refreshDistance, stage == 0 ? this.refreshDistance : this.refreshNearRadius,
                        this.refreshLightView, this.viewport, traversal, geometry, models);
            } finally {
                if (measure) glEndQuery(GL_TIME_ELAPSED);
            }
            if (measure) {
                this.timerPending[slot] = true;
                this.timerIndex[stage] ^= 1;
            }
            if (this.diagnosticRefresh) {
                Logger.info("[rebuild] shadow reason=" + this.refreshReason + " stage=" + (stage == 0 ? "far" : "near") +
                        " reset=" + this.pendingHistoryReset + " spread=" + NoxyRenderConfig.CONFIG.spreadShadowUpdates);
            }
            if (accurateLight==null&&NoxyRenderConfig.CONFIG.spreadShadowUpdates) break;
        }
        } finally {
            glBindVertexArray(0);
            glBindFramebuffer(GL_FRAMEBUFFER, oldFramebuffer);
            glViewport(oldViewport[0], oldViewport[1], oldViewport[2], oldViewport[3]);
            glEnable(GL_CULL_FACE);
            if (scissor) glEnable(GL_SCISSOR_TEST);
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, indirect);
            glBindBuffer(GL_PARAMETER_BUFFER_ARB, parameter);
            glDepthFunc(depthFunction);
            for (int i = 0; i < ubo.length; i++) {
                if (ubo[i] != 0 && uboSize[i] > 0) glBindBufferRange(GL_UNIFORM_BUFFER, i, ubo[i], uboStart[i], uboSize[i]);
                else glBindBufferBase(GL_UNIFORM_BUFFER, i, ubo[i]);
            }
            glBindBuffer(GL_UNIFORM_BUFFER, genericUbo);
        }
    }

    private void cancelRefresh() {
        if (this.cascades[0].pending) this.pendingHistoryReset = true;
        for (var cascade : this.cascades) cascade.pending = false;
        this.supplemental.pending = false;
    }

    private void renderCascade(int index, float distance, float radius, Matrix4f lightView, Viewport<?> camera,
                               HierarchicalOcclusionTraverser traversal, BasicSectionGeometryData geometry, ModelStore models) {
        var cascade = this.cascades[index];
        int resolution = cascade.resolution;
        float halfHeight = this.refreshHalfHeight;
        float centerY = this.refreshCenterY;
        // Tight XY receiver bounds, but full light-space depth: an upstream mountain can be
        // thousands of blocks away and still cast into the near receiver cylinder.
        // A bounding sphere has constant light-space extents as the sun rotates.
        float depthExtent = (float)Math.hypot(distance, halfHeight) + 32;
        float extentX = index == 0 ? depthExtent : (float)Math.hypot(radius, halfHeight) + 16;
        float extentY = extentX;
        float centerX = lightView.m10() * centerY;
        float centerLightY = lightView.m11() * centerY;
        float texelX = 2 * extentX / resolution;
        float texelY = 2 * extentY / resolution;
        Vector3d lightOrigin = new Matrix4d(lightView).transformPosition(new Vector3d(camera.cameraX, camera.cameraY, camera.cameraZ));
        var view = new Matrix4f(lightView);
        view.m30((float)(lightOrigin.x - Math.rint((lightOrigin.x + centerX) / texelX) * texelX));
        view.m31((float)(lightOrigin.y - Math.rint((lightOrigin.y + centerLightY) / texelY) * texelY));
        view.m32(-lightView.m12() * centerY);
        if(this.worldCurvatureEnabled) {
            // XY encloses the receiver cylinder; upstream casters only need the full depth reach.
            float receiverDrop=Math.max(radius-this.curvature.protectedRadiusBlocks(),0);
            receiverDrop=receiverDrop*receiverDrop*this.curvature.inverseTwoRadius();
            float casterDrop=Math.max(distance-this.curvature.protectedRadiusBlocks(),0);
            casterDrop=casterDrop*casterDrop*this.curvature.inverseTwoRadius();
            extentX+=receiverDrop*Math.abs(lightView.m10());
            extentY+=receiverDrop*Math.abs(lightView.m11());
            depthExtent+=casterDrop*Math.abs(lightView.m12());
            texelX=2*extentX/resolution;texelY=2*extentY/resolution;
        }
        this.viewport.shadowLod = index;
        this.viewport.shadowMaxLod = Integer.numberOfTrailingZeros((int)(index == 0 ? this.voxelSizes.x : this.voxelSizes.y));
        this.viewport.shadowDistance = distance;
        this.viewport.setCamera(camera.cameraX, camera.cameraY, camera.cameraZ)
                .setScreenSize(resolution, resolution)
                .setModelView(view)
                .setProjection(new Matrix4f().ortho(-extentX, extentX, -extentY, extentY, -depthExtent, depthExtent))
                .update();
        cascade.matrix.set(this.viewport.MVP);
        cascade.parameters.set(Math.max(texelX, texelY), radius, depthExtent);
        cascade.origin.set(camera.cameraX, camera.cameraY, camera.cameraZ);
        cascade.bands.set(this.viewport.bands);

        traversal.doTraversal(this.viewport);
        this.count.zero();
        this.ordinaryCount.zero();
        this.commandShader.bind();
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, this.viewport.getRenderList().id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, geometry.getMetadataBuffer().id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, this.commands.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, this.count.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 4, this.ordinaryCommands.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 6, this.ordinaryCount.id);
        glUniform4f(0, this.viewport.innerTranslation.x, this.viewport.innerTranslation.y,
                this.viewport.innerTranslation.z, index == 1 ? this.ordinaryRadius : 0);
        glUniform3i(1, this.viewport.section.x, this.viewport.section.y, this.viewport.section.z);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT | GL_BUFFER_UPDATE_BARRIER_BIT);
        glDispatchCompute((MAX_SECTIONS + 127) / 128, 1, 1);

        long ptr = UploadStream.INSTANCE.upload(this.uniform, 0, 96);
        new Matrix4f(this.viewport.MVP).translate(-this.viewport.innerTranslation.x, -this.viewport.innerTranslation.y, -this.viewport.innerTranslation.z).getToAddress(ptr);
        this.viewport.section.getToAddress(ptr + 64);
        MemoryUtil.memPutInt(ptr + 76, 0);
        this.viewport.innerTranslation.getToAddress(ptr + 80);
        UploadStream.INSTANCE.commit();

        var target = index == 1 ? this.supplemental.maps[this.supplemental.readIndex ^ 1]
                : cascade.maps[cascade.readIndex ^ 1];
        // Framebuffer clears honor the inherited write mask.
        glDepthMask(true);
        target.clear(1);
        target.bind();
        glViewport(0, 0, resolution, resolution);
        glEnable(GL_DEPTH_TEST);
        glDepthMask(true);
        glDepthFunc(GL_LEQUAL);
        this.depthShader.bind();
        if(this.worldCurvatureEnabled)glUniform4f(20,this.curvature.protectedRadiusBlocks(),this.curvature.inverseTwoRadius(),1,0);
        this.vao.bind();
        glBindBufferBase(GL_UNIFORM_BUFFER, 0, this.uniform.id);
        glBindBufferBase(GL_UNIFORM_BUFFER, 1, this.maskUniform.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 5, this.builtMask.id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, geometry.getGeometryBuffer().id);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, geometry.getMetadataBuffer().id);
        models.bind(3, 4, 0);
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER, this.commands.id);
        glBindBuffer(GL_PARAMETER_BUFFER_ARB, this.count.id);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT | GL_COMMAND_BARRIER_BIT);
        glUniform1i(0, index == 1 ? 1 : 0);
        glMultiDrawElementsIndirectCountARB(GL_TRIANGLES, GL_UNSIGNED_INT, 0, 0, MAX_SECTIONS, 0);
        if (index == 1) {
            var full = cascade.maps[cascade.readIndex ^ 1];
            glCopyImageSubData(target.getDepthTex().id, GL_TEXTURE_2D, 0, 0, 0, 0,
                    full.getDepthTex().id, GL_TEXTURE_2D, 0, 0, 0, 0, resolution, resolution, 1);
            full.bind();
            glUniform1i(0, 2);
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, this.ordinaryCommands.id);
            glBindBuffer(GL_PARAMETER_BUFFER_ARB, this.ordinaryCount.id);
            glMultiDrawElementsIndirectCountARB(GL_TRIANGLES, GL_UNSIGNED_INT, 0, 0, MAX_SECTIONS, 0);
            this.supplemental.pending = true;
        }
        cascade.pending = true;
    }

    private void uploadBuiltSections(Viewport<?> camera, float nativeRadius, float ordinaryRadius) {
        var mc = Minecraft.getInstance();
        int radius = (int)nativeRadius / 16 + 2;
        int width = radius * 2 + 1;
        int minY = mc.level.getMinSection();
        int height = mc.level.getSectionsCount();
        int words = (height + 31) / 32;
        int length = width * width * words;
        int minX = ((int)Math.floor(camera.cameraX) >> 4) - radius;
        int minZ = ((int)Math.floor(camera.cameraZ) >> 4) - radius;
        long revision = ((IGetVoxyRenderSystem)mc.levelRenderer).voxy$getRenderSystem().chunkBoundRenderer.getSectionRevision();
        // The accepted near meshes change only through the existing section-info
        // notifications. Camera motion within the same section leaves this mask intact.
        if (this.builtBits != null && this.builtRevision == revision && this.builtMinX == minX
                && this.builtMinZ == minZ && this.builtWidth == width && this.ordinaryRadius == ordinaryRadius) return;
        if (this.builtBits == null || this.builtBits.capacity() != length) {
            if (this.builtBits != null) { MemoryUtil.memFree(this.builtBits); this.builtMask.free(); }
            this.builtBits = MemoryUtil.memAllocInt(length);
            this.builtMask = new GlBuffer(length * 4L);
        }
        MemoryUtil.memSet(MemoryUtil.memAddress(this.builtBits), 0, length * 4L);
        var manager = ((AccessorSodiumWorldRenderer)SodiumWorldRenderer.instance()).getRenderSectionManager();
        var sections = ((AccessorRenderSectionManager)manager).getSections();
        this.builtSectionCount = 0;
        sections.values().forEach(section -> {
            if (!section.isBuilt() || section.isDisposed()) return;
            this.builtSectionCount++;
            int x = section.getChunkX() - minX, y = section.getChunkY() - minY, z = section.getChunkZ() - minZ;
            if (x < 0 || x >= width || z < 0 || z >= width || y < 0 || y >= height) return;
            int slot = (x + z * width) * words + (y >> 5);
            this.builtBits.put(slot, this.builtBits.get(slot) | (1 << (y & 31)));
        });
        long ptr = UploadStream.INSTANCE.upload(this.builtMask, 0, length * 4L);
        MemoryUtil.memCopy(MemoryUtil.memAddress(this.builtBits), ptr, length * 4L);
        ptr = UploadStream.INSTANCE.upload(this.maskUniform, 0, 48);
        new Vector3i(minX, minY, minZ).getToAddress(ptr);
        MemoryUtil.memPutInt(ptr + 12, width);
        MemoryUtil.memPutInt(ptr + 16, height);
        MemoryUtil.memPutInt(ptr + 20, words);
        // Only remove casters inside the ordinary shadow's guaranteed central range.
        this.ordinaryRadius = ordinaryRadius;
        MemoryUtil.memPutFloat(ptr + 32, this.ordinaryRadius);
        UploadStream.INSTANCE.commit();
        this.builtRevision = revision;
        this.builtMinX = minX;
        this.builtMinZ = minZ;
        this.builtWidth = width;
    }

    public void addDebug(List<String> lines) {
        lines.add(String.format(java.util.Locale.ROOT, "LOD shadows: far %dpx / near 2 x %dpx / %.0f blocks / near %.0f / every %df", this.cascades[0].resolution, this.cascades[1].resolution, this.cascades[0].publishedParameters.y, this.cascades[1].publishedParameters.y, this.interval)
                + (this.timerQueries.length == 0 ? "" : String.format(java.util.Locale.ROOT, " / %.2fms update (far %.2f / near %.2f)", this.stageMillis[0] + this.stageMillis[1], this.stageMillis[0], this.stageMillis[1])));
        lines.add(String.format(java.util.Locale.ROOT, "Shadow texels: far %.2f / near %.2f blocks; geometry %.1fx; max voxels far %.0f / near %.0f", this.cascades[0].publishedParameters.x, this.cascades[1].publishedParameters.x, this.quality, this.voxelSizes.x, this.voxelSizes.y));
        lines.add("Shadow voxel bands: " + this.cascades[1].publishedBands + "; ordinary radius " + this.ordinaryRadius + "; built sections " + this.builtSectionCount);
    }

    public void free() {
        this.viewport.delete();
        for (var cascade : this.cascades) for (var map : cascade.maps) map.free();
        for (var map : this.supplemental.maps) map.free();
        if (this.builtMask != null) { this.builtMask.free(); MemoryUtil.memFree(this.builtBits); }
        this.maskUniform.free();
        this.commands.free();
        this.count.free();
        this.ordinaryCommands.free();
        this.ordinaryCount.free();
        this.vao.free();
        this.indices.free();
        this.uniform.free();
        this.commandShader.free();
        this.depthShader.free();
        for (int query : this.timerQueries) glDeleteQueries(query);
    }
}
