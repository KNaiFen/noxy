import com.google.gson.JsonParseException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import me.cortex.voxy.client.VoxyCommands;
import me.cortex.voxy.common.StorageConfigUtil;
import me.cortex.voxy.common.config.Serialization;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.StorageConfig;
import me.cortex.voxy.common.config.storage.rocksdb.RocksDBStorageBackend;
import me.cortex.voxy.common.platform.PlatformUtilImpl;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.UnsafeUtil;
import me.cortex.voxy.commonImpl.VoxyCommon;

/** Checks retained storage and rejects removed backends without replacing saved configs. */
public class StorageBackendCheck {
    public static void main(String[] args) throws Exception {
        var platform = VoxyCommon.class.getDeclaredField("PLATFORM_UTIL");
        platform.setAccessible(true);
        platform.set(null, new PlatformUtilImpl() {
            @Override public Path getModRootPath(String modId) { return Path.of(args[0]); }
        });
        Serialization.init();
        var root = Files.createTempDirectory(Path.of(".").toAbsolutePath(), "storage-check-");
        try {
            String json = Serialization.GSON.toJson(StorageConfigUtil.createDefaultSerializer());
            var config = Serialization.GSON.fromJson(json, SectionSerializationStorage.Config.class);
            if (!json.equals(Serialization.GSON.toJson(config)) || !json.contains("RocksDB") || !json.contains("ZSTD")) {
                throw new AssertionError("Default storage config no longer round-trips");
            }
            for (String type : List.of("Redis", "LMDB", "Memory")) {
                String unsupported = "{\"TYPE\":\"" + type + "\"}";
                var file = root.resolve("config.json");
                Files.writeString(file, unsupported);
                try {
                    StorageConfigUtil.getCreateStorageConfig(StorageConfig.class, c -> true,
                            RocksDBStorageBackend.Config::new, root);
                    throw new AssertionError("Removed backend accepted: " + type);
                } catch (IllegalStateException e) {
                    if (!(e.getCause() instanceof JsonParseException) || !e.getCause().getMessage().contains(type)) throw e;
                }
                if (!unsupported.equals(Files.readString(file))) throw new AssertionError("Unsupported config overwritten");
            }
            var imports = VoxyCommands.register().build().getChild("import");
            if (imports.getChild("distant_horizons") != null || imports.getChild("world") == null
                    || imports.getChild("raw") == null || imports.getChild("cancel") == null) {
                throw new AssertionError("Import command tree changed unexpectedly");
            }

            var data = new MemoryBuffer(32768);
            byte[] expected = new byte[(int) data.size];
            new Random(8193).nextBytes(expected);
            UnsafeUtil.memcpy(expected, data.address);
            try {
                var path = root.resolve("rocksdb").toString();
                var db = new RocksDBStorageBackend(path);
                try {
                    db.setSectionData(91, data);
                    db.putIdMapping(7, ByteBuffer.wrap(new byte[]{3, 9, 27}));
                    db.flush();
                } finally { db.close(); }
                db = new RocksDBStorageBackend(path);
                try {
                    var loaded = db.getSectionData(91, data.createUntrackedUnfreeableReference());
                    byte[] actual = new byte[(int) loaded.size];
                    UnsafeUtil.memcpy(loaded.address, actual);
                    if (!Arrays.equals(expected, actual) || !Arrays.equals(new byte[]{3, 9, 27}, db.getIdMappingsData().get(7))) {
                        throw new AssertionError("RocksDB reopen lost data");
                    }
                    db.deleteSectionData(91);
                    if (db.getSectionData(91, data.createUntrackedUnfreeableReference()) != null) throw new AssertionError("RocksDB delete failed");
                } finally { db.close(); }
            } finally { data.free(); }
            System.out.println("STORAGE_BACKEND_PASS default config, removed backend preservation, import commands and RocksDB reopen");
        } finally {
            try (var files = Files.walk(root)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }
}
