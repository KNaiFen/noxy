package me.cortex.voxy.client.mixin.iris;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.cortex.voxy.client.compat.sr.FullDepth;
import me.cortex.voxy.client.core.util.IrisUtil;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import net.minecraft.client.Minecraft;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;

@Mixin(value = Iris.class, remap = false)
public class MixinIris {
    @Inject(method = "destroyEverything", at = @At("HEAD"))
    private static void voxy$releaseRenderer(CallbackInfo ci) {
        var renderer = Minecraft.getInstance().levelRenderer;
        if (renderer != null) ((IGetVoxyRenderSystem) renderer).voxy$shutdownRenderer();
    }

    @Inject(method = "reload", at = @At("RETURN"))
    private static void voxy$recreateRenderer(CallbackInfo ci) {
        var mc = Minecraft.getInstance();
        if (mc.level != null) {
            //? if neoforge {
            /*if (IrisUtil.awaitingBlockIds()) return;
            *///? }
            var renderer = (IGetVoxyRenderSystem) mc.levelRenderer;
            if (renderer.voxy$getRenderSystem() == null) renderer.voxy$createRenderer();
        }
    }

    @WrapOperation(method = "createPipeline", at = @At(value = "NEW", target = "(Lnet/irisshaders/iris/shaderpack/programs/ProgramSet;)Lnet/irisshaders/iris/pipeline/IrisRenderingPipeline;"))
    private static IrisRenderingPipeline voxy$trackSrDepth(ProgramSet programs, Operation<IrisRenderingPipeline> original) {
        return FullDepth.trackCompilation(() -> original.call(programs));
    }
}
