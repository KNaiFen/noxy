package me.cortex.voxy.client.mixin;

import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.client.compat.sr.FullDepth;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class ClientVoxyMixinPlugin implements IMixinConfigPlugin {
    private static boolean valkyrienSkiesInstalled;
    private static boolean nvidiumInstalled;
    private static boolean irisInstalled;

    @Override
    public void onLoad(String mixinPackage) {
        valkyrienSkiesInstalled = VoxyCommon.getPlatformUtil().isModLoaded("valkyrienskies");
        nvidiumInstalled = VoxyCommon.getPlatformUtil().isModLoaded("nvidium");
        irisInstalled = VoxyCommon.getPlatformUtil().isModLoaded("iris") || VoxyCommon.getPlatformUtil().isModLoaded("oculus");
        if (VoxyCommon.getPlatformUtil().isModLoaded("voxy_shadows")) {
            throw new IllegalStateException("Noxy includes LOD shadows. Remove the standalone Voxy Shadows mod to avoid duplicate rendering hooks.");
        }
        if (VoxyCommon.getPlatformUtil().isModLoaded("voxy_sr")) {
            throw new IllegalStateException("Noxy includes Voxy SR depth and shader reload support. Remove the standalone Voxy SR mod to avoid duplicate depth and rendering hooks.");
        }
        if (irisInstalled) FullDepth.initialize();
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (mixinClassName.startsWith("me.cortex.voxy.client.mixin.sr.")) return irisInstalled && FullDepth.available();
        if (mixinClassName.startsWith("me.cortex.voxy.client.mixin.nvidium.")) return nvidiumInstalled;
        return !mixinClassName.startsWith("me.cortex.voxy.client.mixin.iris.") || irisInstalled;
    }

    @Override public List<String> getMixins() {
        List<String> mixins = new ArrayList<>();
        //? if forge {
        if (VoxyCommon.getPlatformUtil().isModLoaded("sereneseasons")) {
            mixins.add("sereneseasons.MixinSeasonHandlerClient");
        }
        //? }
        if (valkyrienSkiesInstalled && !nvidiumInstalled) {
            mixins.add("sodium.MixinSodiumWorldRendererVS");
        } else {
            mixins.add("sodium.MixinDefaultChunkRenderer");
        }

        return mixins;
    }

    @Override
    public String getRefMapperConfig() { return null; }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
