package me.cortex.voxy.client.core.rendering.objects;

import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.core.rendering.util.DepthFramebuffer;
import me.cortex.voxy.common.util.TrackedObject;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3d;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import static org.lwjgl.opengl.GL45C.*;

/** Opaque/cutout objects share scene colour, but never the terrain's placeholder depth/stencil. */
public final class DistantObjectRenderer extends TrackedObject {
    private final boolean worldCurvatureEnabled;
    private final me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature curvature;
    /** texture=0 selects white. Scene owns resources; nonzero historyKey identifies one stable part/draw.
     * Change its key on teleports, ownership or appearance changes; zero opts out of motion history. */
    public record Instance(ObjectMesh mesh, double x, double y, double z, Matrix4fc local,
                           Vector4fc colour, int texture, float blockLight, float skyLight, int material, long historyKey,
                           Matrix4fc[] parts, float[] partUvOffsets) {
        public Instance(ObjectMesh mesh, double x, double y, double z, Matrix4fc local,
                        Vector4fc colour, int texture, float blockLight, float skyLight, int material, long historyKey, Matrix4fc[] parts) {
            this(mesh, x, y, z, local, colour, texture, blockLight, skyLight, material, historyKey, parts, null);
        }
        public Instance(ObjectMesh mesh, double x, double y, double z, Matrix4fc local,
                        Vector4fc colour, int texture, float blockLight, float skyLight, int material, long historyKey) {
            this(mesh, x, y, z, local, colour, texture, blockLight, skyLight, material, historyKey, null);
        }
        public Instance(ObjectMesh mesh, double x, double y, double z, Matrix4fc local,
                        Vector4fc colour, int texture, float blockLight, float skyLight, int material) {
            this(mesh, x, y, z, local, colour, texture, blockLight, skyLight, material, 0, null);
        }
    }

    private final RenderProperties properties;
    private final Shader shader;
    private final FullscreenBlit merge;
    private final FullscreenBlit sourceBridge;
    private final DepthFramebuffer objects;
    private final GlTexture white;
    private final int depthSampler;
    private final ArrayList<Instance> visible = new ArrayList<>();
    private List<Instance> instances = List.of();
    private final Matrix4f relative = new Matrix4f();
    private final Matrix4f mvp = new Matrix4f();
    private final Matrix4f partTransform = new Matrix4f();
    private final Matrix3f normal = new Matrix3f();
    private final Vector3f scale = new Vector3f();
    private int colourCount;
    private boolean rendered;
    private boolean bridgeSource = true;
    private int sourceDepthFormat;
    private int sourceClipDepthMode;
    private final int motionLocation;
    private final boolean motionEnabled;
    private GlTexture motion;
    private final Map<Long, History> history = new HashMap<>();
    private long frame;
    private static final class History {
        final Matrix4f mvp = new Matrix4f();
        final Matrix4f relative,viewProjection;
        final Vector3d camera;
        History(boolean curved){this.relative=curved?new Matrix4f():null;this.viewProjection=curved?new Matrix4f():null;this.camera=curved?new Vector3d():null;}
        int width,height;
        Matrix4f[] parts;
        ObjectMesh mesh;
        int texture;
        long frame;
    }
    public int sourceDepthFormat() { return this.sourceDepthFormat; }
    public int sourceClipDepthMode() { return this.sourceClipDepthMode; }

    /** Zero when this frame had no submitted geometry; keeps stale coverage out of final composition. */
    public int frameDepthTexture() { return this.rendered ? this.objects.getDepthTex().id : 0; }
    public int frameMotionTexture() { return this.rendered && this.motion != null ? this.motion.id : 0; }
    public void beginFrame() {
        this.rendered = false;
        if (!this.motionEnabled) return;
        this.frame++;
        this.history.values().removeIf(value -> value.frame < this.frame - 1);
    }

