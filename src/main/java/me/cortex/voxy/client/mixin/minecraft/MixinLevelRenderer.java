package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.VoxyClientInstance;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.beacon.SeenBeacons;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.remote.RemoteLodHooks;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public abstract class MixinLevelRenderer implements IGetVoxyRenderSystem {
    @Shadow private @Nullable ClientLevel level;
    @Unique private VoxyRenderSystem renderer;
    @Unique private boolean voxy$creatingRenderer;

    @Override
    public VoxyRenderSystem voxy$getRenderSystem() {
        return this.renderer;
    }

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void voxy$beginLevelFrame(CallbackInfo ci) {
        if (this.renderer != null) this.renderer.beginLevelFrame();
    }

    @Inject(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/DimensionSpecialEffects;constantAmbientLight()Z", ordinal = 0, shift = At.Shift.AFTER))
    private void voxy$renderDeferredOpaque(CallbackInfo ci) {
        if (this.renderer != null) this.renderer.renderDeferredOpaque();
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void voxy$endLevelFrame(CallbackInfo ci) {
        if (this.renderer != null) this.renderer.endLevelFrame();
    }

    @Inject(method = "allChanged()V", at = @At("RETURN"), order = 900)//We want to inject before sodium
    private void voxy$reloadVoxyRenderer(CallbackInfo ci) {
        if (this.renderer != null && me.cortex.voxy.client.compat.SeasonalSnow.isSeasonRefresh()
                && me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.incrementalSeasonUpdates) {
            this.renderer.refreshSeason();
            return;
        }
        long start = System.nanoTime();
        if (me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.rebuildDiagnostics) {
            Logger.info("Noxy full renderer refresh: " + StackWalker.getInstance().walk(frames -> frames.limit(8).toList()));
        }
        this.voxy$shutdownRenderer();
        if (this.level != null) {
            this.voxy$createRenderer();
        }
        if (me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.rebuildDiagnostics) {
            Logger.info("Noxy full renderer refresh completed in " + (System.nanoTime() - start) / 1_000_000.0 + " ms");
        }
    }

    @Inject(method = "setLevel", at = @At("HEAD"))
    private void voxy$captureSetWorld(ClientLevel world, CallbackInfo ci) {
        SeenBeacons.world(world);
        if (this.level != world) {
            this.voxy$shutdownRenderer();
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void voxy$injectClose(CallbackInfo ci) {
        SeenBeacons.world(null);
        this.voxy$shutdownRenderer();
    }

    @Override
    public void voxy$shutdownRenderer() {
        var old = this.renderer;
        if (old != null) {
            this.renderer = null;
            old.shutdown();
        }
    }

    @Override
    public void voxy$createRenderer() {
        if (this.voxy$creatingRenderer) return;
        if (this.renderer != null) throw new IllegalStateException("Cannot have multiple renderers");
        //? if neoforge {
        /*if (IrisUtil.awaitingBlockIds()) return;
        *///? }
        if (!VoxyConfig.CONFIG.enabled) {
            Logger.info("Not creating renderer due to disabled");
            return;
        }
        if (!VoxyConfig.CONFIG.isRenderingEnabled()) {
            Logger.info("Not creating renderer due to disabled rendering");
            return;
        }
        if (this.level == null) {
            Logger.error("Not creating renderer due to null world");
            return;
        }
        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        if (instance == null) {
            if (!RemoteLodHooks.isStorageReady()) return; // The remote greeting will start the renderer.
            Logger.error("Not creating renderer due to null instance");
            return;
        }
        WorldEngine world = WorldIdentifier.ofEngine(this.level);
        if (world == null) {
            Logger.error("Null world selected");
            return;
        }
        Throwable failure = null;
        this.voxy$creatingRenderer = true;
        try {
            this.renderer = new VoxyRenderSystem(world, instance.getServiceManager());
        } catch (RuntimeException | LinkageError e) {
            if (!IrisUtil.irisShaderPackEnabled()) throw e;
            Logger.error("Noxy renderer initialization failed; disabling Iris shaders after rollback", e);
            failure = e;
        } finally {
            this.voxy$creatingRenderer = false;
        }
        if (failure != null) {
            if (!IrisUtil.disableIrisShaders()) {
                if (failure instanceof RuntimeException e) throw e;
                throw (LinkageError) failure;
            }
            return;
        }
        instance.updateDedicatedThreads();
    }
}
