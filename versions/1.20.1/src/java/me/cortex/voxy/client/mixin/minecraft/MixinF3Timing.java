package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.RenderStatistics;
import me.cortex.voxy.client.core.util.GPUTiming;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public abstract class MixinF3Timing {
    // Forge only renders its debug overlay while F3 is open.
    @Inject(method = "render", at = @At("HEAD"))
    private void voxy$syncDebugTiming(float partialTick, long finishTimeNano, boolean renderLevel, CallbackInfo ci) {
        boolean enabled = Minecraft.getInstance().options.renderDebug;
        GPUTiming.INSTANCE.setEnabled(enabled);
        RenderStatistics.enabled = enabled;
    }
}
