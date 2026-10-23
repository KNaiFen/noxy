package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.NormalRenderPipeline;
import me.cortex.voxy.client.core.beacon.SeenBeacons;
import me.cortex.voxy.client.core.util.IrisUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public class MixinBeaconFrame {
    @Inject(method="renderLevel",at=@At("HEAD"))
    private void begin(CallbackInfo ci){SeenBeacons.begin(Minecraft.getInstance().level);}
    @Inject(method="renderLevel",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;endBatch(Lnet/minecraft/client/renderer/RenderType;)V",ordinal=23,shift=At.Shift.AFTER))
    private void late(CallbackInfo ci){
        if(IrisUtil.irisShaderPackEnabled()||Minecraft.useShaderTransparency())return;
        var system=((IGetVoxyRenderSystem)this).voxy$getRenderSystem();
        //? if 1.21.1 {
        float partial=Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false);
        //? } else {
        float partial=Minecraft.getInstance().getFrameTime();
        //? }
        if(system!=null&&system.getViewport()!=null&&system.getPipeline() instanceof NormalRenderPipeline normal&&normal.hasBeacons())normal.renderBeaconsAfterBlockEntities(system.getViewport(),partial);
    }
}
