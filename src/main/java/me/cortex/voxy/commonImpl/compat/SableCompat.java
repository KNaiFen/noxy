package me.cortex.voxy.commonImpl.compat;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;

/** Optional detection of the plots stored in a level's chunk coordinate space. */
public final class SableCompat {
    private record PlotAccess(MethodHandle getContainer, MethodHandle inBounds, MethodHandle loaded, boolean count) {
        private static final PlotAccess INSTANCE = load();

        private static PlotAccess load() {
            var platform = VoxyCommon.getPlatformUtil();
            if (platform == null || !platform.isModLoaded("sable")) return null;
            try {
                var type = Class.forName("dev.ryanhcode.sable.api.sublevel.SubLevelContainer", false, SableCompat.class.getClassLoader());
                var lookup = MethodHandles.publicLookup();
                var get = lookup.findStatic(type, "getContainer", MethodType.methodType(type, Level.class))
                        .asType(MethodType.methodType(Object.class, Level.class));
                var bounds = lookup.findVirtual(type, "inBounds", MethodType.methodType(boolean.class, int.class, int.class))
                        .asType(MethodType.methodType(boolean.class, Object.class, int.class, int.class));
                MethodHandle loaded = null;
                boolean count = false;
                try {
                    try {
                        loaded = lookup.findVirtual(type, "getLoadedCount", MethodType.methodType(int.class))
                                .asType(MethodType.methodType(int.class, Object.class));
                        count = true;
                    } catch (NoSuchMethodException noCount) {
                        loaded = lookup.findVirtual(type, "getAllSubLevels", MethodType.methodType(List.class))
                                .asType(MethodType.methodType(List.class, Object.class));
                    }
                } catch (ReflectiveOperationException | LinkageError e) {
                    Logger.warn("Sable depth compatibility disabled: incompatible SubLevelContainer API", e);
                }
                return new PlotAccess(get, bounds, loaded, count);
            } catch (ReflectiveOperationException | LinkageError e) {
                Logger.warn("Sable Plot detection disabled: incompatible SubLevelContainer API", e);
                return null;
            }
        }
    }

    public static boolean hasLoadedSubLevels(Level level) {
        if (level == null) return false;
        var access = PlotAccess.INSTANCE;
        if (access == null || access.loaded == null) return false;
        try {
            Object container = access.getContainer.invokeExact(level);
            return container != null && (access.count ? (int) access.loaded.invokeExact(container) > 0
                    : !((List<?>) access.loaded.invokeExact(container)).isEmpty());
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new AssertionError("Sable SubLevelContainer API threw a checked exception", e);
        }
    }

    public static boolean isPlotChunk(LevelChunk chunk) {
        return PlotAccess.INSTANCE != null && isPlotChunk(chunk.getLevel(), chunk.getPos().x, chunk.getPos().z);
    }

    public static boolean isPlotChunk(Level level, int x, int z) {
        if (level == null) return false;
        var access = PlotAccess.INSTANCE;
        if (access == null) return false;
        try {
            Object container = access.getContainer.invokeExact(level);
            return container != null && (boolean) access.inBounds.invokeExact(container, x, z);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new AssertionError("Sable Plot API threw a checked exception", e);
        }
    }
}
