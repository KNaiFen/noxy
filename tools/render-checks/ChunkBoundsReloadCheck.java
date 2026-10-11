import java.lang.reflect.*;
import java.util.List;
import it.unimi.dsi.fastutil.longs.*;
import me.cortex.voxy.client.core.rendering.ChunkBoundRenderer;
import me.jellysquid.mods.sodium.client.render.chunk.RenderSection;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import sun.misc.Unsafe;

/** Rebuild bounds from existing Sodium sections, then exercise the same live update path. */
public class ChunkBoundsReloadCheck {
    static final Unsafe U;
    static {try {var f=Unsafe.class.getDeclaredField("theUnsafe");f.setAccessible(true);U=(Unsafe)f.get(null);}catch(Exception e){throw new ExceptionInInitializerError(e);}}
    static Field field(Class<?> c,String n)throws Exception {var f=c.getDeclaredField(n);f.setAccessible(true);return f;}
    public static class Level extends ClientLevel {
        LevelChunk chunk;
        Level(){super(null,null,null,null,0,0,null,null,false,0);}
        @Override public LevelChunk getChunk(int x,int z){return chunk;}
        @Override public int getMinBuildHeight(){return 0;}
    }
    public static class Chunk extends LevelChunk {
        LevelChunkSection section;
        Chunk(){super(null,null);}
        @Override public LevelChunkSection getSection(int index){return section;}
    }
    public static class BlocksSection extends LevelChunkSection {
        boolean hole;
        BlocksSection(){super((net.minecraft.core.Registry<net.minecraft.world.level.biome.Biome>)null);}
        @Override public BlockState getBlockState(int x,int y,int z){return hole&&x==15&&y==15&&z==15?Blocks.AIR.defaultBlockState():Blocks.STONE.defaultBlockState();}
    }
    static ChunkBoundRenderer renderer()throws Exception {
        var r=(ChunkBoundRenderer)U.allocateInstance(ChunkBoundRenderer.class);
        for(String name:List.of("addQueue","remQueue","solidSections"))field(ChunkBoundRenderer.class,name).set(r,new LongOpenHashSet());
        field(ChunkBoundRenderer.class,"chunk2idx").set(r,new Long2IntOpenHashMap());return r;
    }
    static LongSet set(ChunkBoundRenderer r,String name)throws Exception{return (LongSet)field(ChunkBoundRenderer.class,name).get(r);}
    public static void main(String[] args)throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();field(net.minecraft.server.Bootstrap.class,"isBootstrapped").setBoolean(null,true);net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        var level=(Level)U.allocateInstance(Level.class);var chunk=(Chunk)U.allocateInstance(Chunk.class);var blocks=(BlocksSection)U.allocateInstance(BlocksSection.class);level.chunk=chunk;chunk.section=blocks;
        var section=new RenderSection(null,1,0,2);field(RenderSection.class,"built").setBoolean(section,true);field(RenderSection.class,"flags").setInt(section,1);
        long pos=SectionPos.asLong(1,0,2);
        var old=renderer();old.restoreSections(level,List.of(section));
        var restored=renderer();restored.restoreSections(level,List.of(section));
        if(!set(old,"addQueue").contains(pos)||!set(restored,"addQueue").contains(pos))throw new AssertionError("Existing terrain not restored");
        set(restored,"addQueue").clear();restored.updateSection(level,section);
        if(!set(restored,"addQueue").isEmpty())throw new AssertionError("Unchanged solid duplicated");
        blocks.hole=true;restored.updateSection(level,section);
        if(!set(restored,"remQueue").contains(pos)||set(restored,"solidSections").contains(pos))throw new AssertionError("Nonempty partial section not removed");
        set(restored,"remQueue").clear();blocks.hole=false;restored.updateSection(level,section);
        if(!set(restored,"addQueue").contains(pos))throw new AssertionError("Nonempty solid section not restored");
        field(RenderSection.class,"built").setBoolean(section,false);restored.updateSection(level,section);
        if(!set(restored,"addQueue").isEmpty()||!set(restored,"solidSections").isEmpty())throw new AssertionError("Unloaded section retained");
        field(RenderSection.class,"built").setBoolean(section,true);blocks.hole=true;
        restored.restoreSections(level,List.of(section));if(!set(restored,"solidSections").isEmpty())throw new AssertionError("Partial terrain restored as solid");
        blocks.hole=false;restored.restoreSections(level,List.of(section));restored.reset();
        for(String name:List.of("addQueue","remQueue","solidSections"))if(!set(restored,name).isEmpty())throw new AssertionError("Reset retained "+name);
        System.out.println("CHUNK_BOUNDS_RELOAD_PASS existing sections restored; solid/partial/unload transitions; no duplicates; reset clears pending state");
    }
}
