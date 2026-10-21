package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.core.beacon.SeenBeacons;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
public class MixinBeaconChanges {
    @Inject(method="setBlocksDirty",at=@At("TAIL"))
    private void noxy$changed(BlockPos pos,BlockState oldState,BlockState state,CallbackInfo ci){
        SeenBeacons.changed(pos,state);
    }
}
