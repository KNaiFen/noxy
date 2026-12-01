import com.mojang.blaze3d.systems.RenderSystem;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.AbstractRenderPipeline;
import me.cortex.voxy.client.core.IrisVoxyRenderPipeline;
import me.cortex.voxy.client.core.NormalRenderPipeline;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlStateGuard;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.post.DepthSnapshot;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.section.geometry.IGeometryData;
import me.cortex.voxy.client.core.rendering.shadow.ShadowOptions;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.common.platform.PlatformUtilImpl;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL;
import sun.misc.Unsafe;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL46C.*;

/** Real production snapshot, depth passes, stencil writes and Iris exit; geometry is deterministic pixel probes. */
public final class SableDepthOcclusionCheck {
    private static final Method SNAPSHOT = method("captureTerrainDepth", int.class, int.class, int.class);
    private static final Method DEFERRED = method("runDeferredPipeline", Viewport.class, int.class, int.class, int.class);
    private static final float D24 = 1.0f / 16777215.0f;
    private static int assertions;

    private record Probe(int x, int y, float depth) {}

    private static final class View extends Viewport<View> {
        View(RenderProperties properties) { super(properties); }
        @Override public GlBuffer getRenderList() { return null; }
    }

    private static final class Pipeline extends IrisVoxyRenderPipeline {
        Runnable afterMask, afterTemporal;
        Pipeline(RenderProperties properties, IrisVoxyRenderPipelineData data) {
            super(properties, data, null, null, null, () -> false);
        }
        @Override protected int setup(Viewport<?> view, int source, int width, int height) {
            int id = super.setup(view, source, width, height);
            if (afterMask != null) afterMask.run();
            return id;
        }
        // The native raster probes exercise stencil/depth; the section tree is not needed in a hidden context.
        @Override protected void innerPrimaryWork(Viewport<?> view, int depth) {}
        @Override protected void postOpaquePreTranslucent(Viewport<?> view, int source) {
            if (afterTemporal != null) afterTemporal.run();
            super.postOpaquePreTranslucent(view, source);
        }
        void normalNear(FullscreenBlit near) { writeStencilDepth(near, 2, 0xFF); }
        void finalBlit(FullscreenBlit blit, int source, View view) {
            transformBlitDepth(blit, this.fb.getDepthTex().id, source, view, view.vanillaProjection);
        }
    }

    private static final class Normal extends NormalRenderPipeline {
        Normal(RenderProperties properties) { super(properties, null, null, null, () -> false); }
        void prepare(View view, int source) { this.setup(view, source, view.width, view.height); }
        void composite(View view, int source) { this.finish(view, source, view.width, view.height); }
    }

