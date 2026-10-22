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
        int faces=0;
        for(int face=0;face<6;face++){
            int axis=face>>1,bit=axis==1?1:axis==2?0:2;
            boolean covered=true;
            for(int i=0;i<8;i++)if(((i>>bit)&1)==(face&1)){
                long voxel=v[i];
                covered&=best>=0&&Mapper.getBlockId(voxel)==Mapper.getBlockId(v[best])
                        &&((voxel&64)==0||(voxel&(1L<<face))!=0);
            }
            if(covered)faces|=1<<face;
        }
        if(best>=0)return(v[best]&~127L)|64|faces;
        int sky=0,block=0;for(long value:v){int light=Mapper.getLightId(value);sky+=light&15;block+=light>>>4;}
        return Mapper.withLight(v[7]&~127L,(block/8<<4)|((sky+7)/8))|64;
    }
    static long mip(long[] v,Mapper m){return Mipper.mip(v[0],v[4],v[1],v[5],v[2],v[6],v[3],v[7],m,1);}
    static void benchmark(Mapper mapper)throws Exception{
        var biomeIds=new IdMapper<Holder<Biome>>();biomeIds.add(biomeA);
        var biomes=new PalettedContainer<>(biomeIds,biomeA,PalettedContainer.Strategy.SECTION_BIOMES);
        var converted=VoxelizedSection.createEmpty();
        for(String scene:new String[]{"solid","flat","terrain","mixed"}){
            var blocks=new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY,Blocks.STONE.defaultBlockState(),PalettedContainer.Strategy.SECTION_STATES);
            var random=new Random(8193);
            for(int y=0;y<16;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++){
                int height=scene.equals("terrain")?8+(int)(3*Math.sin(x*.4)+3*Math.cos(z*.35)):8;
                var state=scene.equals("mixed")?new Block[]{Blocks.AIR,Blocks.STONE,Blocks.WATER,Blocks.GLASS}[random.nextInt(4)].defaultBlockState()
                        :scene.equals("solid")||y<height?Blocks.STONE.defaultBlockState():Blocks.AIR.defaultBlockState();
                blocks.set(x,y,z,state);
            }
            int calls=10000;long[] times=new long[9];long checksum=0;
            for(int round=-3;round<times.length;round++){
                long start=System.nanoTime();
                for(int i=0;i<calls;i++){
                    WorldConversionFactory.convertAndMip(converted,mapper,blocks,biomes,null,null);
                    checksum+=converted.section[4680]&~127L;
                }
                if(round>=0)times[round]=System.nanoTime()-start;
            }
            Arrays.sort(times);System.out.println("LOD_CONVERSION_BENCH scene="+scene+" median_ns="+times[4]/calls+" checksum="+checksum);
        }
    }
    public static void main(String[] args)throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        var boot=net.minecraft.server.Bootstrap.class.getDeclaredField("isBootstrapped");boot.setAccessible(true);boot.setBoolean(null,true);net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        var f=Unsafe.class.getDeclaredField("theUnsafe");f.setAccessible(true);var u=(Unsafe)f.get(null);var mapper=(TestMapper)u.allocateInstance(TestMapper.class);
        var effects=new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build();
        var biome=new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.8f).downfall(.4f).specialEffects(effects).mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(BiomeGenerationSettings.EMPTY).build();
        biomeA=Holder.direct(biome);biomeB=Holder.direct(biome);
        if(System.getenv("LOD_SEAM_BENCHMARK")!=null){benchmark(mapper);return;}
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
            long[] v=new long[8];for(int j=0;j<8;j++)v[j]=Mapper.composeMappingId((byte)random.nextInt(256),random.nextInt(4),random.nextInt(3))
                    |(i%2==0?0:64|random.nextInt(64));
            if(reference(v,mapper)!=mip(v,mapper))throw new AssertionError("Mip tie/opacity/light "+i);
        }
        System.out.println("SNAPSHOT_CONVERSION_PASS cases="+checks+" mip_oracle=100000");
    }
}
