package me.cortex.voxy.common.world;

import it.unimi.dsi.fastutil.longs.Long2ShortOpenHashMap;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.ThreadLocalMemoryBuffer;
import me.cortex.voxy.common.world.other.Mapper;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;

public class SaveLoadSystem3 {
    public static final int STORAGE_VERSION = 0;

    private record SerializationCache(Long2ShortOpenHashMap lutMapCache, MemoryBuffer memoryBuffer, long[] lutBuf, byte[] solidBuf) {
        public SerializationCache() {
            this(new Long2ShortOpenHashMap(1024),
                    ThreadLocalMemoryBuffer.create(WorldSection.SECTION_VOLUME * 2 + WorldSection.SECTION_VOLUME * 8 + 1024),
                    new long[256],
                    new byte[256]);
            this.lutMapCache.defaultReturnValue((short) -1);
        }
    }
    public static int lin2z(int i) {//y,z,x
        int x = i&0x1F;
        int y = (i>>10)&0x1F;
        int z = (i>>5)&0x1F;
        return Integer.expand(x,0b1001001001001)|Integer.expand(y,0b10010010010010)|Integer.expand(z,0b100100100100100);

        //zyxzyxzyxzyxzyx
    }

    public static int z2lin(int i) {
        int x = Integer.compress(i, 0b1001001001001);
        int y = Integer.compress(i, 0b10010010010010);
        int z = Integer.compress(i, 0b100100100100100);
        return x|(y<<10)|(z<<5);
    }

    private static final ThreadLocal<SerializationCache> CACHE = ThreadLocal.withInitial(SerializationCache::new);

    public static MemoryBuffer serialize(WorldSection section) {
        var cache = CACHE.get();
        var data = section.data;

        MemoryBuffer buffer = cache.memoryBuffer().createUntrackedUnfreeableReference();
        long ptr = buffer.address;

        MemoryUtil.memPutLong(ptr, section.key); ptr += 8;
        long metadataPtr = ptr; ptr += 8;

        long blockPtr = ptr; ptr += WorldSection.SECTION_VOLUME*2;
        long prev = data[0];
        boolean uniform = true;
        for (int i = 1; i < data.length; i++) {
            if (data[i] != prev) {
                uniform = false;
                break;
            }
        }
        var lut = cache.lutMapCache;
        int lutSize;
        MemoryUtil.memPutLong(ptr, prev); ptr += 8;
        if (uniform) {
            MemoryUtil.memSet(blockPtr, 0, WorldSection.SECTION_VOLUME * 2L);
            lutSize = 1;
        } else {
            lut.clear();
            lut.put(prev, (short) 0);
            short mapping = 0;
            for (long block : data) {
                if (prev != block) {
                    prev = block;
                    mapping = lut.putIfAbsent(block, (short) lut.size());
                    if (mapping == -1) {
                        mapping = (short) (lut.size() - 1);
                        MemoryUtil.memPutLong(ptr, block); ptr += 8;
                    }
                }
                MemoryUtil.memPutShort(blockPtr, mapping); blockPtr += 2;
            }
            lutSize = lut.size();
            if (lutSize >= 1 << 16) throw new IllegalStateException();
        }

        //TODO: note! can actually have the first (last?) byte of metadata be the storage version!
        long metadata = 0;
        metadata |= Integer.toUnsignedLong(lutSize);//Bottom 2 bytes
        metadata |= Byte.toUnsignedLong(section.getNonEmptyChildren())<<16;//Next byte
        //5 bytes free

        MemoryUtil.memPutLong(metadataPtr, metadata);
        //TODO: do hash

        return buffer.subSize(ptr-buffer.address);//Does not get freed
    }