    private static final class Probes extends AbstractSectionRenderer<View, IGeometryData> {
        final Fixture f;
        List<Probe> opaque = List.of(), temporal = List.of(), occlusion = List.of(), water = List.of();
        int translucentCalls;
        Probes(Fixture f) { super(f.properties, null, null); this.f = f; }
        @Override public View createViewport() { return new View(properties); }
        @Override public void free() {}
        @Override public void renderOpaque(View view) { drawTerrain(view, opaque); }
        @Override public void renderTemporal(View view) { drawTerrain(view, temporal); }
        private void drawTerrain(View view, List<Probe> probes) {
            glEnable(GL_DEPTH_TEST);
            glDepthMask(true);
            glDepthFunc(properties.closerEqualDepthCompare());
            this.f.pipeline.setupAndBindOpaque(view);
            for (var p : probes) this.f.draw(p, this.f.geometry);
        }
        @Override public void buildDrawCalls(View view) {
            require(glGetInteger(GL_STENCIL_WRITEMASK) == 0, "occlusion stencil writes disabled");
            glDepthFunc(properties.closerEqualDepthCompare());
            glDepthMask(false);
            glColorMask(false, false, false, false);
            for (var p : occlusion) this.f.draw(p, this.f.geometry);
            glColorMask(true, true, true, true);
            glDepthMask(true);
        }
        @Override public void renderTranslucent(View view) {
            translucentCalls++;
            require(glIsEnabled(GL_STENCIL_TEST) && glGetInteger(GL_STENCIL_FUNC) == GL_EQUAL
                    && glGetInteger(GL_STENCIL_REF) == 1 && glGetInteger(GL_STENCIL_VALUE_MASK) == 1
                    && glGetInteger(GL_STENCIL_PASS_DEPTH_PASS) == GL_KEEP && glGetInteger(GL_STENCIL_WRITEMASK) == 0,
                    "water tests ownership bit independently of the Photon depth gate");
            this.f.pipeline.setupAndBindTranslucent(view);
            glBindTextureUnit(0, this.f.depthtex1);
            glBindSampler(0, DepthSnapshot.DEPTH_SAMPLER);
            glEnable(GL_DEPTH_TEST);
            glDepthMask(true);
            glDepthFunc(properties.closerEqualDepthCompare());
            for (var p : water) this.f.draw(p, this.f.photonWater);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final int width, height, sourceWidth, sourceHeight, sourceDepth, sourceColour, source;
        final int opaqueColour, colortex13, vxDepthTexTrans, depthtex1, depthtex1Fb;
        final RenderProperties properties;
        final Matrix4f sourceProjection, lodProjection;
        final View view;
        final Pipeline pipeline;
        final Probes probes;
        final FullscreenBlit geometry, photonWater, depthNear, finalBlit;
        final GlStateGuard state = new GlStateGuard();

        Fixture(boolean zero, boolean reverse, int width, int height, int sourceWidth, int sourceHeight,
                boolean skipFix, boolean renderToVanillaDepth) throws Exception {
            this.width = width; this.height = height;
            this.sourceWidth = sourceWidth; this.sourceHeight = sourceHeight;
            properties = new RenderProperties(zero, reverse, false);
            glClipControl(GL_LOWER_LEFT, zero ? GL_ZERO_TO_ONE : GL_NEGATIVE_ONE_TO_ONE);
            sourceProjection = perspective(zero, reverse, 1, 100);
            lodProjection = perspective(zero, reverse, 8, 100);
            sourceDepth = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, sourceDepth);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_DEPTH_COMPONENT, sourceWidth, sourceHeight, 0, GL_DEPTH_COMPONENT, GL_FLOAT, 0L);
            require(glGetTextureParameteri(sourceDepth, GL_TEXTURE_TARGET) == GL_TEXTURE_2D, "DSA texture target");
            glTextureParameteri(sourceDepth, GL_TEXTURE_COMPARE_MODE, GL_COMPARE_REF_TO_TEXTURE);
            sourceColour = texture(GL_RGBA8, sourceWidth, sourceHeight);
            source = framebuffer(sourceDepth, sourceColour);
            depthtex1 = glGenTextures();
            glBindTexture(GL_TEXTURE_2D, depthtex1);
            glTexImage2D(GL_TEXTURE_2D, 0, GL_DEPTH_COMPONENT, sourceWidth, sourceHeight, 0, GL_DEPTH_COMPONENT, GL_FLOAT, 0L);
            depthtex1Fb = framebuffer(depthtex1, 0);
            opaqueColour = texture(GL_RGBA8, width, height);
            colortex13 = texture(GL_RGBA8, width, height);
            vxDepthTexTrans = texture(GL_R32F, width, height);
            pipeline = new Pipeline(properties, irisData(opaqueColour, colortex13, vxDepthTexTrans, skipFix, renderToVanillaDepth));
            probes = new Probes(this);
            view = probes.createViewport();
            view.setScreenSize(width, height).setProjection(lodProjection).setVanillaProjection(sourceProjection).setModelView(new Matrix4f()).update();
            pipeline.setSectionRenderer(probes);
            geometry = probeShader(properties, """
                    layout(location=0) out vec4 colour;
                    void main() { colour = vec4(0, 1, 0, 1); gl_FragDepth = z; }
                    """);
            photonWater = probeShader(properties, """
                    layout(binding=0) uniform sampler2D depthtex1;
                    layout(location=0) out vec4 colortex13;
                    layout(location=1) out float vxDepthTexTrans;
                    void main() {
                        if (texelFetch(depthtex1, ivec2(gl_FragCoord.xy), 0).r < 1.0) discard;
                        colortex13 = vec4(1, 0, 0, 1);
                        vxDepthTexTrans = z;
                        gl_FragDepth = z;
                    }
                    """);
            depthNear = new FullscreenBlit(properties, "voxy:post/depth0.frag");
            finalBlit = new FullscreenBlit(properties, "voxy:post/blit_texture_depth_cutout.frag", b -> b.define("EMIT_COLOUR"));
            error("fixture setup");
        }

        void reset() {
            glDisable(GL_SCISSOR_TEST);
            glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
            glDepthMask(true);
            glColorMask(true, true, true, true);
            glDisable(GL_BLEND);
            glClearNamedFramebufferfv(source, GL_DEPTH, 0, new float[]{properties.clearDepth()});
            glClearNamedFramebufferfv(source, GL_COLOR, 0, new float[]{0, 0, 1, 1});
            glClearTexImage(opaqueColour, 0, GL_RGBA, GL_FLOAT, new float[4]);
            glClearTexImage(colortex13, 0, GL_RGBA, GL_FLOAT, new float[4]);
            glClearTexImage(vxDepthTexTrans, 0, GL_RED, GL_FLOAT, new float[1]);
        }

