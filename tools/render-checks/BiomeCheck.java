import me.cortex.voxy.common.config.NoxyRenderConfig;
import java.lang.reflect.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import me.cortex.voxy.common.config.IMappingStorage;
import me.cortex.voxy.common.voxelization.*;
import me.cortex.voxy.common.world.other.Mapper;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.*;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.*;

/** Runs real Mapper registration and full VoxelizedSection conversion on fixed palettes. */
public class BiomeCheck {
    static class Storage implements IMappingStorage {
        final Int2ObjectOpenHashMap<byte[]> data=new Int2ObjectOpenHashMap<>();
        public void putIdMapping(int id,ByteBuffer b){var bytes=new byte[b.remaining()];b.get(bytes);data.put(id,bytes);}
        public Int2ObjectOpenHashMap<byte[]> getIdMappingsData(){return data;}public void flush(){}public void close(){}
    }
    static void enabled(boolean b){me.cortex.voxy.common.config.NoxyRenderConfig.CONFIG.cacheBiomeIds = b;}
    static Holder<Biome> holder(String name){return Holder.Reference.createStandAlone(new HolderOwner<Biome>(){},ResourceKey.create(Registries.BIOME,ResourceLocation.tryParse("offline:"+name)));}
    public static void main(String[] args)throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();var boot=net.minecraft.server.Bootstrap.class.getDeclaredField("isBootstrapped");boot.setAccessible(true);boot.setBoolean(null,true);net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        Class<?> type=Mapper.class;var get=type.getMethod("getIdForBiome",Holder.class);var ctor=type.getConstructor(IMappingStorage.class);
        var a=holder("a");var b=holder("b");Object first=ctor.newInstance(new Storage());Object second=ctor.newInstance(new Storage());
        enabled(true);if((int)get.invoke(first,a)!=0||(int)get.invoke(first,b)!=1)throw new AssertionError("Registration");
        if((int)get.invoke(second,b)!=0||(int)get.invoke(second,a)!=1)throw new AssertionError("Cross-world ID contamination");
        if((int)get.invoke(first,holder("a"))!=0)throw new AssertionError("Different holder, same key");
        var pool=Executors.newFixedThreadPool(4);var jobs=new ArrayList<Future<?>>();
        for(int t=0;t<4;t++)jobs.add(pool.submit(()->{try{for(int i=0;i<10000;i++)if((int)get.invoke(first,a)!=0)throw new AssertionError("Concurrent cache");}catch(ReflectiveOperationException e){throw new RuntimeException(e);}}));for(var job:jobs)job.get();pool.shutdown();
        var blocks=new PalettedContainer<>(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY,Blocks.STONE.defaultBlockState(),PalettedContainer.Strategy.SECTION_STATES);
        // Palette values are stable holders; conversion needs the key, not biome contents.
        var ids=new net.minecraft.core.IdMapper<Holder<Biome>>();ids.add(a);ids.add(b);
        var biomes=new PalettedContainer<Holder<Biome>>(ids,a,PalettedContainer.Strategy.SECTION_BIOMES);for(int y=0;y<4;y++)for(int z=0;z<4;z++)for(int x=0;x<4;x++)biomes.set(x,y,z,((x+y+z)&1)==0?a:b);
        var conversion=me.cortex.voxy.common.voxelization.WorldConversionFactory.class;var convert=conversion.getMethod("convert",VoxelizedSection.class,type,PalettedContainer.class,PalettedContainerRO.class,ILightingSupplier.class);
        ILightingSupplier light=(x,y,z)->(byte)((x+y+z)&255);var before=VoxelizedSection.createEmpty();var after=VoxelizedSection.createEmpty();
        enabled(false);convert.invoke(null,before,first,blocks,biomes,light);enabled(true);convert.invoke(null,after,first,blocks,biomes,light);
        if(!Arrays.equals(before.section,after.section)||before.lvl0NonAirCount!=after.lvl0NonAirCount)throw new AssertionError("Conversion differs");
        System.out.println("BIOME_PASS full section output identical, independent Mapper IDs, repeated holder keys, 4-thread reads");
    }
}
