package me.cortex.voxy.client.mixin.sodium;

import it.unimi.dsi.fastutil.longs.Long2ReferenceMap;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import net.minecraft.client.multiplayer.ClientLevel;

@Mixin(value = RenderSectionManager.class, remap = false)
public interface AccessorRenderSectionManager {
    @Accessor("sectionByPosition") Long2ReferenceMap<RenderSection> getSections();
    //? if 1.21.1 {
    @Accessor("level") ClientLevel voxy$getLevel();
    //? } else {
    @Accessor("world") ClientLevel voxy$getLevel();
    //? }
}
