package dev.ryanhcode.sable.api.sublevel;

import net.minecraft.world.level.Level;
import java.util.List;

/** The optional API surface in a separate test classpath, with per-level asymmetric bounds. */
public final class SubLevelContainer {
    public static Level plotLevel;
    public static int plotX, plotZ, lookups;
    public static int loadedCount, listLookups;

    public static SubLevelContainer getContainer(Level level) {
        lookups++;
        return level == plotLevel ? new SubLevelContainer() : null;
    }

    public boolean inBounds(int x, int z) {
        return x == plotX && z == plotZ;
    }

    public int getLoadedCount() { return loadedCount; }

    public List<Object> getAllSubLevels() {
        listLookups++;
        return loadedCount == 0 ? List.of() : List.of(new Object());
    }
}
