package me.cortex.voxy.client.mixin.iris;

import me.cortex.voxy.client.iris.ShaderLoadError;
import me.cortex.voxy.common.Logger;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.shaderpack.ShaderPack;
import net.irisshaders.iris.shaderpack.materialmap.NamespacedId;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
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
            var renderer = (IGetVoxyRenderSystem) mc.levelRenderer;
            if (renderer.voxy$getRenderSystem() == null) renderer.voxy$createRenderer();
        }
    }

    @Redirect(method = "createPipeline", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/shaderpack/ShaderPack;getProgramSet(Lnet/irisshaders/iris/shaderpack/materialmap/NamespacedId;)Lnet/irisshaders/iris/shaderpack/programs/ProgramSet;"))
    private static ProgramSet voxy$redirectProgramSet(ShaderPack shaderPack, NamespacedId dim) {
        try {
            return shaderPack.getProgramSet(dim);
        } catch (ShaderLoadError e) {
            Logger.error(e);
            return null;
        }
    }
}
