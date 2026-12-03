import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import it.unimi.dsi.fastutil.ints.*;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import me.cortex.voxy.client.compat.SeasonalSnow;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.model.*;
import me.cortex.voxy.client.core.model.bakery.SoftwareModelTextureBakery;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.common.config.IMappingStorage;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.FoliageColor;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import sun.misc.Unsafe;
import static org.lwjgl.opengl.GL46C.*;

public final class P1ModelStabilityCheck {
    private static Unsafe unsafe;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Field field(Class<?> type, String name) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static Method method(Class<?> type, String name, Class<?>... args) throws Exception {
        var method = type.getDeclaredMethod(name, args);
        method.setAccessible(true);
        return method;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        field(target.getClass(), name).set(target, value);
    }

    private static Biome biome(int water) {
        return new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.5f).downfall(.5f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(water).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(BiomeGenerationSettings.EMPTY).build();
    }

    private static Holder<Biome> holder(int id) {
        return Holder.Reference.createStandAlone(new HolderOwner<Biome>() {},
                ResourceKey.create(Registries.BIOME, ResourceLocation.tryParse("offline:b" + id)));
    }

    private static ModelFactory offlineFactory() throws Exception {
        var factory = (ModelFactory) unsafe.allocateInstance(ModelFactory.class);
        set(factory, "appearance", new ModelFactory.Appearance(0, null));
        set(factory, "biomeQueue", new ConcurrentLinkedDeque<Mapper.BiomeEntry>());
        set(factory, "uploadResults", new ConcurrentLinkedDeque<>());
        set(factory, "bakeQueue", new ConcurrentLinkedDeque<>());
        set(factory, "uploadedBatches", new ConcurrentLinkedDeque<>());
        set(factory, "biomeUploads", new AtomicInteger());
        set(factory, "biomes", new ArrayList<Biome>());
        set(factory, "modelsRequiringBiomeColours", new ArrayList<>());
        set(factory, "blockStatesInFlight", new IntOpenHashSet());
        return factory;
    }

