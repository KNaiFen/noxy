import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import me.cortex.voxy.common.config.compressors.LZ4Compressor;
import me.cortex.voxy.common.config.compressors.ZSTDCompressor;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.other.CompressionStorageAdaptor;
import me.cortex.voxy.common.config.storage.rocksdb.RocksDBStorageBackend;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.SaveLoadSystem3;
import me.cortex.voxy.common.world.WorldSection;
import org.lwjgl.system.MemoryUtil;
import org.rocksdb.AbstractImmutableNativeReference;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;

public final class P1StorageStabilityCheck {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Object field(RocksDBStorageBackend storage, String name) throws ReflectiveOperationException {
        var field = RocksDBStorageBackend.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(storage);
    }

    private static void closeOrder(Path path, boolean failFlush) throws Exception {
        var flushFailure = new IllegalStateException("test flush failure");
        var storage = new RocksDBStorageBackend(path.toString()) {
            @Override public void flush() {
                super.flush();
                if (failFlush) throw flushFailure;
            }
        };
        var dbField = RocksDBStorageBackend.class.getDeclaredField("db");
        dbField.setAccessible(true);
        var db = (RocksDB) dbField.get(storage);
        var read = (AbstractImmutableNativeReference) field(storage, "sectionReadOps");
        var write = (AbstractImmutableNativeReference) field(storage, "sectionWriteOps");
        @SuppressWarnings("unchecked")
        var handles = (List<AbstractImmutableNativeReference>) field(storage, "handles");
        @SuppressWarnings("unchecked")
        var options = (List<AbstractImmutableNativeReference>) field(storage, "optionsToClose");
        var didClose = new boolean[1];
        dbField.set(storage, new RocksDB(0L) {
            @Override public void flushWal(boolean sync) throws RocksDBException {
                check(read.isOwningHandle() && write.isOwningHandle()
                        && handles.stream().allMatch(AbstractImmutableNativeReference::isOwningHandle), "flush after closing read/write resources");
                db.flushWal(sync);
            }

            @Override public void closeE() throws RocksDBException {
                check(!read.isOwningHandle() && !write.isOwningHandle()
                        && handles.stream().noneMatch(AbstractImmutableNativeReference::isOwningHandle), "database closed before read/write resources");
                check(options.stream().allMatch(AbstractImmutableNativeReference::isOwningHandle), "options closed before database");
                db.closeE();
                didClose[0] = true;
            }
        });
        try {
            storage.close();
            check(!failFlush, "flush failure lost");
        } catch (IllegalStateException e) {
            if (e != flushFailure) throw e;
        } finally {
            if (!didClose[0]) db.close();
        }
        check(didClose[0] && options.stream().noneMatch(AbstractImmutableNativeReference::isOwningHandle), "database or options left open");
        new RocksDBStorageBackend(path.toString()).close();
    }

    public static void main(String[] args) throws Exception {
        var root = Files.createTempDirectory(Path.of("."), "p1-storage-");
        var bytes = new MemoryBuffer(16L + WorldSection.SECTION_VOLUME * 2L + 8);
        var section = WorldSection._createRawUntrackedUnsafeSection(0, 0, 0, 0);
        section.acquire();
        try {
            for (long invalid : new long[] {-1, bytes.size + 1}) {
                try {
                    bytes.createUntrackedUnfreeableReference().subSize(invalid);
                    throw new AssertionError("invalid subSize accepted");
                } catch (IllegalArgumentException expected) {}
            }
            check(bytes.createUntrackedUnfreeableReference().subSize(0).size == 0, "zero subSize");
            closeOrder(root.resolve("close"), false);
            closeOrder(root.resolve("close"), true);

            var backend = new RocksDBStorageBackend(root.resolve("sections").toString());
            try {
                try {
                    new RocksDBStorageBackend(root.resolve("sections").toString()).close();
                    throw new AssertionError("second open of locked database succeeded");
                } catch (RuntimeException e) {
                    if (!(e.getCause() instanceof RocksDBException)) throw e;
                }
                var serializer = new SectionSerializationStorage(backend);
                bytes.zero();
                check(!SaveLoadSystem3.deserialize(section, null), "null accepted");
                for (int kind = 0; kind < 4; kind++) {
                    MemoryUtil.memPutLong(bytes.address + 8, ((kind == 1 ? 0 : kind == 2 ? 2 : 1) | 3L << 16));
                    MemoryUtil.memPutShort(bytes.address + 16 + 25L * 2, (short) (kind == 3 ? 1 : 0));
                    var record = bytes.createUntrackedUnfreeableReference().subSize(kind == 0 ? bytes.size - 9 : bytes.size);
                    section._unsafeGetRawDataArray()[0] = 42;
                    check(!SaveLoadSystem3.deserialize(section, record), "invalid record accepted " + kind);
                    if (kind < 3) check(section._unsafeGetRawDataArray()[0] == 42, "header failure modified blocks");
                    if (kind == 3) check(section.getNonEmptyChildren() == 0, "invalid index left children");
                    backend.setSectionData(section.key, record);
                    check(serializer.loadSection(section) == -1, "record not rejected " + kind);
                    check(backend.getSectionData(section.key, bytes.createUntrackedUnfreeableReference()) == null, "record not deleted");
                    for (long voxel : section._unsafeGetRawDataArray()) check(voxel == 0, "section not cleared");
                }

                backend.setSectionData(section.key, bytes);
                var tiny = bytes.createUntrackedUnfreeableReference().subSize(8);
                check(backend.getSectionData(section.key, tiny).size == 0, "oversized read did not return zero");
                backend.setSectionData(section.key, bytes.createUntrackedUnfreeableReference().subSize(0));
                check(backend.getSectionData(section.key, bytes.createUntrackedUnfreeableReference()).size == 0, "empty record");

                for (var compressor : List.of(new ZSTDCompressor(3), new LZ4Compressor())) {
                    var invalid = bytes.createUntrackedUnfreeableReference().subSize(3);
                    check(compressor.decompress(invalid).size == 0, "truncated data " + compressor.getClass());
                    MemoryUtil.memPutInt(bytes.address, 128);
                    MemoryUtil.memPutByte(bytes.address + 4, (byte) 0xFF);
                    invalid = bytes.createUntrackedUnfreeableReference().subSize(5);
                    check(compressor.decompress(invalid).size == 0, "invalid payload " + compressor.getClass());
                    backend.setSectionData(section.key, invalid);
                    var compressed = new SectionSerializationStorage(new CompressionStorageAdaptor(compressor, backend));
                    check(compressed.loadSection(section) == -1, "corrupt compressed section not recovered");
                    check(backend.getSectionData(section.key, bytes.createUntrackedUnfreeableReference()) == null, "corrupt compressed section retained");
                }
            } finally {
                backend.close();
            }
            new RocksDBStorageBackend(root.resolve("sections").toString()).close();
        } finally {
            section.release();
            bytes.free();
            try (var created = Files.walk(root)) {
                for (var path : created.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
        System.out.println("P1_STORAGE_PASS close order, WAL failure identity, bounded reads and recovery");
    }
}
