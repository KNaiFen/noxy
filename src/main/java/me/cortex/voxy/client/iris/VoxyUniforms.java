package me.cortex.voxy.client.iris;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.rendering.shadow.LodShadowRenderer;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.uniforms.CameraUniforms;
import org.joml.Vector2f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import net.irisshaders.iris.gl.uniform.UniformHolder;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.util.function.Supplier;

import static net.irisshaders.iris.gl.uniform.UniformUpdateFrequency.PER_FRAME;

public class VoxyUniforms {
    private static final Vector4f NO_CURVATURE=new Vector4f();
    private static final Vector3f ZERO_VECTOR3=new Vector3f();

    public static Matrix4f getViewProjection() {//This is 1 frame late ;-; cries, since the update occurs _before_ the voxy render pipeline
        var getVrs = (IGetVoxyRenderSystem) Minecraft.getInstance().levelRenderer;
        if (getVrs == null || getVrs.voxy$getRenderSystem() == null) {
            return new Matrix4f();
        }
        var viewport = getVrs.voxy$getRenderSystem().getViewport();
        return viewport == null ? new Matrix4f() : new Matrix4f(viewport.MVP);
    }

    public static Matrix4f getModelView() {//This is 1 frame late ;-; cries, since the update occurs _before_ the voxy render pipeline
        var getVrs = (IGetVoxyRenderSystem) Minecraft.getInstance().levelRenderer;
        if (getVrs == null || getVrs.voxy$getRenderSystem() == null) {
            return new Matrix4f();
        }
        var viewport = getVrs.voxy$getRenderSystem().getViewport();
        return viewport == null ? new Matrix4f() : new Matrix4f(viewport.modelView);
    }

    public static Matrix4f getProjection() {//This is 1 frame late ;-; cries, since the update occurs _before_ the voxy render pipeline
        var getVrs = (IGetVoxyRenderSystem) Minecraft.getInstance().levelRenderer;
        if (getVrs == null || getVrs.voxy$getRenderSystem() == null) {
            return new Matrix4f();
        }
        var viewport = getVrs.voxy$getRenderSystem().getViewport();
        return viewport == null || viewport.projection == null ? new Matrix4f() : new Matrix4f(viewport.projection);
    }