    public DistantObjectRenderer(AbstractRenderPipeline pipeline) {
        this(pipeline.properties, pipeline.taaFunction("objectTaaShift"),
                pipeline.patchObjectShader(ShaderLoader.parse("voxy:objects/object.frag")), pipeline.objectColourOutputs(),
                pipeline instanceof me.cortex.voxy.client.core.IrisVoxyRenderPipeline,pipeline.worldCurvature());
        this.bridgeSource = pipeline instanceof me.cortex.voxy.client.core.IrisVoxyRenderPipeline;
    }

    /** Also used by the native GPU regression with the exact production shaders. */
    public DistantObjectRenderer(RenderProperties properties, String taa, String patchedFragment) {
        this(properties, taa, patchedFragment, true);
    }

    public DistantObjectRenderer(RenderProperties properties, String taa, String patchedFragment, boolean motionEnabled) {
        this(properties, taa, patchedFragment, 1, motionEnabled,me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature.OFF);
    }

    private DistantObjectRenderer(RenderProperties properties, String taa, String patchedFragment, int colourOutputs, boolean motionEnabled, me.cortex.voxy.client.iris.IrisShaderPatch.WorldCurvature curvature) {
        this.curvature=curvature;this.worldCurvatureEnabled=curvature.enabled();
        this.properties = properties;
        this.motionLocation = colourOutputs;
        this.motionEnabled = motionEnabled;
        var rollback = new ArrayDeque<Runnable>();
        rollback.push(super::free0);
        try {
            if (motionEnabled && colourOutputs >= Math.min(glGetInteger(GL_MAX_DRAW_BUFFERS), glGetInteger(GL_MAX_COLOR_ATTACHMENTS)))
                throw new IllegalArgumentException("Object motion requires one free colour output");
            this.objects = new DepthFramebuffer(GL_DEPTH_COMPONENT32F);
            rollback.push(this.objects::free);
            this.white = new GlTexture();
            rollback.push(this.white::free);
            this.white.store(GL_RGBA8, 1, 1, 1);

            String vertex = ShaderLoader.parse("voxy:objects/object.vert");
            if (taa != null) vertex += "\n" + taa;
            this.shader = Shader.make().apply(properties::apply)
                    .define("OBJECT_MOTION_LOCATION", colourOutputs)
                    .defineIf("OBJECT_MOTION", motionEnabled)
                    .defineIf("OBJECT_CURVATURE", this.worldCurvatureEnabled)
                    .defineIf("OBJECT_TAA", taa != null).defineIf("OBJECT_PATCH", patchedFragment != null)
                    .addSource(ShaderType.VERTEX, vertex)
                    .addSource(ShaderType.FRAGMENT, patchedFragment == null
                            ? ShaderLoader.parse("voxy:objects/object.frag") : patchedFragment).compile();
            rollback.push(this.shader::free);
            this.merge = new FullscreenBlit(properties, "voxy:objects/merge_depth.frag");
            rollback.push(this.merge::delete);
            String sourceDepthFragment = ShaderLoader.parse("voxy:objects/source_depth.frag") + (taa == null ? "" : "\n" + taa);
            this.sourceBridge = new FullscreenBlit(properties, "voxy:objects/source_depth.frag",
                    b -> b.defineIf("OBJECT_TAA", taa != null).addSource(ShaderType.FRAGMENT, sourceDepthFragment));
            rollback.push(this.sourceBridge::delete);
            this.depthSampler = glCreateSamplers();
            rollback.push(() -> glDeleteSamplers(this.depthSampler));
            glSamplerParameteri(this.depthSampler, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glSamplerParameteri(this.depthSampler, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glSamplerParameteri(this.depthSampler, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glSamplerParameteri(this.depthSampler, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
            try (var stack = MemoryStack.stackPush()) {
                glClearTexImage(this.white.id, 0, GL_RGBA, GL_UNSIGNED_BYTE,
                        stack.bytes((byte)255, (byte)255, (byte)255, (byte)255));
            }
            glTextureParameteri(this.white.id, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTextureParameteri(this.white.id, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        } catch (RuntimeException | Error failure) {
            while (!rollback.isEmpty()) {
                try {rollback.pop().run();}
                catch (RuntimeException | Error cleanup) {if (cleanup != failure) failure.addSuppressed(cleanup);}
            }
            throw failure;
        }
    }

    /** Called only on the client/render thread; the scene owns instance snapshots and resource lifetime. */
    public void setInstances(List<Instance> instances) {
        for (var instance : instances) {
            if (instance.mesh.parts != (instance.parts == null ? 0 : instance.parts.length))
                throw new IllegalArgumentException("Object instance palette length differs from mesh part count");
            if (instance.partUvOffsets != null && instance.partUvOffsets.length != instance.mesh.parts * 2)
                throw new IllegalArgumentException("Object UV offsets differ from mesh part count");
        }
        this.instances = instances;
    }

    public boolean hasInstances() { return !this.instances.isEmpty(); }

    static Matrix3f safeNormalMatrix(Matrix4fc transform, Matrix3f dest) {
        float det = transform.determinant3x3();
        if (det == 0.0f || !Float.isFinite(det)) return dest.identity();
        transform.normal(dest);
        return dest.isFinite() ? dest : dest.identity();
    }

    /** Source UV scale is the pipeline's terrain-mask mapping, independent of backing texture size. */
    public void render(Viewport<?> viewport, int sourceFramebuffer, int targetFramebuffer,
                       int terrainDepth, int[] colourTargets, Matrix4fc sourceProjection,
                       float sourceU, float sourceV) {
        // Minecraft/Iris' source projection is a finite perspective matrix. Infer its far clear value
        // from its own near-to-far direction, independently of this pass and the GL clear-state cache.
        float sourceClear = sourceProjection.m32() < 0 ? 1.0f : 0.0f;
        this.visible.clear();
        for (var instance : this.instances) {
            instance.local.getScale(this.scale);
            float radius = instance.mesh.radius * Math.max(Math.abs(this.scale.x), Math.max(Math.abs(this.scale.y), Math.abs(this.scale.z)));
            float x = (float)(instance.x - viewport.cameraX) + instance.local.m30();
            float y = (float)(instance.y - viewport.cameraY) + instance.local.m31();
            float z = (float)(instance.z - viewport.cameraZ) + instance.local.m32();
            if(this.worldCurvatureEnabled){
                float nearest=(float)Math.hypot(Math.max(Math.abs(x)-radius,0),Math.max(Math.abs(z)-radius,0));
                float farthest=(float)Math.hypot(Math.abs(x)+radius,Math.abs(z)+radius);
                float lowDrop=Math.max(farthest-this.curvature.protectedRadiusBlocks(),0),highDrop=Math.max(nearest-this.curvature.protectedRadiusBlocks(),0);
                if(viewport.frustum.testAab(x-radius,y-radius-lowDrop*lowDrop*this.curvature.inverseTwoRadius(),z-radius,x+radius,y+radius-highDrop*highDrop*this.curvature.inverseTwoRadius(),z+radius))this.visible.add(instance);
            }else if (viewport.frustum.testSphere(x, y, z, radius)) this.visible.add(instance);
        }
        if (this.visible.isEmpty()) return;
        this.rendered = true;

        if (this.objects.resize(viewport.width, viewport.height)) {
            if (this.motionEnabled) {
                if (this.motion != null) this.motion.free();
                this.motion = new GlTexture().store(GL_RGBA16F, 1, viewport.width, viewport.height);
                glTextureParameteri(this.motion.id, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glTextureParameteri(this.motion.id, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                this.history.clear();
            }
            glTextureParameteri(this.objects.getDepthTex().id, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTextureParameteri(this.objects.getDepthTex().id, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTextureParameteri(this.objects.getDepthTex().id, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTextureParameteri(this.objects.getDepthTex().id, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        }
        for (int i = 0; i < Math.max(this.colourCount, colourTargets.length); i++) {
            glNamedFramebufferTexture(this.objects.framebuffer.id, GL_COLOR_ATTACHMENT0 + i,
                    i < colourTargets.length ? colourTargets[i] : 0, 0);
        }
        this.colourCount = colourTargets.length;
        if (this.colourCount != this.motionLocation) throw new IllegalArgumentException("Object colour outputs changed within pipeline");
        if (this.motionEnabled) glNamedFramebufferTexture(this.objects.framebuffer.id, GL_COLOR_ATTACHMENT0 + this.motionLocation, this.motion.id, 0);
        int outputCount = colourTargets.length + (this.motionEnabled ? 1 : 0);
        int sourceDepth = glGetNamedFramebufferAttachmentParameteri(sourceFramebuffer, GL_DEPTH_ATTACHMENT,
                GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
        if (this.sourceDepthFormat == 0) this.sourceDepthFormat = glGetTextureLevelParameteri(sourceDepth, 0, GL_TEXTURE_INTERNAL_FORMAT);
        this.objects.framebuffer.verify();

        boolean stencil = glIsEnabled(GL_STENCIL_TEST), cull = glIsEnabled(GL_CULL_FACE);
        boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
        boolean depthTest = glIsEnabled(GL_DEPTH_TEST);
        boolean depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
        int depthFunc = glGetInteger(GL_DEPTH_FUNC);
        try (var stack = MemoryStack.stackPush()) {
            var colourMask = stack.malloc(4);
            glGetBooleanv(GL_COLOR_WRITEMASK, colourMask);
            var blendStates = stack.malloc(outputCount);
            for (int i = 0; i < outputCount; i++) {
                blendStates.put(i, (byte)(glIsEnabledi(GL_BLEND, i) ? 1 : 0));
                glDisablei(GL_BLEND, i);
            }
            var buffers = stack.mallocInt(outputCount);
            for (int i = 0; i < outputCount; i++) buffers.put(i, GL_COLOR_ATTACHMENT0 + i);
            glNamedFramebufferDrawBuffers(this.objects.framebuffer.id, buffers);
            glDisable(GL_STENCIL_TEST);
            glDisable(GL_SCISSOR_TEST);
            glDisable(GL_CULL_FACE);
            glColorMask(true, true, true, true);
            glEnable(GL_DEPTH_TEST);
            glDepthMask(true);
            this.objects.clear(this.properties.clearDepth());
            if (this.motionEnabled) glClearNamedFramebufferfv(this.objects.framebuffer.id, GL_COLOR, this.motionLocation, new float[]{0, 0, 0, 0});
            this.objects.bind();
            glDepthFunc(this.properties.closerEqualDepthCompare());
            this.shader.bind();
            glBindTextureUnit(1, sourceDepth);
            glBindTextureUnit(2, terrainDepth);
            glBindSampler(1, this.depthSampler);
            glBindSampler(2, this.depthSampler);
            var matrix = stack.mallocFloat(16);
            var normalMatrix = stack.mallocFloat(9);
            var partMatrices = stack.mallocFloat(16 * 16);
            var partNormals = stack.mallocFloat(16 * 9);
            var uvOffsets = stack.callocFloat(16 * 2);
            var previousMatrices = this.motionEnabled ? stack.mallocFloat(16 * 16) : null;
            glUniformMatrix4fv(8, false, new Matrix4f(viewport.projection).invert().get(matrix));
            glUniformMatrix4fv(12, false, new Matrix4f(sourceProjection).invert().get(matrix));
            glUniform2f(16, viewport.width, viewport.height);
            glUniform2f(17, sourceU, sourceV);
            boolean zeroToOne = glGetInteger(GL_CLIP_DEPTH_MODE) == GL_ZERO_TO_ONE;
            this.sourceClipDepthMode = zeroToOne ? GL_ZERO_TO_ONE : GL_NEGATIVE_ONE_TO_ONE;
            glUniform2f(21, zeroToOne ? 1 : 2, zeroToOne ? 0 : -1);
            glUniform1f(22, sourceClear);
            for (var instance : this.visible) {
                this.relative.translation((float)(instance.x - viewport.cameraX), (float)(instance.y - viewport.cameraY),
                        (float)(instance.z - viewport.cameraZ)).mul(instance.local);
                viewport.MVP.mul(this.relative, this.mvp);
                History previous = !this.motionEnabled || instance.historyKey == 0 ? null : this.history.get(instance.historyKey);
                int partCount = instance.mesh.parts;
                boolean valid = previous != null && previous.frame == this.frame - 1 && previous.mesh == instance.mesh && previous.texture == instance.texture
                        && (previous.parts == null ? 0 : previous.parts.length) == partCount;
                boolean curved=this.worldCurvatureEnabled;
                if(curved){
                    valid&=previous!=null&&previous.width==viewport.width&&previous.height==viewport.height&&previous.camera.distanceSquared(viewport.cameraX,viewport.cameraY,viewport.cameraZ)<=64*64;
                    glUniform4f(241,this.curvature.protectedRadiusBlocks(),this.curvature.inverseTwoRadius(),1,0);glUniformMatrix4fv(225,false,this.relative.get(matrix));glUniformMatrix4fv(229,false,viewport.MVP.get(matrix));
                    if(this.motionEnabled){glUniformMatrix4fv(233,false,(valid?previous.relative:this.relative).get(matrix));glUniformMatrix4fv(237,false,(valid?previous.viewProjection:viewport.MVP).get(matrix));}
                }
                glUniform1i(29, partCount);
                if (this.motionEnabled) {
                    glUniform1i(28, valid ? 1 : 0);
                }
                if (partCount == 0) {
                    if (this.motionEnabled) glUniformMatrix4fv(24, false, (valid ? previous.mvp : this.mvp).get(matrix));
                    glUniformMatrix4fv(0, false, this.mvp.get(matrix));
                    safeNormalMatrix(instance.local, this.normal);
                    glUniformMatrix3fv(4, false, this.normal.get(normalMatrix));
                } else {
                    partMatrices.clear().limit(partCount * 16); partNormals.clear().limit(partCount * 9);
                    if (this.motionEnabled) previousMatrices.clear().limit(partCount * 16);
                    for (int part = 0; part < partCount; part++) {
                        // Curved palettes remain camera-relative until the vertex shader bends each part.
                        (curved?this.relative:this.mvp).mul(instance.parts[part], this.partTransform).get(part * 16, partMatrices);
                        this.partTransform.set(instance.local).mul(instance.parts[part]);
                        safeNormalMatrix(this.partTransform, this.normal).get(part * 9, partNormals);
                        if (this.motionEnabled) {
                            if (valid) previous.parts[part].get(part * 16, previousMatrices);
                            else (curved?this.relative:this.mvp).mul(instance.parts[part], this.partTransform).get(part * 16, previousMatrices);
                        }
                    }
                    glUniformMatrix4fv(32, false, partMatrices);
                    glUniformMatrix3fv(96, false, partNormals);
                    if (this.motionEnabled) glUniformMatrix4fv(144, false, previousMatrices);
                    uvOffsets.clear().limit(partCount * 2);
                    for (int i = 0; i < partCount * 2; i++) uvOffsets.put(i, instance.partUvOffsets == null ? 0 : instance.partUvOffsets[i]);
                    glUniform2fv(208, uvOffsets);
                }
                glUniform4f(18, instance.colour.x(), instance.colour.y(), instance.colour.z(), instance.colour.w());
                glUniform2f(19, instance.blockLight, instance.skyLight);
                glUniform1ui(20, instance.material);
                glBindTextureUnit(0, instance.texture == 0 ? this.white.id : instance.texture);
                glBindSampler(0, 0);
                glBindVertexArray(instance.mesh.vao);
                glUniform1i(30, instance.mesh.rich ? 1 : 0);
                glDrawArrays(GL_TRIANGLES, 0, instance.mesh.vertices);
                if (this.motionEnabled && instance.historyKey != 0) {
                    if (previous == null) { previous = new History(curved); this.history.put(instance.historyKey, previous); }
                    previous.mvp.set(this.mvp); previous.mesh = instance.mesh; previous.texture = instance.texture; previous.frame = this.frame;
                    if(curved){previous.relative.set(this.relative);previous.viewProjection.set(viewport.MVP);previous.camera.set(viewport.cameraX,viewport.cameraY,viewport.cameraZ);previous.width=viewport.width;previous.height=viewport.height;}
                    if (partCount != 0) {
                        if (previous.parts == null || previous.parts.length != partCount) {
                            previous.parts = new Matrix4f[partCount];
                            for (int i = 0; i < partCount; i++) previous.parts[i] = new Matrix4f();
                        }
                        for (int i = 0; i < partCount; i++) previous.parts[i].set(i * 16, partMatrices);
                    } else previous.parts = null;
                }
            }

            glBindFramebuffer(GL_FRAMEBUFFER, targetFramebuffer);
            glColorMask(false, false, false, false);
            glDepthFunc(GL_ALWAYS);
            this.merge.bind();
            glBindTextureUnit(0, this.objects.getDepthTex().id);
            glBindSampler(0, this.depthSampler);
            this.merge.blit();

            // Following vanilla entities must test against visible objects inside vanilla's clip range.
            // This pass only samples objectDepth; sourceDepth is the draw attachment, never sampled here.
            if (this.bridgeSource) {
                glBindFramebuffer(GL_FRAMEBUFFER, sourceFramebuffer);
                // Use the same active source region as sampling: SR may leave full-size backing targets,
                // while a pack scaling only LOD may still use the whole source texture.
                int sourceWidth = Math.round(glGetTextureLevelParameteri(sourceDepth, 0, GL_TEXTURE_WIDTH) * sourceU);
                int sourceHeight = Math.round(glGetTextureLevelParameteri(sourceDepth, 0, GL_TEXTURE_HEIGHT) * sourceV);
                glViewport(0, 0, sourceWidth, sourceHeight);
                glDepthFunc(sourceClear == 1.0f ? GL_LEQUAL : GL_GEQUAL);
                this.sourceBridge.bind();
                glUniformMatrix4fv(1, false, new Matrix4f(viewport.projection).invert().get(matrix));
                glUniformMatrix4fv(5, false, sourceProjection.get(matrix));
                glUniform2f(9, sourceWidth, sourceHeight);
                glUniform2f(10, zeroToOne ? 1 : 2, zeroToOne ? 0 : -1);
                this.sourceBridge.blit();
                glViewport(0, 0, viewport.width, viewport.height);
            }
            glColorMask(colourMask.get(0) != 0, colourMask.get(1) != 0, colourMask.get(2) != 0, colourMask.get(3) != 0);
            for (int i = 0; i < outputCount; i++) {
                if (blendStates.get(i) != 0) glEnablei(GL_BLEND, i);
            }
        } finally {
            glBindFramebuffer(GL_FRAMEBUFFER, targetFramebuffer);
            glBindVertexArray(0);
            for (int i = 0; i < 3; i++) glBindSampler(i, 0);
            if (stencil) glEnable(GL_STENCIL_TEST); else glDisable(GL_STENCIL_TEST);
            if (scissor) glEnable(GL_SCISSOR_TEST); else glDisable(GL_SCISSOR_TEST);
            if (cull) glEnable(GL_CULL_FACE); else glDisable(GL_CULL_FACE);
            if (depthTest) glEnable(GL_DEPTH_TEST); else glDisable(GL_DEPTH_TEST);
            glDepthMask(depthMask);
            glDepthFunc(depthFunc);
        }
    }

    @Override
    public void free() {
        super.free0();
        this.instances = List.of();
        this.visible.clear();
        this.history.clear();
        if (this.motion != null) this.motion.free();
        this.shader.free();
        this.merge.delete();
        this.sourceBridge.delete();
        this.objects.free();
        this.white.free();
        glDeleteSamplers(this.depthSampler);
    }
}
