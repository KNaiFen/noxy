import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.*;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.*;
import net.minecraft.core.registries.*;
import net.minecraft.resources.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import org.lwjgl.system.MemoryUtil;
import sun.misc.Unsafe;

/** Real queue draining and colour providers: one final relocation per registered batch. */
public class BiomeUploadBatchCheck {
    static Unsafe u;
    static Field field(Class<?> type,String name)throws Exception {var f=type.getDeclaredField(name);f.setAccessible(true);return f;}
    static void set(Object object,String name,Object value)throws Exception {field(object.getClass(),name).set(object,value);}
    public static class Level extends ClientLevel {
        RegistryAccess access;
        Level(){super(null,null,null,null,0,0,null,null,false,0);}
        @Override public RegistryAccess registryAccess(){return access;}
    }
    public static void main(String[] args)throws Exception {
        var uf=field(Unsafe.class,"theUnsafe");u=(Unsafe)uf.get(null);
        net.minecraft.SharedConstants.tryDetectVersion();field(net.minecraft.server.Bootstrap.class,"isBootstrapped").setBoolean(null,true);BuiltInRegistries.bootStrap();
        Object modLoader=u.allocateInstance(net.minecraftforge.fml.ModLoader.class);
        var mf=field(net.minecraftforge.fml.ModLoader.class,"INSTANCE");u.putObject(u.staticFieldBase(mf),u.staticFieldOffset(mf),modLoader);
        var registry=new MappedRegistry<Biome>(Registries.BIOME,com.mojang.serialization.Lifecycle.stable());
        int[] colours={0x112233,0x223344,0x334455,0x445566,0x556677};
        for(int i=0;i<colours.length;i++){
            var biome=new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.5f).downfall(.5f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(colours[i]).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(BiomeGenerationSettings.EMPTY).build();
            registry.register(ResourceKey.create(Registries.BIOME,new ResourceLocation("offline","biome"+i)),biome,com.mojang.serialization.Lifecycle.stable());
        }
        var level=(Level)u.allocateInstance(Level.class);level.access=new RegistryAccess.ImmutableRegistryAccess(List.of(registry)).freeze();
        var mc=(Minecraft)u.allocateInstance(Minecraft.class);
        field(Minecraft.class,"level").set(mc,level);
        var blockColors=new BlockColors();field(Minecraft.class,"blockColors").set(mc,blockColors);
        var singleton=field(Minecraft.class,"instance");u.putObject(u.staticFieldBase(singleton),u.staticFieldOffset(singleton),mc);
        var factory=(ModelFactory)u.allocateInstance(ModelFactory.class);
        set(factory,"appearance",new ModelFactory.Appearance(0,null));
        var queue=new ConcurrentLinkedDeque<>();set(factory,"uploadResults",queue);set(factory,"biomeQueue",new ConcurrentLinkedDeque<Mapper.BiomeEntry>());set(factory,"uploadedBatches",new ConcurrentLinkedDeque<>());
        set(factory,"bakeQueue",new ConcurrentLinkedDeque<>());set(factory,"blockStatesInFlight",new IntOpenHashSet());
        set(factory,"biomes",new ArrayList<Biome>());set(factory,"modelsRequiringBiomeColours",new ArrayList<>());
        set(factory,"biomeUploads",new AtomicInteger());
        factory.addBiome(new Mapper.BiomeEntry(0,"offline:biome0"));factory.processAllThings();
        if(!queue.isEmpty())throw new AssertionError("No tinted models should produce no upload");
        set(factory,"modelsRequiringBiomeColours",new ArrayList<>(List.of(new Pair<>(3,Blocks.GRASS_BLOCK.defaultBlockState()),new Pair<>(7,Blocks.OAK_LEAVES.defaultBlockState()))));
        var samples=new AtomicInteger();var late=new AtomicBoolean();
        blockColors.register((state,getter,pos,tint)->{
            samples.incrementAndGet();
            if(late.compareAndSet(true,false))factory.addBiome(new Mapper.BiomeEntry(4,"offline:biome4"));
            return getter.getBlockTint(pos,(biome,x,z)->biome.getWaterColor());
        },Blocks.GRASS_BLOCK,Blocks.OAK_LEAVES);
        for(int i=1;i<=3;i++)factory.addBiome(new Mapper.BiomeEntry(i,"offline:biome"+i));
        late.set(true);factory.processAllThings();
        if(queue.size()!=1||samples.get()!=8)throw new AssertionError("Batch rebuilt intermediate tables: "+queue.size()+" / "+samples);
        factory.processAllThings();
        if(queue.size()!=2||samples.get()!=18)throw new AssertionError("Late biome was lost or merged into an already built table");
        for(int biomes:new int[]{4,5}){
            Object upload=queue.remove();
            var buffer=(MemoryBuffer)field(upload.getClass(),"biomeColourBuffer").get(upload);
            var pairs=(MemoryBuffer)field(upload.getClass(),"modelBiomeIndexPairs").get(upload);
            if(buffer.size!=biomes*2*4)throw new AssertionError("Wrong final table size");
            for(int model=0;model<2;model++){
                long pair=MemoryUtil.memGetLong(pairs.address+model*8);
                if((int)pair!=(model==0?3:7)||(pair>>>32)!=model*biomes)throw new AssertionError("Wrong model relocation");
                for(int b=0;b<biomes;b++)if(MemoryUtil.memGetInt(buffer.address+(model*biomes+b)*4)!=(colours[b]|0xFF000000))throw new AssertionError("Colour mismatch");
            }
            buffer.free();pairs.free();
        }
        factory.processAllThings();if(!queue.isEmpty()||samples.get()!=18)throw new AssertionError("Idle rebuilt colours");
        System.out.println("BIOME_UPLOAD_BATCH_PASS 3 registrations: 18 -> 8 colour samples, 3 -> 1 tables; late registration, offsets and colours retained; empty and idle batches skipped");
    }
}
