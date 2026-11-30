import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.function.LongConsumer;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.client.core.*;
import me.cortex.voxy.client.core.gl.*;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import net.minecraft.client.*;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.texture.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.*;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import sun.misc.Unsafe;
import static org.lwjgl.opengl.GL46C.*;

/** Real renderer constructor and GL resources; only the absent game shell is stubbed. */
public final class RenderInitFailureCheck {
    static Unsafe unsafe;
    static void set(Object o,Class<?> type,String name,Object value)throws Exception{var f=type.getDeclaredField(name);unsafe.putObject(o,unsafe.objectFieldOffset(f),value);}
    static final class Level extends ClientLevel {
        RegistryAccess registry;
        Level(){super(null,null,null,null,0,0,null,null,false,0);}
        public RegistryAccess registryAccess(){return registry;}
        public int getMinSection(){return -4;}public int getMaxSection(){return 20;}
        public float getShade(Direction direction,boolean shade){return 1;}
    }
    public static void main(String[] args)throws Exception{
        var uf=Unsafe.class.getDeclaredField("theUnsafe");uf.setAccessible(true);unsafe=(Unsafe)uf.get(null);
        net.minecraft.SharedConstants.tryDetectVersion();var boot=net.minecraft.server.Bootstrap.class.getDeclaredField("isBootstrapped");boot.setAccessible(true);boot.setBoolean(null,true);net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(32,32,"Render rollback",0,0);GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();com.mojang.blaze3d.systems.RenderSystem.initRenderThread();
        var mc=(Minecraft)unsafe.allocateInstance(Minecraft.class);var instance=Minecraft.class.getDeclaredField("instance");unsafe.putObject(unsafe.staticFieldBase(instance),unsafe.staticFieldOffset(instance),mc);
        var mods=unsafe.allocateInstance(net.minecraftforge.fml.loading.LoadingModList.class);set(mods,net.minecraftforge.fml.loading.LoadingModList.class,"fileById",Map.of());var modList=net.minecraftforge.fml.loading.FMLLoader.class.getDeclaredField("loadingModList");modList.setAccessible(true);modList.set(null,mods);
        var options=(Options)unsafe.allocateInstance(Options.class);set(options,Options.class,"renderDistance",new OptionInstance<Integer>("check",OptionInstance.noTooltip(),(caption,value)->caption,new OptionInstance.IntRange(2,32),8,value->{}));set(mc,Minecraft.class,"options",options);
        var level=(Level)unsafe.allocateInstance(Level.class);var registry=new MappedRegistry<Biome>(Registries.BIOME,com.mojang.serialization.Lifecycle.stable());
        registry.register(Biomes.PLAINS,new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.8f).downfall(.4f).specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build()).mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(BiomeGenerationSettings.EMPTY).build(),com.mojang.serialization.Lifecycle.stable());registry.freeze();level.registry=new RegistryAccess.ImmutableRegistryAccess(List.of(registry));set(mc,Minecraft.class,"level",level);
        var textures=new TextureManager(null);var atlas=(TextureAtlas)unsafe.allocateInstance(TextureAtlas.class);int texture=glGenTextures();glBindTexture(GL_TEXTURE_2D,texture);glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,16,16,0,GL_RGBA,GL_UNSIGNED_BYTE,(ByteBuffer)null);
        var id=AbstractTexture.class.getDeclaredField("id");unsafe.putInt(atlas,unsafe.objectFieldOffset(id),texture);var byPath=TextureManager.class.getDeclaredField("byPath");byPath.setAccessible(true);((Map<ResourceLocation,AbstractTexture>)byPath.get(textures)).put(new ResourceLocation("minecraft:textures/atlas/blocks.png"),atlas);set(mc,Minecraft.class,"textureManager",textures);
        var storage=new SectionStorage(){public int loadSection(me.cortex.voxy.common.world.WorldSection s){return 1;}public void saveSection(me.cortex.voxy.common.world.WorldSection s){}public void putIdMapping(int i,ByteBuffer b){}public Int2ObjectOpenHashMap<byte[]> getIdMappingsData(){return new Int2ObjectOpenHashMap<>();}public void flush(){}public void close(){}public void iteratePositions(int l,LongConsumer c){}};
        var world=new WorldEngine(storage);var manager=new ServiceManager(i->{});System.setProperty("voxy.geometryBufferSizeOverrideMB","16");
        int previousBuffers=-1,previousTextures=-1;long previousBytes=-1;
        for(String shader:List.of("post/ssao.comp","util/memcpy.comp","lod/hierarchical/cleaner/result_transformer.comp","lod/hierarchical/traversal_dev.comp","lod/gl46/buildtranslucents.comp","lod/gl46/cmdgen.comp","chunkoutline/outline.vsh"))for(int round=0;round<2;round++){
            var path=Path.of("assets/voxy/shaders").resolve(shader);Files.createDirectories(path.getParent());Files.writeString(path,"invalid shader syntax\n");
            try{new VoxyRenderSystem(world,manager);throw new AssertionError("injected shader accepted: "+shader);}
            catch(RuntimeException expected){Throwable cause=expected;while(cause.getCause()!=null)cause=cause.getCause();if(!cause.getMessage().contains("Shader"))throw expected;}
            finally{Files.delete(path);Files.deleteIfExists(Path.of("SHADER_DUMP.txt"));RenderResourceReuse.clearResources();}
            var refs=WorldEngine.class.getDeclaredField("refCount");refs.setAccessible(true);if(((java.util.concurrent.atomic.AtomicInteger)refs.get(world)).get()!=0)throw new AssertionError("world ref leak");
            if(Thread.getAllStackTraces().keySet().stream().anyMatch(t->t.isAlive()&&(t.getName().equals("Model factory processor")||t.getName().equals("Async Node Manager"))))throw new AssertionError("constructor started worker before shaders ready");
            var services=ServiceManager.class.getDeclaredField("services");services.setAccessible(true);if(((Object[])services.get(manager)).length!=0)throw new AssertionError("mesh service leak");
            if(previousBuffers>=0&&(GlBuffer.getCount()!=previousBuffers||GlBuffer.getTotalSize()!=previousBytes||GlTexture.getCount()!=previousTextures))throw new AssertionError("GPU resource accumulation "+shader);
            previousBuffers=GlBuffer.getCount();previousBytes=GlBuffer.getTotalSize();previousTextures=GlTexture.getCount();
        }
        for(int round=0;round<2;round++){
            var renderer=new VoxyRenderSystem(world,manager);
            var nodeField=VoxyRenderSystem.class.getDeclaredField("nodeManager");nodeField.setAccessible(true);
            var nodes=nodeField.get(renderer);
            var submit=nodes.getClass().getDeclaredMethod("submitChildChange",me.cortex.voxy.common.world.WorldSection.class);
            submit.setAccessible(true);
            var section=world.acquire(0,0,0,0);
            var begun=new java.util.concurrent.CountDownLatch(1);
            var stopped=new java.util.concurrent.CountDownLatch(1);
            var writer=new java.util.concurrent.FutureTask<Void>(()->{
                submit.invoke(nodes,section);
                begun.countDown();
                for(int i=0;i<32;i++)submit.invoke(nodes,section);
                stopped.await();
                for(int i=0;i<32;i++)submit.invoke(nodes,section);
                return null;
            });
            var writeThread=new Thread(writer,"test section writer");
            writeThread.start();
            try {
                if(!begun.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("section writer did not start");
                renderer.shutdown();
            } finally {
                stopped.countDown();
            }
            writer.get(5,java.util.concurrent.TimeUnit.SECONDS);
            if(section.getRefCount()!=1)throw new AssertionError("shutdown leaked child section refs: "+section.getRefCount());
            section.release();
            RenderResourceReuse.clearResources();
            if(Thread.getAllStackTraces().keySet().stream().anyMatch(t->t.isAlive()&&(t.getName().equals("Model factory processor")||t.getName().equals("Async Node Manager"))))throw new AssertionError("shutdown worker leak");
            if(GlBuffer.getCount()!=previousBuffers||GlBuffer.getTotalSize()!=previousBytes||GlTexture.getCount()!=previousTextures)throw new AssertionError("successful rebuild leaked GPU allocation");
        }
        manager.shutdown();world.free();glDeleteTextures(texture);if(glGetError()!=GL_NO_ERROR)throw new AssertionError("GL error");GLFW.glfwDestroyWindow(window);GLFW.glfwTerminate();
        System.out.println("RENDER_INIT_FAILURE_PASS 14 real constructor failures, two shutdowns with overlapping/late child updates, stable GPU allocation, no worker/service/world/section ref leak");
    }
}
