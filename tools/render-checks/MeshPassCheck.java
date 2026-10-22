import java.lang.reflect.*;
import java.util.*;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.other.Mapper;
import org.lwjgl.system.MemoryUtil;
import sun.misc.Unsafe;

/** Skipped material passes must produce exactly the same encoded quads as all passes. */
public class MeshPassCheck {
    static Field field(Class<?> c,String name)throws Exception{var f=c.getDeclaredField(name);f.setAccessible(true);return f;}
    static class World extends WorldEngine {
        WorldSection neighbor;World(){super(null);}
        @Override public WorldSection acquire(int l,int x,int y,int z){neighbor.acquire();return neighbor;}
    }
    public static void main(String[] args)throws Exception {
        var unsafe=(Unsafe)field(Unsafe.class,"theUnsafe").get(null);
        var models=(ModelFactory)unsafe.allocateInstance(ModelFactory.class);
        field(ModelFactory.class,"renderMappings").set(models,new int[]{0,1,2,3,4});
        field(ModelFactory.class,"metadataCache").set(models,new long[]{0,(64L<<48)|0x070707070707L,(2L<<48)|0x040404040404L,(18L<<48)|0x040404040404L,(8L<<48)|0x040404040404L});
        field(ModelFactory.class,"fluidStateLUT").set(models,new int[]{0,0,0,3,3});
        field(ModelFactory.class,"waterModels").set(models,new boolean[5]);
        field(ModelFactory.class,"sourceWaterBlocks").set(models,new byte[]{1,1,1,1,1});
        var world=(World)unsafe.allocateInstance(World.class);world.neighbor=WorldSection._createRawUntrackedUnsafeSection(0,0,0,0);world.neighbor.acquire();
        Arrays.fill(world.neighbor._unsafeGetRawDataArray(),Mapper.airWithLight((byte)15));
        var section=WorldSection._createRawUntrackedUnsafeSection(0,0,0,0);section.acquire();
        var factory=new RenderDataFactory(world,models,false);
        var yz=RenderDataFactory.class.getDeclaredMethod("generateYZFaces",int.class);yz.setAccessible(true);
        var x=RenderDataFactory.class.getDeclaredMethod("generateXFaces",int.class);x.setAccessible(true);
        int[] counters=(int[])field(RenderDataFactory.class,"quadCounters").get(factory);
        long ptr=field(RenderDataFactory.class,"quadBufferPtr").getLong(factory);
        var random=new Random(1902);int rounds=100;
        for(int round=0;round<rounds;round++){
            long[] raw=section._unsafeGetRawDataArray();Arrays.fill(raw,Mapper.airWithLight((byte)15));
            for(int i=0;i<raw.length;i++)if(random.nextInt(16)<(round%4+1))raw[i]=Mapper.composeMappingId((byte)random.nextInt(256),round%5==4?1+random.nextInt(4):1+round%4,0);
            var mesh=factory.generateMesh(section);int[] expected=counters.clone();long[][] quads=new long[8][];
            for(int bucket=0;bucket<8;bucket++){quads[bucket]=new long[expected[bucket]];for(int i=0;i<expected[bucket];i++)quads[bucket][i]=MemoryUtil.memGetLong(ptr+(bucket*65536L+i)*8);}
            Arrays.fill(counters,0);field(RenderDataFactory.class,"quadCount").setInt(factory,0);
            yz.invoke(factory,7);x.invoke(factory,7);
            if(!Arrays.equals(expected,counters))throw new AssertionError("Quad count/material "+round);
            for(int bucket=0;bucket<8;bucket++)for(int i=0;i<expected[bucket];i++)if(quads[bucket][i]!=MemoryUtil.memGetLong(ptr+(bucket*65536L+i)*8))throw new AssertionError("Quad bytes/material "+round);
            mesh.free();
        }
        factory.free();section.release();world.neighbor.release();
        System.out.println("MESH_PASS_PASS rounds="+rounds+" opaque, translucent, fluid, waterlogged and mixed; exact quad bytes");
    }
}
