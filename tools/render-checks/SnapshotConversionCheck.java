import java.lang.reflect.*;
import java.util.*;
import me.cortex.voxy.common.voxelization.*;
import me.cortex.voxy.common.world.other.*;
import net.minecraft.core.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.chunk.*;
import sun.misc.Unsafe;

/** Compare owned snapshot shortcuts with scalar conversion and an independent mip oracle. */
public class SnapshotConversionCheck {
    static class TestMapper extends Mapper {
        TestMapper(){super(null);}
        @Override public int getIdForBlockState(net.minecraft.world.level.block.state.BlockState state){
            if(state.isAir())return 0;
            return state.is(Blocks.STONE)?1:state.is(Blocks.WATER)?2:3;
        }
        @Override public int getIdForBiome(Holder<Biome> biome){return biome==biomeA?0:1;}
        @Override public int getBlockStateOpacity(int id){return id==1?15:id==2?1:0;}
    }
    static Holder<Biome> biomeA,biomeB;
    static long reference(long[] v,Mapper mapper){
        int best=-1,opacity=-1;
        for(int i=0;i<8;i++)if(!Mapper.isAir(v[i])&&mapper.getBlockStateOpacity(v[i])>=opacity){best=i;opacity=mapper.getBlockStateOpacity(v[i]);}
        if(best>=0)return v[best];
        int sky=0,block=0;for(long value:v){int light=Mapper.getLightId(value);sky+=light&15;block+=light>>>4;}
        return Mapper.withLight(v[7],(block/8<<4)|((sky+7)/8));
    }
    static long mip(long[] v,Mapper m){return Mipper.mip(v[0],v[4],v[1],v[5],v[2],v[6],v[3],v[7],m);}
    public static void main(String[] args)throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        var boot=net.minecraft.server.Bootstrap.class.getDeclaredField("isBootstrapped");boot.setAccessible(true);boot.setBoolean(null,true);net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        var f=Unsafe.class.getDeclaredField("theUnsafe");f.setAccessible(true);var u=(Unsafe)f.get(null);var mapper=(TestMapper)u.allocateInstance(TestMapper.class);
        var effects=new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build();
        var biome=new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.8f).downfall(.4f).specialEffects(effects).mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(BiomeGenerationSettings.EMPTY).build();
        biomeA=Holder.direct(biome);biomeB=Holder.direct(biome);
        var ids=new IdMapper<Holder<Biome>>();ids.add(biomeA);ids.add(biomeB);
        var random=new Random(8193);int checks=0;
        for(var block:new Block[]{Blocks.AIR,Blocks.STONE,Blocks.WATER,Blocks.GLASS})for(int kind=0;kind<12;kind++){
            var blocks=new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY,block.defaultBlockState(),PalettedContainer.Strategy.SECTION_STATES);
            var biomes=new PalettedContainer<>(ids,biomeA,PalettedContainer.Strategy.SECTION_BIOMES);
            if(kind%3==1)biomes.set(3,3,3,biomeB);
            if(kind%3==2)blocks.set(15,15,15,Blocks.WATER.defaultBlockState());
            DataLayer sky=kind<3?null:new DataLayer(kind%16),light=kind<6?null:new DataLayer((kind*3)%16);
            if(kind>=9)for(int i=0;i<4096;i++){sky.set(i&15,i>>8,(i>>4)&15,random.nextInt(16));light.set(i&15,i>>8,(i>>4)&15,random.nextInt(16));}
            final var sl=sky;final var bl=light;
            var expected=VoxelizedSection.createEmpty();
            WorldConversionFactory.convert(expected,mapper,blocks,biomes,(x,y,z)->(byte)((sl==null?0:sl.get(x,y,z))|((bl==null?0:bl.get(x,y,z))<<4)));
            WorldVoxilizedSectionMipper.mipSection(expected,mapper);
            var actual=WorldConversionFactory.convertAndMip(VoxelizedSection.createEmpty(),mapper,blocks,biomes,light,sky);
            if(!Arrays.equals(expected.section,actual.section)||expected.lvl0NonAirCount!=actual.lvl0NonAirCount)throw new AssertionError("Conversion "+block+"/"+kind);
            checks++;
        }
        for(int i=0;i<100000;i++){
            long[] v=new long[8];for(int j=0;j<8;j++)v[j]=Mapper.composeMappingId((byte)random.nextInt(256),random.nextInt(4),random.nextInt(3));
            if(reference(v,mapper)!=mip(v,mapper))throw new AssertionError("Mip tie/opacity/light "+i);
        }
        System.out.println("SNAPSHOT_CONVERSION_PASS cases="+checks+" mip_oracle=100000");
    }
}
