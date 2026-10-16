package me.cortex.voxy.client.mixin.sereneseasons;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import me.cortex.voxy.client.compat.SeasonalSnow;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Only the SS sub-season tick has permission to retain Noxy's renderer. */
@Pseudo
@Mixin(targets = "sereneseasons.season.SeasonHandlerClient", remap = false)
public class MixinSeasonHandlerClient {
    @WrapOperation(method = "onClientTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;allChanged()V", remap = true), remap = false)
    private static void noxy$seasonRefresh(LevelRenderer renderer, Operation<Void> original) {
        SeasonalSnow.runSeasonRefresh(() -> original.call(renderer));
    }
}
