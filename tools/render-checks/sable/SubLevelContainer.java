package dev.ryanhcode.sable.api.sublevel;

import net.minecraft.world.level.Level;

/** The optional API surface in a separate test classpath, with per-level asymmetric bounds. */
public final class SubLevelContainer {
    public static Level plotLevel;
    public static int plotX, plotZ, lookups;

    public static SubLevelContainer getContainer(Level level) {
        lookups++;
        return level == plotLevel ? new SubLevelContainer() : null;
    }

    public boolean inBounds(int x, int z) {
        return x == plotX && z == plotZ;
    }
}
