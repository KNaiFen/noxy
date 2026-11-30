package me.cortex.voxy.common.world.remote;

import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.world.level.chunk.*;

/** The optional transport owns snapshots and must stop before the engine shuts down. */
public final class RemoteLodHooks {
    public interface Handler {
        boolean isStorageReady();
        void worldCreated(WorldEngine world,WorldIdentifier identifier);
        void beforeShutdown();
        boolean handles(WorldEngine world);
        boolean ingestColumn(WorldEngine world,LevelChunk chunk);
        void ingestSection(WorldEngine world,LevelChunkSection section,int x,int y,int z,DataLayer block,DataLayer sky);
    }
    public static volatile Handler handler;
    public static volatile String worldId;
    public static volatile float radiusSquared=-1;
    public static boolean isStorageReady(){var current=handler;return current==null||current.isStorageReady();}
    public static boolean handles(WorldEngine world){var current=handler;return current!=null&&current.handles(world);}
    private RemoteLodHooks(){}
}
