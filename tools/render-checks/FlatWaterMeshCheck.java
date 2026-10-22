import java.lang.reflect.Field;
import java.util.*;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.other.*;
import org.lwjgl.system.MemoryUtil;
import sun.misc.Unsafe;

/** Real CPU meshing: water proofs, partial top exposure, section boundaries and legacy shells. */
public class FlatWaterMeshCheck {
    static Field field(Class<?> type,String name)throws Exception{var f=type.getDeclaredField(name);f.setAccessible(true);return f;}
    static class World extends WorldEngine {
        HashMap<Long,WorldSection> sections;
        World(){super(null);}
        @Override public WorldSection acquire(int level,int x,int y,int z){
            var s=sections.computeIfAbsent(WorldEngine.getWorldSectionId(level,x,y,z),k->{var v=WorldSection._createRawUntrackedUnsafeSection(level,x,y,z);v.acquire();Arrays.fill(v._unsafeGetRawDataArray(),FlatWaterSummary.withCode(0,1));return v;});
            s.acquire();return s;
        }
    }
    static long water(int code,int light,int biome){return FlatWaterSummary.withCode(Mapper.composeMappingId((byte)light,1,biome),code);}
    static void check(boolean value,String message){if(!value)throw new AssertionError(message);}
    static List<Long> quads(RenderDataFactory f,WorldSection section){
        var mesh=f.generateMesh(section);var out=new ArrayList<Long>();
        if(!mesh.isEmpty())for(int i=0;i<mesh.geometryBuffer.size/8;i++)out.add(MemoryUtil.memGetLong(mesh.geometryBuffer.address+i*8L));
        mesh.free();return out;
    }
    public static void main(String[] args)throws Exception{
        var u=(Unsafe)field(Unsafe.class,"theUnsafe").get(null);
        var models=(ModelFactory)u.allocateInstance(ModelFactory.class);
        field(ModelFactory.class,"renderMappings").set(models,new int[]{0,1,2});
        field(ModelFactory.class,"metadataCache").set(models,new long[]{0,(50L<<48)|0x040404040404L,(64L<<48)|0x070707070707L});
        field(ModelFactory.class,"fluidStateLUT").set(models,new int[3]);
        field(ModelFactory.class,"waterModels").set(models,new boolean[]{false,true,false});
        field(ModelFactory.class,"sourceWaterBlocks").set(models,new byte[]{1,2,1});
        var world=(World)u.allocateInstance(World.class);world.sections=new HashMap<>();
        var factory=new RenderDataFactory(world,models,false);int count=0;
        for(int level=0;level<=4;level++)for(int face:new int[]{2,3,4,5}){
            int scale=1<<level,height=Math.min(scale,7),code=height+1;
            var s=world.acquire(level,-1,0,-1);s.release();Arrays.fill(s._unsafeGetRawDataArray(),FlatWaterSummary.withCode(0,1));
            int x=face==4?0:face==5?31:10,z=face==2?0:face==3?31:7,y=2,index=(y<<10)|(z<<5)|x;
            s._unsafeGetRawDataArray()[index]=water(code,240,1);
            int nx=s.x+(face==4?-1:face==5?1:0),nz=s.z+(face==2?-1:face==3?1:0);
            var neighbor=world.acquire(level,nx,0,nz);neighbor.release();Arrays.fill(neighbor._unsafeGetRawDataArray(),FlatWaterSummary.withCode(0,1));
            int ni=(y<<10)|((face==2?31:face==3?0:z)<<5)|(face==4?31:face==5?0:x);
            neighbor._unsafeGetRawDataArray()[ni]=water(code,1,3);
            var qs=quads(factory,s);
            check(qs.stream().noneMatch(q->(q&7)==face),"same-height boundary remains "+level+"/"+face);
            check(qs.stream().anyMatch(q->(q&7)==1&&q<0&&((q>>>42)&15)==scale-height),"top marker "+level);
            for(long q:qs)if(q<0){check(((q>>>26)&65535)==1,"marker pollutes model");check(((q>>>55)&255)==0||((q>>>55)&255)==240,"marker pollutes light");}
            neighbor._unsafeGetRawDataArray()[ni]=water(0,1,3);
            if(level>0)check(quads(factory,s).stream().anyMatch(q->(q&7)==face),"mixed boundary lost certified shell");
            else check(quads(factory,s).stream().noneMatch(q->(q&7)==face),"exact L0 source was not recovered");
            for(long q:quads(factory,s))if((q&7)==face){check(((q>>>16)&31)==y,"side Y transposed");check(((q>>>11)&31)==z,"side Z transposed");}
            var unknown=quads(factory,neighbor);
            if(level>0)check(unknown.stream().anyMatch(q->(q&7)==(face^1)&&q>=0),"mixed boundary lost legacy full-height shell");
            s._unsafeGetRawDataArray()[index+1024]=water(0,1,0);
            qs=quads(factory,s);
            if(height<scale)check(qs.stream().anyMatch(q->(q&7)==1&&q<0),"partial UP hidden by upper representative");
            else check(qs.stream().noneMatch(q->q<0&&(q>>>16&31)==y),"unknown above incorrectly certifies surface");
            neighbor._unsafeGetRawDataArray()[ni]=FlatWaterSummary.withCode(Mapper.composeMappingId((byte)1,2,0),0);
            if(level>0)check(quads(factory,s).stream().anyMatch(q->(q&7)==face),"coarse partial stone erased real shoreline");
            Arrays.fill(s._unsafeGetRawDataArray(),FlatWaterSummary.withCode(0,1));Arrays.fill(neighbor._unsafeGetRawDataArray(),FlatWaterSummary.withCode(0,1));
            count++;
        }
        var body=world.acquire(1,0,0,0);body.release();
        Arrays.fill(body._unsafeGetRawDataArray(),FlatWaterSummary.withCode(0,1));
        int at=(21<<10)|(30<<5)|1;
        body._unsafeGetRawDataArray()[at]=water(3,0,0);
        body._unsafeGetRawDataArray()[at-1]=water(0,0,0); // Real kelp representative's fluid geometry, unknown summary.
        body._unsafeGetRawDataArray()[at+1024]=water(3,0,0);
        var qs=quads(factory,body);
        check(qs.stream().noneMatch(q->(q>>>16&31)==21&&(((q&7)==4&&(q>>>21&31)==1)||((q&7)==5&&(q>>>21&31)==0))),"kelp/full-water body generated internal wall");
        factory.free();for(var s:world.sections.values())s.release();
        System.out.println("FLAT_WATER_MESH_PASS cases="+count);
    }
}
