import java.lang.reflect.*;
import java.util.*;
import sun.misc.Unsafe;
import org.lwjgl.system.MemoryUtil;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.building.RenderDataFactory;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.other.Mapper;

/** Real mesh emission: layered coverage, merge axes, section edges, and coarse exclusion. */
public class LayeredMeshCheck {
    static Field field(Class<?> c, String n) throws Exception { var f=c.getDeclaredField(n);f.setAccessible(true);return f; }
    static class World extends WorldEngine {
        WorldSection neighbor;
        World(){super(null);}
        @Override public WorldSection acquire(int l,int x,int y,int z){neighbor.acquire();return neighbor;}
    }
    public static void main(String[] args) throws Exception {
        var u=(Unsafe)field(Unsafe.class,"theUnsafe").get(null);
        var models=(ModelFactory)u.allocateInstance(ModelFactory.class);
        field(ModelFactory.class,"renderMappings").set(models,new int[]{0,1,2});
        field(ModelFactory.class,"fluidStateLUT").set(models,new int[3]);
        field(ModelFactory.class,"waterModels").set(models,new boolean[3]);
        field(ModelFactory.class,"sourceWaterBlocks").set(models,new byte[]{1,1,1});
        long cube=1L<<54;for(int f=0;f<6;f++)cube|=7L<<(8*f);
        long[] metadata={0,0,cube};field(ModelFactory.class,"metadataCache").set(models,metadata);
        long[][][] layers=new long[3][][];layers[1]=new long[6][];field(ModelFactory.class,"faceLayers").set(models,layers);
        var world=(World)u.allocateInstance(World.class);world.neighbor=WorldSection._createRawUntrackedUnsafeSection(0,0,0,0);world.neighbor.acquire();
        var mesher=new RenderDataFactory(world,models,false);int cases=0;
        try {
            for(int level=0;level<2;level++)for(int face=0;face<6;face++)for(boolean splitX:new boolean[]{false,true})for(boolean edge:new boolean[]{false,true}) {
                int axis=face/2;
                for(int f=0;f<6;f++)layers[1][f]=null;
                int first=splitX?0xF070:0x70F0,second=splitX?0xF0F8:0xF8F0;
                layers[1][face]=new long[]{(100L<<32)|first,(101L<<32)|(32<<16)|second};
                long meta=1L<<59;for(int f=0;f<6;f++)meta|=(f==face?22L:255L)<<(f*8);metadata[1]=meta;
                var section=WorldSection._createRawUntrackedUnsafeSection(level,0,0,0);section.acquire();
                try {
                    Arrays.fill(section._unsafeGetRawDataArray(),Mapper.airWithLight(15));
                    Arrays.fill(world.neighbor._unsafeGetRawDataArray(),Mapper.composeMappingId((byte)15,2,0));
                    int plane=edge?(face%2==0?0:31):8;
                    for(int y=4;y<6;y++)for(int x=3;x<6;x++) {
                        int bx=axis==2?plane:x,by=axis==0?plane:axis==1?y:x,bz=axis==1?plane:axis==0?y:y;
                        section._unsafeGetRawDataArray()[WorldSection.getIndex(bx,by,bz)]=Mapper.composeMappingId((byte)15,1,0);
                        if(!edge){int nx=bx+(axis==2?(face%2==0?-1:1):0),ny=by+(axis==0?(face%2==0?-1:1):0),nz=bz+(axis==1?(face%2==0?-1:1):0);section._unsafeGetRawDataArray()[WorldSection.getIndex(nx,ny,nz)]=Mapper.composeMappingId((byte)15,2,0);}
                    }
                    var mesh=mesher.generateMesh(section);
                    try {
                        int count=0,area=0;
                        for(long p=0;p<mesh.geometryBuffer.size;p+=8){long q=MemoryUtil.memGetLong(mesh.geometryBuffer.address+p);int id=(int)(q>>>26)&65535;
                            if(level!=0&&!edge&&id==1)throw new AssertionError("Coarse neighbour occlusion changed");
                            if(id<100)continue;
                            if(level!=0||(q&7)!=face||((q>>>42)&15)!=0)throw new AssertionError("Layer format");
                            int length=(int)(q>>>3)&15,width=(int)(q>>>7)&15;length++;width++;
                            if(splitX?length!=1:width!=1)throw new AssertionError("Merged across partial face");
                            area+=length*width;count++;
                        }
                        if(level==0&&(count!=(splitX?6:4)||area!=12))throw new AssertionError("Layer mesh "+level+"/"+face+"/"+splitX+"/"+edge+" count="+count+" area="+area);
                        if(level!=0&&count!=0)throw new AssertionError("Coarse layers");
                    }finally{mesh.free();}
                }finally{section.release();}
                cases++;
            }
        }finally{mesher.free();world.neighbor.release();}
        System.out.println("LAYERED_MESH_PASS cases="+cases);
    }
}
