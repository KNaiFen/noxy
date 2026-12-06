import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.remote.*;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.other.FlatWaterSummary;
import me.cortex.voxy.common.world.other.Mapper;
import sun.misc.Unsafe;

/** Full and sparse batches retain untouched octants, including AIR replacing coarse data. */
public class OccupancyBatchCheck {
    static Field field(Class<?> c,String n)throws Exception {var f=c.getDeclaredField(n);f.setAccessible(true);return f;}
    public static class World extends WorldEngine {
        Map<Long,WorldSection> sections;int saves,dirty;
        World(){super(null);}
        @Override public WorldSection acquire(int l,int x,int y,int z){
            var section=sections.computeIfAbsent(WorldEngine.getWorldSectionId(l,x,y,z),k->{var s=WorldSection._createRawUntrackedUnsafeSection(l,x,y,z);s.acquire();Arrays.fill(s._unsafeGetRawDataArray(),Mapper.AIR);return s;});
            section.acquire();return section;
        }
        @Override public void markDirty(WorldSection section,int flags,int neighbors){dirty++;}
        @Override public boolean saveSection(WorldSection section,boolean nonBlocking,boolean acquired){saves++;section.markStored();return true;}
    }
    public static void main(String[] args)throws Exception {
        var u=(Unsafe)field(Unsafe.class,"theUnsafe").get(null);var world=(World)u.allocateInstance(World.class);world.sections=new HashMap<>();
        var coverage=new CoverageStore(Path.of("occupancy-batch-coverage"));coverage.remote(-32,32,64);world.setCoverage(coverage);
        var source=VoxelizedSection.createEmpty();long stone=Mapper.composeMappingId((byte)15,1,0);Random random=new Random(123);
        int checked=0;
        for(int minimum=0;minimum<=4;minimum++)for(int round=0;round<30;round++) {
            var batch=new RemoteLodWorld.Batch(world);
            for(int member=0;member<8;member++){
                int x=random.nextInt(16)-8,y=random.nextInt(8)-4,z=random.nextInt(16)-8;
                source.setPosition(x,y,z);Arrays.fill(source.section,round%2==0?stone:Mapper.AIR);source.lvl0NonAirCount=round%2==0?4096:0;
                synchronized(coverage){RemoteLodWorld.insertSparse(world,source,minimum,1+minimum*30+round,round%2!=0,batch);}
            }
            batch.finish();
            for(var section:world.sections.values())if(section.lvl>0){int before=section.getNonEmptyChildren()&255;RemoteLodWorld.occupancy(section);if(before!=(section.getNonEmptyChildren()&255))throw new AssertionError("Incremental occupancy differs from full scan");checked++;}
        }
        // Match a network batch: adjacent columns share parents until the bounded flush.
        var adjacent=new RemoteLodWorld.Batch(world);int savesBefore=world.saves;
        var pendingField=field(RemoteLodWorld.Batch.class,"pending");int peak=0;
        for(int column=0;column<128;column++){
            for(int y=-4;y<20;y++){
                source.setPosition(column&15,y,column>>4);Arrays.fill(source.section,stone);source.lvl0NonAirCount=4096;
                synchronized(coverage){RemoteLodWorld.insertSparse(world,source,0,1000,false,adjacent);}
            }
            adjacent.publish();
            for(var section:world.sections.values())if(section.lvl>0){int before=section.getNonEmptyChildren()&255;RemoteLodWorld.occupancy(section);if(before!=(section.getNonEmptyChildren()&255))throw new AssertionError("Network publication delayed occupancy");}
            int retained=((Map<?,?>)pendingField.get(adjacent)).size();peak=Math.max(peak,retained);adjacent.flushIfFull();
            if(retained>=64&&!((Map<?,?>)pendingField.get(adjacent)).isEmpty())throw new AssertionError("64-node writeback boundary did not flush");
        }
        adjacent.finish();
        if(!((Map<?,?>)pendingField.get(adjacent)).isEmpty()||world.saves<=savesBefore)throw new AssertionError("Bounded batch did not finish");
        for(var section:world.sections.values())if(section.lvl>0){int before=section.getNonEmptyChildren()&255;RemoteLodWorld.occupancy(section);if(before!=(section.getNonEmptyChildren()&255))throw new AssertionError("Adjacent batch occupancy mismatch");}
        System.out.println("OCCUPANCY_ADJACENT_PASS columns=128 peak_pending="+peak+" published="+(world.saves-savesBefore));
        int beforeRepeat=world.saves,dirtyBefore=world.dirty;
        var repeated=new RemoteLodWorld.Batch(world);
        for(int y=-4;y<20;y++){source.setPosition(0,y,0);Arrays.fill(source.section,stone);source.lvl0NonAirCount=4096;RemoteLodWorld.insertSparse(world,source,0,1000,false,repeated);}
        repeated.finish();
        if(world.saves!=beforeRepeat||world.dirty<=dirtyBefore)throw new AssertionError("Unchanged stored data must publish coverage without saving");
        if(world.dirty==0||world.saves>world.dirty)throw new AssertionError("Batch publication lost");

        long litAir=Mapper.composeMappingId((byte)0xf0,0,0),summaryAir=FlatWaterSummary.withCode(litAir,1);
        var edges=new RemoteLodWorld.Batch(world);
        for(int y=-1;y<=0;y++){
            int x=-64,z=-64,child=1<<WorldSection.getChildIndex((x>>1)&1,(y>>1)&1,(z>>1)&1);
            var target=world.acquire(1,x>>2,y>>2,z>>2);
            try{
                // AIR in a neighbor within the same octant, then after publication, then over the same cells in one batch.
                for(int step=0;step<3;step++){
                    synchronized(coverage){
                        if(step!=1){
                            source.setPosition(x,y,z);Arrays.fill(source.section,Mapper.AIR);
                            source.section[VoxelizedSection.getBaseIndexForLevel(1)]=stone;
                            RemoteLodWorld.insertSparse(world,source,1,1001,false,edges);
                        }
                        source.setPosition(x+(step==0?1:0),y,z);
                        Arrays.fill(source.section,step==2?summaryAir:litAir);
                        RemoteLodWorld.insertSparse(world,source,1,1001,true,edges);
                        edges.publish();
                    }
                    int actual=target.getNonEmptyChildren()&255;
                    RemoteLodWorld.occupancy(target);
                    if(actual!=(step==0?child:0)||actual!=(target.getNonEmptyChildren()&255))
                        throw new AssertionError("AIR/solid occupancy differs at y="+y+", step="+step);
                }
                edges.finish();
                target.markStored();
                target._unsafeSetNonEmptyChildren((byte)child); // Stale positive bit with unchanged AIR on disk.
                int beforeRepair=world.saves;
                synchronized(coverage){RemoteLodWorld.insertSparse(world,source,1,1001,true,edges);edges.publish();}
                int repaired=target.getNonEmptyChildren()&255;
                RemoteLodWorld.occupancy(target);
                if(repaired!=0||repaired!=(target.getNonEmptyChildren()&255))
                    throw new AssertionError("Unchanged AIR did not repair a stale stored mask");
                edges.finish();
                if(world.saves!=beforeRepair+1)throw new AssertionError("Repaired occupancy must be saved once");
            }finally{edges.abort();target.release();}
        }
        for(var section:world.sections.values()){if(section.getRefCount()!=1)throw new AssertionError("Batch reference leak");section.release();}coverage.closeUnconfirmed();
        System.out.println("OCCUPANCY_BATCH_PASS minimum L0-L4, negative pages, mixed octants, same-batch lit/summary AIR, stale stored mask, randomized full-scan comparisons="+checked);
    }
}
