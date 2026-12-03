package me.cortex.voxy.client.mixin.sr;

import me.cortex.voxy.client.compat.sr.FullDepth;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import net.irisshaders.iris.gl.program.Program;
import net.irisshaders.iris.gl.program.ProgramBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import static org.lwjgl.opengl.GL41C.*;

@Mixin(value = ProgramBuilder.class, remap = false)
public class MixinDepthUniform {
    @Inject(method = "build", at = @At("RETURN"))
    private void voxy$registerSrDepth(CallbackInfoReturnable<Program> cir) {
        try {
            if (!FullDepth.available() || !NoxyRenderConfig.CONFIG.fullDistanceDepth) return;
            var result = cir.getReturnValue();
            if (result == null) return;
            int program = result.getProgramId();
            int location = glGetUniformLocation(program, "vxSrDepthNear");
            if (location >= 0) {
                glProgramUniform1f(program, location, FullDepth.near());
                FullDepth.adopt();
            }
        } catch (RuntimeException | LinkageError e) {
            FullDepth.disableAfterFailure(e);
        }
    }
}
