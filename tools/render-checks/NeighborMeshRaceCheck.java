import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.ISectionWatcher;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.client.core.rendering.hierachical.NodeManager;
import me.cortex.voxy.client.core.rendering.section.geometry.IGeometryManager;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.remote.CoverageStore;
import sun.misc.Unsafe;

/** Real boundary meshing and out-of-order results, without a game or GL context. */
public class NeighborMeshRaceCheck {
    static final Unsafe U;
    static {try {var f=Unsafe.class.getDeclaredField("theUnsafe");f.setAccessible(true);U=(Unsafe)f.get(null);}catch(Exception e){throw new ExceptionInInitializerError(e);}}
    static Field field(Class<?> c,String name)throws Exception {var f=c.getDeclaredField(name);f.setAccessible(true);return f;}
    public static class NeighborWorld extends WorldEngine {
        WorldSection neighbor;
        NeighborWorld(){super(null);}
        @Override public WorldSection acquire(int level,int x,int y,int z){neighbor.acquire();return neighbor;}
    }
    public static void main(String[] args)throws Exception {
        var coverage=new CoverageStore(Path.of("neighbor-mesh-coverage"));coverage.remote(-32,32,64);
        coverage.meshBegin(0,0,0,1);coverage.meshEnd(0,0,0,1);
        long pos=CoverageStore.node(0,0,0,0);
        var models=(ModelFactory)U.allocateInstance(ModelFactory.class);
        var raw=new int[4];Arrays.fill(raw,1);field(ModelFactory.class,"renderMappings").set(models,raw);
        field(ModelFactory.class,"metadataCache").set(models,new long[]{0,(64L<<48)|0x070707070707L});
        var world=(NeighborWorld)U.allocateInstance(NeighborWorld.class);world.setCoverage(coverage);
        var neighbor=WorldSection._createRawUntrackedUnsafeSection(0,1,0,0);neighbor.acquire();world.neighbor=neighbor;
        Arrays.fill(neighbor._unsafeGetRawDataArray(),Mapper.AIR);
        long stone=Mapper.composeMappingId((byte)15,1,0);
        neighbor._unsafeGetRawDataArray()[WorldSection.getIndex(0,1,1)]=stone;
        var tracker=(ActiveSectionTracker)U.allocateInstance(ActiveSectionTracker.class);field(ActiveSectionTracker.class,"engine").set(tracker,world);
        var ctor=WorldSection.class.getDeclaredConstructor(int.class,int.class,int.class,int.class,ActiveSectionTracker.class);ctor.setAccessible(true);
        var section=ctor.newInstance(0,0,0,0,tracker);section.acquire();
        Arrays.fill(section._unsafeGetRawDataArray(),Mapper.AIR);
        section._unsafeGetRawDataArray()[WorldSection.getIndex(31,1,1)]=stone;
        var factory=new RenderDataFactory(world,models,false);
        var old=factory.generateMesh(section);var cached=old.clone();long before=coverage.meshGeneration(pos);
        coverage.meshBegin(2,0,0,1);
        neighbor._unsafeGetRawDataArray()[WorldSection.getIndex(0,1,1)]=Mapper.AIR;
        coverage.meshEnd(2,0,0,1);
        var fresh=factory.generateMesh(section);
        if(old.isCurrent()||cached.isCurrent()||!fresh.isCurrent())throw new AssertionError("Boundary/cache generations");
        if(coverage.meshGeneration(pos)!=before||!coverage.saved(pos,before))throw new AssertionError("Neighbor invalidation changed storage generation");
        if(old.geometryBuffer.size!=40||fresh.geometryBuffer.size!=48)throw new AssertionError("Expected five/six boundary faces");
        var acceptedBytes=new AtomicLong();var watching=new HashMap<Long,Integer>();
        var watcher=new ISectionWatcher(){public boolean watch(long p,int t){int v=get(p);watching.put(p,v|t);return (t&~v)!=0;}public boolean unwatch(long p,int t){int v=get(p)&~t;watching.put(p,v);return v==0;}public int get(long p){return watching.getOrDefault(p,0);}};
        var geometry=new IGeometryManager(){public int uploadSection(BuiltSection s){acceptedBytes.set(s.geometryBuffer.size);s.free();return 1;}public int uploadReplaceSection(int oldId,BuiltSection s){acceptedBytes.set(s.geometryBuffer.size);s.free();return oldId;}public void removeSection(int id){}public void downloadAndRemove(int id,Consumer<BuiltSection> callback){}};
        var nodes=new NodeManager(1024,geometry,watcher);nodes.setTLNCallbacks(i->{},i->{});nodes.insertTopLevelNode(pos);
        nodes.processGeometryResult(fresh);nodes.processGeometryResult(old);nodes.processGeometryResult(cached);
        if(acceptedBytes.get()!=48)throw new AssertionError("Late boundary result replaced current geometry");
        nodes.removeTopLevelNode(pos);
        // Every axis, negative page borders and every LOD: a write in progress cannot certify a mesh.
        for(int level=0;level<=4;level++)for(int face=0;face<6;face++) {
            long center=CoverageStore.node(level,0,0,0);long[] generations=new long[6];
            for(int f=0;f<6;f++)generations[f]=coverage.neighborMeshGeneration(center,f);
            var mesh=BuiltSection.empty(center);mesh.stamp(coverage,coverage.meshGeneration(center));mesh.stampNeighbors(generations);
            int delta=(face&1)==0?-1:1,axis=face>>1,span=2<<level;
            int x=axis==0?delta*span:0,y=axis==1?delta*span:0,z=axis==2?delta*span:0;
            coverage.meshBegin(x,z,y,y+1);
            if(mesh.isCurrent())throw new AssertionError("In-flight neighbor accepted "+level+"/"+face);
            coverage.meshEnd(x,z,y,y+1);
            if(mesh.isCurrent())throw new AssertionError("Changed neighbor accepted "+level+"/"+face);
        }
        factory.free();neighbor.release();
        field(WorldSection.class,"tracker").set(section,null);section.release();coverage.closeUnconfirmed();
        System.out.println("NEIGHBOR_MESH_RACE_PASS six faces preserved after late/cached results; all axes/LODs; storage generation unchanged");
    }
}
