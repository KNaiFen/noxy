package me.cortex.voxy.client.core.util;

import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.iris.IGetIrisVoxyPipelineData;
import net.caffeinemc.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.api.v0.IrisApi;
import net.irisshaders.iris.gl.IrisRenderSystem;
import net.irisshaders.iris.gl.sampler.SamplerLimits;
import net.irisshaders.iris.shadows.ShadowRenderer;

import java.io.IOException;

public class IrisUtil {
    public record CapturedViewportParameters(ChunkRenderMatrices matrices, double x, double y, double z) {
        public Viewport<?> apply(VoxyRenderSystem vrs) {
            return vrs.setupViewport(this.matrices.projection(), this.matrices.modelView(), this.x, this.y, this.z);
        }
    }

    public static CapturedViewportParameters CAPTURED_VIEWPORT_PARAMETERS;

    public static final boolean IRIS_INSTALLED = VoxyCommon.getPlatformUtil() != null
            && (VoxyCommon.getPlatformUtil().isModLoaded("iris") || VoxyCommon.getPlatformUtil().isModLoaded("oculus"));
    public static final boolean SHADER_SUPPORT = true;//System.getProperty("voxy.enableExperimentalIrisPipeline", "false").equalsIgnoreCase("true");
    private static boolean disablingIrisShaders;


    private static boolean irisShadowActive0() {
        return ShadowRenderer.ACTIVE;
    }

    public static boolean irisShadowActive() {
        return IRIS_INSTALLED && irisShadowActive0();
    }

    public static void syncSamplerCache(int[] samplers, int count) {
        if (IRIS_INSTALLED) syncSamplerCache0(samplers, count);
    }
    public static void reload() {
        if (IRIS_INSTALLED) reload0();
    }

    private static void reload0() {
        try {
            if (IrisApi.getInstance().isShaderPackInUse()||IrisApi.getInstance().getConfig().areShadersEnabled()) {//Only reload if there is a shaderpack
                Iris.reload();
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static void syncSamplerCache0(int[] samplers, int count) {
        int limit = Math.min(count, SamplerLimits.get().getMaxTextureUnits());
        for (int i = 0; i < limit; i++) {
            // The guard already wrote raw GL, including when Iris would report a cache hit.
            IrisRenderSystem.bindSamplerToUnit(i, samplers[i]);
        }
    }

    private static boolean irisShaderPackEnabled0() {
        return Iris.getCurrentPack().isPresent();
    }

    public static boolean irisShaderPackEnabled() {
        return IRIS_INSTALLED && irisShaderPackEnabled0();
    }
    public static boolean awaitingBlockIds() {
        return IRIS_INSTALLED && awaitingBlockIds0();
    }
    private static boolean awaitingBlockIds0() {
        return Iris.getPipelineManager().getPipelineNullable() instanceof IGetIrisVoxyPipelineData data
                && data.voxy$awaitingBlockIds();
    }
    private static boolean irisShadersEnabledInConfig0() {
        return !Iris.getCurrentPack().isEmpty();
    }
    public static boolean irisShadersEnabledInConfig() {
        return IRIS_INSTALLED && irisShadersEnabledInConfig0();
    }
    public static boolean disableIrisShaders() {
        if (!IRIS_INSTALLED || disablingIrisShaders) return false;
        disablingIrisShaders = true;
        try {
            disableIrisShaders0();
            return true;
        } finally {
            disablingIrisShaders = false;
        }
    }
    private static void disableIrisShaders0() {
        IrisApi.getInstance().getConfig().setShadersEnabledAndApply(false);//Disable shaders
    }
}
