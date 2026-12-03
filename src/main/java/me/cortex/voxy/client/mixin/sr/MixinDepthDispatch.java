package me.cortex.voxy.client.mixin.sr;

import me.cortex.voxy.client.compat.sr.FullDepth;
import io.homo.superresolution.common.upscale.DispatchResource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets = "io.homo.superresolution.shadercompat.IrisShaderCompatUpscaleDispatcher", remap = false)
public class MixinDepthDispatch {
    @Inject(method = "getDispatchResource", at = @At("RETURN"), cancellable = true)
    private static void voxy$srDepthDispatch(CallbackInfoReturnable<DispatchResource> cir) {
        try {
            var d = cir.getReturnValue();
            if (d == null || !FullDepth.active()) return;
            var original = d.projectionMatrix();
            var lastOriginal = d.lastProjectionMatrix();
            var modelView = d.modelViewMatrix();
            var lastModelView = d.lastModelViewMatrix();
            if (original == null || lastOriginal == null || modelView == null || lastModelView == null) return;
            var projection = FullDepth.projection(original);
            var previous = FullDepth.projection(lastOriginal);
            cir.setReturnValue(new DispatchResource(d.renderWidth(), d.renderHeight(), d.renderSize(),
                    d.screenWidth(), d.screenHeight(), d.screenSize(), d.frameCount(), d.frameTimeDelta(),
                    d.verticalFov(), d.horizontalFov(), d.cameraNear(), Float.POSITIVE_INFINITY,
                    d.jitterOffset(), d.jitterSequenceLength(), modelView, projection,
                    new org.joml.Matrix4f(projection).mul(modelView), d.viewMatrix(),
                    lastModelView, previous, new org.joml.Matrix4f(previous).mul(lastModelView),
                    d.lastViewMatrix(), d.preExposure(), d.resources()));
        } catch (RuntimeException | LinkageError e) {
            FullDepth.disableAfterFailure(e);
        }
    }
}
