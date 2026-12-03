package me.cortex.voxy.client.mixin.iris;

import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.compat.sr.FullDepth;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.IGetIrisVoxyPipelineData;
import me.cortex.voxy.client.iris.IGetVoxyPatchData;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import me.cortex.voxy.common.Logger;
import net.irisshaders.iris.gl.buffer.ShaderStorageBufferHolder;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.shaderpack.programs.ProgramSet;
import net.irisshaders.iris.uniforms.custom.CustomUniforms;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import net.irisshaders.iris.pipeline.transform.ShaderPrinter;
import net.irisshaders.iris.shaderpack.programs.ComputeSource;
import net.irisshaders.iris.shaderpack.texture.TextureStage;
import net.irisshaders.iris.gl.program.ComputeProgram;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = IrisRenderingPipeline.class, remap = false)
public class MixinIrisRenderingPipeline implements IGetVoxyPatchData, IGetIrisVoxyPipelineData {
    @Shadow @Final private CustomUniforms customUniforms;
    @Shadow private ShaderStorageBufferHolder shaderStorageBufferHolder;
    @Unique IrisShaderPatch patchData;
    @Unique
    IrisVoxyRenderPipelineData pipeline;
    @Unique private me.cortex.voxy.client.iris.VoxySamplers voxy$samplers;

    //? if neoforge {
    /*@Shadow private boolean initializedBlockIds;
    @Unique private boolean voxy$receivedBlockIds;

    @Override
    public boolean voxy$awaitingBlockIds() {
        return !this.initializedBlockIds && !this.voxy$receivedBlockIds;
    }

    @Inject(method = "beginLevelRendering", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/LevelRenderer;allChanged()V"))
    private void voxy$allowRendererRebuild(CallbackInfo ci) {
        // Iris sets initializedBlockIds after allChanged; the new mapping is already installed.
        this.voxy$receivedBlockIds = true;
    }
    *///? }

    @Override
    public me.cortex.voxy.client.iris.VoxySamplers voxy$getSamplers() {
        // Samplers are requested while Iris is still constructing its programs.
        if (this.voxy$samplers == null) this.voxy$samplers = new me.cortex.voxy.client.iris.VoxySamplers();
        return this.voxy$samplers;
    }

    @Inject(method = "destroy", at = @At("TAIL"))
    private void voxy$freeSamplers(CallbackInfo ci) {
        if (this.voxy$samplers != null) this.voxy$samplers.free();
    }

    @Inject(method = "destroy", at = @At("HEAD"))
    private void voxy$clearSrDepth(CallbackInfo ci) {
        FullDepth.clear((IrisRenderingPipeline)(Object)this);
    }

    @Redirect(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/irisshaders/iris/pipeline/transform/ShaderPrinter;resetPrintState()V"))
    private void voxy$injectPatchDataStore(ProgramSet programSet) {
        ShaderPrinter.resetPrintState();
        if (IrisUtil.SHADER_SUPPORT) {
            this.patchData = ((IGetVoxyPatchData) programSet).voxy$getPatchData();
        }
    }

    @Inject(method = "createSetupComputes", at = @At("HEAD"))
    private void voxy$injectPipeline(ComputeSource[] sources, ProgramSet programSet, TextureStage stage, CallbackInfoReturnable<ComputeProgram[]> cir) {
        if (this.patchData != null && this.pipeline == null) {
            try {
                this.pipeline = IrisVoxyRenderPipelineData.buildPipeline((IrisRenderingPipeline)(Object)this, this.patchData, this.customUniforms, this.shaderStorageBufferHolder);
            } catch (RuntimeException | LinkageError e) {
                this.pipeline = null;
                this.patchData = null;
                Logger.error("Disabled the Voxy patch for this shader pack: failed to build the voxy.json pipeline", e);
            }
        }
    }

    @Inject(method = "beginLevelRendering", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;activeTexture(I)V", shift = At.Shift.BEFORE), remap = false)
    private void voxy$injectViewportSetup(CallbackInfo ci) {
        if (this.pipeline != null && this.pipeline.thePipeline != null) {
            var shadows = this.pipeline.thePipeline.getShadows();
            if (shadows != null) shadows.publish();
        }
        var captured = IrisUtil.CAPTURED_VIEWPORT_PARAMETERS;
        IrisUtil.CAPTURED_VIEWPORT_PARAMETERS = null;
        if (captured != null) {
            var renderer = ((IGetVoxyRenderSystem) Minecraft.getInstance().levelRenderer).voxy$getRenderSystem();
            if (renderer != null) {
                var viewport = captured.apply(renderer);
                if (viewport != null && this.pipeline != null && this.pipeline.thePipeline != null
                        && this.pipeline.thePipeline.needsAccurateCurvatureShadows(viewport))
                    this.pipeline.thePipeline.prepareAccurateCurvatureShadows(viewport,
                            //? if 1.20.1 {
                            net.irisshaders.iris.shadows.ShadowRenderer.createShadowModelView(((IrisRenderingPipeline)(Object)this).getSunPathRotation(),0).last().pose());
                            //? } else {
                            // Iris 1.8 adds near/far arguments; its model-view rotation does not use either plane.
                            net.irisshaders.iris.shadows.ShadowRenderer.createShadowModelView(((IrisRenderingPipeline)(Object)this).getSunPathRotation(),0,0,0).last().pose());
                            //? }
            }
        }
    }

    @Inject(method="beginTranslucents",at=@At("HEAD"),remap=false)
    private void voxy$beaconCore(CallbackInfo ci){
        if(this.pipeline==null||this.pipeline.thePipeline==null||!this.pipeline.thePipeline.hasBeacons()
                ||!this.pipeline.thePipeline.hasPendingDeferredTranslucents())return;
        var renderer=((IGetVoxyRenderSystem)Minecraft.getInstance().levelRenderer).voxy$getRenderSystem();
        //? if 1.21.1 {
        float partial=Minecraft.getInstance().getTimer().getGameTimeDeltaPartialTick(false);
        //? } else {
        float partial=Minecraft.getInstance().getFrameTime();
        //? }
        if(renderer!=null&&renderer.getViewport()!=null)this.pipeline.thePipeline.renderBeaconsBeforeTranslucents(renderer.getViewport(),partial);
    }

    @Inject(method="beginTranslucents",at=@At(value="INVOKE",target="Lnet/irisshaders/iris/targets/RenderTargets;copyPreTranslucentDepth()V",shift=At.Shift.AFTER),remap=false)
    private void voxy$deferredTranslucents(CallbackInfo ci){
        if(this.pipeline==null||this.pipeline.thePipeline==null)return;
        var pipeline=this.pipeline.thePipeline;
        if(!pipeline.hasBeacons()&&!pipeline.hasPendingDeferredTranslucents())return;
        var renderer=((IGetVoxyRenderSystem)Minecraft.getInstance().levelRenderer).voxy$getRenderSystem();
        if(renderer!=null&&renderer.getViewport()!=null)pipeline.renderDeferredTranslucents(renderer.getViewport());
    }

    @Override
    public IrisShaderPatch voxy$getPatchData() {
        return this.patchData;
    }

    @Override
    public IrisVoxyRenderPipelineData voxy$getPipelineData() {
        return this.pipeline;
    }
}
