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
        if (!FullDepth.active()) return;
        var d = cir.getReturnValue();
        var projection = FullDepth.projection(d.projectionMatrix());
        var previous = FullDepth.projection(d.lastProjectionMatrix());
        cir.setReturnValue(new DispatchResource(d.renderWidth(), d.renderHeight(), d.renderSize(),
                d.screenWidth(), d.screenHeight(), d.screenSize(), d.frameCount(), d.frameTimeDelta(),
                d.verticalFov(), d.horizontalFov(), d.cameraNear(), Float.POSITIVE_INFINITY,
                d.jitterOffset(), d.jitterSequenceLength(), d.modelViewMatrix(), projection,
                new org.joml.Matrix4f(projection).mul(d.modelViewMatrix()), d.viewMatrix(),
                d.lastModelViewMatrix(), previous, new org.joml.Matrix4f(previous).mul(d.lastModelViewMatrix()),
                d.lastViewMatrix(), d.preExposure(), d.resources()));
    }
}
