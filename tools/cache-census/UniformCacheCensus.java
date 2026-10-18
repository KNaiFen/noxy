import org.lwjgl.util.zstd.Zstd;
import org.rocksdb.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/** Reads the existing SaveLoadSystem3 v0 format without constructing a world or writable backend. */
public final class UniformCacheCensus {
    private static final int VOLUME = 32 * 32 * 32;
    private static final int PALETTE_OFFSET = 16 + VOLUME * 2;
    private static final long BLOCK_MASK = ((1L << 20) - 1) << 27;

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !(args[1].equals("zstd") || args[1].equals("none")))
            throw new IllegalArgumentException("Usage: UniformCacheCensus <storage directory> <zstd|none>");
        RocksDB.loadLibrary();
        var descriptors = new ArrayList<ColumnFamilyDescriptor>();
        var familyOptions = new ArrayList<ColumnFamilyOptions>();
        try (var options = new Options()) {
            for (byte[] name : RocksDB.listColumnFamilies(options, args[0])) {
                var familyOption = new ColumnFamilyOptions();
                familyOptions.add(familyOption);
                descriptors.add(new ColumnFamilyDescriptor(name, familyOption));
            }
        }
        var handles = new ArrayList<ColumnFamilyHandle>();
        long[][] counts = new long[16][6]; // sections, uniform, uniform AIR, all AIR, palette-one, encoded bytes
        ByteBuffer decoded = ByteBuffer.allocateDirect(PALETTE_OFFSET + VOLUME * 8).order(ByteOrder.LITTLE_ENDIAN);
        try (var options = new DBOptions();
             var database = RocksDB.openReadOnly(options, args[0], descriptors, handles)) {
            try {
                ColumnFamilyHandle sections = null;
                for (var handle : handles)
                    if (new String(handle.getName(), StandardCharsets.UTF_8).equals("world_sections")) sections = handle;
                if (sections == null) throw new IllegalArgumentException("Missing world_sections column family");
                try (var iterator = database.newIterator(sections)) {
                    for (iterator.seekToFirst(); iterator.isValid(); iterator.next()) {
                        byte[] key = iterator.key(), value = iterator.value();
                        if (key.length != 8) throw new IllegalArgumentException("Invalid section key length");
                        long sectionKey = ByteBuffer.wrap(key).getLong();
                        decoded.clear();
                        if (args[1].equals("zstd")) {
                            ByteBuffer compressed = org.lwjgl.system.MemoryUtil.memAlloc(value.length);
                            compressed.put(value).flip();
                            long size = Zstd.ZSTD_decompress(decoded, compressed);
                            org.lwjgl.system.MemoryUtil.memFree(compressed);
                            if (Zstd.ZSTD_isError(size)) throw new IllegalArgumentException(Zstd.ZSTD_getErrorName(size));
                            decoded.limit(Math.toIntExact(size));
                        } else {
                            decoded.put(value).flip();
                        }
                        if (decoded.remaining() < PALETTE_OFFSET || decoded.getLong(0) != sectionKey)
                            throw new IllegalArgumentException("Invalid serialized section " + Long.toUnsignedString(sectionKey));
                        long metadata = decoded.getLong(8);
                        int paletteSize = (int) (metadata & 65535);
                        if (paletteSize < 1 || paletteSize > VOLUME || (metadata >>> 24) != 0
                                || decoded.limit() != PALETTE_OFFSET + paletteSize * 8)
                            throw new IllegalArgumentException("Unsupported section format or invalid palette");
                        long first = 0;
                        boolean uniform = true, allAir = true;
                        for (int i = 0; i < VOLUME; i++) {
                            int index = Short.toUnsignedInt(decoded.getShort(16 + i * 2));
                            if (index >= paletteSize) throw new IllegalArgumentException("Palette index out of bounds");
                            long voxel = decoded.getLong(PALETTE_OFFSET + index * 8);
                            if (i == 0) first = voxel;
                            else uniform &= voxel == first;
                            allAir &= (voxel & BLOCK_MASK) == 0;
                        }
                        long[] row = counts[(int) (sectionKey >>> 60)];
                        row[0]++;
                        if (uniform) row[1]++;
                        if (uniform && allAir) row[2]++;
                        if (allAir) row[3]++;
                        if (paletteSize == 1) row[4]++;
                        row[5] += value.length;
                    }
                    iterator.status();
                }
            } finally {
                handles.forEach(ColumnFamilyHandle::close);
            }
        } finally {
            familyOptions.forEach(ColumnFamilyOptions::close);
        }
        System.out.println("level,sections,uniform64,uniform_air,all_air,palette_one,encoded_bytes,dense_bytes,uniform_dense_bytes");
        for (int level = 0; level < counts.length; level++) {
            long[] row = counts[level];
            if (row[0] == 0) continue;
            System.out.print(level);
            for (long count : row) System.out.print("," + count);
            System.out.println("," + row[0] * VOLUME * 8 + "," + row[1] * VOLUME * 8);
        }
    }
}
