package me.cortex.voxy.common.config.storage.rocksdb;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.ConfigBuildCtx;
import me.cortex.voxy.common.config.storage.StorageBackend;
import me.cortex.voxy.common.config.storage.StorageConfig;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.WorldEngine;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.rocksdb.*;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongConsumer;

public class RocksDBStorageBackend extends StorageBackend {
    private final RocksDB db;
    private final ColumnFamilyHandle worldSections;
    private final ColumnFamilyHandle idMappings;
    private final ReadOptions sectionReadOps;
    private final WriteOptions sectionWriteOps;

    private final List<ColumnFamilyHandle> handles = new ArrayList<>();
    private final List<AbstractImmutableNativeReference> optionsToClose;

    public RocksDBStorageBackend(String path) {
        /*
        var lockPath = new File(path).toPath().resolve("LOCK");
        if (Files.exists(lockPath)) {
            System.err.println("WARNING, deleting rocksdb LOCK file");
            int attempts = 10;
            while (attempts-- != 0) {
                try {
                    Files.delete(lockPath);
                    break;
                } catch (IOException e) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ex) {
                        throw new RuntimeException(ex);
                    }
                }
            }
            if (Files.exists(lockPath)) {
                throw new RuntimeException("Unable to delete rocksdb lock file");
            }
        }
         */
        RocksDB.loadLibrary();

        //TODO: FIXME: DONT USE THE SAME options PER COLUMN FAMILY
        final ColumnFamilyOptions cfOpts = new ColumnFamilyOptions()
                .setCompressionType(CompressionType.ZSTD_COMPRESSION)
                .optimizeForSmallDb();

        final ColumnFamilyOptions cfWorldSecOpts = new ColumnFamilyOptions()
                .setCompressionType(CompressionType.NO_COMPRESSION)
                .setCompactionPriority(CompactionPriority.MinOverlappingRatio)
                .setLevelCompactionDynamicLevelBytes(true)
                .optimizeForPointLookup(128);

        var bCache = new HyperClockCache(128*1024L*1024L,0, 4, false);
        var filter = new BloomFilter(10);
        cfWorldSecOpts.setTableFormatConfig(new BlockBasedTableConfig()
                .setCacheIndexAndFilterBlocksWithHighPriority(true)
                .setBlockCache(bCache)
                .setDataBlockHashTableUtilRatio(0.75)
                //.setIndexType(IndexType.kHashSearch)//Maybe?
                .setDataBlockIndexType(DataBlockIndexType.kDataBlockBinaryAndHash)
                .setFilterPolicy(filter)
        );

        final List<ColumnFamilyDescriptor> cfDescriptors = Arrays.asList(
            new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, cfOpts),
            new ColumnFamilyDescriptor("world_sections".getBytes(), cfWorldSecOpts),
            new ColumnFamilyDescriptor("id_mappings".getBytes(), cfOpts)
        );

        final DBOptions options = new DBOptions()
                //.setUnorderedWrite(true)
                .setAvoidUnnecessaryBlockingIO(true)
                .setIncreaseParallelism(2)
                .setCreateIfMissing(true)
                .setCreateMissingColumnFamilies(true)
                .setMaxTotalWalSize(1024*1024*128);//128 mb max WAL size

