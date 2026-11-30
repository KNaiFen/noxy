package me.cortex.voxy.client.core.model;

import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColor;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.client.model.data.ModelData;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.List;

public final class ModelAccess {
    public static BlockColor colourProvider(Block block) {
        return Minecraft.getInstance().getBlockColors().blockColors.get(ForgeRegistries.BLOCKS.getDelegateOrThrow(block));
    }

    public static Iterable<RenderType> layers(BakedModel model, BlockState state, RandomSource random) {
        return model.getRenderTypes(state, random, ModelData.EMPTY);
    }

    public static List<BakedQuad> quads(BakedModel model, BlockState state, Direction face, RandomSource random, RenderType layer) {
        return model.getQuads(state, face, random, ModelData.EMPTY, layer);
    }
}
