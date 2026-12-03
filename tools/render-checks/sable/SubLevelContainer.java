package dev.ryanhcode.sable.api.sublevel;

import net.minecraft.world.level.Level;
import java.util.List;

/** The optional API surface in a separate test classpath, with per-level asymmetric bounds. */
public final class SubLevelContainer {
    public static Level plotLevel;
    public static int plotX, plotZ, lookups;
    public static int loadedCount, listLookups;
    public static boolean nullList;
    public static RuntimeException depthFailure;
    public static Error plotFailure;

    public static SubLevelContainer getContainer(Level level) {
        lookups++;
        return level == plotLevel ? new SubLevelContainer() : null;
    }

    public boolean inBounds(int x, int z) {
        if (plotFailure != null) throw plotFailure;
        return x == plotX && z == plotZ;
    }

    public int getLoadedCount() { return loadedCount; }

    public List<Object> getAllSubLevels() {
        listLookups++;
        if (depthFailure != null) throw depthFailure;
        if (nullList) return null;
        return loadedCount == 0 ? List.of() : List.of(new Object());
    }
}