    public static void addUniforms(UniformHolder uniforms) {
        uniforms.uniform4f(PER_FRAME,"vx_lod_shadow_curvature",()->{
            var pipeline=Iris.getPipelineManager().getPipelineNullable();
            if(!(pipeline instanceof IGetIrisVoxyPipelineData provider))return NO_CURVATURE;
            var data=provider.voxy$getPipelineData();
            return data==null?NO_CURVATURE:data.worldCurvatureUniform;
        }).uniform3f(PER_FRAME,"vx_lod_shadow_curvature_center",()->{
            var pipeline=Iris.getPipelineManager().getPipelineNullable();
            if(!(pipeline instanceof IGetIrisVoxyPipelineData provider))return ZERO_VECTOR3;
            var data=provider.voxy$getPipelineData();
            if(data==null||data.worldCurvatureUniform.z==0)return ZERO_VECTOR3;
            var shadow=currentShadows();return shadow==null?ZERO_VECTOR3:shadow.getCurvatureCenterFromCamera();
        });
        uniforms.uniform2f(PER_FRAME, "vx_lod_shadow_voxel_sizes", () -> {
            var shadow = currentShadows();
            return shadow == null ? new Vector2f(16, 4) : shadow.getVoxelSizes();
        }).uniform1i(PER_FRAME, "vx_lod_shadow_generation", () -> {
            var shadow = currentShadows();
            return shadow == null ? 0 : shadow.getGeneration();
        }).uniform1b(PER_FRAME, "vx_lod_history_valid", () -> {
            var shadow = currentShadows();
            return shadow != null && shadow.isHistoryValid();
        }).uniformMatrix(PER_FRAME, "vx_lod_previous_clip_from_scene", () -> {
            var shadow = currentShadows();
            return shadow == null ? new Matrix4f() : shadow.getPreviousClipFromScene();
        }).uniformMatrix(PER_FRAME, "vx_lod_previous_scene_from_clip", () -> {
            var shadow = currentShadows();
            return shadow == null ? new Matrix4f() : shadow.getPreviousClipFromScene().invert();
        }).uniformMatrix(PER_FRAME, "vx_lod_scene_from_clip", () -> {
            var system = ((IGetVoxyRenderSystem) Minecraft.getInstance().levelRenderer).voxy$getRenderSystem();
            if (system == null) return new Matrix4f(); // Shader setup before world rendering.
            var viewport = system.getViewport();
            if (viewport == null) return new Matrix4f(); // Iris shadow pass has no Voxy viewport.
            var camera = CameraUniforms.getUnshiftedCameraPosition();
            return new Matrix4f().translation((float)(viewport.cameraX-camera.x),
                    (float)(viewport.cameraY-camera.y), (float)(viewport.cameraZ-camera.z))
                    .mul(new Matrix4f(viewport.MVP).invert());
        });
        for (int i = 0; i < 2; i++) {
            final int cascade = i;
            String prefix = i == 0 ? "vx_lod_shadow" : "vx_lod_shadow_near";
            uniforms.uniformMatrix(PER_FRAME, prefix + "_matrix", () -> {
                var shadow = currentShadows();
                return shadow == null ? new Matrix4f() : shadow.getMatrix(cascade);
            }).uniform3f(PER_FRAME, prefix + "_params", () -> {
                var shadow = currentShadows();
                return shadow == null ? new Vector3f() : shadow.getParameters(cascade);
            }).uniform4f(PER_FRAME, prefix + "_bands", () -> {
                var shadow = currentShadows();
                return shadow == null ? new Vector4f() : shadow.getBands(cascade);
            });
        }
        uniforms
                .uniform1i(PER_FRAME, "vxRenderDistance", ()->Math.round(VoxyConfig.CONFIG.sectionRenderDistance*32))//In chunks
                .uniformMatrix(PER_FRAME, "vxViewProj", VoxyUniforms::getViewProjection)
                .uniformMatrix(PER_FRAME, "vxViewProjInv", new Inverted(VoxyUniforms::getViewProjection))
                .uniformMatrix(PER_FRAME, "vxViewProjPrev", new PreviousMat(VoxyUniforms::getViewProjection))
                .uniformMatrix(PER_FRAME, "vxModelView", VoxyUniforms::getModelView)
                .uniformMatrix(PER_FRAME, "vxModelViewInv", new Inverted(VoxyUniforms::getModelView))
                .uniformMatrix(PER_FRAME, "vxModelViewPrev", new PreviousMat(VoxyUniforms::getModelView))
                .uniformMatrix(PER_FRAME, "vxProj", VoxyUniforms::getProjection)
                .uniformMatrix(PER_FRAME, "vxProjInv", new Inverted(VoxyUniforms::getProjection))
                .uniformMatrix(PER_FRAME, "vxProjPrev", new PreviousMat(VoxyUniforms::getProjection));

        /*
        if (IrisShaderPatch.IMPERSONATE_DISTANT_HORIZONS) {
            uniforms
                    .uniform1f(PER_FRAME, "dhNearPlane", ()->16)//Presently hardcoded in voxy
                    .uniform1f(PER_FRAME, "dhFarPlane", ()->16*3000)//Presently hardcoded in voxy

                    .uniform1i(PER_FRAME, "dhRenderDistance", ()->Math.round(VoxyConfig.CONFIG.sectionRenderDistance*32*16))//In blocks
                    .uniformMatrix(PER_FRAME, "dhProjection", VoxyUniforms::getProjection)
                    .uniformMatrix(PER_FRAME, "dhProjectionInverse", new Inverted(VoxyUniforms::getProjection))
                    .uniformMatrix(PER_FRAME, "dhPreviousProjection", new PreviousMat(VoxyUniforms::getProjection));
        }*/
    }




    private static LodShadowRenderer currentShadows() {
        var pipeline = Iris.getPipelineManager().getPipelineNullable();
        if (!(pipeline instanceof IGetIrisVoxyPipelineData provider)) return null;
        var data = provider.voxy$getPipelineData();
        return data == null || data.thePipeline == null ? null : data.thePipeline.getShadows();
    }

    //? if 1.20.1 {
    private record Inverted(Supplier<Matrix4f> parent) implements Supplier<Matrix4f> {
        private Inverted(Supplier<Matrix4f> parent) {
            this.parent = parent;
        }

        public Matrix4f get() {
            Matrix4f copy = new Matrix4f(this.parent.get());
            copy.invert();
            return copy;
        }

        public Supplier<Matrix4f> parent() {
            return this.parent;
        }
    }

    private static class PreviousMat implements Supplier<Matrix4f> {
        private final Supplier<Matrix4f> parent;
        private Matrix4f previous;

        PreviousMat(Supplier<Matrix4f> parent) {
            this.parent = parent;
            this.previous = new Matrix4f();
        }

        public Matrix4f get() {
            Matrix4f previous = this.previous;
            this.previous = new Matrix4f(this.parent.get());
            return previous;
        }
    }
    //?} else {
        private record Inverted(Supplier<Matrix4fc> parent) implements Supplier<Matrix4fc> {
        private Inverted(Supplier<Matrix4fc> parent) {
            this.parent = parent;
        }

        public Matrix4fc get() {
            Matrix4f copy = new Matrix4f(this.parent.get());
            copy.invert();
            return copy;
        }

        public Supplier<Matrix4fc> parent() {
            return this.parent;
        }
    }

    private static class PreviousMat implements Supplier<Matrix4fc> {
        private final Supplier<Matrix4fc> parent;
        private Matrix4f previous;

        PreviousMat(Supplier<Matrix4fc> parent) {
            this.parent = parent;
            this.previous = new Matrix4f();
        }

        public Matrix4fc get() {
            Matrix4f previous = this.previous;
            this.previous = new Matrix4f(this.parent.get());
            return previous;
        }
    }
    //?}
}
