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
        Runnable beforeRead;
        NeighborWorld(){super(null);}
        @Override public WorldSection acquire(int level,int x,int y,int z){if(beforeRead!=null){var hook=beforeRead;beforeRead=null;hook.run();}neighbor.acquire();return neighbor;}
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
        // An interior voxel reads no neighbouring section; unrelated writes must not discard it.
        Arrays.fill(section._unsafeGetRawDataArray(),Mapper.AIR);
        section._unsafeGetRawDataArray()[WorldSection.getIndex(1,1,1)]=stone;
        var interior=factory.generateMesh(section);var interiorCache=interior.clone();
        if(field(BuiltSection.class,"neighborGenerations").get(interior)!=null)throw new AssertionError("Interior allocated neighbour snapshot");
        coverage.meshBegin(2,0,0,1);coverage.meshEnd(2,0,0,1);
        if(!interior.isCurrent()||!interiorCache.isCurrent())throw new AssertionError("Unread neighbour invalidated interior");
        coverage.meshBegin(0,0,0,1);
        if(interior.isCurrent())throw new AssertionError("Own write accepted");
        coverage.meshEnd(0,0,0,1);interior.free();interiorCache.free();
        // Each real boundary must retain only its corresponding dependency, including cached results.
        for(int face=0;face<6;face++){
            Arrays.fill(section._unsafeGetRawDataArray(),Mapper.AIR);
            int axis=face>>1,edge=(face&1)==0?0:31;
            section._unsafeGetRawDataArray()[WorldSection.getIndex(axis==0?edge:1,axis==1?edge:1,axis==2?edge:1)]=stone;
            var boundary=factory.generateMesh(section);var copy=boundary.clone();
            if(field(BuiltSection.class,"neighborMask").getInt(boundary)!=(1<<face))throw new AssertionError("Wrong boundary mask "+face);
            int other=face^1,delta=(other&1)==0?-2:2;
            int x=axis==0?delta:0,y=axis==1?delta:0,z=axis==2?delta:0;
            coverage.meshBegin(x,z,y,y+1);coverage.meshEnd(x,z,y,y+1);
            if(!boundary.isCurrent()||!copy.isCurrent())throw new AssertionError("Opposite unread boundary rejected");
            delta=(face&1)==0?-2:2;x=axis==0?delta:0;y=axis==1?delta:0;z=axis==2?delta:0;
            coverage.meshBegin(x,z,y,y+1);
            if(boundary.isCurrent()||copy.isCurrent())throw new AssertionError("Read boundary race accepted");
            coverage.meshEnd(x,z,y,y+1);boundary.free();copy.free();
            final int writeX=x,writeY=y,writeZ=z;
            world.beforeRead=()->{coverage.meshBegin(writeX,writeZ,writeY,writeY+1);coverage.meshEnd(writeX,writeZ,writeY,writeY+1);};
            var overlapping=factory.generateMesh(section);
            if(overlapping.isCurrent())throw new AssertionError("Dependency was captured after boundary read "+face);
            overlapping.free();
        }
        // Every axis, negative page borders and every LOD: a write in progress cannot certify a mesh.
        for(int level=0;level<=4;level++)for(int face=0;face<6;face++) {
            long center=CoverageStore.node(level,0,0,0);long[] generations=new long[6];
            for(int f=0;f<6;f++)generations[f]=coverage.neighborMeshGeneration(center,f);
            var mesh=BuiltSection.empty(center);mesh.stamp(coverage,coverage.meshGeneration(center));mesh.stampNeighbors(generations);
            int span=2<<level,delta=(face&1)==0?-1:span,axis=face>>1;
            int x=axis==0?delta:0,y=axis==1?delta:0,z=axis==2?delta:0;
            coverage.meshBegin(x,z,y,y+1);
            if(mesh.isCurrent())throw new AssertionError("In-flight neighbor accepted "+level+"/"+face);
            coverage.meshEnd(x,z,y,y+1);
            if(mesh.isCurrent())throw new AssertionError("Changed neighbor accepted "+level+"/"+face);
        }
        // Coarse neighbours depend on their facing plane, not every write within the node.
        for(int level=1;level<=4;level++)for(int face=0;face<6;face++)for(int origin:new int[]{-1,0,15}){
            int span=2<<level,axis=face>>1,side=(face&1)==0?-1:1;
            long center=CoverageStore.node(level,origin,origin,origin);
            int[] n={origin,origin,origin};n[axis]+=side;
            long neighborPos=CoverageStore.node(level,n[0],n[1],n[2]);
            long expected=coverage.neighborMeshGeneration(center,face);
            // Both an interior column and the opposite plane leave the dependency current.
            for(int coordinate:new int[]{1,side<0?0:span-1}){
                int[] xyz={n[0]*span+1,n[1]*span+1,n[2]*span+1};xyz[axis]=n[axis]*span+coordinate;
                coverage.meshBegin(xyz[0],xyz[2],xyz[1],xyz[1]+1);
                if(coverage.neighborMeshGeneration(center,face)!=expected)throw new AssertionError("Unread coarse plane invalidated "+level+"/"+face);
                if((coverage.meshGeneration(neighborPos)&1)==0)throw new AssertionError("Own generation did not track write");
                coverage.meshEnd(xyz[0],xyz[2],xyz[1],xyz[1]+1);
                if(coverage.neighborMeshGeneration(center,face)!=expected)throw new AssertionError("Interior end invalidated plane");
            }
            int[] xyz={n[0]*span+1,n[1]*span+1,n[2]*span+1};xyz[axis]=n[axis]*span+(side<0?span-1:0);
            coverage.meshBegin(xyz[0],xyz[2],xyz[1],xyz[1]+1);
            if((coverage.neighborMeshGeneration(center,face)&1)==0)throw new AssertionError("Facing write not marked in progress");
            coverage.meshEnd(xyz[0],xyz[2],xyz[1],xyz[1]+1);
            long latest=coverage.neighborMeshGeneration(center,face);
            if(latest==expected||(latest&1)!=0)throw new AssertionError("Facing write not published");
        }
        // Lighting-only voxels still carry children and their own race stamp. Do
        // not use child occupancy as a proxy for the actual geometry being empty.
        for(int i=0;i<32768;i++)section._unsafeGetRawDataArray()[i]=Mapper.airWithLight((byte)i);
        section._unsafeSetNonEmptyChildren((byte)255);
        var empty=factory.generateMesh(section);
        if(!empty.isEmpty()||!empty.isCurrent()||empty.childExistence!=(byte)255)throw new AssertionError("Lighting-only children");
        coverage.meshBegin(0,0,0,1);
        section._unsafeGetRawDataArray()[32767]=stone;
        coverage.meshEnd(0,0,0,1);
        if(empty.isCurrent())throw new AssertionError("Air shortcut certified a concurrent write");
        var lastVoxel=factory.generateMesh(section);
        if(lastVoxel.isEmpty())throw new AssertionError("Last voxel was omitted");
        empty.free();lastVoxel.free();
        factory.free();neighbor.release();
        field(WorldSection.class,"tracker").set(section,null);section.release();coverage.closeUnconfirmed();
        System.out.println("NEIGHBOR_MESH_RACE_PASS six faces preserved after late/cached results; all axes/LODs; storage generation unchanged");
    }
}
