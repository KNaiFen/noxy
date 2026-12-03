package me.cortex.voxy.client.mixin.sr;

import me.cortex.voxy.client.compat.sr.FullDepth;
import io.homo.superresolution.common.workmode.SRWorkModeState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets = "io.homo.superresolution.shadercompat.ShaderCompatSRWorkModeProvider", remap = false)
public class MixinDepthState {
    @Inject(method = "getState", at = @At("RETURN"))
    private void voxy$srDepthState(CallbackInfoReturnable<SRWorkModeState> cir) {
        try {
            var state = cir.getReturnValue();
            if (state == null || !FullDepth.active()) return;
            var description = state.initializationDescription();
            if (description != null) description.setDepthInverted(true);
        } catch (RuntimeException | LinkageError e) {
            FullDepth.disableAfterFailure(e);
        }
    }
}