    public static boolean deserialize(WorldSection section, MemoryBuffer data) {
        long lutOffset = 16L + WorldSection.SECTION_VOLUME * 2L;
        if (data == null || data.size < lutOffset) {
            Logger.error("Truncated serialized section: " + section.key);
            return false;
        }
        long ptr = data.address;
        long key = MemoryUtil.memGetLong(ptr); ptr += 8;

        if (section.key != key) {
            Logger.error("Decompressed section not the same as requested. got: " + key + " expected: " + section.key);
            return false;
        }

        final long metadata = MemoryUtil.memGetLong(ptr); ptr += 8;
        int lutSize = (int) (metadata & 0xFFFFL);
        if (lutSize == 0 || lutOffset + lutSize * 8L > data.size) {
            Logger.error("Invalid serialized section LUT size: " + lutSize + " for " + section.key);
            return false;
        }
        section.nonEmptyChildren = (byte) ((metadata>>>16)&0xFF);
        final long lutBasePtr = data.address + lutOffset;

        final var blockData = section.data;
        if (lutSize == 1) {
            long voxel = MemoryUtil.memGetLong(lutBasePtr);
            int i = 0;
            for (; i < WorldSection.SECTION_VOLUME; i += Long.BYTES / Short.BYTES) {
                if (MemoryUtil.memGetLong(ptr + i * 2L) != 0) {
                    // Preserve the decoded prefix and report the first invalid index.
                    while (MemoryUtil.memGetShort(ptr + i * 2L) == 0) i++;
                    Arrays.fill(blockData, 0, i, voxel);
                    int invalid = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr + i * 2L));
                    return invalidIndex(section, invalid, i);
                }
            }
            Arrays.fill(blockData, voxel);
            if (section.lvl == 0) section.nonEmptyBlockCount = Mapper.isAir(voxel) ? 0 : WorldSection.SECTION_VOLUME;
            return true;
        }

        // Air and one solid state are common. Decode directly from two values.
        if (lutSize == 2) {
            long first = MemoryUtil.memGetLong(lutBasePtr);
            long second = MemoryUtil.memGetLong(lutBasePtr + 8);
            int secondCount = 0;
            for (int i = 0; i < WorldSection.SECTION_VOLUME; i++) {
                int index = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr + i * 2L));
                if (index > 1) return invalidIndex(section, index, i);
                blockData[i] = index == 0 ? first : second;
                secondCount += index;
            }
            if (section.lvl == 0) section.nonEmptyBlockCount =
                    (Mapper.isAir(first) ? 0 : WorldSection.SECTION_VOLUME - secondCount)
                    + (Mapper.isAir(second) ? 0 : secondCount);
            return true;
        }

        if (lutSize > 256) {
            // For a large palette, copying the LUT can cost a full extra pass.
            return deserializeLargePalette(section, ptr, lutBasePtr, lutSize);
        }

        final var cache = CACHE.get();
        final long[] lut = cache.lutBuf;
        final int maxValid = lutSize - 1;
        if (section.lvl == 0) {
            final byte[] solid = cache.solidBuf;
            for (int i = 0; i < lutSize; i++) {
                long voxel = MemoryUtil.memGetLong(lutBasePtr + i * 8L);
                lut[i] = voxel;
                solid[i] = (byte) (Mapper.isAir(voxel) ? 0 : 1);
            }
            int nonEmptyBlockCount = 0;
            for (int i = 0; i < WorldSection.SECTION_VOLUME; i += 4) {
                int idx0 = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr));
                int idx1 = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr + 2));
                int idx2 = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr + 4));
                int idx3 = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr + 6));
                ptr += 8;
                if (((maxValid - idx0) | (maxValid - idx1) | (maxValid - idx2) | (maxValid - idx3)) < 0) {
                    if (idx0 >= lutSize) return invalidIndex(section, idx0, i);
                    blockData[i] = lut[idx0];
                    if (idx1 >= lutSize) return invalidIndex(section, idx1, i + 1);
                    blockData[i + 1] = lut[idx1];
                    if (idx2 >= lutSize) return invalidIndex(section, idx2, i + 2);
                    blockData[i + 2] = lut[idx2];
                    return invalidIndex(section, idx3, i + 3);
                }
                blockData[i] = lut[idx0];
                blockData[i + 1] = lut[idx1];
                blockData[i + 2] = lut[idx2];
                blockData[i + 3] = lut[idx3];
                nonEmptyBlockCount += solid[idx0] + solid[idx1] + solid[idx2] + solid[idx3];
            }
            section.nonEmptyBlockCount = nonEmptyBlockCount;
        } else {
            for (int i = 0; i < lutSize; i++) {
                lut[i] = MemoryUtil.memGetLong(lutBasePtr + i * 8L);
            }
            for (int i = 0; i < WorldSection.SECTION_VOLUME; i += 4) {
                int idx0 = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr));
                int idx1 = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr + 2));
                int idx2 = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr + 4));
                int idx3 = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr + 6));
                ptr += 8;
                if (((maxValid - idx0) | (maxValid - idx1) | (maxValid - idx2) | (maxValid - idx3)) < 0) {
                    if (idx0 >= lutSize) return invalidIndex(section, idx0, i);
                    blockData[i] = lut[idx0];
                    if (idx1 >= lutSize) return invalidIndex(section, idx1, i + 1);
                    blockData[i + 1] = lut[idx1];
                    if (idx2 >= lutSize) return invalidIndex(section, idx2, i + 2);
                    blockData[i + 2] = lut[idx2];
                    return invalidIndex(section, idx3, i + 3);
                }
                blockData[i] = lut[idx0];
                blockData[i + 1] = lut[idx1];
                blockData[i + 2] = lut[idx2];
                blockData[i + 3] = lut[idx3];
            }
        }

        return true;
    }

    private static boolean deserializeLargePalette(WorldSection section, long ptr, long lut, int lutSize) {
        var blocks = section.data;
        for (int i = 0; i < WorldSection.SECTION_VOLUME; i++) {
            int index = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr)); ptr += 2;
            if (index >= lutSize) return invalidIndex(section, index, i);
            blocks[i] = MemoryUtil.memGetLong(lut + index * 8L);
        }
        if (section.lvl == 0) {
            int empty = 0;
            for (long block : blocks) empty += Mapper.isAir(block) ? 1 : 0;
            section.nonEmptyBlockCount = WorldSection.SECTION_VOLUME - empty;
        }
        return true;
    }

    private static boolean invalidIndex(WorldSection section, int index, int voxel) {
        Logger.error("Invalid serialized section LUT index: " + index + " at voxel " + voxel + " for " + section.key);
        section.nonEmptyChildren = 0;
        return false;
    }

}
