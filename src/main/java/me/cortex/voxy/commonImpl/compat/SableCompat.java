package me.cortex.voxy.commonImpl.compat;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Optional detection of the plots stored in a level's chunk coordinate space. */
public final class SableCompat {
    private static final AtomicBoolean PLOT_DISABLED = new AtomicBoolean();
    private static final AtomicBoolean DEPTH_DISABLED = new AtomicBoolean();

    private static final class Container {
        private static final Class<?> TYPE;
        private static final MethodHandle GET;
        private static final Throwable FAILURE;
        static {
            Class<?> type = null;
            MethodHandle get = null;
            Throwable failure = null;
            try {
                type = Class.forName("dev.ryanhcode.sable.api.sublevel.SubLevelContainer", false, SableCompat.class.getClassLoader());
                get = MethodHandles.publicLookup().findStatic(type, "getContainer", MethodType.methodType(type, Level.class))
                        .asType(MethodType.methodType(Object.class, Level.class));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                failure = e;
            }
            TYPE = type;
            GET = get;
            FAILURE = failure;
        }
    }

    private static final class Plot {
        private static final MethodHandle IN_BOUNDS = link();

        private static MethodHandle link() {
            if (Container.FAILURE != null) {
                disablePlot(Container.FAILURE);
                return null;
            }
            try {
                return MethodHandles.publicLookup().findVirtual(Container.TYPE, "inBounds", MethodType.methodType(boolean.class, int.class, int.class))
                        .asType(MethodType.methodType(boolean.class, Object.class, int.class, int.class));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                disablePlot(e);
                return null;
            }
        }
    }

    private record Depth(MethodHandle loaded, boolean count) {
        private static final Depth INSTANCE = link();

        private static Depth link() {
            if (Container.FAILURE != null) {
                disableDepth(Container.FAILURE);
                return null;
            }
            try {
                var lookup = MethodHandles.publicLookup();
                try {
                    var count = lookup.findVirtual(Container.TYPE, "getLoadedCount", MethodType.methodType(int.class))
                            .asType(MethodType.methodType(int.class, Object.class));
                    return new Depth(count, true);
                } catch (NoSuchMethodException noCount) {
                    var list = lookup.findVirtual(Container.TYPE, "getAllSubLevels", MethodType.methodType(List.class))
                            .asType(MethodType.methodType(List.class, Object.class));
                    return new Depth(list, false);
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                disableDepth(e);
                return null;
            }
        }
    }

    private static boolean installed() {
        var platform = VoxyCommon.getPlatformUtil();
        return platform != null && platform.isModLoaded("sable");
    }

    private static void disablePlot(Throwable failure) {
        if (PLOT_DISABLED.compareAndSet(false, true)) {
            Logger.warn("Sable Plot detection failed; rejecting chunks with unknown Plot status", failure);
        }
    }

    private static void disableDepth(Throwable failure) {
        if (DEPTH_DISABLED.compareAndSet(false, true)) {
            Logger.warn("Sable depth compatibility disabled; using normal opaque render order", failure);
        }
    }

    public static boolean hasLoadedSubLevels(Level level) {
        if (level == null || !installed() || DEPTH_DISABLED.get()) return false;
        var access = Depth.INSTANCE;
        if (access == null) return false;
        try {
            Object container = (Object) Container.GET.invokeExact(level);
            if (container == null) return false;
            if (access.count) return (int) access.loaded.invokeExact(container) > 0;
            List<?> loaded = (List<?>) access.loaded.invokeExact(container);
            return loaded != null && !loaded.isEmpty();
        } catch (Throwable failure) {
            if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
            disableDepth(failure);
            return false;
        }
    }

    public static boolean isPlotChunk(LevelChunk chunk) {
        return chunk != null && installed() && isPlotChunk0(chunk.getLevel(), chunk.getPos().x, chunk.getPos().z);
    }

    public static boolean isPlotChunk(Level level, int x, int z) {
        return level != null && installed() && isPlotChunk0(level, x, z);
    }

    private static boolean isPlotChunk0(Level level, int x, int z) {
        if (level == null) return false;
        if (PLOT_DISABLED.get()) return true;
        var bounds = Plot.IN_BOUNDS;
        if (bounds == null) return true;
        try {
            Object container = (Object) Container.GET.invokeExact(level);
            return container != null && (boolean) bounds.invokeExact(container, x, z);
        } catch (Throwable failure) {
            if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
            disablePlot(failure);
            return true;
        }
    }
}
