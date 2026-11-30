package me.cortex.voxy.common.platform;

import net.minecraftforge.fml.loading.FMLLoader;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.fml.loading.LoadingModList;
import net.minecraftforge.fml.loading.moddiscovery.ModFileInfo;
import net.minecraftforge.api.distmarker.Dist;

import java.nio.file.Path;

public class PlatformUtilImpl implements PlatformUtil {
    @Override
    public boolean isModLoaded(String modId) {
        LoadingModList lm = LoadingModList.get();
        if (lm == null) return false;
        return lm.getModFileById(modId) != null;
    }

    @Override
    public Path getModRootPath(String modId) {
        LoadingModList lm = LoadingModList.get();
        if (lm == null) return null;
        ModFileInfo info = lm.getModFileById(modId);
        if (info == null) return null;

        return info.getFile().getSecureJar().getRootPath();
    }

    @Override
    public String getModVersion(String modId) {
        LoadingModList lm = LoadingModList.get();
        if (lm == null) return null;
        ModFileInfo info = lm.getModFileById(modId);
        if (info == null) return null;

        return info.versionString();
    }

    @Override
    public Path getConfigDir() {
        return FMLPaths.CONFIGDIR.get();
    }

    @Override
    public boolean isDedicatedServer() {
        return FMLLoader.getDist() == Dist.DEDICATED_SERVER;
    }
}