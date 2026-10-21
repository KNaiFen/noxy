package me.cortex.voxy.client.core.beacon;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BeaconBlockEntity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import java.util.*;

/** Session-only observations from actual client beacon ticks. Never requests a chunk. */
public final class SeenBeacons {
    public static final boolean ENABLED = Boolean.getBoolean("noxy.beaconCorePrototype");
    public static final int MAX_RECORDS=256, MAX_CAPTURE_SEGMENTS=16;
    public record Segment(int height, float red, float green, float blue) {}
    public static final class Entry {
        public final BlockPos pos;
        public List<Segment> segments = List.of();
        public long version;
        public String reason="created";
        public String snapshotStatus="INACTIVE";
        public int observedSectionCount;
        public long observationEpoch;
        BeaconBlockEntity live;
        Entry(BlockPos pos) { this.pos = pos; }
    }
    private static ClientLevel world;
    private static final Map<BlockPos, Entry> entries = new LinkedHashMap<>();
    private static final Set<BlockPos> vanilla = new HashSet<>();
    private static final Set<Long> unloaded = new HashSet<>();
    public static long frame, captures, changes;
    public static int vanillaCount, lodCount;
    private static long recordRejections,recordEvictions;
    private static Map<String,Object> lastRejected=Map.of();
    // Captures between renderLevel calls share the previous render frame, including catch-up ticks.
    private static final Comparator<Entry> RETENTION=Comparator.<Entry>comparingLong(e->e.observationEpoch).reversed().thenComparingLong(e->e.pos.asLong());
    private SeenBeacons() {}
    public static void world(ClientLevel next) {
        if (world == next) return;
        world = next; entries.clear(); vanilla.clear(); unloaded.clear(); captures = changes = recordRejections = recordEvictions = 0;lastRejected=Map.of();
    }
    public static void capture(BeaconBlockEntity beacon) {
        if (!ENABLED || !(beacon.getLevel() instanceof ClientLevel level)) return;
        world(level);
        var pos = beacon.getBlockPos(); var entry = entries.get(pos);
        var resident=level.getChunkSource().getChunk(pos.getX()>>4,pos.getZ()>>4,ChunkStatus.FULL,false);
        // Old BE tickers can run after their chunk has left the client cache and publish an empty sky scan.
        if(resident==null||resident.getBlockEntity(pos)!=beacon){if(entry!=null){entry.live=null;entry.reason="unobservable-tick";}return;}
        captures++;unloaded.remove(net.minecraft.world.level.ChunkPos.asLong(pos.getX()>>4,pos.getZ()>>4));
        if (entry == null) {
            entry = new Entry(pos.immutable());entry.observationEpoch=frame;
            if (entries.size() == MAX_RECORDS) {
                var worst=Collections.max(entries.values(),RETENTION);
                if(RETENTION.compare(entry,worst)>=0){recordRejections++;lastRejected=Map.of("pos",pos.toShortString(),"epoch",frame,"status","RECORD_LIMIT_EXCEEDED");return;}
                var oldest=worst.pos;entries.remove(oldest);recordEvictions++;
                long chunk=net.minecraft.world.level.ChunkPos.asLong(oldest.getX()>>4,oldest.getZ()>>4);
                if(entries.keySet().stream().noneMatch(p->net.minecraft.world.level.ChunkPos.asLong(p.getX()>>4,p.getZ()>>4)==chunk))unloaded.remove(chunk);
            }
            entries.put(entry.pos, entry);
        }
        entry.live = beacon;entry.observationEpoch=frame;
        var sections = beacon.getBeamSections();
        int count=sections.size();entry.observedSectionCount=count;
        if(count>MAX_CAPTURE_SEGMENTS){if(!entry.snapshotStatus.equals("SEGMENT_LIMIT_EXCEEDED")){entry.segments=List.of();entry.version++;changes++;}entry.snapshotStatus="SEGMENT_LIMIT_EXCEEDED";entry.reason="segment-limit";return;}
        String status=count==0?"INACTIVE":"SUPPORTED";
        boolean same = count == entry.segments.size()&&entry.snapshotStatus.equals(status);
        if (same) for (int i = 0; i < sections.size(); i++) {
            var source = sections.get(i); var old = entry.segments.get(i); var rgb = beamColour(source);
            if (old.height != source.getHeight() || old.red != rgb[0] || old.green != rgb[1] || old.blue != rgb[2]) { same = false; break; }
        }
        if (!same) {
            var copy = new ArrayList<Segment>(count);
            for (var section : sections) { var rgb = beamColour(section); copy.add(new Segment(section.getHeight(), rgb[0], rgb[1], rgb[2])); }
            entry.segments = List.copyOf(copy); entry.version++; changes++;entry.reason="tick";
        }
        entry.snapshotStatus=status;
    }
    private static float[] beamColour(BeaconBlockEntity.BeaconBeamSection section) {
        //? if 1.20.1 {
        return section.getColor();
        //? } else {
        int rgb = section.getColor();
        return new float[]{(rgb >> 16 & 255) / 255f, (rgb >> 8 & 255) / 255f, (rgb & 255) / 255f};
        //? }
    }
    public static void begin(ClientLevel level) {
        if (!ENABLED) return;
        world(level); frame++; vanilla.clear(); vanillaCount = lodCount = 0;
        if (level == null) return;
        for (var entry : entries.values()) {
            if(unloaded.contains(net.minecraft.world.level.ChunkPos.asLong(entry.pos.getX()>>4,entry.pos.getZ()>>4)))continue;
            var chunk = level.getChunkSource().getChunk(entry.pos.getX() >> 4, entry.pos.getZ() >> 4, ChunkStatus.FULL, false);
            if (chunk == null) { entry.live = null; continue; }
            var current = chunk.getBlockEntity(entry.pos);
            if (current instanceof BeaconBlockEntity && current != entry.live) {
                // A loaded replacement must publish its own getter before the old observation can draw.
                entry.live = current instanceof BeaconBlockEntity beacon ? beacon : null;
                if (!entry.segments.isEmpty()||!entry.snapshotStatus.equals("INACTIVE")) { entry.segments = List.of();entry.snapshotStatus="INACTIVE"; entry.version++; changes++;entry.reason="replacement-beacon"; }
            }
        }
    }
    public static void unload(int x, int z) {
        if(!ENABLED)return;
        for(var entry:entries.values())if(entry.pos.getX()>>4==x&&entry.pos.getZ()>>4==z){entry.live=null;unloaded.add(net.minecraft.world.level.ChunkPos.asLong(x,z));}
    }
    public static void loaded(net.minecraft.world.level.chunk.LevelChunk chunk) {
        if(!ENABLED)return;
        unloaded.remove(chunk.getPos().toLong());
        for(var entry:entries.values())if(entry.pos.getX()>>4==chunk.getPos().x&&entry.pos.getZ()>>4==chunk.getPos().z){
            entry.live=null;
            if(!entry.segments.isEmpty()||!entry.snapshotStatus.equals("INACTIVE")){entry.segments=List.of();entry.snapshotStatus="INACTIVE";entry.version++;changes++;entry.reason="chunk-packet";}
        }
    }
    public static void changed(BlockPos pos, BlockState state) {
        if(!ENABLED||state.is(Blocks.BEACON))return;
        var entry=entries.get(pos);
        if(entry!=null&&(!entry.segments.isEmpty()||!entry.snapshotStatus.equals("INACTIVE"))){entry.live=null;entry.segments=List.of();entry.snapshotStatus="INACTIVE";entry.version++;changes++;entry.reason="block-state:"+state;}
    }
    public static void vanilla(BeaconBlockEntity beacon) {
        // Only retained observations need native ownership exclusion; rejected positions have no LOD candidate.
        if (ENABLED && beacon.getLevel() == world && entries.containsKey(beacon.getBlockPos()) && !beacon.getBeamSections().isEmpty()) vanilla.add(beacon.getBlockPos());
    }
    public static Collection<Entry> distant() {
        vanillaCount = vanilla.size();
        var result = new ArrayList<Entry>();
        for (var entry : entries.values()) if (!entry.segments.isEmpty() && !vanilla.contains(entry.pos)) result.add(entry);
        lodCount = result.size(); return result;
    }
    public static Map<String, Object> diagnostics() {
        var sources = new ArrayList<Map<String,Object>>();
        entries.values().stream().sorted(RETENTION).forEach(entry->sources.add(Map.of("pos",entry.pos.toShortString(),"version",entry.version,"segments",entry.segments,"live",entry.live!=null,"vanilla",vanilla.contains(entry.pos),"lod",!entry.segments.isEmpty()&&!vanilla.contains(entry.pos),"reason",entry.reason,"snapshotStatus",entry.snapshotStatus,"observedSectionCount",entry.observedSectionCount,"observationEpoch",entry.observationEpoch)));
        return Map.ofEntries(Map.entry("frame",frame),Map.entry("sources",sources),Map.entry("active",entries.values().stream().filter(e->!e.segments.isEmpty()).count()),Map.entry("captures",captures),Map.entry("changes",changes),Map.entry("vanilla",vanillaCount),Map.entry("vanillaScope","RETAINED_OBSERVATIONS_THIS_FRAME"),Map.entry("lod",lodCount),Map.entry("recordRejections",recordRejections),Map.entry("recordEvictions",recordEvictions),Map.entry("lastRejected",lastRejected));
    }
}
