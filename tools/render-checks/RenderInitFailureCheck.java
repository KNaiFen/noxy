import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.function.LongConsumer;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.client.VoxyClientInstance;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.*;
import me.cortex.voxy.client.core.gl.*;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.IGetIrisVoxyPipelineData;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import me.cortex.voxy.client.mixin.minecraft.MixinLevelRenderer;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.platform.PlatformUtilImpl;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.*;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.config.IrisConfig;
import net.irisshaders.iris.gl.IrisRenderSystem;
import net.irisshaders.iris.pipeline.*;
import net.irisshaders.iris.shaderpack.ShaderPack;
import net.minecraft.client.*;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.texture.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.*;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import org.objectweb.asm.ClassWriter;
import sun.misc.Unsafe;
import static org.lwjgl.opengl.GL46C.*;
import static org.objectweb.asm.Opcodes.*;

/** Real renderer constructor and GL resources; only the absent game shell is stubbed. */
public final class RenderInitFailureCheck {
    static Unsafe unsafe;
    static void set(Object o,Class<?> type,String name,Object value)throws Exception{var f=type.getDeclaredField(name);unsafe.putObject(o,unsafe.objectFieldOffset(f),value);}
    static final class Level extends ClientLevel implements IWorldGetIdentifier {
        RegistryAccess registry;
        WorldIdentifier identifier;
        Level(){super(null,null,null,null,0,0,null,null,false,0);}
        public RegistryAccess registryAccess(){return registry;}
        public int getMinSection(){return -4;}public int getMaxSection(){return 20;}
        public float getShade(Direction direction,boolean shade){return 1;}
        public WorldIdentifier voxy$getIdentifier() { return identifier; }
    }
    public static void main(String[] args)throws Exception{
        var uf=Unsafe.class.getDeclaredField("theUnsafe");uf.setAccessible(true);unsafe=(Unsafe)uf.get(null);
        net.minecraft.SharedConstants.tryDetectVersion();var boot=net.minecraft.server.Bootstrap.class.getDeclaredField("isBootstrapped");boot.setAccessible(true);boot.setBoolean(null,true);net.minecraft.core.registries.BuiltInRegistries.bootStrap();
        if(!GLFW.glfwInit())throw new AssertionError("GLFW");GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE,GLFW.GLFW_FALSE);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR,4);GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR,6);
        long window=GLFW.glfwCreateWindow(32,32,"Render rollback",0,0);GLFW.glfwMakeContextCurrent(window);GL.createCapabilities();com.mojang.blaze3d.systems.RenderSystem.initRenderThread();
        var mc=(Minecraft)unsafe.allocateInstance(Minecraft.class);var instance=Minecraft.class.getDeclaredField("instance");unsafe.putObject(unsafe.staticFieldBase(instance),unsafe.staticFieldOffset(instance),mc);
        if (!RunRegression.neoForge()) {
            var loadingMods = Class.forName("net.minecraftforge.fml.loading.LoadingModList");
            var mods = unsafe.allocateInstance(loadingMods);
            set(mods, loadingMods, "fileById", Map.of());
            var modList = Class.forName("net.minecraftforge.fml.loading.FMLLoader").getDeclaredField("loadingModList");
            modList.setAccessible(true);
            modList.set(null, mods);
        }
        var options=(Options)unsafe.allocateInstance(Options.class);set(options,Options.class,"renderDistance",new OptionInstance<Integer>("check",OptionInstance.noTooltip(),(caption,value)->caption,new OptionInstance.IntRange(2,32),8,value->{}));set(mc,Minecraft.class,"options",options);
        var level=(Level)unsafe.allocateInstance(Level.class);var registry=new MappedRegistry<Biome>(Registries.BIOME,com.mojang.serialization.Lifecycle.stable());
        Registry.register(registry,Biomes.PLAINS,new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.8f).downfall(.4f).specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build()).mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(BiomeGenerationSettings.EMPTY).build());registry.freeze();level.registry=new RegistryAccess.ImmutableRegistryAccess(List.of(registry));set(mc,Minecraft.class,"level",level);
        var textures=new TextureManager(null);var atlas=(TextureAtlas)unsafe.allocateInstance(TextureAtlas.class);int texture=glGenTextures();glBindTexture(GL_TEXTURE_2D,texture);glTexImage2D(GL_TEXTURE_2D,0,GL_RGBA8,16,16,0,GL_RGBA,GL_UNSIGNED_BYTE,(ByteBuffer)null);
        var id=AbstractTexture.class.getDeclaredField("id");unsafe.putInt(atlas,unsafe.objectFieldOffset(id),texture);var byPath=TextureManager.class.getDeclaredField("byPath");byPath.setAccessible(true);((Map<ResourceLocation,AbstractTexture>)byPath.get(textures)).put(ResourceLocation.tryParse("minecraft:textures/atlas/blocks.png"),atlas);set(mc,Minecraft.class,"textureManager",textures);
        var storage=new SectionStorage(){public int loadSection(me.cortex.voxy.common.world.WorldSection s){return 1;}public void saveSection(me.cortex.voxy.common.world.WorldSection s){}public void putIdMapping(int i,ByteBuffer b){}public Int2ObjectOpenHashMap<byte[]> getIdMappingsData(){return new Int2ObjectOpenHashMap<>();}public void flush(){}public void close(){}public void iteratePositions(int l,LongConsumer c){}};
        var world=new WorldEngine(storage);var manager=new ServiceManager(i->{});System.setProperty("voxy.geometryBufferSizeOverrideMB","16");
        if (args[0].equals("iris-fallback")) {
            try { checkIrisFallback(level, world, manager, texture); }
            finally { manager.shutdown(); world.free(); glDeleteTextures(texture); GLFW.glfwDestroyWindow(window); GLFW.glfwTerminate(); }
            return;
        }
        checkModelAllocation(mc, level, world);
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
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            glViewport(2, 3, 10, 11);
            var view = renderer.getViewport();
            view.setScreenSize(8, 8);
            renderer.renderOpaque(view);
            renderer.renderOpaque(view);
            var viewport = new int[4];
            glGetIntegerv(GL_VIEWPORT, viewport);
            if (!Arrays.equals(viewport, new int[]{2, 3, 10, 11}) || glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) != 0)
                throw new AssertionError("Skipped default framebuffer render changed GL state");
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
        System.out.println("RENDER_INIT_FAILURE_PASS 14 real constructor failures, two shutdowns with overlapping/late child updates, stable GPU allocation, no worker/service/world/section ref leak; default framebuffer skipped");
    }

    private static void checkModelAllocation(Minecraft mc, Level level, WorldEngine world) throws Exception {
        int before = modelNativeAllocations();
        mc.level = null;
        try {
            new ModelFactory(world.getMapper(), null);
            throw new AssertionError("Missing world unexpectedly constructed a model factory");
        } catch (NullPointerException expected) {
            if (modelNativeAllocations() != before) throw new AssertionError("Scratch allocated before validating world");
        } finally {
            mc.level = level;
        }
        var marker = new AssertionError("injected first bake queue failure");
        try {
            new ModelFactory(world.getMapper(), null) {
                @Override public boolean addEntry(int id) {
                    if (modelNativeAllocations() != before + 1) throw new AssertionError("Scratch allocation not observed");
                    throw marker;
                }
            };
            throw new AssertionError("Failed model constructor returned");
        } catch (AssertionError expected) {
            if (expected != marker) throw expected;
            if (modelNativeAllocations() != before) throw new AssertionError("Scratch leaked after allocation");
        }
        System.out.println("MODEL_NATIVE_ROLLBACK_PASS before allocation and during first bake queue insertion");
    }

    private static int modelNativeAllocations() {
        var count = new int[1];
        MemoryUtil.memReport((address, bytes, thread, name, stack) -> {
            if (bytes == ModelFactory.MODEL_TEXTURE_SIZE * ModelFactory.MODEL_TEXTURE_SIZE * 8 * 6
                    && Arrays.stream(stack).anyMatch(f -> f.getClassName().equals(ModelFactory.class.getName()) && f.getMethodName().equals("<init>"))) {
                count[0]++;
            }
        });
        return count[0];
    }

    private static void checkIrisFallback(Level level, WorldEngine world, ServiceManager services, int texture) throws Exception {
        var platform = VoxyCommon.class.getDeclaredField("PLATFORM_UTIL");
        platform.setAccessible(true);
        platform.set(null, new PlatformUtilImpl() {
            @Override public boolean isModLoaded(String mod) { return mod.equals(RunRegression.neoForge() ? "iris" : "oculus"); }
        });
        IrisRenderSystem.initRenderer();
        VoxyConfig.CONFIG.enabled = true;
        VoxyConfig.CONFIG.enableRendering = true;
        level.identifier = new WorldIdentifier(net.minecraft.world.level.Level.OVERWORLD, 0, null);
        set(level, net.minecraft.world.level.Level.class, "dimension", net.minecraft.world.level.Level.OVERWORLD);
        var type = new net.minecraft.world.level.dimension.DimensionType(OptionalLong.empty(), true, false, false, true,
                1, true, false, -64, 384, 384, net.minecraft.tags.BlockTags.INFINIBURN_OVERWORLD,
                ResourceLocation.tryParse("minecraft:overworld"), 0,
                new net.minecraft.world.level.dimension.DimensionType.MonsterSettings(false, true, net.minecraft.util.valueproviders.ConstantInt.of(0), 0));
        set(level, net.minecraft.world.level.Level.class, "dimensionTypeRegistration", Holder.direct(type));
        var mixin = new MixinLevelRenderer() {};
        set(mixin, MixinLevelRenderer.class, "level", level);
        int[] lookups = {0}, reloads = {0};
        class Instance extends VoxyClientInstance {
            WorldEngine fixtureWorld;
            ServiceManager fixtureServices;
            int rebuilds;
            @Override public WorldEngine getOrCreate(WorldIdentifier id) { return fixtureWorld; }
            @Override public ServiceManager getServiceManager() { return fixtureServices; }
            @Override public void updateDedicatedThreads() { rebuilds++; }
        }
        var global = VoxyCommon.class.getDeclaredField("INSTANCE");
        global.setAccessible(true);
        var clientInstance = (Instance) unsafe.allocateInstance(Instance.class);
        clientInstance.fixtureWorld = world;
        clientInstance.fixtureServices = services;
        VoxyCommon.setInstanceFactory(() -> clientInstance);
        global.set(null, clientInstance);
        // Warm shared GL resources before measuring the attempted Iris build.
        new VoxyRenderSystem(world, services).shutdown();
        RenderResourceReuse.clearResources();
        int buffers = GlBuffer.getCount(), textures = GlTexture.getCount();
        long bytes = GlBuffer.getTotalSize();
        var refs = WorldEngine.class.getDeclaredField("refCount");
        refs.setAccessible(true);
        var refCount = (java.util.concurrent.atomic.AtomicInteger) refs.get(world);
        var registered = ServiceManager.class.getDeclaredField("services");
        registered.setAccessible(true);
        var data = (IrisVoxyRenderPipelineData) unsafe.allocateInstance(IrisVoxyRenderPipelineData.class);
        set(data, IrisVoxyRenderPipelineData.class, "opaqueDrawTargets", new int[]{texture});
        set(data, IrisVoxyRenderPipelineData.class, "translucentDrawTargets", new int[]{texture});
        set(data, IrisVoxyRenderPipelineData.class, "worldCurvature", IrisShaderPatch.WorldCurvature.OFF);
        var broken = (WorldRenderingPipeline) java.lang.reflect.Proxy.newProxyInstance(RenderInitFailureCheck.class.getClassLoader(),
                new Class<?>[]{WorldRenderingPipeline.class, IGetIrisVoxyPipelineData.class}, (proxy, method, values) -> switch (method.getName()) {
                    case "voxy$awaitingBlockIds" -> false;
                    case "voxy$getPipelineData" -> {
                        if (++lookups[0] == 2) {
                            mixin.voxy$createRenderer();
                            if (mixin.voxy$getRenderSystem() != null || refCount.get() != 1) throw new AssertionError("Reentrant renderer escaped");
                        }
                        yield data;
                    }
                    default -> throw new AssertionError("Unexpected pipeline call " + method);
                });
        Path bad = Path.of("assets/voxy/shaders/post/depth_far.frag");
        var manager = new PipelineManager(dimension -> {
            reloads[0]++;
            if (refCount.get() != 0 || mixin.voxy$getRenderSystem() != null || IrisUtil.disableIrisShaders())
                throw new AssertionError("Iris fallback started before rollback or reentered disable");
            try {
                if (((Object[]) registered.get(services)).length != 0) throw new AssertionError("Renderer service not rolled back");
                Files.delete(bad);
            } catch (ReflectiveOperationException | java.io.IOException e) {
                throw new RuntimeException(e);
            }
            RenderResourceReuse.clearResources();
            if (GlBuffer.getCount() != buffers || GlBuffer.getTotalSize() != bytes || GlTexture.getCount() != textures
                    || Thread.getAllStackTraces().keySet().stream().anyMatch(t -> t.getName().equals("Model factory processor") || t.getName().equals("Async Node Manager")))
                throw new AssertionError("Iris rollback retained GPU resources or workers");
            mixin.voxy$createRenderer(); // Equivalent to the level renderer callback during Iris reload.
            return new VanillaRenderingPipeline();
        });
        var slot = PipelineManager.class.getDeclaredField("pipeline"); slot.setAccessible(true); slot.set(manager, broken);
        var managerField = Iris.class.getDeclaredField("pipelineManager"); managerField.setAccessible(true); managerField.set(null, manager);
        var pack = Iris.class.getDeclaredField("currentPack"); pack.setAccessible(true); pack.set(null, unsafe.allocateInstance(ShaderPack.class));
        // The launcher normally widens OptionInstance for Iris's GUI-backed config I/O.
        // Keep real Iris reload and Noxy rollback; provide only in-memory config storage.
        var fixture = new ClassWriter(0);
        fixture.visit(V21, ACC_PUBLIC, "InMemoryIrisConfig", null, IrisConfig.class.getName().replace('.', '/'), null);
        for (String method : List.of("initialize", "save")) {
            var body = fixture.visitMethod(ACC_PUBLIC, method, "()V", null, null);
            body.visitCode(); body.visitInsn(RETURN); body.visitMaxs(0, 1); body.visitEnd();
        }
        fixture.visitEnd();
        var irisConfig = (IrisConfig) unsafe.allocateInstance(java.lang.invoke.MethodHandles.lookup().defineClass(fixture.toByteArray()));
        irisConfig.setShadersEnabled(true);
        var configField = Iris.class.getDeclaredField("irisConfig"); configField.setAccessible(true); configField.set(null, irisConfig);
        Files.createDirectories(bad.getParent());
        Files.writeString(bad, "invalid Iris shader syntax\n");
        try {
            mixin.voxy$createRenderer();
            if (mixin.voxy$getRenderSystem() == null || refCount.get() != 1 || lookups[0] != 2 || reloads[0] != 1 || clientInstance.rebuilds != 1)
                throw new AssertionError("Expected one failed Iris build and one normal rebuild: " + lookups[0] + "/" + reloads[0] + "/" + clientInstance.rebuilds);
        } finally {
            mixin.voxy$shutdownRenderer();
            RenderResourceReuse.clearResources();
            Files.deleteIfExists(bad);
            Files.deleteIfExists(Path.of("SHADER_DUMP.txt"));
            global.set(null, null);
        }
        if (refCount.get() != 0) throw new AssertionError("Iris fallback world ref leak");
        System.out.println("IRIS_RENDER_ROLLBACK_PASS recursive creation blocked, Iris reload once, old GPU/workers/services released, world refs=0");
    }
}
