import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.remote.*;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.other.Mapper;
import sun.misc.Unsafe;

/** Repeated confirmed vanilla snapshots must not publish mesh or save work. */
public class UnchangedSnapshotCheck {
    static Field field(Class<?> c,String n)throws Exception {var f=c.getDeclaredField(n);f.setAccessible(true);return f;}
    public static class World extends WorldEngine {
        Map<Long,WorldSection> sections;int saves,dirty;Map<Long,Integer> neighbors=new HashMap<>();
        World(){super(null);}
        @Override public WorldSection acquire(int l,int x,int y,int z){
            var s=sections.computeIfAbsent(WorldEngine.getWorldSectionId(l,x,y,z),k->{var v=WorldSection._createRawUntrackedUnsafeSection(l,x,y,z);v.acquire();Arrays.fill(v._unsafeGetRawDataArray(),Mapper.AIR);return v;});
            s.acquire();return s;
        }
        @Override public WorldSection acquireIfExists(int l,int x,int y,int z){var s=sections.get(WorldEngine.getWorldSectionId(l,x,y,z));if(s!=null)s.acquire();return s;}
        @Override public void markDirty(WorldSection section,int flags,int mask){dirty++;neighbors.merge(section.key,mask,(a,b)->a|b);}
        @Override public boolean saveSection(WorldSection section,boolean nonBlocking,boolean acquired){saves++;section.markStored();return true;}
    }
    public static void main(String[] args)throws Exception {
        var u=(Unsafe)field(Unsafe.class,"theUnsafe").get(null);var world=(World)u.allocateInstance(World.class);world.sections=new HashMap<>();world.neighbors=new HashMap<>();field(WorldEngine.class,"isLive").setBoolean(world,true);
        var coverage=new CoverageStore(Path.of("unchanged-snapshot-coverage"));coverage.remote(-32,32,64);world.setCoverage(coverage);
        var source=VoxelizedSection.createEmpty();Random r=new Random(92341);int repetitions=0;
        for(int round=0;round<20;round++){
            int x=r.nextInt(64)-32,y=r.nextInt(16)-8,z=r.nextInt(64)-32;source.setPosition(x,y,z);
            for(int i=0;i<source.section.length;i++)source.section[i]=Mapper.composeMappingId((byte)r.nextInt(256),1+r.nextInt(4),r.nextInt(3));
            source.lvl0NonAirCount=4096;
            long version=round+1;RemoteLodWorld.insertRemoteFull(world,source,version);
            int saves=world.saves,dirty=world.dirty;long[] generations=new long[5];
            for(int l=0;l<5;l++)generations[l]=coverage.meshGeneration(WorldEngine.getWorldSectionId(l,x>>(l+1),y>>(l+1),z>>(l+1)));
            for(int i=0;i<100;i++){coverage.restrict(x,z,y,y+1,version);RemoteLodWorld.insertRemoteFull(world,source,version);repetitions++;}
            if(world.saves!=saves||world.dirty!=dirty)throw new AssertionError("Unchanged snapshot published work");
            for(int l=0;l<5;l++)if(generations[l]!=coverage.meshGeneration(WorldEngine.getWorldSectionId(l,x>>(l+1),y>>(l+1),z>>(l+1))))throw new AssertionError("Unchanged generation");
            // Every mip is checked, including its last cell and negative coordinate offsets.
            for(int l=0;l<5;l++){
                int offset=VoxelizedSection.getBaseIndexForLevel(l)+(4096>>(l*3))-1;source.section[offset]^=1L<<56;
                saves=world.saves;RemoteLodWorld.insertRemoteFull(world,source,version);
                if(world.saves==saves)throw new AssertionError("Changed light/mip omitted: "+l);
            }
            saves=world.saves;coverage.restrict(x,z,y,y+1,version+1);RemoteLodWorld.insertRemoteFull(world,source,version+1);
            if(world.saves!=saves||!coverage.hasFull(x,y,z,version+1))throw new AssertionError("Identical pending revision must confirm coverage without saving");
            saves=world.saves;RemoteLodWorld.insertRemoteFull(world,source,version);if(world.saves!=saves)throw new AssertionError("Stale revision accepted");
            coverage.received(x,y,z,version+1,2,false);RemoteLodWorld.insertRemoteFull(world,source,version+1);
            if(world.saves!=saves||!coverage.hasFull(x,y,z,version+1))throw new AssertionError("Identical coarse values failed to confirm L0 without saving");
            saves=world.saves;
            var missing=world.sections.remove(WorldEngine.getWorldSectionId(4,x>>5,y>>5,z>>5));missing.release();
            RemoteLodWorld.insertRemoteFull(world,source,version+1);if(world.saves==saves)throw new AssertionError("Missing coarse parent not restored");
            Arrays.fill(source.section,Mapper.AIR);source.lvl0NonAirCount=0;RemoteLodWorld.insertRemoteFull(world,source,version+1);
            saves=world.saves;RemoteLodWorld.insertRemoteFull(world,source,version+1);if(world.saves!=saves)throw new AssertionError("Repeated AIR published work");
        }
        source.setPosition(9,3,5);Arrays.fill(source.section,Mapper.composeMappingId((byte)15,1,0));source.lvl0NonAirCount=4096;world.neighbors.clear();
        RemoteLodWorld.insertRemoteFull(world,source,1000);
        for(int l=1;l<=4;l++){
            long key=WorldEngine.getWorldSectionId(l,source.x>>(l+1),source.y>>(l+1),source.z>>(l+1));
            int mask=(2<<l)-1,expected=0;
            if((source.y&mask)==0)expected|=1;if((source.y&mask)==mask)expected|=2;
            if((source.x&mask)==0)expected|=4;if((source.x&mask)==mask)expected|=8;
            if((source.z&mask)==0)expected|=16;if((source.z&mask)==mask)expected|=32;
            if(world.neighbors.getOrDefault(key,0)!=expected)throw new AssertionError("Unrelated coarse neighbor dirtied L"+l);
        }
        source.setPosition(-25,-6,-25);Arrays.fill(source.section,Mapper.composeMappingId((byte)15,1,0));source.lvl0NonAirCount=4096;
        long revision=coverage.revision();int saved=world.saves;RemoteLodWorld.insertFull(world,source,revision);
        if(world.saves-saved!=5||!coverage.hasFull(source.x,source.y,source.z,0)||coverage.revision()!=revision)throw new AssertionError("Local snapshot coverage/save contract");
        coverage.markFull(source.x,source.y,source.z,false);saved=world.saves;
        Arrays.fill(source.section,Mapper.AIR);source.lvl0NonAirCount=0;RemoteLodWorld.insertFull(world,source,revision);
        if(world.saves!=saved)throw new AssertionError("Local stale snapshot replaced exploration");
        RemoteLodWorld.insertFull(world,source,coverage.revision());
        if(world.saves-saved!=5)throw new AssertionError("Local AIR did not erase all parents");
        for(var s:world.sections.values()){if(s.lvl>0){int children=s.getNonEmptyChildren();RemoteLodWorld.occupancy(s);if(children!=s.getNonEmptyChildren())throw new AssertionError("Full receive occupancy");}if(s.getRefCount()!=1)throw new AssertionError("Reference leak");s.release();}coverage.closeUnconfirmed();
        System.out.println("UNCHANGED_SNAPSHOT_PASS repetitions="+repetitions+"; mip/light changes, pending/stale revisions, missing parents, negative coordinates and AIR");
    }
}
