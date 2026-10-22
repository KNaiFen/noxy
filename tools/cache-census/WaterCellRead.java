import java.nio.*;
import java.util.*;
import org.rocksdb.*;
import org.lwjgl.util.zstd.Zstd;
import net.minecraft.nbt.NbtIo;

/** Targeted read-only persisted water proof inspection. Never constructs a writable backend. */
public class WaterCellRead {
    public static void main(String[] args)throws Exception{
        RocksDB.loadLibrary();var descriptors=new ArrayList<ColumnFamilyDescriptor>();var handles=new ArrayList<ColumnFamilyHandle>();
        try(var options=new Options()){for(byte[] name:RocksDB.listColumnFamilies(options,args[0]))descriptors.add(new ColumnFamilyDescriptor(name,new ColumnFamilyOptions()));}
        try(var options=new DBOptions();var db=RocksDB.openReadOnly(options,args[0],descriptors,handles)){
            ColumnFamilyHandle sections=null,mappings=null;for(var handle:handles){if(new String(handle.getName()).equals("world_sections"))sections=handle;if(new String(handle.getName()).equals("id_mappings"))mappings=handle;}
            int level=Integer.parseInt(args[1]),x=Integer.parseInt(args[2]),y=Integer.parseInt(args[3]),z=Integer.parseInt(args[4]);
            for(int dy=0;dy<=1;dy++)for(int dx=-1;dx<=1;dx++){
                int vx=x+dx,vy=y+dy;long key=me.cortex.voxy.common.world.WorldEngine.getWorldSectionId(level,vx>>5,vy>>5,z>>5);
                byte[] bytes=db.get(sections,ByteBuffer.allocate(8).putLong(key).array());if(bytes==null)throw new IllegalStateException("Missing section");
                var data=org.lwjgl.system.MemoryUtil.memAlloc(16+65536+32768*8).order(ByteOrder.LITTLE_ENDIAN);var compressed=org.lwjgl.system.MemoryUtil.memAlloc(bytes.length);compressed.put(bytes).flip();
                try{
                    long size=Zstd.ZSTD_decompress(data,compressed);if(Zstd.ZSTD_isError(size))throw new IllegalStateException(Zstd.ZSTD_getErrorName(size));data.limit((int)size);
                    int index=((vy&31)<<10)|((z&31)<<5)|(vx&31);long voxel=data.getLong(16+65536+Short.toUnsignedInt(data.getShort(16+index*2))*8);int block=(int)(voxel>>>27)&0xfffff;
                    byte[] mapping=db.get(mappings,ByteBuffer.allocate(4).putInt(block|(1<<30)).array());
                    System.out.println("cell="+vx+","+vy+","+z+" word="+Long.toUnsignedString(voxel)+" code="+((voxel>>>7)&31)+" mapping="+(mapping==null?"AIR":NbtIo.readCompressed(new java.io.ByteArrayInputStream(mapping))));
                }finally{org.lwjgl.system.MemoryUtil.memFree(data);org.lwjgl.system.MemoryUtil.memFree(compressed);}
            }
        }finally{for(var handle:handles)handle.close();for(var d:descriptors)d.getOptions().close();}
    }
}