        void sourcePixel(int x, int y, float depth) {
            glDepthMask(true);
            glEnable(GL_SCISSOR_TEST);
            glScissor(x, y, 1, 1);
            glClearNamedFramebufferfv(source, GL_DEPTH, 0, new float[]{depth});
            glDisable(GL_SCISSOR_TEST);
        }

        void draw(Probe p, FullscreenBlit shader) {
            glEnable(GL_SCISSOR_TEST);
            glScissor(p.x, p.y, 1, 1);
            shader.bind();
            glUniform1f(0, p.depth);
            shader.blit();
            glDisable(GL_SCISSOR_TEST);
        }

        void snapshot() throws Exception {
            try (var ignored = state.capture()) { SNAPSHOT.invoke(pipeline, sourceDepth, view.width, view.height); }
            require(glGetTextureParameteri(sourceDepth, GL_TEXTURE_COMPARE_MODE) == GL_COMPARE_REF_TO_TEXTURE,
                    "snapshot leaves source texture compare mode unchanged");
        }

        void render() throws Exception {
            try (var ignored = state.capture()) {
                glViewport(0, 0, view.width, view.height);
                DEFERRED.invoke(pipeline, view, source, sourceWidth, sourceHeight);
            }
            error("deferred pipeline");
        }

        void copyPreTranslucentDepth() {
            glBlitNamedFramebuffer(source, depthtex1Fb, 0, 0, sourceWidth, sourceHeight, 0, 0, sourceWidth, sourceHeight,
                    GL_DEPTH_BUFFER_BIT, GL_NEAREST);
        }

