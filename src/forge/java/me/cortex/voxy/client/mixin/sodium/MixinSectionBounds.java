package me.cortex.voxy.client.mixin.sodium;

import me.cortex.voxy.client.core.rendering.ISectionBounds;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildContext;
import me.jellysquid.mods.sodium.client.render.chunk.compile.ChunkBuildOutput;
import me.jellysquid.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask;
import me.jellysquid.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import me.jellysquid.mods.sodium.client.util.task.CancellationToken;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.client.renderer.chunk.VisibilitySet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

public final class MixinSectionBounds {
    @Mixin(VisGraph.class)
    public interface Graph {
        @Accessor("empty") int voxy$emptyBlocks();
    }

    @Mixin(value=ChunkBuilderMeshingTask.class,remap=false)
    public static class Task {
        @Unique private boolean voxy$fullyOpaque;
        @Redirect(method="execute(Lme/jellysquid/mods/sodium/client/render/chunk/compile/ChunkBuildContext;Lme/jellysquid/mods/sodium/client/util/task/CancellationToken;)Lme/jellysquid/mods/sodium/client/render/chunk/compile/ChunkBuildOutput;",
                at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/chunk/VisGraph;resolve()Lnet/minecraft/client/renderer/chunk/VisibilitySet;",remap=true))
        private VisibilitySet voxy$captureBounds(VisGraph graph) {
            this.voxy$fullyOpaque=((Graph)(Object)graph).voxy$emptyBlocks()==0;
            return graph.resolve();
        }
        @Inject(method="execute(Lme/jellysquid/mods/sodium/client/render/chunk/compile/ChunkBuildContext;Lme/jellysquid/mods/sodium/client/util/task/CancellationToken;)Lme/jellysquid/mods/sodium/client/render/chunk/compile/ChunkBuildOutput;",at=@At("RETURN"))
        private void voxy$publishBounds(ChunkBuildContext context,CancellationToken token,CallbackInfoReturnable<ChunkBuildOutput> ci) {
            var output=ci.getReturnValue();
            if(output!=null)((ISectionBounds)(Object)output.info).voxy$setFullyOpaque(this.voxy$fullyOpaque);
        }
    }

    @Mixin(value=BuiltSectionInfo.class,remap=false)
    public static class Info implements ISectionBounds {
        @Unique private boolean voxy$fullyOpaque;
        public boolean voxy$isFullyOpaque(){return this.voxy$fullyOpaque;}
        public void voxy$setFullyOpaque(boolean opaque){this.voxy$fullyOpaque=opaque;}
    }

    @Mixin(value=RenderSection.class,remap=false)
    public static class Section implements ISectionBounds {
        @Unique private boolean voxy$fullyOpaque;
        public boolean voxy$isFullyOpaque(){return this.voxy$fullyOpaque;}
        public void voxy$setFullyOpaque(boolean opaque){this.voxy$fullyOpaque=opaque;}
        @Inject(method="setInfo",at=@At("TAIL"))
        private void voxy$acceptBounds(BuiltSectionInfo info,CallbackInfo ci) {
            this.voxy$fullyOpaque=info!=null&&((ISectionBounds)(Object)info).voxy$isFullyOpaque();
        }
    }
}
