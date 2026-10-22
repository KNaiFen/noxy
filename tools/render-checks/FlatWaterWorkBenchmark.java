import java.lang.reflect.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import org.rocksdb.*;
import org.lwjgl.util.zstd.Zstd;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.building.RenderDataFactory;
import me.cortex.voxy.common.world.*;
import sun.misc.Unsafe;
import com.google.gson.*;

/** Fixed persisted real sections and metadata; complete single-worker meshes measured in CPU time. */
public class FlatWaterWorkBenchmark {
    static Field field(Class<?> t,String n)throws Exception{var f=t.getDeclaredField(n);f.setAccessible(true);return f;}
    static class World extends WorldEngine {
        HashMap<Long,WorldSection> data;
        World(){super(null);}
        @Override public WorldSection acquire(int l,int x,int y,int z){var s=data.get(WorldEngine.getWorldSectionId(l,x,y,z));if(s==null)throw new IllegalStateException("Missing fixed neighbor");s.acquire();return s;}
    }
    public static void main(String[] args)throws Exception{
        RocksDB.loadLibrary();var descriptors=new ArrayList<ColumnFamilyDescriptor>();var handles=new ArrayList<ColumnFamilyHandle>();
        try(var o=new Options()){for(byte[] n:RocksDB.listColumnFamilies(o,args[0]))descriptors.add(new ColumnFamilyDescriptor(n,new ColumnFamilyOptions()));}
        var u=(Unsafe)field(Unsafe.class,"theUnsafe").get(null);var world=(World)u.allocateInstance(World.class);world.data=new HashMap<>();var targets=new ArrayList<WorldSection>();var waterBlocks=new HashSet<Integer>();int maxBlock=0;
        try(var options=new DBOptions();var db=RocksDB.openReadOnly(options,args[0],descriptors,handles)){
            ColumnFamilyHandle sections=null,mappings=null;for(var h:handles){if(new String(h.getName()).equals("world_sections"))sections=h;if(new String(h.getName()).equals("id_mappings"))mappings=h;}
            for(int l=0;l<=2;l++)for(int sx=8;sx<=9;sx++){
                int tx=l==0?sx*2:sx,tz=l==0?42:l==1?21:10;var target=WorldSection._createRawUntrackedUnsafeSection(l,tx,0,tz);long targetKey=target.key;
                for(int[] offset:new int[][]{{0,0,0},{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}}){
                    long key=WorldEngine.getWorldSectionId(l,tx+offset[0],offset[1],tz+offset[2]);if(world.data.containsKey(key))continue;byte[] bytes=db.get(sections,ByteBuffer.allocate(8).putLong(key).array());
                    var section=WorldSection._createRawUntrackedUnsafeSection(l,tx+offset[0],offset[1],tz+offset[2]);section.acquire();world.data.put(key,section);if(bytes==null)continue;
                    var data=org.lwjgl.system.MemoryUtil.memAlloc(16+65536+32768*8).order(ByteOrder.LITTLE_ENDIAN);var compressed=org.lwjgl.system.MemoryUtil.memAlloc(bytes.length);compressed.put(bytes).flip();
                    try{long size=Zstd.ZSTD_decompress(data,compressed);if(Zstd.ZSTD_isError(size))throw new IllegalStateException(Zstd.ZSTD_getErrorName(size));
                        long[] raw=section._unsafeGetRawDataArray();for(int i=0;i<32768;i++){long word=data.getLong(16+65536+Short.toUnsignedInt(data.getShort(16+i*2))*8);raw[i]=word;maxBlock=Math.max(maxBlock,(int)(word>>>27)&0xfffff);}
                    }finally{org.lwjgl.system.MemoryUtil.memFree(data);org.lwjgl.system.MemoryUtil.memFree(compressed);}
                }
                targets.add(world.data.get(targetKey));
            }
            for(int block=1;block<=maxBlock;block++){
                byte[] bytes=db.get(mappings,ByteBuffer.allocate(4).putInt(block|(1<<30)).array());if(bytes==null)continue;
                String name=net.minecraft.nbt.NbtIo.readCompressed(new java.io.ByteArrayInputStream(bytes)).getCompound("block_state").getString("Name");
                if(Set.of("minecraft:water","minecraft:kelp","minecraft:kelp_plant","minecraft:seagrass","minecraft:tall_seagrass").contains(name))waterBlocks.add(block);
            }
        }finally{for(var h:handles)h.close();for(var d:descriptors)d.getOptions().close();}
        var models=(ModelFactory)u.allocateInstance(ModelFactory.class);var gson=new Gson();var captured=JsonParser.parseString(Files.readString(Path.of(args[1]))).getAsJsonObject().getAsJsonObject("snapshot").getAsJsonObject("cpuModelData");
        int[] ids=gson.fromJson(captured.get("mappings"),int[].class),fluid=gson.fromJson(captured.get("fluidLUT"),int[].class);long[] metadata=gson.fromJson(captured.get("metadata"),long[].class);boolean[] water=new boolean[metadata.length];for(int id:waterBlocks)if(ids[id]>=0)water[ids[id]]=true;
        field(ModelFactory.class,"renderMappings").set(models,ids);field(ModelFactory.class,"metadataCache").set(models,metadata);field(ModelFactory.class,"fluidStateLUT").set(models,fluid);field(ModelFactory.class,"waterModels").set(models,water);byte[] source=new byte[ids.length];Arrays.fill(source,(byte)1);for(int id:waterBlocks)source[id]=2;field(ModelFactory.class,"sourceWaterBlocks").set(models,source);
        var digest=java.security.MessageDigest.getInstance("SHA-256");for(var section:targets)for(long value:section._unsafeGetRawDataArray())digest.update(ByteBuffer.allocate(8).putLong(value).array());
        var factory=new RenderDataFactory(world,models,false);long checksum=0;for(int round=0;round<12;round++)for(var section:targets){var mesh=factory.generateMesh(section);checksum+=mesh.isEmpty()?0:mesh.geometryBuffer.size/8;mesh.free();}
        var bean=java.lang.management.ManagementFactory.getThreadMXBean();long cpu=bean.getCurrentThreadCpuTime(),wall=System.nanoTime(),quads=0;int batches=Integer.parseInt(args[2]);
        for(int round=0;round<batches;round++)for(var section:targets){var mesh=factory.generateMesh(section);quads+=mesh.isEmpty()?0:mesh.geometryBuffer.size/8;mesh.free();}
        System.out.println("WATER_FULL_MESH_WORK sections="+targets.size()+" batches="+batches+" cpuNs="+(bean.getCurrentThreadCpuTime()-cpu)+" wallNs="+(System.nanoTime()-wall)+" quads="+quads+" checksum="+checksum+" inputSHA256="+java.util.HexFormat.of().formatHex(digest.digest()));factory.free();for(var section:world.data.values())section.release();
    }
}