        int opaqueFb() { return pipeline.fb.framebuffer.id; }
        float sourceZ(float distance) { return windowDepth(sourceProjection, distance, properties.isZero2One()); }
        float lodZ(float distance) { return windowDepth(lodProjection, distance, properties.isZero2One()); }
        @Override public void close() {
            view.delete();
            pipeline.free();
            geometry.delete(); photonWater.delete(); depthNear.delete(); finalBlit.delete();
            glDeleteFramebuffers(new int[]{source, depthtex1Fb});
            glDeleteTextures(new int[]{sourceDepth, sourceColour, depthtex1, opaqueColour, colortex13, vxDepthTexTrans});
            error("free");
        }
    }

    public static void main(String[] args) throws Exception {
        require(glfwInit(), "GLFW");
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 6);
        glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
        long window = glfwCreateWindow(64, 64, "Sable depth occlusion", 0, 0);
        require(window != 0, "OpenGL 4.6 window");
        try {
            glfwMakeContextCurrent(window);
            require(GL.createCapabilities().OpenGL46, "OpenGL 4.6 capabilities");
            RenderSystem.initRenderThread();
            for (boolean zero : new boolean[]{false, true}) for (boolean reverse : new boolean[]{false, true}) {
                classifications(zero, reverse);
            }
            photonAndNormalOrders();
            scaledStencilAndResize();
            normalBeaconSnapshot();
            System.out.println("SABLE_DEPTH_GPU_PASS assertions=" + assertions + " GL=" + glGetString(GL_VERSION)
                    + " | R32F + D24 step; 4 clip conventions; S-W-G/W-G-S/W-S-G; 2->3->2; scaled subregion; GL restoration");
        } finally {
            glfwDestroyWindow(window);
            glfwTerminate();
        }
    }

    private static void classifications(boolean zero, boolean reverse) throws Exception {
        try (var f = new Fixture(zero, reverse, 16, 8, 16, 8, false, false)) {
            int y = 2;
            f.reset();
            for (int x : new int[]{1, 4, 5}) f.sourcePixel(x, y, f.sourceZ(9));
            f.sourcePixel(3, y, f.sourceZ(30));
            int d24Code = 10485760;
            f.sourcePixel(10, y, d24Code * D24);
            // Adversarial external state must survive both passes, including independent read/draw FBOs.
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, f.source);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, f.depthtex1Fb);
            glViewport(0, 0, 16, 8);
            glBindTextureUnit(0, f.sourceColour);
            glEnable(GL_SCISSOR_TEST); glScissor(11, 3, 1, 1);
            glEnable(GL_CULL_FACE); glCullFace(GL_FRONT_AND_BACK);
            glEnable(GL_BLEND); glBlendEquation(GL_FUNC_REVERSE_SUBTRACT);
            glEnable(GL_DEPTH_TEST); glEnable(GL_STENCIL_TEST);
            glStencilMask(0x80); glDepthMask(false); glColorMask(false, true, false, false);
            glPolygonMode(GL_FRONT_AND_BACK, GL_LINE);
            glProvokingVertex(GL_FIRST_VERTEX_CONVENTION);
            int[] expectedState = state();
            f.snapshot();
            require(Arrays.equals(expectedState, state()), "snapshot restored state");
            var terrainSnapshot = (DepthSnapshot) field(AbstractRenderPipeline.class, "terrainSnapshot").get(f.pipeline);
            glDisable(GL_SCISSOR_TEST);
            f.sourcePixel(2, y, f.sourceZ(12)); f.sourcePixel(3, y, f.sourceZ(12));
            f.sourcePixel(4, y, f.sourceZ(18)); f.sourcePixel(5, y, f.sourceZ(9));
            f.sourcePixel(6, y, f.sourceZ(3));
            for (int x = 7; x <= 9; x++) f.sourcePixel(x, y, f.sourceZ(20));
            f.sourcePixel(10, y, (d24Code + (reverse ? 1 : -1)) * D24);
            var current = new DepthSnapshot(f.properties);
            try {
                try (var ignored = f.state.capture()) { current.capture(f.sourceDepth, f.sourceWidth, f.sourceHeight); }
                require(Float.floatToRawIntBits(sample(terrainSnapshot.texture(), 1, y, GL_RED, 1)[0]) ==
                        Float.floatToRawIntBits(sample(current.texture(), 1, y, GL_RED, 1)[0]), "unchanged dVan equals dNow bit-for-bit");
                float step = Math.abs(sample(terrainSnapshot.texture(), 10, y, GL_RED, 1)[0] - sample(current.texture(), 10, y, GL_RED, 1)[0]);
                require(step > 0.5f * D24 && step < 1.5f * D24, "source distance is one D24 step");
            } finally { current.free(); }
            f.pipeline.afterMask = () -> {
                int[] stencil = {1, 0, 2, 2, 0, 0, 2, 2, 2, 2, 2};
                for (int x = 0; x < stencil.length; x++) expectStencil(f.opaqueFb(), x, y, stencil[x]);
                near(depth(f.opaqueFb(), 2, y), f.lodZ(12), "Sable projection");
                require(depth(f.opaqueFb(), 6, y) == f.properties.inverseClearDepth(), "Sable near-plane clamp");
                f.probes.opaque = List.of(new Probe(6, y, f.properties.inverseClearDepth()), new Probe(7, y, depth(f.opaqueFb(), 7, y)));
                f.probes.occlusion = List.of(new Probe(8, y, f.lodZ(10)));
                f.probes.temporal = List.of(new Probe(9, y, f.lodZ(10)));
            };
            f.pipeline.afterTemporal = () -> {
                for (int x = 6; x < 9; x++) expectStencil(f.opaqueFb(), x, y, 2);
                expectStencil(f.opaqueFb(), 9, y, 3);
                require(glGetInteger(GL_STENCIL_WRITEMASK) == 0 && glGetInteger(GL_DEPTH_FUNC) == f.properties.closerEqualDepthCompare(),
                        "temporal pass restored read-only stencil and inclusive depth test");
            };
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, f.depthtex1Fb);
            glBindFramebuffer(GL_READ_FRAMEBUFFER, f.source);
            glDisable(GL_BLEND); glCullFace(GL_BACK);
            int[] deferredState = state();
            f.render();
            require(Arrays.equals(deferredState, state()), "deferred draw restored caller FBO and state");
            require(depth(f.opaqueFb(), 2, y) == f.properties.clearDepth(), "Iris explicitly writes FAR");
        }
    }

    private static void photonAndNormalOrders() throws Exception {
        try (var f = new Fixture(false, false, 16, 8, 16, 8, false, false)) {
            int x = 3, y = 2;
            for (int frame = 0; frame < 3; frame++) {
                // S-W-G -> W-G-S -> W-S-G, on one pixel over three frames.
                boolean lodWins = frame == 1;
                float sable = f.sourceZ(frame == 0 ? 12 : lodWins ? 35 : 22);
                float ground = f.lodZ(lodWins ? 25 : 35), water = f.lodZ(18);
                f.reset(); f.snapshot(); f.sourcePixel(x, y, sable);
                f.probes.opaque = List.of(new Probe(x, y, ground));
                f.probes.water = List.of(new Probe(x, y, water));
                f.render();
                expectStencil(f.opaqueFb(), x, y, lodWins ? 3 : 2);
                near(depth(f.opaqueFb(), x, y), lodWins ? ground : 1, "Iris opaque depth after ownership reset");
                near(depth(f.source, x, y), lodWins ? 1 : sable, "Iris source clears only when LOD wins");
                require(sample(f.colortex13, x, y, GL_RGBA, 4)[0] == 0 && sample(f.vxDepthTexTrans, x, y, GL_RED, 1)[0] == 0,
                        "no translucent writes before copy");
                f.copyPreTranslucentDepth();
                near(depth(f.depthtex1Fb, x, y), lodWins ? 1 : sable, "copied depthtex1 does not carry old clear");
                require(f.pipeline.hasPendingDeferredTranslucents(), "Iris water pending");
                int calls = f.probes.translucentCalls;
                f.pipeline.renderDeferredTranslucents(f.view);
                f.pipeline.renderDeferredTranslucents(f.view);
                require(!f.pipeline.hasPendingDeferredTranslucents() && f.probes.translucentCalls == calls + 1, "Iris water consumed once");
                require(sample(f.colortex13, x, y, GL_RGBA, 4)[0] == (lodWins ? 1 : 0), "Photon colortex13 ownership");
                near(sample(f.vxDepthTexTrans, x, y, GL_RED, 1)[0], lodWins ? water : 0, "Photon vxDepthTexTrans ownership");

                // Normal output uses the same stencil writes, the production NEAR shader and final depth projection.
                try (var ignored = f.state.capture()) {
                    glViewport(0, 0, f.width, f.height);
                    f.sourcePixel(x, y, sable);
                    f.pipeline.normalNear(f.depthNear);
                    near(depth(f.opaqueFb(), x, y), lodWins ? ground : 0, "Normal Sable-won NEAR placeholder");
                    glBindTextureUnit(3, f.opaqueColour); glBindSampler(3, DepthSnapshot.DEPTH_SAMPLER);
                    glEnable(GL_BLEND); glBlendEquation(GL_FUNC_ADD);
                    glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                    f.pipeline.finalBlit(f.finalBlit, f.source, f.view);
                    var colour = sample(f.sourceColour, x, y, GL_RGBA, 4);
                    require(colour[1] == (lodWins ? 1 : 0) && colour[2] == (lodWins ? 0 : 1), "Normal finalBlit preserves/overwrites Sable colour");
                    near(depth(f.source, x, y), lodWins ? f.sourceZ(25) : sable, "Normal finalBlit preserves/overwrites Sable depth");
                }
                error("Iris/Normal depth order frame " + frame);
            }
        }
        try (var f = new Fixture(false, false, 16, 8, 16, 8, true, true)) {
            f.reset(); f.copyPreTranslucentDepth(); f.snapshot();
            f.sourcePixel(3, 2, f.sourceZ(20)); f.sourcePixel(4, 2, f.sourceZ(35));
            f.probes.opaque = List.of(new Probe(4, 2, f.lodZ(25)));
            f.probes.water = List.of(new Probe(4, 2, f.lodZ(18)));
            f.render();
            expectStencil(f.opaqueFb(), 3, 2, 2);
            require(depth(f.opaqueFb(), 3, 2) == 1, "skipShaderDepthHackFix still clears state 2 to FAR");
            require(!f.pipeline.hasPendingDeferredTranslucents() && f.probes.translucentCalls == 1, "renderToVanillaDepth draws water immediately");
            near(depth(f.source, 3, 2), f.sourceZ(20), "renderToVanillaDepth leaves Sable winner alone");
            expectStencil(f.opaqueFb(), 4, 2, 3);
            near(depth(f.source, 4, 2), f.sourceZ(18), "renderToVanillaDepth writes the nearer translucent depth");
        }
    }

    private static void normalBeaconSnapshot() throws Exception {
        // The production Normal constructor reads Minecraft's render mode and the beacon option.
        var unsafe = (Unsafe) field(Unsafe.class, "theUnsafe").get(null);
        var mc = (Minecraft) unsafe.allocateInstance(Minecraft.class);
        var gameRenderer = (GameRenderer) unsafe.allocateInstance(GameRenderer.class);
        gameRenderer.setPanoramicMode(true); // Shader transparency is off, with no live Options object needed.
        field(Minecraft.class, "gameRenderer").set(mc, gameRenderer);
        var instance = field(Minecraft.class, "instance");
        var renderDistance = field(GameRenderer.class, "renderDistance");
        instance.set(null, mc);
        NoxyRenderConfig.CONFIG.distantBeacons = true;
        VoxyConfig.CONFIG.ssaoMode = "basic";
        VoxyConfig.CONFIG.useEnvironmentalFog = false;
        try (var f = new Fixture(false, false, 16, 8, 16, 8, false, false)) {
            deferredSourceRevalidation(f, unsafe, mc);
            f.reset();
            int x = 3, y = 2, tracked = GlTexture.getCount(), beaconTexture;
            var normal = new Normal(f.properties);
            try {
                f.sourcePixel(x, y, f.sourceZ(35));
                try (var ignored = f.state.capture()) {
                    glViewport(0, 0, f.width, f.height);
                    normal.prepare(f.view, f.source);
                    glClearNamedFramebufferfi(normal.fb.framebuffer.id, GL_DEPTH_STENCIL, 0, f.lodZ(25), 3);
                    int ssao = ((GlTexture) field(NormalRenderPipeline.class, "colourSSAOTex").get(normal)).id;
                    glClearTexImage(ssao, 0, GL_RGBA, GL_FLOAT, new float[]{0, 1, 0, 1});
                    glBindSampler(3, DepthSnapshot.DEPTH_SAMPLER);
                    RenderSystem.setShaderFogEnd(256);
                    normal.composite(f.view, f.source);
                    var beacon = (DepthSnapshot) field(NormalRenderPipeline.class, "earlySourceDepth").get(normal);
                    beaconTexture = beacon.texture();
                    require(glGetTextureLevelParameteri(beaconTexture, 0, GL_TEXTURE_INTERNAL_FORMAT) == GL_R32F, "Normal beacon uses R32F");
                    near(depth(f.source, x, y), f.sourceZ(25), "Normal finalBlit drew the nearer LOD");
                    near(sample(beaconTexture, x, y, GL_RED, 1)[0], f.sourceZ(25), "Normal beacon captures after finalBlit");
                    require(sample(f.sourceColour, x, y, GL_RGBA, 4)[1] == 1, "Normal composite colour");

                    f.reset(); f.sourcePixel(x, y, f.sourceZ(35));
                    renderDistance.setFloat(gameRenderer, 2);
                    RenderSystem.setShaderFogEnd(1);
                    normal.composite(f.view, f.source);
                    near(depth(f.source, x, y), f.sourceZ(35), "fog skip preserves source depth");
                    require(sample(f.sourceColour, x, y, GL_RGBA, 4)[2] == 1, "fog skip preserves source colour");
                    near(sample(beaconTexture, x, y, GL_RED, 1)[0], f.sourceZ(35), "fog skip still captures original source");
                }
            } finally { normal.free(); }
            require(!glIsTexture(beaconTexture) && GlTexture.getCount() == tracked, "Normal beacon snapshot freed");
            error("Normal unsized GL_DEPTH_COMPONENT beacon capture");
            System.out.println("SABLE_NORMAL_BEACON_R32F_PASS sourceFormat=0x" + Integer.toHexString(
                    glGetTextureLevelParameteri(f.sourceDepth, 0, GL_TEXTURE_INTERNAL_FORMAT)) + " | finalBlit then snapshot; fog skip; free");
        } finally {
            NoxyRenderConfig.CONFIG.distantBeacons = false;
            instance.set(null, null);
        }
    }

    private static void deferredSourceRevalidation(Fixture f, Unsafe unsafe, Minecraft mc) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        field(net.minecraft.server.Bootstrap.class, "isBootstrapped").setBoolean(null, true);
        net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        var platform = field(VoxyCommon.class, "PLATFORM_UTIL");
        var oldPlatform = platform.get(null);
        platform.set(null, new PlatformUtilImpl() {
            @Override public boolean isModLoaded(String id) { return id.equals("sable"); }
        });
        mc.level = (ClientLevel) unsafe.allocateInstance(ClientLevel.class);
        SubLevelContainer.plotLevel = mc.level;
        SubLevelContainer.loadedCount = 1;
        var renderer = (VoxyRenderSystem) unsafe.allocateInstance(VoxyRenderSystem.class);
        field(VoxyRenderSystem.class, "pipeline").set(renderer, f.pipeline);
        field(VoxyRenderSystem.class, "glState").set(renderer, new GlStateGuard());
        field(VoxyRenderSystem.class, "sourceViewport").set(renderer, new int[4]);
        try (var ignored = f.state.capture()) {
            f.reset();
            glBindFramebuffer(GL_FRAMEBUFFER, f.source);
            glViewport(0, 0, f.width, f.height);
            require(!renderer.tryDeferOpaque(f.view), "only a renderLevel frame can defer");
            renderer.beginLevelFrame();
            glViewport(1, 0, f.width, f.height);
            int textures = GlTexture.getCount();
            require(!renderer.tryDeferOpaque(f.view) && GlTexture.getCount() == textures, "viewport origin mismatch allocates no snapshot");
            glViewport(0, 0, f.width, f.height);
            require(renderer.tryDeferOpaque(f.view), "unsized GL_DEPTH_COMPONENT capture admitted");
            int lookups = SubLevelContainer.lookups;
            glBindFramebuffer(GL_DRAW_FRAMEBUFFER, f.depthtex1Fb);
            glNamedFramebufferTexture(f.source, GL_DEPTH_ATTACHMENT, 0, 0);
            int[] state = state();
            renderer.renderDeferredOpaque();
            renderer.renderDeferredOpaque();
            require(Arrays.equals(state, state()) && SubLevelContainer.lookups == lookups,
                    "changed BC-581 attachment discarded without querying Sable again or disturbing the current FBO");
            glNamedFramebufferTexture(f.source, GL_DEPTH_ATTACHMENT, f.sourceDepth, 0);
            glBindFramebuffer(GL_FRAMEBUFFER, f.source);
            require(renderer.tryDeferOpaque(f.view), "another capture can reuse the same snapshot");
            renderer.endLevelFrame();
            renderer.renderDeferredOpaque();
            require(!renderer.isInLevelFrame(), "unconsumed frame discarded at RETURN");
            error("BC-581 lifecycle");
        } finally {
            SubLevelContainer.plotLevel = null;
            SubLevelContainer.loadedCount = 0;
            mc.level = null;
            platform.set(null, oldPlatform);
        }
    }

    private static void scaledStencilAndResize() throws Exception {
        int textures = GlTexture.getCount();
        int[] viewIds = new int[2];
        try (var f = new Fixture(false, false, 128, 72, 193, 109, false, false)) {
            var stencil = IrisVoxyRenderPipeline.class.getDeclaredField("stencilView"); stencil.setAccessible(true);
            var bob = new Matrix4f().translate(0.05f, -0.04f, 0.03f).rotateX(0.08f).rotateY(-0.06f);
            var bobSource = new Matrix4f(f.sourceProjection).mul(bob);
            var bobLod = new Matrix4f(f.lodProjection).mul(bob);
            for (int i = 0; i < 2; i++) {
                int w = 128 - i, h = 72 - i, x = w - 1, y = h - 1;
                f.view.setScreenSize(w, h).setVanillaProjection(bobSource).setProjection(bobLod).update();
                f.reset();
                float sable = f.sourceZ(35);
                f.sourcePixel(x, y, f.sourceZ(60));
                f.sourcePixel(x + 1, y, f.sourceZ(9));
                f.snapshot();
                f.sourcePixel(x, y, sable); f.sourcePixel(x + 1, y, sable); f.sourcePixel(x, y + 1, sable);
                var ray = new Matrix4f(bobSource).invert().transform(new Vector4f(
                        (x + 0.5f) / w * 2.0f - 1.0f - 0.01f, (y + 0.5f) / h * 2.0f - 1.0f + 0.02f, sable * 2.0f - 1.0f, 1.0f));
                var clip = bobLod.transform(new Vector4f(ray.x / ray.w, ray.y / ray.w, ray.z / ray.w, 1.0f));
                float expectedLodZ = clip.z / clip.w * 0.5f + 0.5f;
                f.pipeline.afterMask = () -> near(depth(f.opaqueFb(), x, y), expectedLodZ,
                        "bobbed scaled subregion uses active viewport NDC");
                f.probes.opaque = List.of(new Probe(x, y, f.lodZ(20)));
                f.render();
                viewIds[i] = ((GlTexture) stencil.get(f.pipeline)).id;
                require(glGetTextureParameteri(viewIds[i], GL_DEPTH_STENCIL_TEXTURE_MODE) == GL_STENCIL_INDEX, "integer stencil view");
                require(glGetTextureParameteri(f.pipeline.fb.getDepthTex().id, GL_DEPTH_STENCIL_TEXTURE_MODE) == GL_DEPTH_COMPONENT,
                        "view does not retarget base depth texture");
                expectStencil(f.opaqueFb(), x, y, 3);
                require(depth(f.source, x, y) == 1, "clear the last texel inside scaled rectangle");
                near(depth(f.source, x + 1, y), sable, "leave right-hand padding untouched");
                near(depth(f.source, x, y + 1), sable, "leave upper padding untouched");
            }
        }
        require(!glIsTexture(viewIds[0]) && !glIsTexture(viewIds[1]), "stencil views freed on resize and close");
        require(GlTexture.getCount() == textures, "scaled pipeline released tracked textures");
    }

    private static IrisVoxyRenderPipelineData irisData(int opaque, int translucent, int translucentDepth,
                                                       boolean skip, boolean renderToVanillaDepth) throws Exception {
        var unsafeField = Unsafe.class.getDeclaredField("theUnsafe"); unsafeField.setAccessible(true);
        var data = (IrisVoxyRenderPipelineData) ((Unsafe) unsafeField.get(null)).allocateInstance(IrisVoxyRenderPipelineData.class);
        Object[][] fields = {{"opaqueDrawTargets", new int[]{opaque}}, {"translucentDrawTargets", new int[]{translucent, translucentDepth}},
                {"shadowOptions", new ShadowOptions()}, {"worldCurvature", IrisShaderPatch.WorldCurvature.OFF},
                {"TAA", "{ return vec2(0.01, -0.02); }"}, {"useViewportDims", true}, {"renderToVanillaDepth", renderToVanillaDepth}};
        for (var pair : fields) {
            var field = IrisVoxyRenderPipelineData.class.getField((String) pair[0]); field.setAccessible(true); field.set(data, pair[1]);
        }
        data.skipShaderDepthHackFix = skip;
        return data;
    }

    private static FullscreenBlit probeShader(RenderProperties properties, String body) {
        return new FullscreenBlit(properties, "voxy:post/depth_far.frag", b -> b.addSource(ShaderType.FRAGMENT,
                "#version 450 core\nlayout(location=0) uniform float z;\n" + body));
    }

    private static int[] state() {
        int[] viewport = new int[4], modes = new int[2], scissor = new int[4];
        glGetIntegerv(GL_VIEWPORT, viewport); glGetIntegerv(GL_POLYGON_MODE, modes); glGetIntegerv(GL_SCISSOR_BOX, scissor);
        return new int[]{glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING), glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
                glGetInteger(GL_CURRENT_PROGRAM), glGetInteger(GL_VERTEX_ARRAY_BINDING), glGetInteger(GL_TEXTURE_BINDING_2D),
                glGetIntegeri(GL_SAMPLER_BINDING, 0), glGetInteger(GL_STENCIL_WRITEMASK), glGetInteger(GL_DEPTH_FUNC),
                glGetInteger(GL_CULL_FACE_MODE), glGetInteger(GL_BLEND_EQUATION_RGB), modes[0], glGetInteger(GL_PROVOKING_VERTEX),
                glIsEnabled(GL_SCISSOR_TEST) ? 1 : 0, glIsEnabled(GL_BLEND) ? 1 : 0, glIsEnabled(GL_CULL_FACE) ? 1 : 0,
                glGetBoolean(GL_DEPTH_WRITEMASK) ? 1 : 0, Arrays.hashCode(viewport), Arrays.hashCode(scissor)};
    }

    private static int texture(int format, int w, int h) {
        int texture = glCreateTextures(GL_TEXTURE_2D);
        glTextureStorage2D(texture, 1, format, w, h);
        return texture;
    }

    private static int framebuffer(int depth, int colour) {
        int fb = glCreateFramebuffers();
        glNamedFramebufferTexture(fb, GL_DEPTH_ATTACHMENT, depth, 0);
        if (colour != 0) glNamedFramebufferTexture(fb, GL_COLOR_ATTACHMENT0, colour, 0);
        else { glNamedFramebufferDrawBuffer(fb, GL_NONE); glNamedFramebufferReadBuffer(fb, GL_NONE); }
        require(glCheckNamedFramebufferStatus(fb, GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE, "source framebuffer complete");
        return fb;
    }

    private static float depth(int fb, int x, int y) {
        glBindFramebuffer(GL_READ_FRAMEBUFFER, fb);
        float[] p = new float[1]; glReadPixels(x, y, 1, 1, GL_DEPTH_COMPONENT, GL_FLOAT, p); return p[0];
    }

    private static float[] sample(int texture, int x, int y, int format, int count) {
        float[] p = new float[count]; glGetTextureSubImage(texture, 0, x, y, 0, 1, 1, 1, format, GL_FLOAT, p); return p;
    }

    private static void expectStencil(int fb, int x, int y, int value) {
        glBindFramebuffer(GL_READ_FRAMEBUFFER, fb);
        int[] p = new int[1]; glReadPixels(x, y, 1, 1, GL_STENCIL_INDEX, GL_UNSIGNED_INT, p);
        require(p[0] == value, "stencil at " + x + "," + y + " expected " + value + " but read " + p[0]);
    }

    private static Matrix4f perspective(boolean zero, boolean reverse, float near, float far) {
        return new Matrix4f().perspective(1, 1, reverse ? far : near, reverse ? near : far, zero);
    }

    private static float windowDepth(Matrix4f projection, float distance, boolean zero) {
        var v = projection.transform(new Vector4f(0, 0, -distance, 1));
        return zero ? v.z / v.w : v.z / v.w * 0.5f + 0.5f;
    }

    private static Method method(String name, Class<?>... args) {
        try {
            var method = AbstractRenderPipeline.class.getDeclaredMethod(name, args); method.setAccessible(true); return method;
        } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
    }

    private static java.lang.reflect.Field field(Class<?> type, String name) throws ReflectiveOperationException {
        var field = type.getDeclaredField(name); field.setAccessible(true); return field;
    }

    private static void error(String where) {
        int error = glGetError(); require(error == GL_NO_ERROR, where + " GL error 0x" + Integer.toHexString(error));
    }

    private static void near(float value, float expected, String label) {
        require(Math.abs(value - expected) <= 8 * D24, label + " expected " + expected + " but read " + value);
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
        assertions++;
    }
}