    private static void mapper(Biome known, Biome unknown) throws Exception {
        var persisted = new Int2ObjectOpenHashMap<byte[]>();
        var mapper = new Mapper(new IMappingStorage() {
            public synchronized void putIdMapping(int id, ByteBuffer buffer) {
                var bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                persisted.put(id, bytes);
            }
            public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() { return persisted; }
            public void flush() {}
            public void close() {}
        });
        var factory = offlineFactory();
        set(factory, "mapper", mapper);
        var climate = new SeasonalSnow.Climate(known, true, 0, 13, 17, 19);
        var climates = new HashMap<String, SeasonalSnow.Climate>();
        for (int id = 0; id < 512; id++) climates.put("offline:b" + id, climate);
        var order = new ArrayList<Integer>();
        var holdingFactory = new CountDownLatch(1);
        var enteredCallback = new CountDownLatch(1);
        var states = new ArrayList<BlockState>();
        for (var block : BuiltInRegistries.BLOCK) states.addAll(block.getStateDefinition().getPossibleStates());
        check(states.size() >= 512, "offline registry lacks states");
        mapper.setBiomeCallback(entry -> {
            order.add(entry.id);
            enteredCallback.countDown();
            factory.addBiome(entry);
        });
        var pool = Executors.newFixedThreadPool(6, runnable -> {
            var thread = new Thread(runnable);
            thread.setDaemon(true);
            return thread;
        });
        try {
            var refresh = pool.submit(() -> {
                synchronized (factory) {
                    holdingFactory.countDown();
                    check(enteredCallback.await(5, TimeUnit.SECONDS), "registration never reached callback");
                    factory.refreshSeason(new SeasonalSnow(climates, true));
                    check(factory.appearance().snow().climate(0) == climate, "refresh missed published biome");
                }
                return null;
            });
            check(holdingFactory.await(5, TimeUnit.SECONDS), "refresh worker did not hold factory");
            var first = pool.submit(() -> mapper.getIdForBiome(holder(0)));
            refresh.get(5, TimeUnit.SECONDS);
            check(first.get(5, TimeUnit.SECONDS) == 0, "initial biome");
            var jobs = new ArrayList<Future<?>>();
            var start = new CountDownLatch(1);
            for (int thread = 0; thread < 4; thread++) {
                int startId = thread;
                jobs.add(pool.submit(() -> {
                    start.await();
                    for (int id = startId; id < 512; id += 4) {
                        mapper.getIdForBiome(holder(id));
                        var state = states.get(id);
                        int blockId = mapper.getIdForBlockState(state);
                        if (!state.isAir()) {
                            check(mapper.getBlockStateFromBlockId(blockId) == state, "published state changed");
                            mapper.getBlockStateOpacity(blockId);
                        }
                    }
                    return null;
                }));
            }
            jobs.add(pool.submit(() -> {
                start.await();
                for (int round = 0; round < 300; round++) factory.refreshSeason(new SeasonalSnow(climates, true));
                return null;
            }));
            jobs.add(pool.submit(() -> {
                start.await();
                for (int round = 0; round < 1000; round++) {
                    int count = mapper.getBlockStateCount();
                    for (int id = 0; id < count; id++) {
                        check(mapper.getBlockStateFromBlockId(id) != null, "published count exposed null state");
                        mapper.getBlockStateOpacity(id);
                    }
                }
                return null;
            }));
            start.countDown();
            for (var job : jobs) job.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        int previousSize = persisted.size();
        for (int id = 512; id < 532; id++) check(mapper.getIdForBiome(holder(id)) == 0, "overflow did not use biome 0");
        check(persisted.size() == previousSize, "overflow persisted");
        check(mapper.getBiomeEntries().length == 512 && order.size() == 512, "biome count");
        var snow = factory.appearance().snow();
        for (int id = 0; id < 512; id++) {
            check(order.get(id) == id, "callback order broken");
            check(snow.climate(id) == climate, "latest season missed biome " + id);
        }
        for (long mapping : new long[] {Mapper.composeMappingId((byte) 0xA5, -1, 513),
                Mapper.withBlockBiome(Mapper.airWithLight(0xA5), -1, 513)}) {
            check(Mapper.getLightId(mapping) == 0xA5 && Mapper.getBlockId(mapping) == 0xFFFFF
                    && Mapper.getBiomeId(mapping) == 1, "mapping exceeded its bit field");
        }
        snow.addBiome(new Mapper.BiomeEntry(-1, "offline:b0"));
        snow.addBiome(new Mapper.BiomeEntry(900, "offline:b0"));
        check(snow.climate(900) == climate && snow.climate(-1) == null && snow.climate(2000) == null, "climate growth");
        check(snow.birchColour(unknown) == FoliageColor.getBirchColor(), "unknown birch tint");
        var grass = net.minecraft.client.renderer.BiomeColors.GRASS_COLOR_RESOLVER;
        check(snow.colour(unknown, grass) == grass.getColor(unknown, 0, 0), "unknown resolver tint");
    }

    private static void bake(ModelFactory factory, Biome known, Biome later) throws Exception {
        var ids = new int[4];
        Arrays.fill(ids, -1);
        set(factory, "idMappings", ids);
        var textures = new Object2IntOpenHashMap<>();
        textures.defaultReturnValue(-1);
        set(factory, "modelTexture2id", textures);
        set(factory, "metadataCache", new long[4]);
        set(factory, "waterModels", new boolean[4]);
        set(factory, "fluidStateLUT", new int[4]);
        set(factory, "faceLayers", new long[4][][]);
        set(factory, "bakery2", unsafe.allocateInstance(SoftwareModelTextureBakery.class));
        set(factory, "blockStatesInFlightLock", new ReentrantLock());
        @SuppressWarnings("unchecked")
        var biomes = (List<Biome>) field(ModelFactory.class, "biomes").get(factory);
        factory.addBiome(new Mapper.BiomeEntry(0, "offline:no_world"));
        check(!factory.processAllThings() && biomes.isEmpty(), "unavailable biome was not skipped");
        Collections.addAll(biomes, known, null, later);
        var inFlight = (IntOpenHashSet) field(ModelFactory.class, "blockStatesInFlight").get(factory);
        var bake = method(ModelFactory.class, "processTextureBakeResult", int.class, net.minecraft.world.level.block.state.BlockState.class,
                ColourDepthTextureData[].class, boolean.class, boolean.class, RenderType.class);
        var buildBiomeUpload = method(ModelFactory.class, "buildBiomeUpload");
        for (int id = 0; id < 3; id++) {
            var colour = new int[256];
            var depth = new int[256];
            for (int y = 0; y < 14; y++) for (int x = 0; x < 14; x++) {
                colour[y * 16 + x] = 0xFF123456 + id;
                depth[y * 16 + x] = x < 7 ? 1 : (1 << 28) | 1;
            }
            var faces = new ColourDepthTextureData[6];
            Arrays.fill(faces, new ColourDepthTextureData(colour, depth, 16, 16));
            set(factory, "geometryModelStart", id == 0 ? 16 : 2);
            inFlight.add(id);
            Object result = bake.invoke(factory, id, Blocks.GRASS_BLOCK.defaultBlockState(), faces, false, false, RenderType.solid());
            check(!inFlight.contains(id), "bake left in-flight ID");
            if (id == 2) {
                check(result == null && ids[id] == 0, "full model buffer did not fall back to 0");
                continue;
            }
            check(result != null && ids[id] == id, "base model lost");
            try {
                var type = result.getClass();
                check((field(type, "geometry").get(result) != null) == (id == 0), "fixture did not exercise layered model collision");
                var colours = (MemoryBuffer) field(type, "biomeUpload").get(result);
                checkColours(colours, 1, known, later);
            } finally {
                method(result.getClass(), "free").invoke(result);
            }
        }
        Object relocation = buildBiomeUpload.invoke(factory);
        try {
            var colours = (MemoryBuffer) field(relocation.getClass(), "biomeColourBuffer").get(relocation);
            checkColours(colours, 2, known, later);
        } finally {
            method(relocation.getClass(), "free").invoke(relocation);
        }
    }

    private static void checkColours(MemoryBuffer colours, int models, Biome first, Biome last) {
        check(colours.size == models * 12L, "wrong colour stride");
        for (int model = 0; model < models; model++) {
            long address = colours.address + model * 12L;
            check(MemoryUtil.memGetInt(address) == (0xFF000000 | first.getWaterColor())
                    && MemoryUtil.memGetInt(address + 4) == 0xFFFFFFFF
                    && MemoryUtil.memGetInt(address + 8) == (0xFF000000 | last.getWaterColor()), "null slot shifted biome colours");
        }
    }

    private static void colourCapacity() throws Exception {
        check(GLFW.glfwInit(), "GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 6);
        long window = GLFW.glfwCreateWindow(32, 32, "P1 colour capacity", 0, 0);
        check(window != 0, "GL context");
        GLFW.glfwMakeContextCurrent(window);
        GL.createCapabilities();
        var store = (ModelStore) unsafe.allocateInstance(ModelStore.class);
        var models = new GlBuffer(ModelStore.MODEL_SIZE * 32769L);
        var atlas = new GlTexture().store(GL_RGBA8, 4, 48, 32);
        var old = new GlBuffer(4L * (1 << 16));
        set(store, "modelBuffer", models);
        set(store, "modelColourBuffer", old);
        set(store, "textures", atlas);
        var colours = field(ModelStore.class, "modelColourBuffer");
        var stream = UploadStream.INSTANCE;
        try {
            MemoryUtil.memPutInt(stream.upload(old, 0, 4), 0x12003456);
            var type = Class.forName(ModelFactory.class.getName() + "$ModelBakeResultUpload");
            var constructor = type.getDeclaredConstructor();
            constructor.setAccessible(true);
            var result = constructor.newInstance();
            var upload = method(type, "upload", ModelStore.class);
            try {
                set(result, "modelId", 0);
                set(result, "biomeUploadIndex", (int) (old.size() / 4));
                var colour = new MemoryBuffer(4);
                MemoryUtil.memPutInt(colour.address, 0x65432100);
                set(result, "biomeUpload", colour);
                upload.invoke(result, store);
                stream.commit();
                var grown = (GlBuffer) colours.get(store);
                int[] value = new int[1];
                glGetNamedBufferSubData(grown.id, 0, value);
                check(!glIsBuffer(old.id) && grown.size() == old.size() * 2 && value[0] == 0x12003456, "growth lost pending old upload");
                glGetNamedBufferSubData(grown.id, old.size(), value);
                check(value[0] == 0x65432100, "growth lost new colour");
            } finally {
                method(type, "free").invoke(result);
            }
            type = Class.forName(ModelFactory.class.getName() + "$BiomeUploadResult");
            constructor = type.getDeclaredConstructor(int.class, int.class);
            constructor.setAccessible(true);
            var grown = (GlBuffer) colours.get(store);
            var relocation = constructor.newInstance((int) (grown.size() / 4 + 1), 1);
            try {
                var data = (MemoryBuffer) field(type, "biomeColourBuffer").get(relocation);
                data.zero();
                MemoryUtil.memPutInt(data.address + grown.size(), 0x25000000);
                ((MemoryBuffer) field(type, "modelBiomeIndexPairs").get(relocation)).zero();
                method(type, "upload", ModelStore.class).invoke(relocation, store);
                stream.commit();
                int[] value = new int[1];
                var next = (GlBuffer) colours.get(store);
                glGetNamedBufferSubData(next.id, grown.size(), value);
                check(!glIsBuffer(grown.id) && next.size() == grown.size() * 2 && value[0] == 0x25000000, "relocation failed to grow colour buffer");
                check(glGetError() == GL_NO_ERROR, "GL colour growth error");
            } finally {
                method(type, "free").invoke(relocation);
            }
            var large = constructor.newInstance(512, 32769);
            try {
                var data = (MemoryBuffer) field(type, "biomeColourBuffer").get(large);
                check(data.size > stream.capacity(), "large table fits the staging buffer");
                data.zero();
                long[] offsets = {0, stream.capacity() / 2, data.size - 4};
                for (int i = 0; i < offsets.length; i++) MemoryUtil.memPutInt(data.address + offsets[i], 0x12345678 + i);
                var pairs = (MemoryBuffer) field(type, "modelBiomeIndexPairs").get(large);
                for (int i = 0; i < 32769; i++) MemoryUtil.memPutLong(pairs.address + i * 8L, i | ((long) (i * 512) << 32));
                method(type, "upload", ModelStore.class).invoke(large, store);
                stream.commit();
                var next = (GlBuffer) colours.get(store);
                int[] value = new int[1];
                for (int i = 0; i < offsets.length; i++) {
                    glGetNamedBufferSubData(next.id, offsets[i], value);
                    check(value[0] == 0x12345678 + i, "chunked upload corrupted colour " + i);
                }
                glGetNamedBufferSubData(models.id, 32768L * ModelStore.MODEL_SIZE + 28, value);
                check(value[0] == 32768 * 512 && glGetError() == GL_NO_ERROR, "chunked upload did not finish relocation");
            } finally {
                method(type, "free").invoke(large);
            }
        } finally {
            ((GlBuffer) colours.get(store)).free();
            models.free();
            atlas.free();
            GLFW.glfwDestroyWindow(window);
            GLFW.glfwTerminate();
        }
    }

    public static void main(String[] args) throws Exception {
        unsafe = (Unsafe) field(Unsafe.class, "theUnsafe").get(null);
        net.minecraft.SharedConstants.tryDetectVersion();
        field(net.minecraft.server.Bootstrap.class, "isBootstrapped").setBoolean(null, true);
        BuiltInRegistries.bootStrap();
        if (!RunRegression.neoForge()) RunRegression.initForgeModLoader(unsafe);
        var mc = (Minecraft) unsafe.allocateInstance(Minecraft.class);
        var singleton = field(Minecraft.class, "instance");
        unsafe.putObject(unsafe.staticFieldBase(singleton), unsafe.staticFieldOffset(singleton), mc);
        var colours = new BlockColors();
        field(Minecraft.class, "blockColors").set(mc, colours);
        colours.register((state, getter, pos, tint) -> getter.getBlockTint(pos, (biome, x, z) -> biome.getWaterColor()), Blocks.GRASS_BLOCK);
        var first = biome(0x112233);
        var later = biome(0x556677);
        mapper(first, later);
        var factory = offlineFactory();
        net.minecraft.client.color.block.BlockColor shade = (state, getter, pos, tint) ->
                (int) (getter.getShade(Direction.UP, true) * 100);
        var capture = method(ModelFactory.class, "captureColourConstant", net.minecraft.client.color.block.BlockColor.class,
                net.minecraft.world.level.block.state.BlockState.class, Biome.class);
        check((int) capture.invoke(factory, shade, Blocks.GRASS_BLOCK.defaultBlockState(), first) == 100, "offline shade fallback");
        bake(factory, first, later);
        colourCapacity();
        System.out.println("P1_MODEL_PASS concurrent snapshots and refresh, offline tint slots, capacity fallback and GPU growth");
    }
}
