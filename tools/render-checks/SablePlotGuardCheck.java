import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.platform.PlatformUtilImpl;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.remote.RemoteLodHooks;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.IWorldGetIdentifier;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.VoxyInstance;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import me.cortex.voxy.commonImpl.compat.SableCompat;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import sun.misc.Unsafe;

import java.nio.ByteBuffer;
import java.util.function.LongConsumer;

public final class SablePlotGuardCheck {
    private static final int X = -37, Z = 281;

    private static final class TestLevel extends ClientLevel implements IWorldGetIdentifier {
        WorldIdentifier identifier;
        TestLevel() { super(null, null, null, null, 0, 0, null, null, false, 0); }
        @Override public WorldIdentifier voxy$getIdentifier() { return this.identifier; }
    }

    private static final class Remote implements RemoteLodHooks.Handler {
        int dispatches, columns, sections, worlds;
        public boolean isStorageReady() { return true; }
        public void worldCreated(WorldEngine world, WorldIdentifier identifier) { this.worlds++; }
        public void beforeShutdown() {}
        public boolean handles(WorldEngine world) { this.dispatches++; return true; }
        public boolean ingestColumn(WorldEngine world, LevelChunk chunk) { this.columns++; return true; }
        public void ingestSection(WorldEngine world, LevelChunkSection section, int x, int y, int z, DataLayer block, DataLayer sky) { this.sections++; }
    }

    public static void main(String[] args) throws Exception {
        var uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        var unsafe = (Unsafe) uf.get(null);
        net.minecraft.SharedConstants.tryDetectVersion();
        var boot = net.minecraft.server.Bootstrap.class.getDeclaredField("isBootstrapped");
        boot.setAccessible(true);
        boot.setBoolean(null, true);
        BuiltInRegistries.bootStrap();
        if (!RunRegression.neoForge()) RunRegression.initForgeModLoader(unsafe);
        var level = (TestLevel) unsafe.allocateInstance(TestLevel.class);
        var otherLevel = (TestLevel) unsafe.allocateInstance(TestLevel.class);
        var id = level.identifier = new WorldIdentifier(Level.OVERWORLD, 0, null);
        otherLevel.identifier = id;
        SubLevelContainer.plotLevel = level;
        SubLevelContainer.plotX = X;
        SubLevelContainer.plotZ = Z;
        var platform = VoxyCommon.class.getDeclaredField("PLATFORM_UTIL");
        platform.setAccessible(true);
        boolean installed = args[0].equals("present");
        if (installed) {
            platform.set(null, new PlatformUtilImpl() {
                @Override public boolean isModLoaded(String mod) { return mod.equals("sable"); }
            });
        } else if (args[0].equals("no-platform")) {
            platform.set(null, null);
        }
        require(SableCompat.isPlotChunk(level, X, Z) == installed, "optional detector status");
        require(!SableCompat.isPlotChunk(null, X, Z), "null level");
        require(!SableCompat.isPlotChunk(otherLevel, X, Z), "level without container");
        require(!SableCompat.isPlotChunk(level, X + 1, Z), "adjacent chunk outside Plot");
        require(installed ? SubLevelContainer.lookups == 3 : SubLevelContainer.lookups == 0, "optional API lookups");
        require(!SableCompat.hasLoadedSubLevels(null), "null Sable depth level");
        require(!SableCompat.hasLoadedSubLevels(otherLevel), "missing Sable container");
        require(!SableCompat.hasLoadedSubLevels(level), "empty Sable container");
        SubLevelContainer.loadedCount = 1;
        require(SableCompat.hasLoadedSubLevels(level) == installed, "loaded Sable sub-level");
        require(SubLevelContainer.listLookups == 0, "preferred count getter bypassed");

        var plot = chunk(unsafe, level, X, Z);
        var mainland = chunk(unsafe, level, X + 1, Z);
        var section = (LevelChunkSection) unsafe.allocateInstance(LevelChunkSection.class);
        var remote = new Remote();
        RemoteLodHooks.handler = remote;
        VoxyCommon.setInstanceFactory(() -> new VoxyInstance() {
            @Override protected SectionStorage createStorage(WorldIdentifier world) {
                return new SectionStorage() {
                    public int loadSection(WorldSection section) { return 1; }
                    public void saveSection(WorldSection section) {}
                    public void putIdMapping(int id, ByteBuffer data) {}
                    public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() { return new Int2ObjectOpenHashMap<>(); }
                    public void flush() {}
                    public void close() {}
                    public void iteratePositions(int level, LongConsumer visitor) {}
                };
            }
        });
        VoxyCommon.createInstance();
        try {
            if (installed) {
                require(!VoxelIngestService.tryIngestChunk(id, plot), "explicit Plot column accepted");
                require(!VoxelIngestService.tryAutoIngestChunk(plot), "automatic Plot column accepted");
                require(!VoxelIngestService.ingestBeforeUnload(plot), "unloaded Plot column accepted");
                require(!VoxelIngestService.rawIngest(level, id, section, X, 0, Z, null, null), "identifier Plot section accepted");
                require(remote.worlds == 0 && remote.dispatches == 0, "Plot opened world storage or reached remote dispatch");
            }
            require(VoxelIngestService.tryIngestChunk(id, installed ? mainland : plot), "normal column did not reach remote");
            require(VoxelIngestService.tryAutoIngestChunk(mainland), "normal automatic column did not reach remote");
            require(VoxelIngestService.ingestBeforeUnload(mainland), "normal unload did not reach remote");
            require(VoxelIngestService.rawIngest(level, id, section, X + 1, 0, Z, null, null), "normal section did not reach remote");
            var instance = VoxyCommon.getInstance();
            var world = instance.getOrCreate(id);
            var service = instance.getIngestService();
            if (installed) {
                require(!service.enqueueIngest(world, plot), "direct Plot column accepted");
                require(!VoxelIngestService.rawIngest(level, world, section, X, 0, Z, null, null), "direct Plot section accepted");
            }
            require(remote.worlds == 1 && remote.columns == 3 && remote.sections == 1 && remote.dispatches == 4,
                    "wrong remote dispatch totals");
            require(service.getTaskCount() == 0, "remote ingress unexpectedly queued local data");
            RemoteLodHooks.handler = null;
            if (installed) {
                require(!service.enqueueIngest(world, plot), "Plot column reached local path");
                require(!VoxelIngestService.rawIngest(level, world, section, X, 0, Z, null, null), "Plot section reached local path");
                require(service.getTaskCount() == 0, "Plot joined the local queue");
            }
            require(VoxelIngestService.rawIngest(level, world, section, X + 1, 0, Z, null, null), "normal section rejected locally");
            require(service.getTaskCount() == 1, "normal section did not join the local queue");
        } finally {
            VoxyCommon.shutdownInstance();
            RemoteLodHooks.handler = null;
        }
        System.out.println("SABLE_PLOT_GUARD_PASS " + args[0] + ", per-level bounds, loaded count, remote dispatch and local admission");
    }

    private static LevelChunk chunk(Unsafe unsafe, Level level, int x, int z) throws Exception {
        var chunk = (LevelChunk) unsafe.allocateInstance(LevelChunk.class);
        unsafe.putObject(chunk, unsafe.objectFieldOffset(LevelChunk.class.getDeclaredField("level")), level);
        unsafe.putObject(chunk, unsafe.objectFieldOffset(ChunkAccess.class.getDeclaredField("chunkPos")), new ChunkPos(x, z));
        return chunk;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
