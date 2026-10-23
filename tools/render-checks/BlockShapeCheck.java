import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.ZipFile;
import java.io.*;
import com.google.common.collect.ImmutableMap;
import com.google.gson.*;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.block.BlockModelShaper;
import net.minecraft.client.renderer.block.model.*;
import net.minecraft.client.renderer.texture.*;
import net.minecraft.client.resources.model.*;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraftforge.client.*;
import org.lwjgl.system.MemoryUtil;
import sun.misc.Unsafe;
import me.cortex.voxy.client.core.model.*;
import me.cortex.voxy.client.core.model.bakery.*;
import me.cortex.voxy.common.config.IMappingStorage;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.client.core.rendering.building.RenderDataFactory;

/** Vanilla JSON -> Forge model -> Noxy bake queue/rasterizer/production metadata. */
public class BlockShapeCheck {
    static Unsafe unsafe;
    static ZipFile zip;
    static final Map<ResourceLocation,BlockModel> models = new HashMap<>();
    static final Map<Material,TextureAtlasSprite> sprites = new HashMap<>();
    static final int[] atlas = new int[2048 * 2048];
    static Field field(Class<?> type, String name) throws ReflectiveOperationException {
        var f = type.getDeclaredField(name); f.setAccessible(true); return f;
    }
    static void set(Object target, String name, Object value) throws Exception {
        field(target.getClass(), name).set(target, value);
    }
    static String json(String name) throws IOException {
        return new String(zip.getInputStream(zip.getEntry(name)).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    }
    static BlockModel model(ResourceLocation id) {
        var known = models.get(id); if (known != null) return known;
        try {
            var model = BlockModel.fromString(json("assets/" + id.getNamespace() + "/models/" + id.getPath() + ".json"));
            models.put(id, model); model.resolveParents(BlockShapeCheck::model); return model;
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
    static TextureAtlasSprite sprite(Material material) {
        var known = sprites.get(material); if (known != null) return known;
        try {
            var id = material.texture();
            var image = javax.imageio.ImageIO.read(zip.getInputStream(zip.getEntry("assets/" + id.getNamespace() + "/textures/" + id.getPath() + ".png")));
            int size = Math.min(image.getWidth(), image.getHeight());
            if (size > 32) throw new AssertionError("Fixture texture too large: " + id);
            int slot = sprites.size(), x = (slot % 64) * 32, y = (slot / 64) * 32;
            for (int by = 0; by < size; by++) for (int bx = 0; bx < size; bx++) {
                int c = image.getRGB(bx, by);
                atlas[(y + by) * 2048 + x + bx] = (c & 0xff00ff00) | ((c & 255) << 16) | ((c >>> 16) & 255);
            }
            var contents = (SpriteContents) unsafe.allocateInstance(SpriteContents.class);
            for (String dim : List.of("width", "height")) unsafe.putInt(contents, unsafe.objectFieldOffset(field(SpriteContents.class, dim)), size);
            var ctor = TextureAtlasSprite.class.getDeclaredConstructor(ResourceLocation.class, SpriteContents.class, int.class, int.class, int.class, int.class);
            ctor.setAccessible(true);
            var result = ctor.newInstance(new ResourceLocation("minecraft:textures/atlas/blocks.png"), contents, 2048, 2048, x, y);
            sprites.put(material, result); return result;
        } catch (ReflectiveOperationException | IOException e) { throw new RuntimeException(e); }
    }
    @SuppressWarnings({"rawtypes", "unchecked"})
    static boolean matches(String key, BlockState state) {
        if (key.isEmpty()) return true;
        for (String part : key.split(",")) {
            String[] kv = part.split("="); Property property = state.getBlock().getStateDefinition().getProperty(kv[0]);
            if (!property.getName(state.getValue(property)).equals(kv[1])) return false;
        }
        return true;
    }
    static class Storage implements IMappingStorage {
        public void putIdMapping(int id, ByteBuffer data) {}
        public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() { return new Int2ObjectOpenHashMap<>(); }
        public void flush() {}
        public void close() {}
    }
    static class World extends WorldEngine {
        WorldSection neighbor;
        World() { super(null); }
        @Override public WorldSection acquire(int level, int x, int y, int z) { neighbor.acquire(); return neighbor; }
    }
    record Baked(ColourDepthTextureData[] textures, int flags, RenderType layer) {}
    static Baked capture(SoftwareModelTextureBakery bakery, BlockState state, long buffer) {
        int flags = bakery.renderToOutput(state, buffer);
        var textures = new ColourDepthTextureData[6];
        for (int face = 0; face < 6; face++) {
            int[] colour = new int[256], depth = new int[256];
            for (int i = 0; i < 256; i++) { long v = MemoryUtil.memGetLong(buffer + (face * 256L + i) * 8); colour[i] = (int)v; depth[i] = (int)(v >>> 32); }
            textures[face] = new ColourDepthTextureData(colour, depth, 16, 16);
        }
        RenderType layer = null;
        if ((flags & 4) != 0) {
            boolean translucent = false, solid = true;
            for (var t : textures) { translucent |= TextureUtils.hasTranslucentPixel(t); solid &= TextureUtils.isSolidWhereDrawn(t); }
            layer = translucent ? RenderType.translucent() : solid ? RenderType.solid() : RenderType.cutout();
        }
        if (layer == null && (flags & 8) != 0) layer = RenderType.cutout();
        if (layer == null || SoftwareModelTextureBakery.isLeaves(state) && !bakery.naturalLeaves) layer = RenderType.solid();
        return new Baked(textures, flags, layer);
    }
    public static void main(String[] args) throws Exception {
        String stage = args.length > 1 ? args[1] : "fixed";
        unsafe = (Unsafe)field(Unsafe.class, "theUnsafe").get(null);
        net.minecraft.SharedConstants.tryDetectVersion(); field(net.minecraft.server.Bootstrap.class, "isBootstrapped").setBoolean(null, true);
        BuiltInRegistries.bootStrap();
        Object modLoader = unsafe.allocateInstance(net.minecraftforge.fml.ModLoader.class);
        var mi = field(net.minecraftforge.fml.ModLoader.class, "INSTANCE"); unsafe.putObject(unsafe.staticFieldBase(mi), unsafe.staticFieldOffset(mi), modLoader);
        var mc = (Minecraft)unsafe.allocateInstance(Minecraft.class);
        var manager = (ModelManager)unsafe.allocateInstance(ModelManager.class); var shaper = new BlockModelShaper(manager);
        set(manager, "blockModelShaper", shaper); set(mc, "modelManager", manager); set(mc, "blockColors", new BlockColors());
        var singleton = field(Minecraft.class, "instance"); unsafe.putObject(unsafe.staticFieldBase(singleton), unsafe.staticFieldOffset(singleton), mc);
        ItemBlockRenderTypes.setFancy(true);
        Map<ResourceLocation,RenderTypeGroup> types = new HashMap<>();
        var defaults = NamedRenderTypeManager.class.getDeclaredMethod("preRegisterVanillaRenderTypes", Map.class); defaults.setAccessible(true); defaults.invoke(null, types);
        field(NamedRenderTypeManager.class, "RENDER_TYPES").set(null, ImmutableMap.copyOf(types));
        me.cortex.voxy.client.config.VoxyConfig.CONFIG.naturalLeaves = true;
        ModelBaker baker = new ModelBaker() {
            public UnbakedModel getModel(ResourceLocation id) { return model(id); }
            public BakedModel bake(ResourceLocation id, ModelState state) { return model(id).bake(this, BlockShapeCheck::sprite, state, id); }
            public BakedModel bake(ResourceLocation id, ModelState state, java.util.function.Function<Material,TextureAtlasSprite> getter) { return model(id).bake(this, getter, state, id); }
            public java.util.function.Function<Material,TextureAtlasSprite> getModelTextureGetter() { return BlockShapeCheck::sprite; }
        };
        String[] names = {"oak_stairs", "blackstone_stairs", "oak_planks", "blackstone", "oak_slab", "stone_slab", "oak_fence", "oak_fence_gate", "cobblestone_wall", "oak_door", "iron_door", "oak_trapdoor", "iron_trapdoor", "glass", "black_stained_glass", "glass_pane", "black_stained_glass_pane", "iron_bars", "ladder", "scaffolding", "oak_leaves", "grass", "fern", "dandelion", "vine", "snow", "white_carpet", "farmland", "dirt_path", "soul_sand", "cauldron", "hopper", "anvil", "grindstone", "stonecutter", "composter", "cactus", "chain", "end_rod", "rail", "piston", "piston_head", "stone_button", "oak_pressure_plate", "flower_pot"};
        Map<BlockState,BakedModel> cache = new LinkedHashMap<>();
        try (var resource = new ZipFile(args[0])) {
            zip = resource;
            for (String name : names) {
                var block = BuiltInRegistries.BLOCK.get(new ResourceLocation("minecraft", name));
                var context = new BlockModelDefinition.Context(); context.setDefinition(block.getStateDefinition());
                var definition = BlockModelDefinition.fromStream(context, new StringReader(json("assets/minecraft/blockstates/" + name + ".json")));
                for (var state : block.getStateDefinition().getPossibleStates()) {
                    UnbakedModel unbaked = definition.isMultiPart() ? definition.getMultiPart() : definition.getVariants().entrySet().stream().filter(e -> matches(e.getKey(), state)).findFirst().orElseThrow().getValue();
                    unbaked.resolveParents(BlockShapeCheck::model);
                    cache.put(state, unbaked.bake(baker, BlockShapeCheck::sprite, BlockModelRotation.X0_Y0, new ResourceLocation("minecraft", name)));
                    state.initCache();
                }
            }
            Blocks.AIR.defaultBlockState().initCache(); Blocks.WATER.defaultBlockState().initCache();
            shaper.replaceCache(cache);
            var bakery = new SoftwareModelTextureBakery();
            ((SoftwareRasterizer)field(SoftwareModelTextureBakery.class, "rasterizer").get(bakery)).setSamplerTexture(atlas, 2048, 2048);
            var mapper = new Mapper(new Storage()); int waterId = mapper.getIdForBlockState(Blocks.WATER.defaultBlockState());
            var factory = (ModelFactory)unsafe.allocateInstance(ModelFactory.class);
            int[] mappings = new int[1 << 20]; Arrays.fill(mappings, -1); mappings[0] = 0; mappings[waterId] = 1;
            int[] fluids = new int[1 << 16]; Arrays.fill(fluids, -1); fluids[1] = 1;
            set(factory, "mapper", mapper); set(factory, "idMappings", mappings); set(factory, "renderMappings", mappings);
            set(factory, "fluidStateLUT", fluids); set(factory, "metadataCache", new long[1 << 16]); set(factory, "waterModels", new boolean[1 << 16]);
            set(factory, "faceLayers", new long[1 << 16][][]); set(factory, "geometryModelStart", 1 << 16);
            set(factory, "bakery2", bakery); set(factory, "blockStatesInFlight", new IntOpenHashSet()); set(factory, "blockStatesInFlightLock", new ReentrantLock());
            var queue = new ConcurrentLinkedDeque<>(); set(factory, "bakeQueue", queue);
            var entries = new Object2IntOpenHashMap<Object>(); entries.defaultReturnValue(-1);
            var entryCtor = Class.forName(ModelFactory.class.getName() + "$ModelEntry").getDeclaredConstructor(ColourDepthTextureData[].class, int.class, int.class, boolean.class); entryCtor.setAccessible(true);
            entries.put(entryCtor.newInstance(new ColourDepthTextureData[6], -1, -1, false), 0);
            entries.put(entryCtor.newInstance(new ColourDepthTextureData[6], 1, -1, false), 1); set(factory, "modelTexture2id", entries);
            var process = ModelFactory.class.getDeclaredMethod("processTextureBakeResult", int.class, BlockState.class, ColourDepthTextureData[].class, boolean.class, boolean.class, RenderType.class); process.setAccessible(true);
            Map<Integer,int[]> faceData = new HashMap<>(); var report = new JsonArray(); long buffer = MemoryUtil.nmemAlloc(16 * 16 * 8 * 6);
            int layeredFaces = 0, layeredStairStates = 0;
            int replaced = 0, lostFluid = 0, filledFaces = 0, wrongOcclusion = 0;
            long bakeNanos = 0, metadataNanos = 0;
            try {
                for (var source : cache.keySet()) {
                    int id = mapper.getIdForBlockState(source); factory.addEntry(id);
                    var queued = queue.remove(); var stateMethod = queued.getClass().getDeclaredMethod("state"); stateMethod.setAccessible(true);
                    var state = (BlockState)stateMethod.invoke(queued);
                    if (state != source) replaced++;
                    if (!source.getFluidState().isEmpty() && state.getFluidState().isEmpty()) lostFluid++;
                    long started = System.nanoTime();
                    var baked = capture(bakery, state, buffer);
                    bakeNanos += System.nanoTime() - started;
                    started = System.nanoTime();
                    Object upload = process.invoke(factory, id, state, baked.textures, (baked.flags & 1) != 0, (baked.flags & 2) != 0, baked.layer);
                    metadataNanos += System.nanoTime() - started;
                    int modelId = mappings[id];
                    if (upload != null) {
                        var model = (MemoryBuffer)field(upload.getClass(), "model").get(upload); int[] faces = new int[6];
                        for (int f = 0; f < 6; f++) faces[f] = MemoryUtil.memGetInt(model.address + f * 4L);
                        faceData.put(modelId, faces);
                        var free = upload.getClass().getDeclaredMethod("free"); free.setAccessible(true); free.invoke(upload);
                    }
                    long metadata = factory.getModelMetadataFromClientId(modelId);
                    if (!stage.equals("baseline") && ModelQueries.containsFluid(metadata) != !source.getFluidState().isEmpty()) throw new AssertionError("Fluid metadata " + source);
                    if (!source.getFluidState().isEmpty() && !stage.equals("baseline") && factory.getFluidClientStateId(modelId) != 1) throw new AssertionError("Fluid LUT " + source);
                    var row = new JsonObject(); row.addProperty("state", source.toString()); row.addProperty("model", modelId); row.addProperty("metadata", Long.toUnsignedString(metadata)); var faces = new JsonArray();
                    boolean layeredStair = false;
                    for (int f = 0; f < 6; f++) {
                        var texture = baked.textures[f]; int check = baked.layer == RenderType.solid() ? TextureUtils.WRITE_CHECK_STENCIL : TextureUtils.WRITE_CHECK_ALPHA;
                        int written = TextureUtils.getWrittenPixelCount(texture, check); if (written == 0) continue;
                        int[] bounds = TextureUtils.computeBounds(texture, check); int area = (bounds[1] - bounds[0] + 1) * (bounds[3] - bounds[2] + 1);
                        int data = faceData.get(modelId)[f]; boolean discard = (data & (1 << 22)) != 0;
                        long[] layers = factory.getFaceLayers(modelId, f);
                        if (layers != null) {
                            layeredFaces++; layeredStair |= source.getBlock() instanceof StairBlock;
                            int[] coverage = new int[256]; Arrays.fill(coverage, -1);
                            for (long piece : layers) {
                                int boundsData = (int)piece, depth = (boundsData >>> 16) & 63;
                                for (int y = (boundsData >>> 8) & 15; y <= ((boundsData >>> 12) & 15); y++) {
                                    for (int x = boundsData & 15; x <= ((boundsData >>> 4) & 15); x++) {
                                        int pixel = y * 16 + x;
                                        if (coverage[pixel] != -1) throw new AssertionError("Overlapping layer " + source);
                                        coverage[pixel] = depth;
                                    }
                                }
                            }
                            for (int pixel = 0; pixel < 256; pixel++) {
                                int raw = texture.depth()[pixel];
                                boolean present = (raw & 255) != 0;
                                if (present != (coverage[pixel] >= 0)) throw new AssertionError("Layer coverage " + source);
                                if (present && Math.abs((raw >>> 8) - coverage[pixel] * (16777215.0 / 64)) > 4) throw new AssertionError("Layer depth " + source);
                            }
                        }
                        boolean filled = baked.layer != RenderType.translucent() && written < area && !discard;
                        boolean atBoundary = true;
                        for (int d : texture.depth()) if ((d >>> 8) > 4) atBoundary = false;
                        boolean wrong = ModelQueries.faceOccludes(metadata, f) && (written != 256 || !atBoundary);
                        if (filled) filledFaces++; if (wrong) wrongOcclusion++;
                        if (stage.equals("fixed") && (filled || wrong)) throw new AssertionError("Incorrect face " + source + " / " + f + " filled=" + filled + " occlusion=" + wrong);
                        var face = new JsonObject(); face.addProperty("direction", f); face.addProperty("written", written); face.addProperty("area", area); face.addProperty("discard", discard); face.addProperty("occludes", ModelQueries.faceOccludes(metadata, f)); face.addProperty("data", data); faces.add(face);
                    }
                    if (layeredStair) layeredStairStates++;
                    row.add("faces", faces); report.add(row);
                }
                if (!stage.equals("baseline") && replaced != 0) throw new AssertionError("Replaced states: " + replaced);
                if (!stage.equals("baseline") && layeredStairStates != 160) throw new AssertionError("Missing stair layers: " + layeredStairStates);
                System.out.println("MODEL_LAYERS faces=" + layeredFaces + " stairStates=" + layeredStairStates + " records=" + ((1 << 16) - (int)field(ModelFactory.class, "geometryModelStart").get(factory)));
                for (var block : List.of(Blocks.OAK_PLANKS, Blocks.BLACKSTONE, Blocks.STONE_SLAB)) {
                    var state = block == Blocks.STONE_SLAB ? block.defaultBlockState().setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.SLAB_TYPE, net.minecraft.world.level.block.state.properties.SlabType.DOUBLE) : block.defaultBlockState();
                    if (!ModelQueries.isFullyOpaque(factory.getModelMetadataFromClientId(mappings[mapper.getIdForBlockState(state)]))) throw new AssertionError("Full cube fast path lost: " + state);
                }
                if (args.length > 2) Files.writeString(Path.of(args[2]), new GsonBuilder().setPrettyPrinting().create().toJson(report));
                System.out.println("BLOCK_SHAPE_PASS stage=" + stage + " states=" + cache.size() + " uniqueModels=" + entries.size() + " replaced=" + replaced + " lostFluid=" + lostFluid + " filledFaces=" + filledFaces + " wrongOcclusion=" + wrongOcclusion);
                if (args.length > 3 && (args[3].equals("benchmark") || args[3].equals("stress"))) {
                    boolean stress = args[3].equals("stress");
                    System.out.println("MODEL_COST bake_ns=" + bakeNanos + " metadata_ns=" + metadataNanos);
                    var world = (World)unsafe.allocateInstance(World.class);
                    world.neighbor = WorldSection._createRawUntrackedUnsafeSection(0, 0, 0, 0); world.neighbor.acquire();
                    Arrays.fill(world.neighbor._unsafeGetRawDataArray(), Mapper.airWithLight(15));
                    set(factory, "sourceWaterBlocks", new byte[1 << 20]);
                    var section = WorldSection._createRawUntrackedUnsafeSection(0, 0, 0, 0); section.acquire();
                    var mesher = new RenderDataFactory(world, factory, false);
                    try {
                        int solid = mapper.getIdForBlockState(Blocks.BLACKSTONE.defaultBlockState());
                        var dryStairs = cache.keySet().stream().filter(s -> s.getBlock() == Blocks.OAK_STAIRS && s.getFluidState().isEmpty()).toList();
                        var dryWalls = cache.keySet().stream().filter(s -> s.getBlock() == Blocks.COBBLESTONE_WALL && s.getFluidState().isEmpty()).toList();
                        for (String scene : List.of("solid", "stairs", "walls")) {
                            long[] raw = section._unsafeGetRawDataArray(); Arrays.fill(raw, Mapper.airWithLight(15));
                            for (int z = 0; z < 32; z++) for (int x = 0; x < 32; x++) {
                                for (int y = 0; y < 12; y++) raw[WorldSection.getIndex(x, y, z)] = Mapper.composeMappingId((byte)15, solid, 0);
                                if (scene.equals("solid")) continue;
                                var states = scene.equals("stairs") ? dryStairs : dryWalls;
                                int id = mapper.getIdForBlockState(states.get((z * 32 + x) % states.size()));
                                raw[WorldSection.getIndex(x, 12, z)] = Mapper.composeMappingId((byte)15, id, 0);
                            }
                            if (stress && !scene.equals("solid")) {
                                var states = scene.equals("stairs") ? dryStairs : dryWalls;
                                for (int v = 0; v < raw.length; v++) raw[v] = Mapper.composeMappingId((byte)15, mapper.getIdForBlockState(states.get(v % states.size())), 0);
                            }
                            long quads = 0;
                            for (int warm = 0; warm < (stress ? 1 : 100); warm++) {
                                var mesh = mesher.generateMesh(section); quads = mesh.geometryBuffer.size / 8;
                                for (int group = 0; group < 8; group++) {
                                    long end = group == 7 ? quads : mesh.offsets[group + 1];
                                    if (end - mesh.offsets[group] > 65535) throw new AssertionError("Directional draw count overflow");
                                }
                                mesh.free();
                            }
                            long[] samples = new long[7];
                            var thread = java.lang.management.ManagementFactory.getThreadMXBean();
                            for (int trial = 0; trial < samples.length; trial++) {
                                long start = thread.getCurrentThreadCpuTime();
                                int repeats = stress ? 1 : 2000;
                                for (int repeat = 0; repeat < repeats; repeat++) mesher.generateMesh(section).free();
                                samples[trial] = (thread.getCurrentThreadCpuTime() - start) / repeats;
                            }
                            Arrays.sort(samples);
                            System.out.println("MESH_COST scene=" + scene + " quads=" + quads + " cpu_ns=" + Arrays.toString(samples));
                        }
                    } finally { mesher.free(); section.release(); world.neighbor.release(); }
                }
            } finally { MemoryUtil.nmemFree(buffer); bakery.free(); }
        }
    }
}
