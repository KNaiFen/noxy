package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.core.beacon.SeenBeacons;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.util.function.Consumer;

@Mixin(ClientChunkCache.class)
public class MixinBeaconChunk {
    @Inject(method="drop",at=@At("HEAD"))
    //? if 1.21.1 {
    private void noxy$unload(ChunkPos pos,CallbackInfo ci){SeenBeacons.unload(pos.x,pos.z);}
    //? } else {
    private void noxy$unload(int x,int z,CallbackInfo ci){SeenBeacons.unload(x,z);}
    //? }
    @Inject(method="replaceWithPacketData",at=@At("RETURN"))
    private void noxy$completeChunk(int x,int z,FriendlyByteBuf data,CompoundTag heightmaps,Consumer<ClientboundLevelChunkPacketData.BlockEntityTagOutput> consumer,CallbackInfoReturnable<LevelChunk> ci) {
        if(ci.getReturnValue()!=null)SeenBeacons.loaded(ci.getReturnValue());
    }
}
