package me.cortex.voxy.client.core.model;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.compat.SeasonalSnow;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.model.bakery.SoftwareModelTextureBakery;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.util.Pair;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColor;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;


import java.lang.invoke.VarHandle;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static me.cortex.voxy.client.core.model.ModelStore.MODEL_SIZE;
import static org.lwjgl.opengl.ARBDirectStateAccess.nglTextureSubImage2D;
import static org.lwjgl.opengl.GL11.*;

//Manages the storage and updating of model states, textures and colours

//Also has a fast long[] based metadata lookup for when the terrain mesher needs to look up the face occlusion data

//TODO: support more than 65535 states, what should actually happen is a blockstate is registered, the model data is generated, then compared
// to all other models already loaded, if it is a duplicate, create a mapping from the id to the already loaded id, this will help with meshing aswell
// as leaves and such will be able to be merged



//TODO: NOTE!!! is it worth even uploading as a 16x16 texture, since automatic lod selection... doing 8x8 textures might be perfectly ok!!!
// this _quarters_ the memory requirements for the texture atlas!!! WHICH IS HUGE saving
public class ModelFactory {
    // Request namespace only: never encoded in a Mapper voxel or written to storage.
    public static final int SNOW_VARIANT = 1 << 20;
    public volatile SeasonalSnow seasonalSnow;
    public record Appearance(long generation, SeasonalSnow snow) {}
    private volatile Appearance appearance;
    private long colourGeneration;

    public Appearance appearance() { return this.appearance; }

    public synchronized void refreshSeason(SeasonalSnow snapshot) {
        if (snapshot == null) return;
        for (var biome : this.mapper.getBiomeEntries()) snapshot.addBiome(biome);
        this.appearance = new Appearance(this.appearance.generation() + 1, snapshot);
    }
    private final boolean[] snowCapable;
    private int[] snowTexture;
    public static final int MODEL_TEXTURE_SIZE = 16;
    public static final int LAYERS = Integer.numberOfTrailingZeros(MODEL_TEXTURE_SIZE);

    //TODO: replace the fluid BlockState with a client model id integer of the fluidState, requires looking up
    // the fluid state in the mipper
    private record ModelEntry(ColourDepthTextureData down, ColourDepthTextureData up, ColourDepthTextureData north, ColourDepthTextureData south, ColourDepthTextureData west, ColourDepthTextureData east, int fluidBlockStateId, int tintingColour, boolean cullsSame) {
        public ModelEntry(ColourDepthTextureData[] textures, int fluidBlockStateId, int tintingColour, boolean cullsSame) {
            this(textures[0], textures[1], textures[2], textures[3], textures[4], textures[5], fluidBlockStateId, tintingColour, cullsSame);
        }
    }

    private final Biome DEFAULT_BIOME;
    private final Registry<Biome> biomeRegistry;
    private final float[] directionShade = new float[12];

    public final SoftwareModelTextureBakery bakery2;
    private final long bakeScratchBuffer;


    //Model data might also contain a constant colour if the colour resolver produces a constant colour, this saves space in the
    // section buffer reverse indexing

    //model data also contains if a face should be randomly rotated,flipped etc to get rid of moire effect
    // this would be done in the fragment shader

    //The Meta-cache contains critical information needed for meshing, colour provider bit, per-face = is empty, has alpha, is solid, full width, full height
    // alpha means that some pixels have alpha values and belong in the translucent rendering layer,
    // is empty means that the face is air/shouldent be rendered as there is nothing there
    // is solid means that every pixel is fully opaque
    // full width, height, is if the blockmodel dimentions occupy a full block, e.g. comparator, some faces do some dont and some only in a specific axis

    //FIXME: the issue is e.g. leaves are translucent but the alpha value is used to colour the leaves, so a block can have alpha but still be only made up of transparent or opaque pixels
    // will need to find a way to send this info to the shader via the material, if it is in the opaque phase render as transparent with blending shiz

    //TODO: ADD an occlusion mask that can be queried (16x16 pixels takes up 4 longs) this mask shows what pixels are exactly occluded at the edge of the block
    // so that full block occlusion can work nicely


    //TODO: what might work maybe, is that all the transparent pixels should be set to the average of the other pixels
    // that way the block is always "fully occluding" (if the block model doesnt cover the entire thing), maybe
    // this has some issues with quad merging
    //TODO: ACTUALLY, full out all the transparent pixels that are _within_ the bounding box of the model
    // this will mean that when quad merging and rendering, the transparent pixels of the block where there shouldent be
    // might still work???

    // this has an issue with scaffolding i believe tho, so maybe make it a probability to render??? idk
    private final long[] metadataCache;
    private final int[] fluidStateLUT;
    private final boolean[] waterModels = new boolean[1 << 16];
    // Geometry-only records grow down from the unused end of the existing model buffer.
    private final long[][][] faceLayers = new long[1 << 16][][];
    private int geometryModelStart = 1 << 16;
    private boolean warnedModelCapacity;
    private boolean warnedFaceLayerCapacity;
    private final byte[] sourceWaterBlocks = new byte[1 << 20];

    //Provides a map from id -> model id as multiple ids might have the same internal model id
    private final int[] idMappings;
    private final int[] renderMappings;
    private final boolean[] uploadedModels = new boolean[1 << 16];
    private final Int2ObjectOpenHashMap<IntArrayList> pendingMappings = new Int2ObjectOpenHashMap<>();
    private final AtomicInteger biomeUploads = new AtomicInteger();
    private final Map<Integer, List<Runnable>> waiting = new HashMap<>();
    private final Object2IntOpenHashMap<ModelEntry> modelTexture2id = new Object2IntOpenHashMap<>();

    //Contains the set of all block ids that are currently inflight/being baked
    // this is required due to "async" nature of gpu feedback
    private final IntOpenHashSet blockStatesInFlight = new IntOpenHashSet();
    private final ReentrantLock blockStatesInFlightLock = new ReentrantLock();

    private final List<Biome> biomes = new ArrayList<>();
    private final List<Pair<Integer, BlockState>> modelsRequiringBiomeColours = new ArrayList<>();

    private static final ObjectSet<BlockState> LOGGED_SELF_CULLING_WARNING = new ObjectOpenHashSet<>();

    private final Mapper mapper;
    private final ModelStore storage;

    private final ConcurrentLinkedDeque<BlockBake> bakeQueue = new ConcurrentLinkedDeque<>();

