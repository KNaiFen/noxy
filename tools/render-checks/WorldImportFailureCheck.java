import com.mojang.serialization.Lifecycle;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.commonImpl.importers.WorldImporter;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.*;

import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongConsumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class WorldImportFailureCheck {
    public static void main(String[] args) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        var boot = net.minecraft.server.Bootstrap.class.getDeclaredField("isBootstrapped");
        boot.setAccessible(true); boot.setBoolean(null, true);
        net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        var registry = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        Registry.register(registry, Biomes.PLAINS, new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.8f).downfall(.4f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(BiomeGenerationSettings.EMPTY).build());
        registry.freeze();
        var unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        unsafe.setAccessible(true);
        var level = (Level) ((sun.misc.Unsafe) unsafe.get(null)).allocateInstance(ClientLevel.class);
        var access = Level.class.getDeclaredField("registryAccess");
        access.setAccessible(true);
        access.set(level, new RegistryAccess.ImmutableRegistryAccess(List.of(registry)));
        var world = new WorldEngine(new SectionStorage() {
            public int loadSection(WorldSection s) { return 1; }
            public void saveSection(WorldSection s) { throw new AssertionError("Malformed chunk wrote voxels"); }
            public void putIdMapping(int id, ByteBuffer data) { throw new AssertionError("Malformed chunk mapped a block"); }
            public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() { return new Int2ObjectOpenHashMap<>(); }
            public void flush() {}
            public void close() {}
            public void iteratePositions(int level, LongConsumer action) {}
        });
        int buffers = MemoryBuffer.getCount();
        var zip = Files.createTempFile(Path.of("."), "noxy-import-", ".zip");
        try {
            var bytes = ByteBuffer.allocate(5 * 4096 + 4);
            for (int i = 0; i < 4; i++) bytes.putInt(i * 4, ((i+2) << 8) | 1);
            bytes.position(2 * 4096).putInt(2).put((byte) 127).put((byte) 0); // Unknown compression.
            bytes.position(3 * 4096).putInt(2).put((byte) 3).put((byte) 10); // Truncated raw NBT.
            bytes.position(4 * 4096).putInt(8192).put((byte) 3); // Payload exceeds allocation and bytes read.
            bytes.position(5 * 4096).putInt(2); // Incomplete 5-byte header.
            try (var out = new ZipOutputStream(Files.newOutputStream(zip))) {
                out.putNextEntry(new ZipEntry("region/r.0.0.mca"));
                out.write(bytes.array());
            }
            for (boolean cancel : new boolean[]{false, true}) {
                var queued = new CountDownLatch(1);
                var manager = new ServiceManager(i -> queued.countDown());
                var importer = new WorldImporter(world, level, manager, () -> !cancel);
                importer.importZippedRegionDirectoryAsync(zip.toFile(), "region/");
                var complete = new CompletableFuture<Integer>();
                var processed = new AtomicInteger();
                importer.runImport((done, total) -> processed.accumulateAndGet(done, Math::max), complete::complete);
                if (!queued.await(5, TimeUnit.SECONDS)) throw new AssertionError("No chunk reached the save limiter");
                if (cancel) {
                    var stop = new FutureTask<>(importer::shutdown, null);
                    Thread.ofPlatform().daemon().start(stop);
                    stop.get(5, TimeUnit.SECONDS);
                } else {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!complete.isDone() && System.nanoTime() < deadline) {
                        if (manager.tryRunAJob() != 0) Thread.sleep(1);
                    }
                }
                if (complete.get(1, TimeUnit.SECONDS) != 0 || processed.get() != (cancel ? 0 : 2))
                    throw new AssertionError("Malformed entries did not settle exactly once");
                importer.shutdown();
                manager.shutdown();
                if (world.isWorldUsed() || MemoryBuffer.getCount() != buffers)
                    throw new AssertionError("Import retained a world or buffer");
            }
        } finally {
            Files.delete(zip);
        }
        world.free();
        System.out.println("WORLD_IMPORT_FAILURE_PASS malformed sector boundaries, compression/NBT failures, blocked save cancellation, ZIP and native buffer cleanup");
    }
}