        this.optionsToClose = List.of(options, cfOpts, cfWorldSecOpts, filter, bCache);
        var sectionOptions = new ArrayList<AbstractImmutableNativeReference>(2);
        RocksDB opened = null;
        try {
            opened = RocksDB.open(options, path, cfDescriptors, this.handles);
            this.sectionReadOps = new ReadOptions();
            sectionOptions.add(this.sectionReadOps);
            this.sectionWriteOps = new WriteOptions();
            sectionOptions.add(this.sectionWriteOps);
            this.worldSections = this.handles.get(1);
            this.idMappings = this.handles.get(2);
            opened.flushWal(true);
            this.db = opened;
        } catch (RocksDBException e) {
            this.closeNativeResources(opened, sectionOptions, e);
            throw new RuntimeException(e);
        } catch (RuntimeException | Error e) {
            this.closeNativeResources(opened, sectionOptions, e);
            throw e;
        }
    }

    @Override
    public void iteratePositions(int level, LongConsumer consumer) {
        try (var stack = MemoryStack.stackPush()) {
            try (var iter = this.db.newIterator(this.worldSections, this.sectionReadOps)) {
                ByteBuffer keyBuff = stack.calloc(8);
                long keyBuffPtr = MemoryUtil.memAddress(keyBuff);
                //TODO: this can be optimized if needed by useing a prefix-seek https://github.com/facebook/rocksdb/wiki/Prefix-Seek

                if (level != -1) {//-1 means iterate all
                    var seekBuff = stack.calloc(8);
                    MemoryUtil.memPutLong(MemoryUtil.memAddress(seekBuff), Long.reverseBytes(Integer.toUnsignedLong(level) << 60));
                    iter.seek(seekBuff);//we seak to the first level
                } else {
                    iter.seekToFirst();
                }
                while (iter.isValid()) {
                    keyBuff.clear();
                    iter.key(keyBuff);
                    long key = Long.reverseBytes(MemoryUtil.memGetLong(keyBuffPtr));
                    if (level != -1 && WorldEngine.getLevel(key) != level) {
                        break;
                    }
                    consumer.accept(key);
                    iter.next();
                }
            }
        }
    }

    @Override
    public MemoryBuffer getSectionData(long key, MemoryBuffer scratch) {
        try (var stack = MemoryStack.stackPush()){
            var buffer = stack.malloc(8);
            //HATE JAVA HATE JAVA HATE JAVA, Long.reverseBytes()
            //THIS WILL ONLY WORK ON LITTLE ENDIAN SYSTEM AAAAAAAAA ;-;

            MemoryUtil.memPutLong(MemoryUtil.memAddress(buffer), Long.reverseBytes(swizzlePos(key)));

            var result = this.db.get(this.worldSections,
                    this.sectionReadOps,
                    buffer,
                    MemoryUtil.memByteBuffer(scratch.address, (int) (scratch.size)));

            if (result < 0) {
                return null;
            }
            if (result > scratch.size) {
                Logger.error("RocksDB section exceeds read capacity: " + key + " (" + result + " > " + scratch.size + ")");
                return scratch.subSize(0);
            }

            return scratch.subSize(result);
        } catch (RocksDBException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void setSectionData(long key, MemoryBuffer data) {
        try (var stack = MemoryStack.stackPush()) {
            var keyBuff = stack.calloc(8);
            MemoryUtil.memPutLong(MemoryUtil.memAddress(keyBuff), Long.reverseBytes(swizzlePos(key)));
            this.db.put(this.worldSections, this.sectionWriteOps, keyBuff, data.asByteBuffer());
        } catch (RocksDBException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void deleteSectionData(long key) {
        try {
            this.db.delete(this.worldSections, longToBytes(swizzlePos(key)));
        } catch (RocksDBException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void putIdMapping(int id, ByteBuffer data) {
        try {
            var buffer = new byte[data.remaining()];
            data.get(buffer);
            data.rewind();
            this.db.put(this.idMappings, intToBytes(id), buffer);
        } catch (
                RocksDBException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() {
        var out = new Int2ObjectOpenHashMap<byte[]>();
        try (var iterator = this.db.newIterator(this.idMappings)) {
            for (iterator.seekToFirst(); iterator.isValid(); iterator.next()) {
                out.put(bytesToInt(iterator.key()), iterator.value());
            }
        }
        return out;
    }

    @Override
    public void flush() {
        try {
            this.db.flushWal(true);
        } catch (RocksDBException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public void close() {
        Throwable failure = null;
        try {
            this.flush();
        } catch (RuntimeException | Error e) {
            failure = e;
        }
        failure = this.closeNativeResources(this.db, List.of(this.sectionReadOps, this.sectionWriteOps), failure);
        if (failure instanceof RuntimeException e) throw e;
        if (failure instanceof Error e) throw e;
        if (failure != null) throw new RuntimeException(failure);
    }

    private Throwable closeNativeResources(RocksDB database, List<AbstractImmutableNativeReference> sectionOptions, Throwable failure) {
        failure = closeAll(sectionOptions, failure);
        failure = closeAll(this.handles, failure);
        if (database != null) {
            try {
                database.closeE();
            } catch (RocksDBException | RuntimeException | Error e) {
                if (failure == null) failure = e;
                else if (failure != e) failure.addSuppressed(e);
            }
        }
        return closeAll(this.optionsToClose, failure);
    }

    private static Throwable closeAll(List<? extends AbstractImmutableNativeReference> resources, Throwable failure) {
        for (var resource : resources) {
            try {
                resource.close();
            } catch (RuntimeException | Error e) {
                if (failure == null) failure = e;
                else if (failure != e) failure.addSuppressed(e);
            }
        }
        return failure;
    }

    private static byte[] intToBytes(int i) {
        return new byte[] {(byte)(i>>24), (byte)(i>>16), (byte)(i>>8), (byte) i};
    }
    private static int bytesToInt(byte[] i) {
        return (Byte.toUnsignedInt(i[0])<<24)|(Byte.toUnsignedInt(i[1])<<16)|(Byte.toUnsignedInt(i[2])<<8)|(Byte.toUnsignedInt(i[3]));
    }

    private static byte[] longToBytes(long l) {
        byte[] result = new byte[Long.BYTES];
        for (int i = Long.BYTES - 1; i >= 0; i--) {
            result[i] = (byte)(l & 0xFF);
            l >>= Byte.SIZE;
        }
        return result;
    }

    private static long bytesToLong(final byte[] b) {
        long result = 0;
        for (int i = 0; i < Long.BYTES; i++) {
            result <<= Byte.SIZE;
            result |= (b[i] & 0xFF);
        }
        return result;
    }

    public static class Config extends StorageConfig {
        @Override
        public StorageBackend build(ConfigBuildCtx ctx) {
            return new RocksDBStorageBackend(ctx.ensurePathExists(ctx.substituteString(ctx.resolvePath())));
        }

        public static String getConfigTypeName() {
            return "RocksDB";
        }
    }

    private static long swizzlePos(long key) {
        if (true) {
            return key;
        }
        if (WorldEngine.POS_FORMAT_VERSION != 1) throw new IllegalStateException("TODO: UPDATE THIS");
        return  (key&(0xFL<<60)) |
                Long.expand((key>>> 4)&((1L<<24)-1), 0b01010101010101010101010101010101_001001001001001001001001L) |
                Long.expand((key>>>52)&0xFF,         0b00000000000000000000000000000000_100100100100100100100100L) |
                Long.expand((key>>>28)&((1L<<24)-1), 0b10101010101010101010101010101010_010010010010010010010010L);
    }
}