    private final ConcurrentLinkedDeque<ResultUploader> uploadResults = new ConcurrentLinkedDeque<>();
    private final ConcurrentLinkedDeque<IntArrayList> uploadedBatches = new ConcurrentLinkedDeque<>();
    private ResultUploader deferredHead;

    private Object2IntMap<BlockState> customBlockStateIdMapping;

    //TODO: NOTE!!! is it worth even uploading as a 16x16 texture, since automatic lod selection... doing 8x8 textures might be perfectly ok!!!
    // this _quarters_ the memory requirements for the texture atlas!!! WHICH IS HUGE saving
    public ModelFactory(Mapper mapper, ModelStore storage) {
        this.mapper = mapper;
        this.storage = storage;
        var level = Minecraft.getInstance().level;
        this.biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);
        this.DEFAULT_BIOME = level.registryAccess().lookupOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS).value();
        for (var direction : Direction.values()) {
            int index = direction.ordinal() * 2;
            this.directionShade[index] = level.getShade(direction, false);
            this.directionShade[index + 1] = level.getShade(direction, true);
        }
        this.seasonalSnow = SeasonalSnow.capture(mapper);
        this.appearance = new Appearance(0, this.seasonalSnow);
        boolean snow = this.seasonalSnow != null;
        this.snowCapable = snow ? new boolean[1 << 20] : null;
        this.metadataCache = new long[1<<16];
        this.fluidStateLUT = new int[1<<16];
        this.idMappings = new int[snow ? 2 << 20 : 1 << 20];
        Arrays.fill(this.idMappings, -1);
        this.renderMappings = NoxyRenderConfig.CONFIG.budgetModelUploads ? this.idMappings.clone() : this.idMappings;
        Arrays.fill(this.fluidStateLUT, -1);

        this.modelTexture2id.defaultReturnValue(-1);
        this.bakery2 = new SoftwareModelTextureBakery();
        long scratch = 0;
        try {
            this.bakery2.setupTexture();
            this.bakeScratchBuffer = scratch = MemoryUtil.nmemAllocChecked(MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE * 8 * 6);
            this.addEntry(0);//Add air as the first entry
        } catch (RuntimeException | Error failure) {
            MemoryUtil.nmemFree(scratch);
            try {
                this.bakery2.free();
            } catch (RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    public void setCustomBlockStateMapping(Object2IntMap<BlockState> mapping) {
        this.customBlockStateIdMapping = mapping;
    }

    private static final record BlockBake(int blockId, BlockState state) {
    }

    public boolean addEntry(int blockId) {
        if (this.idMappings[blockId] != -1) {
            return false;
        }



        boolean snow = (blockId & SNOW_VARIANT) != 0;
        int sourceId = blockId & (SNOW_VARIANT - 1);
        var blockState = this.mapper.getBlockStateFromBlockId(sourceId);
        if (this.snowCapable != null && !snow) {
            this.snowCapable[sourceId] = canReceiveSnow(blockState);
        }

        //We do this first so that it is always guarenteed that fluid models are ordered before the block models

        //Before we enqueue the baking of this blockstate, we must check if it has a fluid state associated with it
        // if it does, we must ensure that it is (effectivly) baked BEFORE we bake this blockstate
        boolean isFluid = blockState.getBlock() instanceof LiquidBlock;
        if ((!isFluid) && (!blockState.getFluidState().isEmpty())) {
            //Insert into the fluid LUT
            var fluidState = blockState.getFluidState().createLegacyBlock();

            int fluidStateId = this.mapper.getIdForBlockState(fluidState);

            if (this.idMappings[fluidStateId] == -1) {
                //Dont have to check for inflight as that is done recursively :p

                //This is a hack but does work :tm: due to how the download stream is setup
                // it should enforce that the fluid state is processed before our blockstate
                addEntry(fluidStateId);
            }
        }

        //We are (probably) going to be baking the block id
        // check that it is currently not inflight, if it is, return as its already being baked
        // else add it to the flight as it is going to be baked
        this.blockStatesInFlightLock.lock();
        try {
            if (!this.blockStatesInFlight.add(blockId)) {
                //Block baking is already in-flight
                return false;
            }

            VarHandle.loadLoadFence();

            //We must do this in here as otherwise there is a race condition, the order in which blocks are added to the
            // blockStatesInFlight must be the the oder they are added to the bake queue

            //We need to get it twice cause of threading
            if (this.idMappings[blockId] != -1) {
                return false;
            }
            this.bakeQueue.add(new BlockBake(blockId, blockState));
            return true;

        } finally {
            this.blockStatesInFlightLock.unlock();
        }
    }

    private boolean processModelResult() {
        this.publishUploadedModels();
        var bake = this.bakeQueue.poll();
        if (bake == null) return false;
        ColourDepthTextureData[] textureData = new ColourDepthTextureData[6];

        int flags = this.bakery2.renderToOutput(bake.state, this.bakeScratchBuffer);


        {//Create texture data
            long ptr = this.bakeScratchBuffer;
            //long ptr = result.rawData.address;
            final int FACE_SIZE = MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE;
            for (int face = 0; face < 6; face++) {
                long faceDataPtr = ptr + (FACE_SIZE * 4) * face * 2;
                int[] colour = new int[FACE_SIZE];
                int[] depth = new int[FACE_SIZE];

                //Copy out colour
                for (int i = 0; i < FACE_SIZE; i++) {
                    ////De-interpolate results
                    //colour[i] = MemoryUtil.memGetInt(faceDataPtr + (i * 4 * 2));
                    //depth[i] = MemoryUtil.memGetInt(faceDataPtr + (i * 4 * 2) + 4);

                    long value = MemoryUtil.memGetLong(faceDataPtr+i*8);
                    colour[i] = (int)value;
                    depth[i] = (int) (value>>>32);
                }
                textureData[face] = new ColourDepthTextureData(colour, depth, MODEL_TEXTURE_SIZE, MODEL_TEXTURE_SIZE);
            }
        }


        boolean hasDarkenedTextures = (flags&2)!=0;
        boolean isShaded = (flags&1)!=0;
        RenderType layer = null;
        if (layer==null && (flags&4)!=0) {
            //we do an extra check here to be sure texture is translucent

            //TODO: check this is right
            boolean anyTranslucent = false;
            for (var face : textureData) {
                anyTranslucent|=TextureUtils.hasTranslucentPixel(face);
                if (anyTranslucent) break;
            }
            if (anyTranslucent) {
                layer = RenderType.translucent();
            } else {
                boolean solid = true;
                for (var face : textureData) {
                    solid&=TextureUtils.isSolidWhereDrawn(face);
                    if (!solid) break;
                }
                if (solid) {
                    layer = RenderType.solid();
                } else {
                    layer = RenderType.cutout();
                }
            }
        }
        if (layer==null && (flags&8)!=0) {
            layer = RenderType.cutout();
        }
        if (SoftwareModelTextureBakery.isLeaves(bake.state) && !this.bakery2.naturalLeaves) {
            layer = RenderType.solid();
        }
        if (layer == null) {
            layer = RenderType.solid();
        }

        if ((bake.blockId & SNOW_VARIANT) != 0) {
            if (this.snowTexture == null) {
                this.bakery2.renderToOutput(Blocks.SNOW_BLOCK.defaultBlockState(), this.bakeScratchBuffer);
                this.snowTexture = new int[MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE];
                for (int i = 0; i < this.snowTexture.length; i++) {
                    this.snowTexture[i] = MemoryUtil.memGetInt(this.bakeScratchBuffer + (this.snowTexture.length + i) * 8L);
                }
            }
            textureData[1] = snowTop(textureData[1], this.snowTexture);
        }


        var bakeResult = this.processTextureBakeResult(bake.blockId, bake.state, textureData, isShaded, hasDarkenedTextures, layer);
        if (NoxyRenderConfig.CONFIG.budgetModelUploads) this.trackModelMapping(bake.blockId);
        if (bakeResult!=null) {
            this.uploadResults.add(bakeResult);
        }
        this.modelChanged(bake.blockId, true);
        this.modelChanged(this.idMappings[bake.blockId], false);
        return !this.bakeQueue.isEmpty();
    }

    private final ConcurrentLinkedDeque<Mapper.BiomeEntry> biomeQueue = new ConcurrentLinkedDeque<>();
    public synchronized void addBiome(Mapper.BiomeEntry biome) {
        if (this.seasonalSnow != null) this.seasonalSnow.addBiome(biome);
        var snapshot = this.appearance.snow();
        if (snapshot != null && snapshot != this.seasonalSnow) snapshot.addBiome(biome);
        this.biomeQueue.add(biome);
    }

    private static boolean canReceiveSnow(BlockState state) {
        if (!state.getFluidState().isEmpty() || state.getLightEmission() != 0
                || state.is(BlockTags.SNOW_LAYER_CANNOT_SURVIVE_ON) || state.is(Blocks.SNOW)
                || state.is(Blocks.SNOW_BLOCK) || state.is(Blocks.ICE) || state.is(Blocks.PACKED_ICE)
                || state.is(Blocks.BLUE_ICE)) return false;
        return SoftwareModelTextureBakery.isLeaves(state)
                || state.isFaceSturdy(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO, Direction.UP);
    }

    /** Preserve coverage, depth and alpha; snow replaces only the visible top's colour/tint. */
    static ColourDepthTextureData snowTop(ColourDepthTextureData top, int[] snow) {
        int[] colour = top.colour().clone(), depth = top.depth().clone();
        for (int i = 0; i < colour.length; i++) {
            colour[i] = (colour[i] & 0xFF000000) | (snow[i] & 0xFFFFFF);
            depth[i] &= ~(1 << 7);
        }
        return new ColourDepthTextureData(colour, depth, top.width(), top.height());
    }

    public boolean canReceiveSnow(int blockId) {
        return this.snowCapable[blockId];
    }

    public int snowModel(int blockId) {
        return this.getModelId(blockId | SNOW_VARIANT);
    }

    public boolean processAllThings() {
        var appearance = this.appearance;
        boolean seasonChanged = appearance.generation() != this.colourGeneration;
        if (seasonChanged) {
            this.seasonalSnow = appearance.snow();
            this.colourGeneration = appearance.generation();
        }
        var biomeEntry = this.biomeQueue.poll();
        boolean biomesChanged = false;
        var biomeRegistry = this.biomeRegistry;
        if (biomeEntry != null && biomeRegistry == null) {
            var mc = Minecraft.getInstance();
            var level = mc == null ? null : mc.level;
            if (level != null) biomeRegistry = level.registryAccess().registryOrThrow(Registries.BIOME);
        }
        while (biomeEntry != null) {
            var biomeId = ResourceLocation.tryParse(biomeEntry.biome);
            var biome = biomeRegistry == null || biomeId == null ? null : biomeRegistry.getOptional(biomeId).orElse(null);
            if (biome == null) {
                Logger.error("Could not find biome: " + biomeEntry.biome + " using default");
                biome = this.DEFAULT_BIOME;
            }
            if (biome != null) biomesChanged |= this.addBiome0(biomeEntry.id, biome);
            biomeEntry = this.biomeQueue.poll();
        }
        if (biomesChanged || seasonChanged) {
            var res = this.buildBiomeUpload();
            if (res != null) {
                this.biomeUploads.incrementAndGet();
                this.uploadResults.add(res);
            }
        }

        while (this.processModelResult());
        return (this.blockStatesInFlight.size()!=0)||(!this.bakeQueue.isEmpty())||!this.biomeQueue.isEmpty()||!this.uploadedBatches.isEmpty()||this.appearance.generation()!=this.colourGeneration;
    }

    public boolean processUploads(long budgetNanos) {
        return this.processUploads(budgetNanos, true);
    }

    public boolean processUploads(long budgetNanos, boolean allowDeferFirst) {
        long deadline = System.nanoTime() + budgetNanos;
        boolean budgeted = NoxyRenderConfig.CONFIG.budgetModelUploads;
        var upload = this.uploadResults.peek();
        if (upload == null) {
            this.deferredHead = null;
            return false;
        }
        IntArrayList completed = budgeted ? new IntArrayList() : null;

        glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
        glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
        glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        boolean submitted = false;
        boolean beforeRelocation = false;
        do {
            var stream = UploadStream.INSTANCE;
            long bytes = upload.uploadBytes();
            if (bytes > stream.capacity() || !stream.canUpload(bytes)) {
                if (submitted && budgeted && !beforeRelocation) break;
                if (!submitted && budgeted && allowDeferFirst && !beforeRelocation
                        && bytes <= stream.capacity() && stream.hasInFlight() && upload != this.deferredHead) {
                    this.deferredHead = upload;
                    break;
                }
                // A relocation or a head that must make progress may wait on prior copies.
                stream.commit();
            }
            this.uploadResults.remove();
            // Model upload resets modelId; capture it before submitting.
            int modelId = upload instanceof ModelBakeResultUpload model ? model.modelId : -1;
            upload.upload(this.storage);
            upload.free();
            this.deferredHead = null;
            if (modelId == -1) {
                this.biomeUploads.decrementAndGet();
            }
            else if (budgeted) completed.add(modelId);
            submitted = true;
            // Models preceding a relocation use the old stride; complete through
            // that relocation atomically. Later models already use the new stride
            // and can wait for the next frame without exposing mismatched colours.
            beforeRelocation = modelId != -1 && this.biomeUploads.get() != 0;
            if (budgeted && !beforeRelocation && System.nanoTime() >= deadline) break;
            upload = this.uploadResults.peek();
        } while (upload != null);
        if (!submitted) return false;
        UploadStream.INSTANCE.commit();
        if (budgeted) {
            // The GL commit precedes publication. Mapping and mesh wakeups belong to the model worker.
            this.uploadedBatches.add(completed);
        }
        return budgeted;
    }

    private void publishUploadedModels() {
        IntArrayList completed;
        while ((completed = this.uploadedBatches.poll()) != null) {
            for (int model : completed) {
                this.uploadedModels[model] = true;
                var blocks = this.pendingMappings.remove(model);
                if (blocks != null) for (int block : blocks) this.renderMappings[block] = model;
                if (blocks != null) for (int block : blocks) this.modelChanged(block, true);
            }
        }
    }

    private void trackModelMapping(int block) {
        int model = this.idMappings[block];
        if (this.uploadedModels[model]) this.renderMappings[block] = model;
        else this.pendingMappings.computeIfAbsent(model, k -> new IntArrayList()).add(block);
    }

    public void awaitModel(int id, boolean blockId, Runnable ready) {
        synchronized (this.waiting) {
            if ((blockId ? this.renderMappings : this.fluidStateLUT)[id] == -1) {
                this.waiting.computeIfAbsent((id << 1) | (blockId ? 1 : 0), k -> new ArrayList<>()).add(ready);
                return;
            }
        }
        ready.run();
    }

    private void modelChanged(int id, boolean blockId) {
        List<Runnable> ready;
        synchronized (this.waiting) {
            if ((blockId ? this.renderMappings : this.fluidStateLUT)[id] == -1) return;
            ready = this.waiting.remove((id << 1) | (blockId ? 1 : 0));
        }
        if (ready != null) ready.forEach(Runnable::run);
    }

    private interface ResultUploader {
        long uploadBytes();
        void upload(ModelStore store);
        void free();
    }

    private static final class ModelBakeResultUpload implements ResultUploader {
        private final MemoryBuffer model = new MemoryBuffer(MODEL_SIZE).zero();
        private final MemoryBuffer texture = new MemoryBuffer((2L*3*computeSizeWithMips(MODEL_TEXTURE_SIZE))*4);

        public int modelId = -1;
        private MemoryBuffer geometry;
        private int geometryStart;

        public int biomeUploadIndex = -1;
        public @Nullable MemoryBuffer biomeUpload;

        @Override
        public long uploadBytes() {
            int alignment = UploadStream.BASE_ALLOCATION_ALIGNEMENT;
            return UploadStream.alignUp(this.model.size, alignment)
                    + (this.geometry == null ? 0 : UploadStream.alignUp(this.geometry.size, alignment))
                    + (this.biomeUpload == null ? 0 : UploadStream.alignUp(this.biomeUpload.size, alignment));
        }

        public void upload(ModelStore store) {//Uploads and resets for reuse
            if (this.biomeUploadIndex != -1 && this.biomeUpload != null) {
                store.ensureColourCapacity(this.biomeUploadIndex * 4L + this.biomeUpload.size);
            }
            this.upload(store.modelBuffer, store.modelColourBuffer, store.textures);
        }

        public void upload(GlBuffer modelBuffer, GlBuffer colourBuffer, GlTexture atlas) {//Uploads and resets for reuse
            this.model.cpyTo(UploadStream.INSTANCE.upload(modelBuffer, (long) this.modelId * MODEL_SIZE, MODEL_SIZE));
            if (this.geometry != null) {
                this.geometry.cpyTo(UploadStream.INSTANCE.upload(modelBuffer, (long) this.geometryStart * MODEL_SIZE, this.geometry.size));
            }
            if (this.biomeUploadIndex != -1) {
                this.biomeUpload.cpyTo(UploadStream.INSTANCE.upload(colourBuffer, this.biomeUploadIndex * 4L, this.biomeUpload.size));
                this.biomeUploadIndex = -1;
                this.biomeUpload.free();
                this.biomeUpload = null;
            }

            int X = (this.modelId&0xFF) * MODEL_TEXTURE_SIZE*3;
            int Y = ((this.modelId>>8)&0xFF) * MODEL_TEXTURE_SIZE*2;

            long cAddr = this.texture.address;
            for (int lvl = 0; lvl < LAYERS; lvl++) {
                nglTextureSubImage2D(atlas.id, lvl, X >> lvl, Y >> lvl, (MODEL_TEXTURE_SIZE*3) >> lvl, (MODEL_TEXTURE_SIZE*2) >> lvl, GL_RGBA, GL_UNSIGNED_BYTE, cAddr);
                cAddr += (MODEL_TEXTURE_SIZE*MODEL_TEXTURE_SIZE*3*2*4)>>(lvl<<1);
            }

            this.modelId = -1;
        }

        public void free() {
            this.model.free();
            this.texture.free();
            if (this.geometry != null) this.geometry.free();
            if (this.biomeUpload != null) {
                this.biomeUpload.free();
            }
        }
    }

    private ModelBakeResultUpload processTextureBakeResult(int blockId, BlockState blockState, ColourDepthTextureData[] textureData, boolean isShaded, boolean darkenedTinting, RenderType layer) {
        if (this.idMappings[blockId] != -1) {
            //This should be impossible to reach as it means that multiple bakes for the same blockId happened and where inflight at the same time!
            throw new IllegalStateException("Block id already added: " + blockId + " for state: " + blockState);
        }

        this.blockStatesInFlightLock.lock();
        if (!this.blockStatesInFlight.contains(blockId)) {
            this.blockStatesInFlightLock.unlock();
            throw new IllegalStateException("processing a texture bake result but the block state was not in flight!!");
        }
        this.blockStatesInFlightLock.unlock();

        //TODO: add thing for `blockState.hasEmissiveLighting()` and `blockState.getLuminance()`

        boolean isFluid = blockState.getBlock() instanceof LiquidBlock;
        int modelId = -1;


        int clientFluidStateId = -1;

        if ((!isFluid) && (!blockState.getFluidState().isEmpty())) {
            //Insert into the fluid LUT
            var fluidState = blockState.getFluidState().createLegacyBlock();

            int fluidStateId = this.mapper.getIdForBlockState(fluidState);

            clientFluidStateId = this.idMappings[fluidStateId];
            if (clientFluidStateId == -1) {
                throw new IllegalStateException("Block has a fluid state but fluid state is not already baked!!!");
            }
        }

        var colourProvider = getColourProvider(blockState.getBlock());

        boolean isBiomeColourDependent = false;
        if (colourProvider != null) {
            isBiomeColourDependent = isBiomeDependentColour(colourProvider, blockState);
        }

        boolean cullsSame = this.bakery2.naturalLeaves && SoftwareModelTextureBakery.isLeaves(blockState);
        if (!cullsSame) {
            cullsSame = true;
            for (var direction : Direction.values()) {
                if (!blockState.skipRendering(blockState, direction)) {
                    cullsSame = false;
                    break;
                }
            }
        }

        ModelEntry entry;
        {//Deduplicate same entries
            entry = new ModelEntry(textureData, clientFluidStateId, isBiomeColourDependent || colourProvider == null
                    ? -1 : this.captureBiomeColour(colourProvider, blockState, this.DEFAULT_BIOME), cullsSame);
            int possibleDuplicate = this.modelTexture2id.getInt(entry);
            modelId = this.modelTexture2id.size();
            if (possibleDuplicate != -1 || modelId >= this.geometryModelStart) {
                if (possibleDuplicate != -1) {
                    this.idMappings[blockId] = possibleDuplicate;
                    if (blockState.is(Blocks.WATER)) this.waterModels[possibleDuplicate] = true;
                } else {
                    if (!this.warnedModelCapacity) {
                        Logger.warn("Model buffer full; using model 0 for additional blocks");
                        this.warnedModelCapacity = true;
                    }
                    this.idMappings[blockId] = 0;
                }
                //Remove from flight
                this.blockStatesInFlightLock.lock();
                if (!this.blockStatesInFlight.remove(blockId)) {
                    this.blockStatesInFlightLock.unlock();
                    throw new IllegalStateException();
                }
                this.blockStatesInFlightLock.unlock();
                return null;
            } else {//Not a duplicate so create a new entry
                //NOTE: we set the mapping at the very end so that race conditions with this and getMetadata dont occur
                //this.idMappings[blockId] = modelId;
                this.modelTexture2id.put(entry, modelId);
            }
        }

        if (isFluid) {
            this.fluidStateLUT[modelId] = modelId;
            this.waterModels[modelId] = blockState.is(Blocks.WATER);
        } else if (clientFluidStateId != -1) {
            this.fluidStateLUT[modelId] = clientFluidStateId;
        }


        int checkMode = layer==RenderType.solid()?TextureUtils.WRITE_CHECK_STENCIL:TextureUtils.WRITE_CHECK_ALPHA;




        ModelBakeResultUpload uploadResult = new ModelBakeResultUpload();
        uploadResult.modelId = modelId;
        long uploadPtr = uploadResult.model.address;

        //TODO: implement;
        // TODO: if it has a constant colour instead... idk why (apparently for things like spruce leaves)?? but premultiply the texture data by the constant colour

        //If it contains fluid but isnt a fluid
        if ((!isFluid) && (!blockState.getFluidState().isEmpty()) && clientFluidStateId != -1) {

            //Or it with the fluid state biome dependency
            isBiomeColourDependent |= ModelQueries.isBiomeColoured(this.getModelMetadataFromClientId(clientFluidStateId));
        }



        //TODO: special case stuff like vines and glow lichen, where it can be represented by a single double sided quad
        // since that would help alot with perf of lots of vines, can be done by having one of the faces just not exist and the other be in no occlusion mode

        var depths = computeModelDepth(textureData, checkMode, layer!=RenderType.solid()?TextureUtils.DEPTH_MODE_MIN:TextureUtils.DEPTH_MODE_AVG);

        //TODO: THIS, note this can be tested for in 2 ways, re render the model with quad culling disabled and see if the result
        // is the same, (if yes then needs double sided quads)
        // another way to test it is if e.g. up and down havent got anything rendered but the sides do (e.g. all plants etc)
        boolean needsDoubleSidedQuads = (depths[0] < -0.1 && depths[1] < -0.1) || (depths[2] < -0.1 && depths[3] < -0.1) || (depths[4] < -0.1 && depths[5] < -0.1);


        //Each face gets 1 byte, with the top 2 bytes being for whatever
        long metadata = 0;
        metadata |= isBiomeColourDependent?1:0;
        metadata |= layer == RenderType.translucent()?2:0;
        metadata |= needsDoubleSidedQuads?4:0;
        metadata |= ((!isFluid) && !blockState.getFluidState().isEmpty())?8:0;//Has a fluid state accosiacted with it and is not itself a fluid
        metadata |= isFluid?16:0;//Is a fluid

        metadata |= cullsSame?32:0;

        boolean fullyOpaque = true;

        //TODO: FIXME faces that have the same "alignment depth" e.g. (sizes[0]+sizes[1])~=1 can be merged into a double faced single quad

        //TODO: add a bunch of control config options for overriding/setting options of metadata for each face of each type
        for (int face = 5; face != -1; face--) {//In reverse order to make indexing into the metadata long easier
            long faceUploadPtr = uploadPtr + 4L * face;//Each face gets 4 bytes worth of data
            metadata <<= 8;
            float offset = depths[face];
            if (offset < -0.1) {//Face is empty, so ignore
                metadata |= 0xFF;//Mark the face as non-existent
                //Set to -1 as safepoint
                MemoryUtil.memPutInt(faceUploadPtr, -1);

                fullyOpaque = false;
                continue;
            }
            var faceSize = TextureUtils.computeBounds(textureData[face], checkMode);
            int writeCount = TextureUtils.getWrittenPixelCount(textureData[face], checkMode);

            boolean faceCoversFullBlock = faceSize[0] == 0 && faceSize[2] == 0 &&
                    faceSize[1] == (MODEL_TEXTURE_SIZE-1) && faceSize[3] == (MODEL_TEXTURE_SIZE-1);

            //TODO: use faceSize and the depths to compute if mesh can be correctly rendered

            metadata |= faceCoversFullBlock?2:0;

            // Only a completely covered outer boundary can hide an entire neighbor face.
            boolean occludesFace = layer != RenderType.translucent()
                    && writeCount == MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE;
            if (occludesFace) {
                for (int pixelDepth : textureData[face].depth()) {
                    // Four 24-bit depth units cover raster rounding, not visible indentation.
                    if ((pixelDepth >>> 8) > 4) {
                        occludesFace = false;
                        break;
                    }
                }
            }
            metadata |= occludesFace?1:0;
            fullyOpaque &= occludesFace;



            boolean canBeOccluded = true;
            //TODO: make this an option on how far/close
            canBeOccluded &= offset < 0.3;//If the face is rendered far away from the other face, then it cant be occluded

            metadata |= canBeOccluded?4:0;

            //Face uses its own lighting if its not flat against the adjacent block & isnt traslucent
            metadata |= (offset > 0.01 || layer == RenderType.translucent())?0b1000:0;



            if (MODEL_TEXTURE_SIZE-1 != 15) {
                //Scale face size from 0->this.modelTextureSize-1 to 0->15
                for (int i = 0; i < 4; i++) {
                    faceSize[i] = Math.round((((float) faceSize[i]) / (MODEL_TEXTURE_SIZE - 1)) * 15);
                }
            }

            int faceModelData = 0;
            faceModelData |= faceSize[0] | (faceSize[1]<<4) | (faceSize[2]<<8) | (faceSize[3]<<12);
            //Change the scale from 0->1 (ends inclusive)
            // this is cursed also warning stuff at 63 (i.e half a pixel from the end will be clamped to the end)
            int enc = Math.round(offset*64);
            faceModelData |= Math.min(enc,62)<<16;
            //Still have 11 bits free

            //Stuff like fences are solid, however they have extra side piece that mean it needs to have discard on
            int area = (faceSize[1]-faceSize[0]+1) * (faceSize[3]-faceSize[2]+1);
            boolean needsAlphaDiscard = writeCount < area;

            needsAlphaDiscard |= layer != RenderType.solid();
            needsAlphaDiscard &= layer != RenderType.translucent();//Translucent doesnt have alpha discard
            faceModelData |= needsAlphaDiscard?1<<22:0;

            faceModelData |= ((!faceCoversFullBlock)&&layer != RenderType.translucent())?1<<23:0;//Alpha discard override, translucency doesnt have alpha discard

            //Bits 24,25 are tint metadata
            if (colourProvider!=null) {//We have a colour provider
                int tintState = TextureUtils.computeFaceTint(textureData[face], checkMode);
                if (tintState == 2) {//Partial tint
                    faceModelData |= 1<<24;
                } else if (tintState == 3) {//Full tint
                    faceModelData |= 2<<24;
                }
            }

            MemoryUtil.memPutInt(faceUploadPtr, faceModelData);
        }

        metadata |= fullyOpaque?(1L<<(48+6)):0;

        boolean canBeCorrectlyRendered = true;//This represents if a model can be correctly (perfectly) represented
        // i.e. no gaps

        //block emission
        metadata |= ((long)getBlockLightEmission(blockState))<<(48+7);

        this.metadataCache[modelId] = metadata;

        uploadPtr += 4*6;
        //Have 40 bytes free for remaining model data
        // todo: put in like the render layer type ig? along with colour resolver info
        int modelFlags = 0;
        modelFlags |= colourProvider != null?1:0;
        modelFlags |= isBiomeColourDependent?2:0;//Basicly whether to use the next int as a colour or as a base index/id into a colour buffer for biome dependent colours
        modelFlags |= layer == RenderType.translucent()?4:0;//Is translucent


        //TODO: THIS
        modelFlags |= isShaded?8:0;//model has AO and shade

        //modelFlags |= blockRenderLayer == RenderLayer.getSolid()?0:1;// should discard alpha
        MemoryUtil.memPutInt(uploadPtr, modelFlags); uploadPtr += 4;


        //Temporary override to always be non biome specific
        if (colourProvider == null) {
            MemoryUtil.memPutInt(uploadPtr, -1);//Set the default to nothing so that its faster on the gpu
        } else if (!isBiomeColourDependent) {
            MemoryUtil.memPutInt(uploadPtr, entry.tintingColour);
        } else {
            //Populate the list of biomes for the model state
            int biomeIndex = this.modelsRequiringBiomeColours.size() * this.biomes.size();
            MemoryUtil.memPutInt(uploadPtr, biomeIndex);
            this.modelsRequiringBiomeColours.add(new Pair<>(modelId, blockState));
            if (!this.biomes.isEmpty()) {
                uploadResult.biomeUploadIndex = biomeIndex;
                long clrUploadPtr = (uploadResult.biomeUpload = new MemoryBuffer(4L * this.biomes.size())).address;
                this.writeBiomeColours(clrUploadPtr, colourProvider, blockState);
            }
        }
        uploadPtr += 4;

        //have 32 bytes of free space after here

        //install the custom mapping id if it exists
        if (this.customBlockStateIdMapping != null && this.customBlockStateIdMapping.containsKey(blockState)) {
            MemoryUtil.memPutInt(uploadPtr, this.customBlockStateIdMapping.getInt(blockState));
        } else {
            MemoryUtil.memPutInt(uploadPtr, 0);
        } uploadPtr += 4;

        if (layer == RenderType.solid() && !isFluid && !needsDoubleSidedQuads && !fullyOpaque) {
            int[][] pieces = new int[6][];
            int maxPieces = 0;
            for (int face = 0; face < 6; face++) {
                if (depths[face] < 0) continue;
                pieces[face] = ModelFaceLayers.split(textureData[face], checkMode);
                if (pieces[face] != null) maxPieces = Math.max(maxPieces, pieces[face].length);
            }
            int start = this.geometryModelStart - maxPieces;
            if (maxPieces != 0 && start <= modelId) {
                if (!this.warnedFaceLayerCapacity) {
                    Logger.warn("Model buffer full; keeping unsplit faces for additional models");
                    this.warnedFaceLayerCapacity = true;
                }
            } else if (maxPieces != 0) {
                this.geometryModelStart = start;
                uploadResult.geometryStart = start;
                uploadResult.geometry = new MemoryBuffer((long) maxPieces * MODEL_SIZE).zero();
                this.faceLayers[modelId] = new long[6][];
                this.metadataCache[modelId] |= 1L << 59;
                // Each geometry record can hold one piece for each of the six directions.
                for (int i = 0; i < maxPieces; i++) {
                    MemoryUtil.memPutInt(uploadResult.geometry.address + (long) i * MODEL_SIZE + 36, modelId + 1);
                }
                for (int face = 0; face < 6; face++) {
                    if (pieces[face] == null) continue;
                    long[] layers = new long[pieces[face].length];
                    int original = MemoryUtil.memGetInt(uploadResult.model.address + face * 4L);
                    for (int i = 0; i < layers.length; i++) {
                        int data = pieces[face][i] | (original & 0x03000000);
                        // Alpha holes were partitioned into geometry; texture sampling stays shared.
                        MemoryUtil.memPutInt(uploadResult.geometry.address + (long) i * MODEL_SIZE + face * 4L, data);
                        layers[i] = ((long) (start + i) << 32) | Integer.toUnsignedLong(data);
                    }
                    this.faceLayers[modelId][face] = layers;
                    this.metadataCache[modelId] |= 16L << (face * 8);
                }
            }
        }


        //Note: if the layer isSolid then need to fill all the points in the texture where alpha == 0 with the average colour
        // of the surrounding blocks but only within the computed face size bounds

        //TODO callback to inject extra data into the model data


        MipGen.putTextures(darkenedTinting, textureData, uploadResult.texture);

        //glGenerateTextureMipmap(this.textures.id);

        //Set the mapping at the very end
        this.idMappings[blockId] = modelId;

        this.blockStatesInFlightLock.lock();
        if (!this.blockStatesInFlight.remove(blockId)) {
            this.blockStatesInFlightLock.unlock();
            throw new IllegalStateException("processing a texture bake result but the block state was not in flight!!");
        }
        this.blockStatesInFlightLock.unlock();

        return uploadResult;
    }

    public long[] getFaceLayers(int modelId, int face) {
        long[][] layers = this.faceLayers[modelId];
        return layers == null ? null : layers[face];
    }

    private static int getBlockLightEmission(BlockState state) {
        boolean isEmissive = state.emissiveRendering(new BlockGetter() {
            @Override
            public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return state.getFluidState();
            }

            @Override
            public int getHeight() {
                return 0;
            }

            @Override
            public int getMinBuildHeight() {
                return 0;
            }
        }, BlockPos.ZERO);
        if (isEmissive) {
            return 15;//full bright
        }
        return Math.clamp(state.getLightEmission(),0,15);
    }

    private static final class BiomeUploadResult implements ResultUploader {
        private final MemoryBuffer biomeColourBuffer;
        private final MemoryBuffer modelBiomeIndexPairs;
        private BiomeUploadResult(int biomes, int models) {
            this.biomeColourBuffer = new MemoryBuffer(biomes*models*4);
            this.modelBiomeIndexPairs = new MemoryBuffer(models*8);
        }

        @Override
        public long uploadBytes() {
            int alignment = UploadStream.BASE_ALLOCATION_ALIGNEMENT;
            return UploadStream.alignUp(this.biomeColourBuffer.size, alignment)
                    + (this.modelBiomeIndexPairs.size / 8) * alignment;
        }

        public void upload(ModelStore store) {
            store.ensureColourCapacity(this.biomeColourBuffer.size);
            this.upload(store.modelBuffer, store.modelColourBuffer);
        }

        public void upload(GlBuffer modelBuffer, GlBuffer modelColourBuffer) {
            var stream = UploadStream.INSTANCE;
            boolean oversized = this.uploadBytes() > stream.capacity();
            if (oversized) {
                // A full colour table can outgrow the staging buffer. Submit it in
                // pieces on this render tick, before publishing the model offsets.
                long chunkSize = stream.capacity() / 2;
                stream.commit();
                for (long offset = 0; offset < this.biomeColourBuffer.size; offset += chunkSize) {
                    long bytes = Math.min(chunkSize, this.biomeColourBuffer.size - offset);
                    MemoryUtil.memCopy(this.biomeColourBuffer.address + offset, stream.upload(modelColourBuffer, offset, bytes), bytes);
                    stream.commit();
                }
            } else {
                this.biomeColourBuffer.cpyTo(stream.upload(modelColourBuffer, 0, this.biomeColourBuffer.size));
            }

            //TODO: optimize this to like a compute scatter update or something
            long ptr = this.modelBiomeIndexPairs.address;
            for (long offset = 0; offset < this.modelBiomeIndexPairs.size; offset += 8) {
                if (oversized && !stream.canUpload(UploadStream.BASE_ALLOCATION_ALIGNEMENT)) stream.commit();
                long v = MemoryUtil.memGetLong(ptr);ptr += 8;
                MemoryUtil.memPutInt(stream.upload(modelBuffer, (MODEL_SIZE*(v&((1L<<32)-1)))+ 4*6 + 4, 4), (int) (v>>>32));
            }

            this.biomeColourBuffer.free();
            this.modelBiomeIndexPairs.free();
        }

        public void free() {
            if (!this.biomeColourBuffer.isFreed()) {
                this.biomeColourBuffer.free();
                this.modelBiomeIndexPairs.free();
            }
        }
    }

    private boolean addBiome0(int id, Biome biome) {
        if (biome == null) {
            throw new IllegalStateException("Null biome");
        }
        for (int i = this.biomes.size(); i <= id; i++) {
            this.biomes.add(null);
        }
        var oldBiome = this.biomes.set(id, biome);

        if (oldBiome != null && oldBiome != biome) {
            throw new IllegalStateException("Biome was put in an id that was not null");
        }
        if (oldBiome == biome) {
            Logger.error("Biome added was a duplicate: " + id);
            return false;
        }
        return true;
    }

    private BiomeUploadResult buildBiomeUpload() {
        if (this.biomes.isEmpty() || this.modelsRequiringBiomeColours.isEmpty()) return null;

        var result = new BiomeUploadResult(this.biomes.size(), this.modelsRequiringBiomeColours.size());

        int i = 0;
        long modelUpPtr = result.modelBiomeIndexPairs.address;
        for (var entry : this.modelsRequiringBiomeColours) {
            var colourProvider = getColourProvider(entry.right().getBlock());
            if (colourProvider == null) {
                throw new IllegalStateException();
            }
            //Populate the list of biomes for the model state
            int biomeIndex = (i++) * this.biomes.size();
            MemoryUtil.memPutLong(modelUpPtr, Integer.toUnsignedLong(entry.left())|(Integer.toUnsignedLong(biomeIndex)<<32));modelUpPtr+=8;
            long clrUploadPtr = result.biomeColourBuffer.address + biomeIndex * 4L;
            this.writeBiomeColours(clrUploadPtr, colourProvider, entry.right());
        }

        return result;
    }

    private static BlockColor getColourProvider(Block block) {
        return ModelAccess.colourProvider(block);
    }

    private int captureBiomeColour(BlockColor colourProvider, BlockState state, Biome biome) {
        if (biome == null) biome = this.DEFAULT_BIOME;
        return biome == null ? 0xFFFFFFFF : this.captureColourConstant(colourProvider, state, biome) | 0xFF000000;
    }

    private void writeBiomeColours(long ptr, BlockColor provider, BlockState state) {
        for (var biome : this.biomes) {
            MemoryUtil.memPutInt(ptr, this.captureBiomeColour(provider, state, biome));
            ptr += 4;
        }
    }

    //TODO: add a method to detect biome dependent colours (can do by detecting if getColor is ever called)
    // if it is, need to add it to a list and mark it as biome colour dependent or something then the shader
    // will either use the uint as an index or a direct colour multiplier
    private int captureColourConstant(BlockColor colorProvider, BlockState state, Biome biome) {
        if (this.seasonalSnow != null && state.is(Blocks.BIRCH_LEAVES)) {
            return this.seasonalSnow.birchColour(biome);
        }
        var getter = new BlockAndTintGetter() {

            @Override
            public int getBrightness(LightLayer type, BlockPos pos) {
                return 0;
            }

            @Override
            public LevelLightEngine getLightEngine() {
                return null;
            }

            @Override
            public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
                return seasonalSnow == null ? colorResolver.getColor(biome, 0, 0) : seasonalSnow.colour(biome, colorResolver);
            }

            @Nullable
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return state.getFluidState();
            }

            @Override
            public int getHeight() {
                return 0;
            }

            @Override
            public int getMinBuildHeight() {
                return 0;
            }

            @Override
            public float getShade(Direction direction, boolean bl) {
                if (directionShade != null) return directionShade[direction.ordinal() * 2 + (bl ? 1 : 0)];
                var mc = Minecraft.getInstance();
                var level = mc == null ? null : mc.level;
                return level == null ? 1.0f : level.getShade(direction, bl);
            }
        };
        int c = colorProvider.getColor(state, getter, BlockPos.ZERO, 0);
        if (c!=-1) return c;
        return colorProvider.getColor(state, getter, BlockPos.ZERO, 1);
    }

    private boolean isBiomeDependentColour(BlockColor colorProvider, BlockState state) {
        if (this.seasonalSnow != null && state.is(Blocks.BIRCH_LEAVES)) return true;
        boolean[] biomeDependent = new boolean[1];
        var getter = new BlockAndTintGetter() {
            @Override
            public float getShade(Direction direction, boolean shaded) {
                return 0;
            }

            @Override
            public int getBrightness(LightLayer type, BlockPos pos) {
                return 0;
            }

            @Override
            public LevelLightEngine getLightEngine() {
                return null;
            }

            @Override
            public int getBlockTint(BlockPos pos, ColorResolver colorResolver) {
                biomeDependent[0] = true;
                return 0;
            }

            @Nullable
            @Override
            public BlockEntity getBlockEntity(BlockPos pos) {
                return null;
            }

            @Override
            public BlockState getBlockState(BlockPos pos) {
                return state;
            }

            @Override
            public FluidState getFluidState(BlockPos pos) {
                return state.getFluidState();
            }

            @Override
            public int getHeight() {
                return 0;
            }

            @Override
            public int getMinBuildHeight() {
                return 0;
            }
        };
        colorProvider.getColor(state, getter, BlockPos.ZERO, 0);
        colorProvider.getColor(state, getter, BlockPos.ZERO, 1);
        return biomeDependent[0];
    }

    private static float[] computeModelDepth(ColourDepthTextureData[] textures, int checkMode) {
        return computeModelDepth(textures, checkMode, TextureUtils.DEPTH_MODE_AVG);
    }

    private static float[] computeModelDepth(ColourDepthTextureData[] textures, int checkMode, int computeMode) {
        float[] res = new float[6];
        for (var dir : Direction.values()) {
            var data = textures[dir.get3DDataValue()];
            float fd = TextureUtils.computeDepth(data, computeMode, checkMode);//Compute the min float depth, smaller means closer to the camera, range 0-1
            //int depth = Math.round(fd * MODEL_TEXTURE_SIZE);
            //If fd is -1, it means that there was nothing rendered on that face and it should be discarded
            if (fd < -0.1) {
                res[dir.ordinal()] = -1;
            } else {
                res[dir.ordinal()] = fd;//((float) depth)/MODEL_TEXTURE_SIZE;
            }
        }
        return res;
    }

    public int[] _unsafeRawAccess() {
        return this.renderMappings;
    }

    public long[] _unsafeRawMetadataAccess() {
        return this.metadataCache;
    }

    public int getModelId(int blockId) {
        int map = this.renderMappings[blockId];
        if (map == -1) {
            throw new IdNotYetComputedException(blockId, true);
        }
        return map;
    }

    public boolean hasModelForBlockId(int blockId) {
        return this.idMappings[blockId] != -1;
    }

    public int getFluidClientStateId(int clientBlockStateId) {
        int map = this.fluidStateLUT[clientBlockStateId];
        if (map == -1) {
            throw new IdNotYetComputedException(clientBlockStateId, false);
        }
        return map;
    }

    public boolean isWaterModel(int modelId) { return this.waterModels[modelId]; }

    public boolean isSourceWaterBlock(int blockId) {
        if (this.sourceWaterBlocks == null) {
            return this.mapper != null && me.cortex.voxy.common.world.other.FlatWaterSummary.fromState(this.mapper.getBlockStateFromBlockId(blockId)) == 2;
        }
        byte known = this.sourceWaterBlocks[blockId];
        if (known == 0) {
            known = (byte) (me.cortex.voxy.common.world.other.FlatWaterSummary.fromState(this.mapper.getBlockStateFromBlockId(blockId)) == 2 ? 2 : 1);
            this.sourceWaterBlocks[blockId] = known;
        }
        return known == 2;
    }

    public final long getModelMetadataFromClientId(int clientId) {
        return this.metadataCache[clientId];
    }


    public void free() {
        this.bakery2.free();
        MemoryUtil.nmemFree(this.bakeScratchBuffer);
        while (!this.uploadResults.isEmpty()) {
            this.uploadResults.poll().free();
        }
    }

    public int getBakedCount() {
        return this.modelTexture2id.size();
    }

    public int getInflightCount() {
        //TODO replace all of this with an atomic?
        int size = this.blockStatesInFlight.size();
        size += this.uploadResults.size();
        size += this.biomeQueue.size();
        size += this.bakeQueue.size();
        size += this.uploadedBatches.size();
        return size;
    }


    private static int computeSizeWithMips(int size) {
        int total = 0;
        for (;size!=0;size>>=1) total += size*size;
        return total;
    }
}
