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
    private static volatile long replayChecksum;
    private static void replay(RocksDB database,ColumnFamilyHandle sections,String compression,boolean spaced) throws Exception {
        var keys=new ArrayList<byte[]>();
        try(var iterator=database.newIterator(sections)) {
            int total=0;for(iterator.seekToFirst();iterator.isValid();iterator.next())total++;iterator.status();
            if(total<2048)throw new IllegalArgumentException("Replay needs at least 2048 sections");
            int ordinal=0,next=0;
            for(iterator.seekToFirst();iterator.isValid()&&next<2048;iterator.next(),ordinal++) {
                int target=spaced?(int)((long)next*(total-1)/2047):next;
                if(ordinal==target){keys.add(iterator.key());next++;}
            }
            iterator.status();
        }
        var digest=java.security.MessageDigest.getInstance("SHA-256");
        long uniform=0,encodedBytes=0;int samples=0;
        var data=org.lwjgl.system.MemoryUtil.memAlloc(PALETTE_OFFSET+VOLUME*8).order(ByteOrder.LITTLE_ENDIAN);
        long[] scratch=new long[VOLUME];
        try {
            {
                for(byte[] key:keys) {
                    byte[] value=database.get(sections,key);digest.update(key);digest.update(ByteBuffer.allocate(4).putInt(value.length).array());digest.update(value);encodedBytes+=value.length;
                    data.clear();if(compression.equals("zstd")) {
                        var compressed=org.lwjgl.system.MemoryUtil.memAlloc(value.length);compressed.put(value).flip();long size=Zstd.ZSTD_decompress(data,compressed);org.lwjgl.system.MemoryUtil.memFree(compressed);
                        if(Zstd.ZSTD_isError(size))throw new IllegalArgumentException(Zstd.ZSTD_getErrorName(size));data.limit(Math.toIntExact(size));
                    }else data.put(value).flip();
                    int palette=(int)(data.getLong(8)&65535);long first=data.getLong(PALETTE_OFFSET+Short.toUnsignedInt(data.getShort(16))*8);boolean same=true;
                    for(int i=0;i<VOLUME;i++)same&=data.getLong(PALETTE_OFFSET+Short.toUnsignedInt(data.getShort(16+i*2))*8)==first;
                    if(same)uniform++;samples++;
                }
            }
            if(samples!=2048)throw new IllegalArgumentException("Replay requires first 2048 sorted records");
            System.out.println("REPLAY_INPUT method="+(spaced?"full-index-equidistant":"lex-prefix")+" sections="+samples+" uniform="+uniform+" compressedBytes="+encodedBytes+" sha256="+java.util.HexFormat.of().formatHex(digest.digest())+" simultaneousDensePayload="+(samples*262144L)+" uniformPayload="+(uniform*262144L));
            var bean=(com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();bean.setThreadAllocatedMemoryEnabled(true);
            System.out.println("round,writePercent,wallNs,threadCpuNs,allocatedBytes,writeCount,writeNsTotal,writeP99Ns,poolArrays");
            for(int writes:new int[]{0,1,10,100})for(int round=-1;round<5;round++) {
                var writeTimes=new long[2048];int writeCount=0;long checksum=0,writeTotal=0;
                long allocated=bean.getThreadAllocatedBytes(Thread.currentThread().threadId()),cpu=bean.getCurrentThreadCpuTime(),started=System.nanoTime();
                {
                    for(int ordinal=0;ordinal<2048;ordinal++) {
                        byte[] key=keys.get(ordinal),value=database.get(sections,key);long sectionKey=ByteBuffer.wrap(key).getLong();data.clear();
                        if(compression.equals("zstd")) {
                            var compressed=org.lwjgl.system.MemoryUtil.memAlloc(value.length);compressed.put(value).flip();long size=Zstd.ZSTD_decompress(data,compressed);org.lwjgl.system.MemoryUtil.memFree(compressed);
                            if(Zstd.ZSTD_isError(size))throw new IllegalArgumentException(Zstd.ZSTD_getErrorName(size));data.limit(Math.toIntExact(size));
                        }else data.put(value).flip();
                        var section=me.cortex.voxy.common.world.WorldSection._createRawUntrackedUnsafeSection((int)(sectionKey>>>60),(int)(sectionKey<<36>>40),(int)(sectionKey<<4>>56),(int)(sectionKey<<12>>40));section.acquire();
                        try {
                            var memory=me.cortex.voxy.common.util.MemoryBuffer.createUntrackedUnfreeableRawFrom(org.lwjgl.system.MemoryUtil.memAddress(data),data.remaining());
                            if(!me.cortex.voxy.common.world.SaveLoadSystem3.deserialize(section,memory))throw new IllegalArgumentException("Real deserialize rejected section");
                            section.copyDataTo(scratch);checksum^=scratch[ordinal%VOLUME];
                            if((ordinal*37%100)<writes) {
                                long writeStart=System.nanoTime();section.set(0,0,0,scratch[0]^0x0100000000000000L);long elapsed=System.nanoTime()-writeStart;writeTimes[writeCount++]=elapsed;writeTotal+=elapsed;
                            }
                            var saved=me.cortex.voxy.common.world.SaveLoadSystem3.serialize(section);checksum^=saved.size;
                        }finally{section.release();}
                    }
                }
                long elapsed=System.nanoTime()-started,cpuElapsed=bean.getCurrentThreadCpuTime()-cpu,allocation=bean.getThreadAllocatedBytes(Thread.currentThread().threadId())-allocated;
                java.util.Arrays.sort(writeTimes,0,writeCount);long p99=writeCount==0?0:writeTimes[(int)Math.ceil(writeCount*.99)-1];
                var field=me.cortex.voxy.common.world.WorldSection.class.getDeclaredField("ARRAY_REUSE_CACHE");field.setAccessible(true);int pool=((java.util.Deque<?>)field.get(null)).size();replayChecksum=checksum;
                System.out.println(round+","+writes+","+elapsed+","+cpuElapsed+","+allocation+","+writeCount+","+writeTotal+","+p99+","+pool);
            }
        }finally{org.lwjgl.system.MemoryUtil.memFree(data);}
    }

    public static void main(String[] args) throws Exception {
        if ((args.length != 2&&args.length!=3) || !(args[1].equals("zstd") || args[1].equals("none")) || (args.length==3&&!args[2].equals("replay")&&!args[2].equals("replay-spaced")))
            throw new IllegalArgumentException("Usage: UniformCacheCensus <storage directory> <zstd|none> [replay]");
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
                if(args.length==3){replay(database,sections,args[1],args[2].equals("replay-spaced"));return;}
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
