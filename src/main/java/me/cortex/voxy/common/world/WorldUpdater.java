package me.cortex.voxy.common.world;

import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.VoxyCommon;

import static me.cortex.voxy.common.world.WorldEngine.*;

public class WorldUpdater {
    public static final long WROTE_NON_AIR = 1L << 14;

    //Executes an update to the world and automatically updates all the parent mip layers up to level 4 (e.g. where 1 chunk section is 1 block big)

    //NOTE: THIS RUNS ON THE THREAD IT WAS EXECUTED ON, when this method exits, the calling method may assume that VoxelizedSection is no longer needed
    public static void insertUpdate(WorldEngine into,VoxelizedSection section) {
        var state=into.getCoverage();
        if(state==null){insertUpdate0(into,section);return;}
        synchronized(state){
            if((state.remote()||me.cortex.voxy.common.world.remote.RemoteLodHooks.handles(into))&&!me.cortex.voxy.common.world.remote.RemoteLodWorld.background())return;
            state.beginWrite(section.x,section.z,section.y,section.y+1);
            state.meshBegin(section.x,section.z,section.y,section.y+1);
            try{insertUpdate0(into,section);me.cortex.voxy.common.world.remote.RemoteLodWorld.afterFull(into,section);}
            finally{state.meshEnd(into,section.x,section.z,section.y,section.y+1);}
        }
    }
    private static void insertUpdate0(WorldEngine into, VoxelizedSection section) {//TODO: add a bitset of levels to update and if it should force update

        //Do some very cheeky stuff for MiB
        if (VoxyCommon.IS_MINE_IN_ABYSS) {
            int sector = (section.x+512)>>10;
            section.setPosition(section.x-(sector<<10), section.y+16+(256-32-sector*30), section.z);//Note sector size mult is 30 because the top chunk is replicated (and so is bottom chunk)
        }

        if (!into.isLive) throw new IllegalStateException("World is not live");
        WorldSection previousSection = null;
        try {
            for (int lvl = 0; lvl <= MAX_LOD_LAYER; lvl++) {
                WorldSection worldSection = into.acquire(lvl, section.x >> (lvl + 1), section.y >> (lvl + 1), section.z >> (lvl + 1));
                try {
                    int emptinessStateChange = 0;
                    //Propagate the child existence state of the previous iteration to this section
                    if (previousSection != null) {
                        var child = previousSection;
                        previousSection = null;
                        try {
                            emptinessStateChange = worldSection.updateEmptyChildState(child);
                        } finally {
                            child.release();
                        }
                    }

                    long status = insertSectionLvlIntoWorld(section, worldSection);
                    boolean didStateChange = (status&1)==1;
                    int airCount = (int) ((status>>1)&0x1FFF);


                    if (lvl == 0) {
                        int nonAirCountDelta = section.lvl0NonAirCount-(4096-airCount);
                        if (nonAirCountDelta != 0) {
                            worldSection.addNonEmptyBlockCount(nonAirCountDelta);
                            emptinessStateChange = worldSection.updateLvl0State() ? 2 : 0;
                        }
                    }

                    if (didStateChange||(emptinessStateChange!=0)) {
                        int neighbors = 0;
                        if (didStateChange) {
                            neighbors |= ((section.y^(section.y-1))>>(lvl+1))==0?0:1<<0;
                            neighbors |= ((section.y^(section.y+1))>>(lvl+1))==0?0:1<<1;
                            neighbors |= ((section.x^(section.x-1))>>(lvl+1))==0?0:1<<2;
                            neighbors |= ((section.x^(section.x+1))>>(lvl+1))==0?0:1<<3;
                            neighbors |= ((section.z^(section.z-1))>>(lvl+1))==0?0:1<<4;
                            neighbors |= ((section.z^(section.z+1))>>(lvl+1))==0?0:1<<5;
                        }

                        into.markDirty(worldSection, (didStateChange?UPDATE_TYPE_BLOCK_BIT:0)|(emptinessStateChange!=0?UPDATE_TYPE_CHILD_EXISTENCE_BIT:0), neighbors);
                    }

                    if (emptinessStateChange == 2) {
                        previousSection = worldSection;
                        worldSection = null;
                    } else if (!didStateChange) {
                        break;
                    }
                } finally {
                    if (worldSection != null) worldSection.release();
                }
            }
        } finally {
            if (previousSection != null) previousSection.release();
        }
    }


    public static long insertSectionLvlIntoWorld(VoxelizedSection section, WorldSection worldSection) {
        final long[] vdat = section.section;
        final int lvl = worldSection.lvl;

        final int msk = (1<<(lvl+1))-1;
        final int bx = (section.x&msk)<<(4-lvl);
        final int by = (section.y&msk)<<(4-lvl);
        final int bz = (section.z&msk)<<(4-lvl);

        int airCount = 0;
        boolean didStateChange = false;
        boolean wroteNonAir = false;


        //TODO: remove the nonAirCountDelta stuff if level != 0

        {//Do sequential row writes aligned with VoxelizedSection layout
            var secD = worldSection.data;
            int baseSec = bx | (bz << 5) | (by << 10);
            if (lvl == 0) {
                int vIdx = 0;
                for (int y = 0; y < 16; y++) {
                    int yBase = baseSec + (y << 10);
                    for (int z = 0; z < 16; z++) {
                        int rowBase = yBase + (z << 5);
                        for (int x = 0; x < 16; x++) {
                            long newId = vdat[vIdx++];
                            long oldId = secD[rowBase + x];
                            airCount += Mapper.isAir(oldId) ? 1 : 0;
                            didStateChange |= newId != oldId;
                            secD[rowBase + x] = newId;
                        }
                    }
                }
            } else {
                final int size = 16 >> lvl;
                int vIdx = VoxelizedSection.getBaseIndexForLevel(lvl);
                for (int y = 0; y < size; y++) {
                    int yBase = baseSec + (y << 10);
                    for (int z = 0; z < size; z++) {
                        int rowBase = yBase + (z << 5);
                        for (int x = 0; x < size; x++) {
                            long newId = vdat[vIdx++];
                            long oldId = secD[rowBase + x];
                            didStateChange |= newId != oldId;
                            wroteNonAir |= !Mapper.isAir(newId);
                            secD[rowBase + x] = newId;
                        }
                    }
                }
            }
        }

        if (didStateChange) worldSection.markPresent();
        long status = 0;
        status |= didStateChange?1:0;
        status |= Integer.toUnsignedLong(airCount)<<1;//VERY VERY VERY IMPORTANT NOTE: IS 13 BITS BIG NOT 12 BITS (since it can be 4096 which is 6 bits large)
        status |= wroteNonAir ? WROTE_NON_AIR : 0;
        return status;
    }
}
