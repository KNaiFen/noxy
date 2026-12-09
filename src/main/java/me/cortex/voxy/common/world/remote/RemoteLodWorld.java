package me.cortex.voxy.common.world.remote;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.other.Mapper;

/** Native sparse writes and the corresponding occupancy, coverage and publication. */
public final class RemoteLodWorld {
    private static final ThreadLocal<Boolean> BACKGROUND=ThreadLocal.withInitial(()->false);
    public static boolean background(){return BACKGROUND.get();}
    public static void insertFull(WorldEngine world,VoxelizedSection section,long revision) {
        var state=world.getCoverage();
        synchronized(state){
            if(state.changedSince(section.x,section.y,section.z,revision))return;
            if(!me.cortex.voxy.commonImpl.VoxyCommon.IS_MINE_IN_ABYSS){
                state.beginWrite(section.x,section.z,section.y,section.y+1);
                state.meshBegin(section.x,section.z,section.y,section.y+1);
                try{
                    var batch=new Batch(world);
                    try{
                        writeLevels(world,section,0,batch);
                        state.markFull(section.x,section.y,section.z,true);
                        batch.finish();
                    }finally{batch.abort();}
                }finally{state.meshEnd(world,section.x,section.z,section.y,section.y+1);}
                return;
            }
            BACKGROUND.set(true);
            try{WorldUpdater.insertUpdate(world,section);}finally{BACKGROUND.remove();}
        }
    }
    public static void insertRemoteFull(WorldEngine world,VoxelizedSection section,long version) {
        var state=world.getCoverage();
        synchronized(state){
            if(!state.accepts(section.x,section.y,section.z,version,0))return;
            // A vanilla reload can repeat an already confirmed snapshot. Check all mip
            // levels: an identical L0 alone must not hide a stale coarse parent.
            if(state.hasFull(section.x,section.y,section.z,version)){
                boolean identical=true;
                for(int level=0;level<=4&&identical;level++){
                    var target=world.acquireIfExists(level,section.x>>(level+1),section.y>>(level+1),section.z>>(level+1));
                    if(target==null){identical=false;break;}
                    try{
                        long[] data=target._unsafeGetRawDataArray();int mask=(1<<(level+1))-1,size=16>>level;
                        int base=((section.x&mask)<<(4-level))|((section.z&mask)<<(9-level))|((section.y&mask)<<(14-level));
                        int source=VoxelizedSection.getBaseIndexForLevel(level);
                        for(int y=0;y<size&&identical;y++)for(int z=0;z<size&&identical;z++){
                            int row=base+(y<<10)+(z<<5);
                            identical=java.util.Arrays.equals(data,row,row+size,section.section,source,source+size);
                            source+=size;
                        }
                    }finally{target.release();}
                }
                if(identical)return;
            }
            state.beginWrite(section.x,section.z,section.y,section.y+1);
            state.meshBegin(section.x,section.z,section.y,section.y+1);
            try{
                var batch=new Batch(world);
                try{
                    insertSparse(world,section,0,version,false,batch);
                    batch.finish();
                }finally{batch.abort();}
            }
            finally{state.meshEnd(world,section.x,section.z,section.y,section.y+1);}
        }
    }
    public static void afterFull(WorldEngine world,VoxelizedSection source) {
        var state=world.getCoverage();state.markFull(source.x,source.y,source.z,background());
        if(state.remote()||state.isCoarse(CoverageStore.group(source.x,source.y,source.z))) {
            // Unchanged L0 AIR must still erase an older coarse parent.
            for(int level=1;level<=4;level++){
                var upper=world.acquire(level,source.x>>(level+1),source.y>>(level+1),source.z>>(level+1));
                int child=WorldSection.getChildIndex((source.x>>level)&1,(source.y>>level)&1,(source.z>>level)&1);
                try{WorldUpdater.insertSectionLvlIntoWorld(source,upper);occupancy(upper,1<<child);world.markDirty(upper,WorldEngine.DEFAULT_UPDATE_FLAGS,63);}
                finally{upper.release();}
            }
        }
        for(int level=0;level<=4;level++){
            var target=world.acquire(level,source.x>>(level+1),source.y>>(level+1),source.z>>(level+1));
            try{state.awaitingSave(target.key);world.saveSection(target,true,false);}finally{target.release();}
        }
    }
    /** Caller holds coverage while mapping a column and publishing its completed generation. */
    public static void insertSparse(WorldEngine world,VoxelizedSection source,int minimum,long version,boolean air,Batch batch) {
        var state=world.getCoverage();
        if(!state.accepts(source.x,source.y,source.z,version,minimum))return;
        try{
            state.beginWrite(source.x,source.z,source.y,source.y+1);
            writeLevels(world,source,minimum,batch);
            state.received(source.x,source.y,source.z,version,minimum,air);
        }catch(RuntimeException | Error failure){
            // A caller may try to publish the shared batch after this call fails.
            batch.abort();
            throw failure;
        }
    }
    private static void writeLevels(WorldEngine world,VoxelizedSection source,int minimum,Batch batch){
        batch.touchedPages.add(CoverageStore.pageKey(source.x,source.y,source.z));
        for(int level=minimum;level<=4;level++){
            var target=world.acquire(level,source.x>>(level+1),source.y>>(level+1),source.z>>(level+1));
            try{
                long status=WorldUpdater.insertSectionLvlIntoWorld(source,target);
                boolean changed=(status&1)!=0;
                boolean save=changed||!target.isStored();
                boolean wroteNonAir=level>0&&(status&WorldUpdater.WROTE_NON_AIR)!=0;
                if(level==0){target.addNonEmptyBlockCount(source.lvl0NonAirCount-(4096-(int)((status>>1)&8191)));save|=target.updateLvl0State();}
                int neighbors=0;
                if(changed){
                    neighbors|=((source.y^(source.y-1))>>(level+1))==0?0:1;
                    neighbors|=((source.y^(source.y+1))>>(level+1))==0?0:2;
                    neighbors|=((source.x^(source.x-1))>>(level+1))==0?0:4;
                    neighbors|=((source.x^(source.x+1))>>(level+1))==0?0:8;
                    neighbors|=((source.z^(source.z-1))>>(level+1))==0?0:16;
                    neighbors|=((source.z^(source.z+1))>>(level+1))==0?0:32;
                }
                int child=level>0?1<<WorldSection.getChildIndex((source.x>>level)&1,(source.y>>level)&1,(source.z>>level)&1):0;
                batch.add(target,neighbors,child,wroteNonAir,changed,save);
            }finally{target.release();}
        }
    }
    public static final class Batch {
        private static final int MAX_PENDING=64;
        private final WorldEngine world;
        private final Long2ObjectOpenHashMap<Node> pending=new Long2ObjectOpenHashMap<>();
        private final LongOpenHashSet touchedPages=new LongOpenHashSet();
        public Batch(WorldEngine world){this.world=world;}
        private void add(WorldSection section,int neighbors,int child,boolean wroteNonAir,boolean changed,boolean save){
            var node=pending.get(section.key);
            if(node==null){section.acquire();node=new Node(section);pending.put(section.key,node);}
            if(save&&!node.save)world.getCoverage().awaitingSave(section.key);
            if(wroteNonAir){
                node.knownOccupied|=child;node.scanChildren&=~child;
            }else if(changed||((section.getNonEmptyChildren()&child)!=0&&(node.knownOccupied&child)==0)){
                // This write may have overwritten the non-AIR voxels proven by an earlier one,
                // or an unchanged AIR write may need to repair a stale stored child bit.
                node.knownOccupied&=~child;node.scanChildren|=child;
            }
            node.neighbors|=neighbors;node.save|=save;node.updated=true;
        }
        public void flushIfFull(){if(pending.size()>=MAX_PENDING)finish();}
        /** Publish completed voxels now, retaining only nodes still awaiting a save. */
        public void publish(){
            synchronized(world.getCoverage()){
                for(var it=pending.values().iterator();it.hasNext();){
                    var node=it.next();if(!node.updated)continue;
                    var section=node.section;
                    if(section.lvl>0){
                        int children=section.getNonEmptyChildren();
                        if(node.knownOccupied!=0)section._unsafeSetNonEmptyChildren((byte)(children|node.knownOccupied));
                        if(node.scanChildren!=0)occupancy(section,node.scanChildren);
                        node.save|=children!=section.getNonEmptyChildren();
                        node.knownOccupied=0;node.scanChildren=0;
                    }
                    // Coverage can change the rendered split without changing stored voxels.
                    world.markDirty(section,WorldEngine.DEFAULT_UPDATE_FLAGS|(node.save?0:WorldEngine.UPDATE_TYPE_DONT_SAVE),node.neighbors);
                    if(node.save)world.getCoverage().awaitingSave(section.key);
                    node.updated=false;node.neighbors=0;
                    if(!node.save){it.remove();section.release();}
                }
            }
        }
        public void finish(){
            synchronized(world.getCoverage()){
                try{
                    publish();
                    for(var node:pending.values())world.saveSection(node.section,true,false);
                    touchedPages.clear();
                }finally{abort();}
            }
        }
        /** Release batch-owned references without publishing incomplete writes. */
        public void abort(){
            var coverage=world.getCoverage();
            synchronized(coverage){
                for(var it=touchedPages.iterator();it.hasNext();)coverage.unconfirmed(it.nextLong());
                touchedPages.clear();
                for(var node:pending.values())node.section.release();
                pending.clear();
            }
        }
        private static final class Node {
            final WorldSection section;int neighbors,knownOccupied,scanChildren;boolean save,updated;
            Node(WorldSection section){this.section=section;}
        }
    }
    public static void occupancy(WorldSection section){occupancy(section,255);}
    public static void occupancy(WorldSection section,int changedChildren){
        int mask=section.getNonEmptyChildren()&255;long[] data=section._unsafeGetRawDataArray();
        for(int bit=0;bit<8;bit++)if((changedChildren&(1<<bit))!=0){
            int base=((bit&1)<<4)|((bit&2)<<8)|((bit&4)<<12);boolean occupied=false;
            for(int y=0;y<16&&!occupied;y++)for(int z=0;z<16&&!occupied;z++)for(int x=0;x<16;x++)if(!Mapper.isAir(data[base+(y<<10)+(z<<5)+x])){occupied=true;break;}
            mask=occupied?mask|(1<<bit):mask&~(1<<bit);
        }
        section._unsafeSetNonEmptyChildren((byte)mask);
    }
    public static byte renderChildren(WorldSection section,boolean mesh){
        var world=section.getWorldEngine();if(world==null||world.getCoverage()==null)return section.getNonEmptyChildren();
        var state=world.getCoverage();
        if(!mesh){int cached=state.cachedMeshChildren(section.key);if(cached>=0)return(byte)cached;}
        if(section.lvl==0||state.canSplit(section.key))return section.getNonEmptyChildren();
        if(!mesh||!state.blockedOnlyByStale(section.key))return 0;
        int mask=section.getNonEmptyChildren()&255;
        for(int bit=0;bit<8;bit++)if((mask&(1<<bit))!=0){
            var child=world.acquireIfExists(section.lvl-1,section.x*2+(bit&1),section.y*2+((bit>>2)&1),section.z*2+((bit>>1)&1));
            if(child==null)return 0;child.release();
        }
        return(byte)mask;
    }
    private RemoteLodWorld(){}
}
