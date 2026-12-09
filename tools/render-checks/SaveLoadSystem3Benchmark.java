import it.unimi.dsi.fastutil.longs.Long2ShortOpenHashMap;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.zip.CRC32C;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.SaveLoadSystem3;
import me.cortex.voxy.common.world.WorldSection;
import org.lwjgl.system.MemoryUtil;

/** Same-JVM comparison for the pre-optimization and current section codec. */
public final class SaveLoadSystem3Benchmark {
    private static final int VOLUME = WorldSection.SECTION_VOLUME;
    private static final VarHandle NON_EMPTY;
    static {
        try {
            NON_EMPTY = MethodHandles.privateLookupIn(WorldSection.class, MethodHandles.lookup())
                    .findVarHandle(WorldSection.class, "nonEmptyBlockCount", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static MemoryBuffer reference(WorldSection section, MemoryBuffer storage, Long2ShortOpenHashMap map) {
        map.clear();
        var buffer = storage.createUntrackedUnfreeableReference();
        long ptr = buffer.address;
        MemoryUtil.memPutLong(ptr, section.key); ptr += 8;
        long metadataPtr = ptr; ptr += 8;
        long blockPtr = ptr; ptr += VOLUME * 2L;
        long[] blocks = section._unsafeGetRawDataArray();
        long prev = blocks[0];
        MemoryUtil.memPutLong(ptr, prev); ptr += 8;
        map.put(prev, (short) 0);
        short mapping = 0;
        for (long block : blocks) {
            if (prev != block) {
                prev = block;
                mapping = map.putIfAbsent(block, (short) map.size());
                if (mapping == -1) {
                    mapping = (short) (map.size() - 1);
                    MemoryUtil.memPutLong(ptr, block); ptr += 8;
                }
            }
            MemoryUtil.memPutShort(blockPtr, mapping); blockPtr += 2;
        }
        long metadata = Integer.toUnsignedLong(map.size()) | ((section.getNonEmptyChildren() & 255L) << 16);
        MemoryUtil.memPutLong(metadataPtr, metadata);
        return buffer.subSize(ptr - buffer.address);
    }

    private static void checkBytes(MemoryBuffer a, MemoryBuffer b) {
        if (a.size != b.size) throw new AssertionError("size mismatch " + a.size + "/" + b.size);
        for (long i = 0; i < a.size; i++) {
            if (MemoryUtil.memGetByte(a.address + i) != MemoryUtil.memGetByte(b.address + i)) {
                throw new AssertionError("serialized byte mismatch at " + i);
            }
        }
    }

    private static boolean referenceDeserialize(WorldSection section, MemoryBuffer buffer) {
        long ptr = buffer.address;
        if (MemoryUtil.memGetLong(ptr) != section.key) return false;
        ptr += 8;
        long metadata = MemoryUtil.memGetLong(ptr); ptr += 8;
        int lutSize = (int) (metadata & 0xFFFF);
        long lut = buffer.address + 16L + VOLUME * 2L;
        section._unsafeSetNonEmptyChildren((byte) ((metadata >>> 16) & 255));
        long[] blocks = section._unsafeGetRawDataArray();
        for (int i = 0; i < VOLUME; i++) {
            int index = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr)); ptr += 2;
            if (index >= lutSize) return false;
            blocks[i] = MemoryUtil.memGetLong(lut + index * 8L);
        }
        if (section.lvl == 0) {
            int nonEmpty = 0;
            for (long block : blocks) if (!Mapper.isAir(block)) nonEmpty++;
            NON_EMPTY.setVolatile(section, nonEmpty);
        }
        return true;
    }

    public static void main(String[] args) {
        for (String kind : new String[] {"uniform", "sparse", "dense"}) {
            var source = WorldSection._createRawUntrackedUnsafeSection(0, 3, -2, 7);
            var target = WorldSection._createRawUntrackedUnsafeSection(0, 3, -2, 7);
            source.acquire(); target.acquire();
            var storage = new MemoryBuffer(16L + VOLUME * 2L + VOLUME * 8L);
            try {
                long[] values = source._unsafeGetRawDataArray();
                long air = 0L, stone = 15L << 27;
                if (kind.equals("uniform")) Arrays.fill(values, air);
                else if (kind.equals("sparse")) {
                    Arrays.fill(values, air);
                    for (int i = 0; i < values.length; i += 4096) values[i] = stone;
                } else {
                    for (int i = 0; i < values.length; i++) values[i] = i * 0x9E3779B97F4A7C15L;
                }
                source._unsafeSetNonEmptyChildren((byte) 0xA5);
                var referenceLut = new Long2ShortOpenHashMap(1024);
                referenceLut.defaultReturnValue((short) -1);
                var expected = reference(source, storage, referenceLut);
                var actual = SaveLoadSystem3.serialize(source);
                checkBytes(expected, actual);
                checkDecode(source, target, referenceDeserialize(target, actual));
                checkDecode(source, target, SaveLoadSystem3.deserialize(target, expected));
                for (int i = 0; i < 2_000; i++) {
                    expected = reference(source, storage, referenceLut);
                    actual = SaveLoadSystem3.serialize(source);
                    referenceDeserialize(target, expected);
                    SaveLoadSystem3.deserialize(target, actual);
                }
                long[] before = new long[9], after = new long[9], beforeRead = new long[9], afterRead = new long[9];
                for (int i = 0; i < before.length; i++) {
                    long start = System.nanoTime();
                    for (int j = 0; j < 200; j++) expected = reference(source, storage, referenceLut);
                    before[i] = System.nanoTime() - start;
                    start = System.nanoTime();
                    for (int j = 0; j < 200; j++) actual = SaveLoadSystem3.serialize(source);
                    after[i] = System.nanoTime() - start;

                    start = System.nanoTime();
                    for (int j = 0; j < 200; j++) if (!referenceDeserialize(target, expected)) throw new AssertionError("reference decode failed");
                    beforeRead[i] = System.nanoTime() - start;
                    start = System.nanoTime();
                    for (int j = 0; j < 200; j++) if (!SaveLoadSystem3.deserialize(target, actual)) throw new AssertionError("optimized decode failed");
                    afterRead[i] = System.nanoTime() - start;
                }
                checkBytes(expected, actual);
                checkDecode(source, target, true);
                var crc = new CRC32C();
                crc.update(actual.asByteBuffer());
                double writeBefore = medianNs(before), writeAfter = medianNs(after);
                double readBefore = medianNs(beforeRead), readAfter = medianNs(afterRead);
                System.out.printf(java.util.Locale.ROOT, "BENCH %s serialize_before_ns=%.1f serialize_after_ns=%.1f serialize_speedup=%.3fx deserialize_before_ns=%.1f deserialize_after_ns=%.1f deserialize_speedup=%.3fx bytes=%d crc32c=%08x voxel_hash=%08x%n",
                        kind, writeBefore, writeAfter, writeBefore / writeAfter, readBefore, readAfter,
                        readBefore / readAfter, actual.size, crc.getValue(), Arrays.hashCode(target._unsafeGetRawDataArray()));
            } finally {
                storage.free();
                source.release(); target.release();
            }
        }
    }

    private static double medianNs(long[] times) {
        Arrays.sort(times);
        return times[times.length / 2] / 200.0;
    }

    private static void checkDecode(WorldSection source, WorldSection target, boolean accepted) {
        int nonEmpty = 0;
        for (long block : source._unsafeGetRawDataArray()) if (!Mapper.isAir(block)) nonEmpty++;
        if (!accepted || !Arrays.equals(source._unsafeGetRawDataArray(), target._unsafeGetRawDataArray())
                || source.getNonEmptyChildren() != target.getNonEmptyChildren() || nonEmpty != target.getNonEmptyBlockCount()) {
            throw new AssertionError("decoded section differs from source");
        }
    }
}
