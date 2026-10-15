import java.io.*;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.function.LongConsumer;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.StorageBackend;
import me.cortex.voxy.common.config.storage.rocksdb.RocksDBStorageBackend;
import me.cortex.voxy.common.config.storage.other.CompressionStorageAdaptor;
import me.cortex.voxy.common.config.compressors.ZSTDCompressor;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.remote.RemoteLodWorld;
import me.cortex.voxy.common.voxelization.VoxelizedSection;

/** Real tracker, mip writes, occupancy, serialization, ZSTD and RocksDB, without a game. */
public final class ReceiveStorageCheck {
    static final class Disk extends StorageBackend {
        final StorageBackend delegate;long reads,hits,writes,readBytes,writeBytes;
        Disk(Path path){delegate=new RocksDBStorageBackend(path.toString());}
        public MemoryBuffer getSectionData(long key,MemoryBuffer scratch){reads++;var value=delegate.getSectionData(key,scratch);if(value!=null){hits++;readBytes+=value.size;}return value;}
        public void setSectionData(long key,MemoryBuffer data){writes++;writeBytes+=data.size;delegate.setSectionData(key,data);}
        public void deleteSectionData(long key){delegate.deleteSectionData(key);}
        public void putIdMapping(int id,ByteBuffer data){delegate.putIdMapping(id,data);}
        public Int2ObjectOpenHashMap<byte[]> getIdMappingsData(){return delegate.getIdMappingsData();}
        public void iteratePositions(int level,LongConsumer consumer){delegate.iteratePositions(level,consumer);}
        public void flush(){delegate.flush();}public void close(){delegate.close();}
    }
    public static void main(String[] args)throws Exception {
        var root=Files.createTempDirectory(Path.of("."),"receive-storage-");var disk=new Disk(root.resolve("rocksdb"));
        var storage=new SectionSerializationStorage(new CompressionStorageAdaptor(new ZSTDCompressor(1),disk));
        var tracker=new ActiveSectionTracker(6,storage::loadSection,2048);
        var source=VoxelizedSection.createEmpty();var cpu=ManagementFactory.getThreadMXBean();
        long start=System.nanoTime(),cpuStart=cpu.getCurrentThreadCpuTime();int columns=0;
        var pending=new LinkedHashMap<Long,WorldSection>();
        var touched=new TreeSet<Long>();boolean storageOpen=true;
        try(var input=new DataInputStream(new BufferedInputStream(Files.newInputStream(Path.of(args[0]))))){
            long entries=Files.size(Path.of(args[0]))/8;
            while(columns<entries){int x=input.readInt(),z=input.readInt();
                for(int y=-4;y<32;y++){
                    source.setPosition(x,y,z);
                    long value=Mapper.composeMappingId((byte)((x^z^y)&255),1+((x+z+y)&3),0);
                    Arrays.fill(source.section,value);
                    for(int level=2;level<=4;level++){
                        var section=tracker.acquire(level,x>>(level+1),y>>(level+1),z>>(level+1),false);
                        touched.add(section.key);
                        try{long status=WorldUpdater.insertSectionLvlIntoWorld(source,section);int children=section.getNonEmptyChildren();RemoteLodWorld.occupancy(section,1<<WorldSection.getChildIndex((x>>level)&1,(y>>level)&1,(z>>level)&1));
                            if((status&1)!=0||children!=section.getNonEmptyChildren()||!section.isStored())if(!pending.containsKey(section.key)){section.acquire();pending.put(section.key,section);}
                        }finally{section.release();}
                    }
                }
                columns++;
                if(columns%16==0||columns==entries){for(var section:pending.values()){storage.saveSection(section);section.markStored();section.release();}pending.clear();}
                if(columns%10000==0)System.out.printf(Locale.ROOT,"STORAGE_WINDOW columns=%d wall_s=%.3f cpu_s=%.3f loads=%d hits=%d saves=%d read_bytes=%d write_bytes=%d heap_bytes=%d%n",columns,(System.nanoTime()-start)/1e9,(cpu.getCurrentThreadCpuTime()-cpuStart)/1e9,disk.reads,disk.hits,disk.writes,disk.readBytes,disk.writeBytes,Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory());
            }
            storage.flush();
            System.out.printf(Locale.ROOT,"STORAGE_DONE columns=%d wall_s=%.3f cpu_s=%.3f loads=%d hits=%d saves=%d read_bytes=%d write_bytes=%d%n",columns,(System.nanoTime()-start)/1e9,(cpu.getCurrentThreadCpuTime()-cpuStart)/1e9,disk.reads,disk.hits,disk.writes,disk.readBytes,disk.writeBytes);
            var digest=java.security.MessageDigest.getInstance("SHA-256");var buffer=ByteBuffer.allocate(32768*8+9);
            for(long key:touched){var section=tracker.acquire(key,false);try{buffer.clear();buffer.putLong(key);buffer.put(section.getNonEmptyChildren());for(long value:section._unsafeGetRawDataArray())buffer.putLong(value);digest.update(buffer.array());}finally{section.release();}}
            byte[] expected=digest.digest();storage.close();storageOpen=false;
            var reopened=new SectionSerializationStorage(new CompressionStorageAdaptor(new ZSTDCompressor(1),new RocksDBStorageBackend(root.resolve("rocksdb").toString())));
            try{for(long key:touched){var section=WorldSection._createRawUntrackedUnsafeSection(WorldEngine.getLevel(key),WorldEngine.getX(key),WorldEngine.getY(key),WorldEngine.getZ(key));section.acquire();try{if(reopened.loadSection(section)!=0)throw new AssertionError("missing reopened section "+key);buffer.clear();buffer.putLong(key);buffer.put(section.getNonEmptyChildren());for(long value:section._unsafeGetRawDataArray())buffer.putLong(value);digest.update(buffer.array());}finally{section.release();}}}finally{reopened.close();}
            if(!Arrays.equals(expected,digest.digest()))throw new AssertionError("RocksDB reopen changed voxel/occupancy data");
            System.out.println("STORAGE_REOPEN_PASS unique_nodes="+touched.size()+" checksum="+HexFormat.of().formatHex(expected));
        }finally{if(storageOpen)storage.close();try(var files=Files.walk(root)){for(var file:files.sorted(Comparator.reverseOrder()).toList())Files.delete(file);}}
    }
}
