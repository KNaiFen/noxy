import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.core.RenderProperties;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlStateGuard;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.model.ModelQueries;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.building.RenderDataFactory;
import me.cortex.voxy.client.core.rendering.post.DepthSnapshot;
import me.cortex.voxy.client.core.rendering.util.DownloadStream;
import me.cortex.voxy.common.config.IMappingStorage;
import me.cortex.voxy.common.platform.PlatformUtilImpl;
import me.cortex.voxy.common.util.AllocationArena;
import me.cortex.voxy.common.util.MemoryBuffer;
import me.cortex.voxy.common.voxelization.ILightingSupplier;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldConversionFactory;
import me.cortex.voxy.common.world.SaveLoadSystem3;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.WorldUpdater;
import me.cortex.voxy.common.world.other.FlatWaterSummary;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.remote.CoverageStore;
import me.cortex.voxy.common.world.remote.RemoteLodWorld;
import me.cortex.voxy.commonImpl.VoxyCommon;
import net.irisshaders.iris.gl.IrisRenderSystem;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMapper;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import sun.misc.Unsafe;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

import static org.lwjgl.opengl.GL46C.*;

/**
 * Offline equivalence, edge-case and GL-restoration verification for the 5 JFR optimizations:
 * 1. RenderDataFactory.prepareSectionData + ModelFactory._unsafeRawMetadataAccess
 * 2. GlStateGuard.captureDepthBlit + DownloadStream pooling + zero-alloc projection/matrix scratch
 * 3. SaveLoadSystem3.deserialize LUT cache + lvl!=0 skip + invalidIndex semantics
 * 4. Mapper.getBlockStateOpacity snapshot + WorldConversionFactory all-air biome skip
 * 5. WorldUpdater.insertSectionLvlIntoWorld sequential loops + RemoteLodWorld.Batch fastutil & occupancy
 */
public final class JfrOptimizationCheck {
    private static Unsafe unsafe;

    private static Field field(Class<?> type, String name) throws Exception {
        var f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Method method(Class<?> type, String name, Class<?>... params) throws Exception {
        var m = type.getDeclaredMethod(name, params);
        m.setAccessible(true);
        return m;
    }

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Throwable {
        unsafe = (Unsafe) field(Unsafe.class, "theUnsafe").get(null);
        SharedConstants.tryDetectVersion();
        field(Bootstrap.class, "isBootstrapped").setBoolean(null, true);
        BuiltInRegistries.bootStrap();
        if (!RunRegression.neoForge()) RunRegression.initForgeModLoader(unsafe);

        checkPrepareSectionDataEquivalence();
        checkSaveLoadSystem3Deserialization();
        checkMapperOpacityAndWorldConversion();
        checkWorldUpdaterAndRemoteBatch();
        checkGlStateGuardDepthBlitAndDownloadStream();

        System.out.println("JFR_OPTIMIZATION_CHECK_PASS all_5_tasks_verified");
    }

    // =========================================================================
    // Task 1: RenderDataFactory.prepareSectionData + ModelFactory
    // =========================================================================
    private static final class ReferencePrepareState {
        final long[] sectionData = new long[32 * 32 * 32 * 2];
        final int[] opaqueMasks = new int[32 * 32];
        final int[] nonOpaqueMasks = new int[32 * 32];
        final int[] fluidMasks = new int[32 * 32];
        final byte[] flatWaterCodes = new byte[32 * 32 * 32];
        boolean hasFlatWater;
        boolean hasFlatWaterSurface;

        static long getQuadTyping(long metadata) {
            return 0b111L & (0b000_000_010_100L >> (ModelQueries._isTranslucent(metadata) * 6 + ModelQueries._isDoubleSided(metadata) * 3));
        }

        static long packPartialQuadData(int modelId, long state, long metadata) {
            long lightAndBiome = (state & ((0x1FFL << 47) | (0xFFL << 56))) >>> 1;
            lightAndBiome &= ~(ModelQueries._notIsBiomeColoured(metadata) * (0x1FFL << 46));
            lightAndBiome &= ~(ModelQueries._isFullyOpaque(metadata) * (0xFFL << 55));
            long quadData = lightAndBiome;
            quadData |= Integer.toUnsignedLong(modelId) << 26;
            quadData |= getQuadTyping(metadata);
            return quadData;
        }

        static int getNeighborMsk(long notEmpty, int i) {
            int packedEmpty = (int) ((notEmpty >>> 32) | notEmpty);
            int neighborMsk = 0;
            neighborMsk += packedEmpty & 1;
            neighborMsk += (packedEmpty >>> 30) & 0b10;
            neighborMsk += ((((i - 1) >> 10) == 0) ? 0b100 : 0) * (packedEmpty != 0 ? 1 : 0);
            neighborMsk += ((((i - 1) >> 10) == 31) ? 0b1000 : 0) * (packedEmpty != 0 ? 1 : 0);
            neighborMsk += (((((i - 33) >> 5) & 0x1F) == 0) ? 0b10000 : 0) * (((int) notEmpty) != 0 ? 1 : 0);
            neighborMsk += (((((i - 1) >> 5) & 0x1F) == 31) ? 0b100000 : 0) * ((notEmpty >>> 32) != 0 ? 1 : 0);
            return neighborMsk;
        }

        int run(long[] rawSectionData, ModelFactory modelMan, boolean isCoarse, int waterLvl) {
            Arrays.fill(this.sectionData, 0);
            Arrays.fill(this.opaqueMasks, 0);
            Arrays.fill(this.nonOpaqueMasks, 0);
            Arrays.fill(this.fluidMasks, 0);
            Arrays.fill(this.flatWaterCodes, (byte) 0);
            this.hasFlatWater = false;
            this.hasFlatWaterSurface = false;

            final int[] rawModelIds = modelMan._unsafeRawAccess();
            long opaque = 0, notEmpty = 0, pureFluid = 0, partialFluid = 0;
            int neighborAcquireMskAndFlags = 0;
            int waterScale = 1 << waterLvl;
            int i = 0;
            for (int q = 0; q < 512; q++) {
                for (int j = 0; j < 64; i++, j++) {
                    long block = rawSectionData[i];
                    int flatWaterCode = FlatWaterSummary.code(block);
                    if (Mapper.isAir(block)) {
                        this.sectionData[i * 2] = (block & (0xFFL << 56)) >>> 1;
                        this.sectionData[i * 2 + 1] = 0;
                    } else {
                        int modelId = rawModelIds[Mapper.getBlockId(block)];
                        if (modelId == -1) {
                            return Mapper.getBlockId(block) | (1 << 31);
                        }
                        if (modelId == 0) {
                            this.sectionData[i * 2] = (block & (0xFFL << 56)) >>> 1;
                            this.sectionData[i * 2 + 1] = 0;
                        } else {
                            long modelMetadata = modelMan.getModelMetadataFromClientId(modelId);
                            boolean layered = !isCoarse && ModelQueries.hasLayeredGeometry(modelMetadata);
                            if (layered) {
                                for (int face = 0; face < 6; face++) {
                                    if (ModelQueries.faceHasLayers(modelMetadata, face)) {
                                        modelMetadata &= ~(4L << (face * 8));
                                    }
                                }
                            }
                            if ((ModelQueries._isFluid(modelMetadata) | ModelQueries._containsFluid(modelMetadata)) != 0) {
                                if (flatWaterCode == 0 && waterLvl == 0 && modelMan.isSourceWaterBlock(Mapper.getBlockId(block))) {
                                    flatWaterCode = 2;
                                }
                                if (flatWaterCode > 1) {
                                    this.hasFlatWater = true;
                                    if (!this.hasFlatWaterSurface) {
                                        this.hasFlatWaterSurface = flatWaterCode <= waterScale
                                                || i < 31 * 1024 && FlatWaterSummary.code(rawSectionData[i + 1024]) == 1;
                                    }
                                }
                            }
                            this.sectionData[i * 2] = packPartialQuadData(modelId, block, modelMetadata);
                            if (layered) this.sectionData[i * 2] |= 1L << 42;
                            this.sectionData[i * 2 + 1] = modelMetadata;
                            notEmpty |= 1L << j;
                            opaque |= ModelQueries._isFullyOpaque(modelMetadata) << j;
                            pureFluid |= ModelQueries._isFluid(modelMetadata) << j;
                            partialFluid |= ModelQueries._containsFluid(modelMetadata) << j;
                        }
                    }
                    this.flatWaterCodes[i] = (byte) flatWaterCode;
                }
                if (notEmpty != 0) {
                    long nonOpaque = (notEmpty ^ opaque) & ~pureFluid;
                    long fluid = pureFluid | partialFluid;
                    this.opaqueMasks[(i >> 5) - 2] = (int) opaque;
                    this.opaqueMasks[(i >> 5) - 1] = (int) (opaque >>> 32);
                    this.nonOpaqueMasks[(i >> 5) - 2] = (int) nonOpaque;
                    this.nonOpaqueMasks[(i >> 5) - 1] = (int) (nonOpaque >>> 32);
                    this.fluidMasks[(i >> 5) - 2] = (int) fluid;
                    this.fluidMasks[(i >> 5) - 1] = (int) (fluid >>> 32);
                    neighborAcquireMskAndFlags |= getNeighborMsk(notEmpty, i);
                    neighborAcquireMskAndFlags |= opaque != 0 ? (1 << 6) : 0;
                    neighborAcquireMskAndFlags |= fluid != 0 ? (1 << 7) : 0;
                    neighborAcquireMskAndFlags |= nonOpaque != 0 ? (1 << 8) : 0;
                    opaque = 0;
                    notEmpty = 0;
                    pureFluid = 0;
                    partialFluid = 0;
                }
            }
            return neighborAcquireMskAndFlags;
        }
    }

    private static void checkPrepareSectionDataEquivalence() throws Throwable {
        // Block IDs:
        // 0: air
        // 1: model 1 = opaque stone (biome coloured=0, fullyOpaque=1)
        // 2: model 2 = opaque grass (biome coloured=1, fullyOpaque=1)
        // 3: model 3 = layered solid (hasLayeredGeometry=1, faces 0,2,5 have layers + canBeOccluded)
        // 4: model 4 = water source fluid (isFluid=1, sourceWaterBlock=2)
        // 5: model 5 = non-source fluid / lava (isFluid=1, sourceWaterBlock=1)
        // 6: model 6 = waterlogged kelp (containsFluid=1, sourceWaterBlock=2)
        // 7: model 7 = translucent stained glass (isTranslucent=1)
        // 8: model 8 = double-sided plant (isDoubleSided=1, biomeColoured=1)
        // 9: model 0 = invisible non-air block (modelId == 0)
        // 10: model -1 = unbaked block
        int[] renderMappings = {0, 1, 2, 3, 4, 5, 6, 7, 8, 0, -1};
        long[] metadata = new long[16];
        metadata[1] = (64L << 48) | 0x070707070707L;
        metadata[2] = (65L << 48) | 0x070707070707L;
        metadata[3] = (1L << 59) | (1L << 48) | (0x14L) | (0x04L << 8) | (0x14L << 16) | (0x04L << 24) | (0x04L << 32) | (0x14L << 40);
        metadata[4] = (16L << 48) | 0x040404040404L;
        metadata[5] = (16L << 48) | 0x040404040404L;
        metadata[6] = (8L << 48) | 0x040404040404L;
        metadata[7] = (2L << 48) | 0x040404040404L;
        metadata[8] = (5L << 48) | 0x040404040404L;

        var models = (ModelFactory) unsafe.allocateInstance(ModelFactory.class);
        field(ModelFactory.class, "renderMappings").set(models, renderMappings);
        field(ModelFactory.class, "metadataCache").set(models, metadata);
        field(ModelFactory.class, "sourceWaterBlocks").set(models, new byte[]{1, 1, 1, 1, 2, 1, 2, 1, 1, 1, 1});
        check(models._unsafeRawMetadataAccess() == metadata, "_unsafeRawMetadataAccess must return metadataCache");

        var factory = new RenderDataFactory(null, models, false, false);
        var prepareMethod = method(RenderDataFactory.class, "prepareSectionData", long[].class);
        var prepareHandle = MethodHandles.lookup().unreflect(prepareMethod).bindTo(factory);
        var fSectionData = field(RenderDataFactory.class, "sectionData");
        var fOpaque = field(RenderDataFactory.class, "opaqueMasks");
        var fNonOpaque = field(RenderDataFactory.class, "nonOpaqueMasks");
        var fFluid = field(RenderDataFactory.class, "fluidMasks");
        var fFlatCodes = field(RenderDataFactory.class, "flatWaterCodes");
        var fHasFlatWater = field(RenderDataFactory.class, "hasFlatWater");
        var fHasFlatWaterSurface = field(RenderDataFactory.class, "hasFlatWaterSurface");
        var fWaterSection = field(RenderDataFactory.class, "waterSection");
        var fIsCoarse = field(RenderDataFactory.class, "isCoarse");

        var ref = new ReferencePrepareState();
        var rng = new SplittableRandom(0x1122334455667788L);
        try {
            long[] raw = new long[32768];
            for (int scenario = 0; scenario < 14; scenario++) {
                boolean isCoarse = (scenario & 1) != 0;
                int lvl = scenario % 5;
                var ws = WorldSection._createRawUntrackedUnsafeSection(lvl, 0, 0, 0);
                ws.acquire();
                try {
                    if (scenario == 0) {
                        // Pure air with varying light & flatWaterCode=1
                        for (int i = 0; i < raw.length; i++) raw[i] = FlatWaterSummary.withCode(Mapper.airWithLight(i & 255), i % 3 == 0 ? 1 : 0);
                    } else if (scenario == 1) {
                        // Pure stone run, then same blockId with varying light & biome
                        long baseStone = Mapper.composeMappingId((byte) 0xF0, 1, 3);
                        Arrays.fill(raw, baseStone);
                        for (int i = 1000; i < 1200; i++) raw[i] = Mapper.composeMappingId((byte) (i & 255), 2, i & 7);
                    } else if (scenario == 2 || scenario == 3) {
                        // Critical boundary: long identical water run (flatWaterCode > waterScale), air above only at a middle index!
                        long fullWater = FlatWaterSummary.withCode(Mapper.composeMappingId((byte) 0x55, 4, 2), (1 << lvl) + 2);
                        Arrays.fill(raw, fullWater);
                        if (scenario == 2) {
                            raw[10 * 1024 + 1024 + 333] = FlatWaterSummary.withCode(Mapper.airWithLight(0xF0), 1);
                        } else {
                            // Above code == 1 only at y == 31 (i >= 31*1024), must NOT trigger hasFlatWaterSurface from i+1024!
                            raw[31 * 1024 + 50] = FlatWaterSummary.withCode(Mapper.airWithLight(0xF0), 1);
                        }
                    } else if (scenario == 4) {
                        // modelId == 0 blocks (both identical run and varying light/biome) + layered model
                        for (int i = 0; i < raw.length; i++) {
                            int id = (i < 500) ? 9 : (i < 1000 ? 9 : 3);
                            int light = i < 500 ? 0xA5 : (i & 255);
                            raw[i] = FlatWaterSummary.withCode(Mapper.composeMappingId((byte) light, id, i & 3), i & 3);
                        }
                    } else if (scenario == 5) {
                        // Unbaked model (-1) after valid blocks and after same blockId attempt
                        Arrays.fill(raw, Mapper.composeMappingId((byte) 0xF0, 1, 0));
                        raw[20000] = Mapper.composeMappingId((byte) 0x10, 10, 0);
                    } else {
                        // Randomized mixed terrain with short runs of all block types
                        int i = 0;
                        while (i < raw.length) {
                            int run = 1 + rng.nextInt(32);
                            int blockId = rng.nextInt(10); // 0..9 (valid models incl 0)
                            long voxel = FlatWaterSummary.withCode(
                                    Mapper.composeMappingId((byte) rng.nextInt(256), blockId, rng.nextInt(8)),
                                    rng.nextInt(1 << (lvl + 1))
                            );
                            boolean varyLight = rng.nextBoolean();
                            for (int k = 0; k < run && i < raw.length; k++, i++) {
                                raw[i] = varyLight ? Mapper.withLight(voxel, rng.nextInt(256)) : voxel;
                            }
                        }
                    }

                    // Reset factory arrays cleanly before each run
                    Arrays.fill((long[]) fSectionData.get(factory), 0L);
                    Arrays.fill((int[]) fOpaque.get(factory), 0);
                    Arrays.fill((int[]) fNonOpaque.get(factory), 0);
                    Arrays.fill((int[]) fFluid.get(factory), 0);
                    Arrays.fill((byte[]) fFlatCodes.get(factory), (byte) 0);
                    fHasFlatWater.setBoolean(factory, false);
                    fHasFlatWaterSurface.setBoolean(factory, false);
                    fWaterSection.set(factory, ws);
                    fIsCoarse.setBoolean(factory, isCoarse);

                    int actualRet = (int) prepareHandle.invokeExact(raw);
                    int expectedRet = ref.run(raw, models, isCoarse, lvl);

                    check(actualRet == expectedRet, "prepareSectionData ret mismatch scenario=" + scenario + " actual=" + actualRet + " expected=" + expectedRet);
                    if (actualRet >= 0) {
                        check(Arrays.equals((long[]) fSectionData.get(factory), ref.sectionData), "sectionData mismatch scenario=" + scenario);
                        check(Arrays.equals((int[]) fOpaque.get(factory), ref.opaqueMasks), "opaqueMasks mismatch scenario=" + scenario);
                        check(Arrays.equals((int[]) fNonOpaque.get(factory), ref.nonOpaqueMasks), "nonOpaqueMasks mismatch scenario=" + scenario);
                        check(Arrays.equals((int[]) fFluid.get(factory), ref.fluidMasks), "fluidMasks mismatch scenario=" + scenario);
                        check(Arrays.equals((byte[]) fFlatCodes.get(factory), ref.flatWaterCodes), "flatWaterCodes mismatch scenario=" + scenario);
                        check(fHasFlatWater.getBoolean(factory) == ref.hasFlatWater, "hasFlatWater mismatch scenario=" + scenario);
                        check(fHasFlatWaterSurface.getBoolean(factory) == ref.hasFlatWaterSurface, "hasFlatWaterSurface mismatch scenario=" + scenario);
                    }
                } finally {
                    ws.release();
                }
            }

            // MeshPrepareBenchmark compatibility: Unsafe.allocateInstance with sourceWaterBlocks == null and waterSection == null
            var benchModels = (ModelFactory) unsafe.allocateInstance(ModelFactory.class);
            field(ModelFactory.class, "renderMappings").set(benchModels, new int[]{0, 1, 4});
            field(ModelFactory.class, "metadataCache").set(benchModels, metadata);
            var benchFactory = new RenderDataFactory(null, benchModels, false, false);
            try {
                var benchHandle = MethodHandles.lookup().unreflect(prepareMethod).bindTo(benchFactory);
                long[] benchRaw = new long[32768];
                for (int i = 0; i < benchRaw.length; i++) benchRaw[i] = Mapper.composeMappingId((byte) 0xF0, i % 3 == 0 ? 0 : (i % 2 == 0 ? 1 : 2), 0);
                int r = (int) benchHandle.invokeExact(benchRaw);
                check(r >= 0, "Unsafe ModelFactory with null sourceWaterBlocks and null waterSection failed");
            } finally {
                benchFactory.free();
            }
        } finally {
            factory.free();
        }
        System.out.println("TASK1_PASS prepareSectionData bit-exact across 14 scenarios + Unsafe null-sourceWaterBlocks");
    }

    // =========================================================================
    // Task 2: GlStateGuard.captureDepthBlit + DownloadStream + Zero-alloc matrices
    // =========================================================================
    private static void checkGlStateGuardDepthBlitAndDownloadStream() throws Exception {
        check(GLFW.glfwInit(), "GLFW init");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 6);
        GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_CORE_PROFILE);
        long window = GLFW.glfwCreateWindow(64, 64, "JFR optimization GL check", 0, 0);
        check(window != 0, "GLFW window");
        try {
            GLFW.glfwMakeContextCurrent(window);
            GL.createCapabilities();
            RenderSystem.initRenderThread();
            var platform = field(VoxyCommon.class, "PLATFORM_UTIL");
            var oldPlatform = platform.get(null);
            platform.set(null, new PlatformUtilImpl() {
                @Override public boolean isModLoaded(String id) { return id.equals(RunRegression.neoForge() ? "iris" : "oculus"); }
            });
            try {
                IrisRenderSystem.initRenderer();
                checkDepthBlitStateGuard();
                checkDownloadStreamPooling();
                checkProjectionMatrixEquivalence();
            } finally {
                platform.set(null, oldPlatform);
            }
        } finally {
            GL.setCapabilities(null);
            GLFW.glfwDestroyWindow(window);
        }

        // Default VAO == 0 EBO restoration under captureDepthBlit (compatibility profile)
        GLFW.glfwWindowHint(GLFW.GLFW_OPENGL_PROFILE, GLFW.GLFW_OPENGL_COMPAT_PROFILE);
        long compat = GLFW.glfwCreateWindow(32, 32, "JFR depthBlit default VAO", 0, 0);
        check(compat != 0, "GLFW compat window");
        try {
            GLFW.glfwMakeContextCurrent(compat);
            GL.createCapabilities();
            int ebo = glCreateBuffers();
            glBindVertexArray(0);
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ebo);
            var guard = new GlStateGuard();
            try (var ignored = guard.captureDepthBlit()) {
                glBindVertexArray(glCreateVertexArrays());
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0);
            }
            check(glGetInteger(GL_VERTEX_ARRAY_BINDING) == 0 && glGetInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING) == ebo,
                    "captureDepthBlit failed to restore default VAO element buffer");
            check(glGetError() == GL_NO_ERROR, "GL error in compat captureDepthBlit");
        } finally {
            GL.setCapabilities(null);
            GLFW.glfwDestroyWindow(compat);
            GLFW.glfwTerminate();
        }
        System.out.println("TASK2_PASS GlStateGuard.captureDepthBlit + flag toggle + DownloadStream pooling/exceptions + projection equivalence");
    }

    private static void checkDepthBlitStateGuard() throws Exception {
        int drawFb = glCreateFramebuffers(), readFb = glCreateFramebuffers();
        int texCol = glCreateTextures(GL_TEXTURE_2D), texSrcDepth = glCreateTextures(GL_TEXTURE_2D), texOther = glCreateTextures(GL_TEXTURE_2D);
        glTextureStorage2D(texCol, 1, GL_RGBA8, 16, 16);
        glTextureStorage2D(texSrcDepth, 1, GL_DEPTH_COMPONENT32F, 16, 16);
        glTextureStorage2D(texOther, 1, GL_RGBA8, 16, 16);
        glNamedFramebufferTexture(drawFb, GL_COLOR_ATTACHMENT0, texCol, 0);
        glNamedFramebufferTexture(readFb, GL_COLOR_ATTACHMENT0, texOther, 0);
        int samplerA = glCreateSamplers(), samplerB = glCreateSamplers();
        int vaoA = glCreateVertexArrays(), vaoB = glCreateVertexArrays();
        int ssbo = glCreateBuffers(), ubo = glCreateBuffers(), arrBuf = glCreateBuffers();
        glNamedBufferData(ssbo, 64L, GL_STATIC_DRAW);
        glNamedBufferData(ubo, 64L, GL_STATIC_DRAW);
        glNamedBufferData(arrBuf, 64L, GL_STATIC_DRAW);
        int vs = glCreateShader(GL_VERTEX_SHADER), fs = glCreateShader(GL_FRAGMENT_SHADER);
        glShaderSource(vs, "#version 460 core\nvoid main(){gl_Position=vec4(0);}");
        glShaderSource(fs, "#version 460 core\nout vec4 c;void main(){c=vec4(1);}");
        glCompileShader(vs); glCompileShader(fs);
        int prog = glCreateProgram(); glAttachShader(prog, vs); glAttachShader(prog, fs); glLinkProgram(prog);
        glDeleteShader(vs); glDeleteShader(fs);

        var guard = new GlStateGuard();
        int maxDrawBuffers = glGetInteger(GL_MAX_DRAW_BUFFERS);
        var props = new RenderProperties(false, false, false);
        var snapshot = new DepthSnapshot(props);
        try {
            for (boolean exceptional : new boolean[]{false, true}) {
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, drawFb);
                glBindFramebuffer(GL_READ_FRAMEBUFFER, readFb);
                glViewport(2, 3, 11, 9);
                glUseProgram(prog);
                glBindVertexArray(vaoA);
                glBindBuffer(GL_ARRAY_BUFFER, arrBuf);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, ssbo);
                glBindBufferBase(GL_UNIFORM_BUFFER, 0, ubo);
                glEnablei(GL_SCISSOR_TEST, 0);
                glDisablei(GL_SCISSOR_TEST, 1);
                glEnable(GL_DEPTH_TEST);
                glDepthFunc(GL_GREATER);
                glEnable(GL_STENCIL_TEST);
                glStencilMask(0x55);
                glEnable(GL_CULL_FACE);
                glPolygonMode(GL_FRONT_AND_BACK, GL_LINE);
                for (int i = 0; i < maxDrawBuffers; i++) {
                    if (i % 2 == 0) glEnablei(GL_BLEND, i); else glDisablei(GL_BLEND, i);
                    glColorMaski(i, i % 2 == 0, i % 3 == 0, true, false);
                }
                GlStateManager._activeTexture(GL_TEXTURE0);
                GlStateManager._bindTexture(texCol);
                glBindTextureUnit(1, texOther);
                IrisRenderSystem.bindSamplerToUnit(0, samplerB);
                glBindSampler(0, samplerA); // Deliberately stale Iris cache on unit 0
                GlStateManager._activeTexture(GL_TEXTURE3);
                glActiveTexture(GL_TEXTURE2);
                glPixelStorei(GL_UNPACK_ALIGNMENT, 8);

                try (var ignored = guard.captureDepthBlit()) {
                    snapshot.capture(texSrcDepth, 16, 16);
                    glActiveTexture(GL_TEXTURE4);
                    GlStateManager._activeTexture(GL_TEXTURE1);
                    if (exceptional) throw new RuntimeException("simulated depth blit error");
                } catch (RuntimeException expected) {
                    if (!exceptional) throw expected;
                }

                check(glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == drawFb, "drawFramebuffer lost");
                check(glGetInteger(GL_READ_FRAMEBUFFER_BINDING) == readFb, "readFramebuffer lost");
                int[] vp = new int[4]; glGetIntegerv(GL_VIEWPORT, vp);
                check(vp[0] == 2 && vp[1] == 3 && vp[2] == 11 && vp[3] == 9, "viewport lost");
                check(glGetInteger(GL_CURRENT_PROGRAM) == prog, "program lost");
                check(glGetInteger(GL_VERTEX_ARRAY_BINDING) == vaoA, "vao lost");
                check(glIsEnabledi(GL_SCISSOR_TEST, 0) && !glIsEnabledi(GL_SCISSOR_TEST, 1), "scissor test lost");
                check(glIsEnabled(GL_DEPTH_TEST) && glIsEnabled(GL_STENCIL_TEST) && glIsEnabled(GL_CULL_FACE), "enable switches lost");
                int[] poly = new int[2]; glGetIntegerv(GL_POLYGON_MODE, poly);
                check(poly[0] == GL_LINE, "polygonMode lost");
                try (var stack = MemoryStack.stackPush()) {
                    var mask = stack.malloc(4);
                    for (int i = 0; i < maxDrawBuffers; i++) {
                        check(glIsEnabledi(GL_BLEND, i) == (i % 2 == 0), "blend[" + i + "] lost");
                        glGetBooleani_v(GL_COLOR_WRITEMASK, i, mask);
                        check((mask.get(0) != 0) == (i % 2 == 0) && (mask.get(1) != 0) == (i % 3 == 0)
                                && mask.get(2) != 0 && mask.get(3) == 0, "colorMask[" + i + "] lost");
                    }
                }
                check(glGetInteger(GL_ACTIVE_TEXTURE) == GL_TEXTURE2, "raw active texture lost");
                check(GlStateManager._getActiveTexture() == GL_TEXTURE3, "Mojang active texture lost");
                glActiveTexture(GL_TEXTURE0);
                check(glGetInteger(GL_TEXTURE_BINDING_2D) == texCol, "unit 0 texture lost");
                check(glGetIntegeri(GL_SAMPLER_BINDING, 0) == samplerA, "unit 0 sampler lost");
                glBindSampler(0, samplerB);
                IrisRenderSystem.bindSamplerToUnit(0, samplerA);
                check(glGetIntegeri(GL_SAMPLER_BINDING, 0) == samplerB, "Iris sampler cache was not synced to samplerA");
                // Non-blit states must remain intact
                check(glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 0) == ssbo, "SSBO disturbed");
                check(glGetIntegeri(GL_UNIFORM_BUFFER_BINDING, 0) == ubo, "UBO disturbed");
                check(glGetInteger(GL_ARRAY_BUFFER_BINDING) == arrBuf, "ARRAY_BUFFER disturbed");
                check(glGetInteger(GL_DEPTH_FUNC) == GL_GREATER, "DEPTH_FUNC disturbed");
                check(glGetInteger(GL_STENCIL_WRITEMASK) == 0x55, "STENCIL_WRITEMASK disturbed");
                glActiveTexture(GL_TEXTURE1);
                check(glGetInteger(GL_TEXTURE_BINDING_2D) == texOther, "unit 1 disturbed");
                check(glGetInteger(GL_UNPACK_ALIGNMENT) == 8, "UNPACK_ALIGNMENT disturbed");
            }

            // Toggle flag: captureDepthBlit -> full capture -> captureDepthBlit on the SAME GlStateGuard instance
            var depthBlitField = field(GlStateGuard.class, "depthBlitOnly");
            check(depthBlitField.getBoolean(guard), "depthBlitOnly should be true");
            try (var ignored = guard.capture(List.of(GL_TEXTURE_2D, GL_TEXTURE_2D), 2)) {
                check(!depthBlitField.getBoolean(guard), "capture(...) did not reset depthBlitOnly to false");
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, 0);
                glBindVertexArray(vaoB);
                glBindTextureUnit(1, 0);
            }
            check(glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 0) == ssbo, "full capture after captureDepthBlit failed to restore SSBO");
            check(glGetInteger(GL_VERTEX_ARRAY_BINDING) == vaoA, "full capture failed to restore VAO");
            glActiveTexture(GL_TEXTURE1);
            check(glGetInteger(GL_TEXTURE_BINDING_2D) == texOther, "full capture failed to restore unit 1");

            try (var ignored = guard.captureDepthBlit()) {
                check(depthBlitField.getBoolean(guard), "captureDepthBlit did not set depthBlitOnly to true");
                glDisable(GL_DEPTH_TEST);
            }
            check(glIsEnabled(GL_DEPTH_TEST), "subsequent captureDepthBlit failed to restore GL_DEPTH_TEST");
            check(glGetError() == GL_NO_ERROR, "GL error in checkDepthBlitStateGuard");
        } finally {
            GlStateManager._activeTexture(GL_TEXTURE0);
            glActiveTexture(GL_TEXTURE0);
            snapshot.free();
            glDeleteProgram(prog);
            glDeleteVertexArrays(new int[]{vaoA, vaoB});
            glDeleteBuffers(new int[]{ssbo, ubo, arrBuf});
            glDeleteSamplers(new int[]{samplerA, samplerB});
            glDeleteFramebuffers(new int[]{drawFb, readFb});
            glDeleteTextures(new int[]{texCol, texSrcDepth, texOther});
        }
    }

    @SuppressWarnings("unchecked")
    private static void checkDownloadStreamPooling() throws Exception {
        var stream = new DownloadStream(1 << 20);
        var buf = new GlBuffer(4096);
        var fPool = field(DownloadStream.class, "framePool");
        var fArena = field(DownloadStream.class, "allocationArena");
        var mSubmit = method(DownloadStream.class, "submitFrame");
        var pool = (Deque<?>) fPool.get(stream);
        var arena = (AllocationArena) fArena.get(stream);
        try {
            // 1. Submit 20 frames in flight without draining, then drain all -> pool capped at 16
            for (int i = 0; i < 20; i++) {
                stream.download(buf, 0, 64, (ptr, size) -> {});
                mSubmit.invoke(stream);
            }
            glFinish();
            stream.tick();
            check(pool.size() == 16, "framePool cap must be 16, got " + pool.size());
            check(arena.getSize() == 0, "DownloadStream arena leaked allocations: " + arena.getSize());

            // 2. Verify object identity reuse + clean fields inside pooled frames
            var seen = Collections.newSetFromMap(new IdentityHashMap<>());
            seen.addAll(pool);
            Field fFence = null, fAllocs = null, fData = null;
            for (Object frame : pool) {
                if (fFence == null) {
                    fFence = field(frame.getClass(), "fence");
                    fAllocs = field(frame.getClass(), "allocations");
                    fData = field(frame.getClass(), "data");
                }
                check(fFence.get(frame) == null, "pooled frame retained fence");
                check(((Collection<?>) fAllocs.get(frame)).isEmpty(), "pooled frame retained allocations");
                check(((Collection<?>) fData.get(frame)).isEmpty(), "pooled frame retained data");
            }
            for (int round = 0; round < 32; round++) {
                stream.download(buf, 0, 128, (ptr, size) -> {});
                stream.tick();
                glFinish();
                stream.tick();
            }
            check(pool.size() == 16, "pool size drifted");
            for (Object frame : pool) check(seen.contains(frame), "pool allocated fresh DownloadFrame instead of reusing");

            // 3. Exception safety in drainReady via tick() and flushWaitClear()
            stream.download(buf, 0, 256, (ptr, size) -> { throw new IllegalStateException("consumer boom"); });
            stream.tick();
            glFinish();
            boolean caught = false;
            try {
                stream.tick();
            } catch (IllegalStateException expected) {
                caught = "consumer boom".equals(expected.getMessage());
            }
            check(caught, "DownloadStream.tick did not propagate consumer exception");
            check(arena.getSize() == 0, "DownloadStream leaked arena block after exception");
            check(pool.size() == 16, "DownloadStream did not recycle frame after exception");
            for (Object frame : pool) {
                check(fFence.get(frame) == null, "exception path left non-null fence");
                check(((Collection<?>) fAllocs.get(frame)).isEmpty(), "exception path left allocations");
                check(((Collection<?>) fData.get(frame)).isEmpty(), "exception path left data");
            }

            stream.download(buf, 0, 128, (ptr, size) -> { throw new IllegalArgumentException("flush boom"); });
            caught = false;
            try {
                stream.flushWaitClear();
            } catch (IllegalArgumentException expected) {
                caught = "flush boom".equals(expected.getMessage());
            }
            check(caught, "flushWaitClear did not propagate exception");
            check(arena.getSize() == 0 && pool.size() == 16, "flushWaitClear leaked arena or frame on exception");
        } finally {
            stream.flushWaitClear();
            buf.free();
        }
    }

    private static void checkProjectionMatrixEquivalence() throws Exception {
        var mCompute = method(VoxyRenderSystem.class, "computeProjectionMat", RenderProperties.class, Matrix4fc.class, Matrix4f.class);
        var vrs = (VoxyRenderSystem) unsafe.allocateInstance(VoxyRenderSystem.class);
        field(VoxyRenderSystem.class, "scratchProjInv").set(vrs, new Matrix4f());
        field(VoxyRenderSystem.class, "scratchProjBase").set(vrs, new Matrix4f());

        // Set RenderSystem projection matrix & Minecraft instance with Options/renderDistance
        var mc = (net.minecraft.client.Minecraft) unsafe.allocateInstance(net.minecraft.client.Minecraft.class);
        var options = (net.minecraft.client.Options) unsafe.allocateInstance(net.minecraft.client.Options.class);
        var rdOpt = new net.minecraft.client.OptionInstance<>("options.renderDistance", net.minecraft.client.OptionInstance.noTooltip(),
                (c, v) -> net.minecraft.network.chat.Component.empty(), new net.minecraft.client.OptionInstance.IntRange(2, 32), 12, v -> {});
        field(net.minecraft.client.Options.class, "renderDistance").set(options, rdOpt);
        field(net.minecraft.client.Minecraft.class, "options").set(mc, options);
        var singleton = field(net.minecraft.client.Minecraft.class, "instance");
        var prevMc = singleton.get(null);
        unsafe.putObject(unsafe.staticFieldBase(singleton), unsafe.staticFieldOffset(singleton), mc);
        try {
            var rawMcProj = new Matrix4f().perspective(1.1f, 16f / 9f, 0.05f, 512f);
            var bob = new Matrix4f().translate(0.02f, -0.03f, 0.01f).rotateZ(0.05f);
            var base = new Matrix4f(rawMcProj).mul(bob);
            RenderSystem.setProjectionMatrix(rawMcProj, com.mojang.blaze3d.vertex.VertexSorting.DISTANCE_TO_ORIGIN);

            for (boolean zero : new boolean[]{false, true}) {
                for (boolean rev : new boolean[]{false, true}) {
                    var props = new RenderProperties(zero, rev, false);
                    var dest = new Matrix4f();
                    var actual = (Matrix4f) mCompute.invoke(vrs, props, base, dest);
                    check(actual == dest, "computeProjectionMat did not write to dest");

                    float near = 16f, far = 16f * 3000f;
                    if (rev) { float t = near; near = far; far = t; }
                    var expected = rawMcProj.invert(new Matrix4f()).mul(base).mulLocal(
                            new Matrix4f(rawMcProj)
                                    .m22((zero ? far : (far + near)) / (near - far))
                                    .m32((zero ? far : (far + far)) * near / (near - far))
                    );
                    check(actual.equals(expected, 1e-6f), "computeProjectionMat mismatch for zero=" + zero + " rev=" + rev);
                }
            }
        } finally {
            unsafe.putObject(unsafe.staticFieldBase(singleton), unsafe.staticFieldOffset(singleton), prevMc);
        }
    }

    // =========================================================================
    // Task 3: SaveLoadSystem3.deserialize
    // =========================================================================
    private static boolean referenceDeserialize(WorldSection section, MemoryBuffer data) {
        long lutOffset = 16L + WorldSection.SECTION_VOLUME * 2L;
        if (data == null || data.size < lutOffset) return false;
        long ptr = data.address;
        if (MemoryUtil.memGetLong(ptr) != section.key) return false;
        ptr += 8;
        long metadata = MemoryUtil.memGetLong(ptr); ptr += 8;
        int lutSize = (int) (metadata & 0xFFFFL);
        if (lutSize == 0 || lutOffset + lutSize * 8L > data.size) return false;
        section._unsafeSetNonEmptyChildren((byte) ((metadata >>> 16) & 0xFF));
        long lutBasePtr = data.address + lutOffset;
        long[] blocks = section._unsafeGetRawDataArray();
        for (int i = 0; i < WorldSection.SECTION_VOLUME; i++) {
            int idx = Short.toUnsignedInt(MemoryUtil.memGetShort(ptr)); ptr += 2;
            if (idx >= lutSize) {
                section._unsafeSetNonEmptyChildren((byte) 0);
                return false;
            }
            blocks[i] = MemoryUtil.memGetLong(lutBasePtr + idx * 8L);
        }
        if (section.lvl == 0) {
            int count = 0;
            for (long b : blocks) if (!Mapper.isAir(b)) count++;
            try {
                field(WorldSection.class, "nonEmptyBlockCount").setInt(section, count);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        return true;
    }

    private static void checkSaveLoadSystem3Deserialization() throws Exception {
        var fNonEmptyCount = field(WorldSection.class, "nonEmptyBlockCount");
        int[] lutSizes = {1, 2, 3, 4, 5, 17, 128, 255, 256, 257, 512};
        var rng = new SplittableRandom(0x5A9E3001L);
        int cases = 0;

        for (int lvl = 0; lvl <= 4; lvl++) {
            for (int targetLut : lutSizes) {
                var src = WorldSection._createRawUntrackedUnsafeSection(lvl, lvl - 2, 1, targetLut);
                var actual = WorldSection._createRawUntrackedUnsafeSection(lvl, lvl - 2, 1, targetLut);
                var expected = WorldSection._createRawUntrackedUnsafeSection(lvl, lvl - 2, 1, targetLut);
                src.acquire(); actual.acquire(); expected.acquire();
                try {
                    long[] srcData = src._unsafeGetRawDataArray();
                    long[] palette = new long[targetLut];
                    palette[0] = Mapper.airWithLight(0xF0);
                    for (int k = 1; k < targetLut; k++) {
                        palette[k] = Mapper.composeMappingId((byte) (k & 255), k, k & 7);
                    }
                    for (int i = 0; i < srcData.length; i++) {
                        srcData[i] = palette[i < targetLut ? i : rng.nextInt(targetLut)];
                    }
                    src._unsafeSetNonEmptyChildren((byte) (0x3C ^ targetLut));
                    MemoryBuffer serialized = SaveLoadSystem3.serialize(src).copy();
                    try {
                        if (lvl != 0) fNonEmptyCount.setInt(actual, 77777);
                        boolean okA = SaveLoadSystem3.deserialize(actual, serialized);
                        boolean okE = referenceDeserialize(expected, serialized);
                        check(okA && okE, "deserialize failed for lvl=" + lvl + " lutSize=" + targetLut);
                        check(Arrays.equals(actual._unsafeGetRawDataArray(), expected._unsafeGetRawDataArray()),
                                "voxel mismatch lvl=" + lvl + " lutSize=" + targetLut);
                        check(actual.getNonEmptyChildren() == expected.getNonEmptyChildren(),
                                "nonEmptyChildren mismatch lvl=" + lvl + " lutSize=" + targetLut);
                        if (lvl == 0) {
                            check(actual.getNonEmptyBlockCount() == expected.getNonEmptyBlockCount(),
                                    "nonEmptyBlockCount mismatch lutSize=" + targetLut);
                        } else {
                            check(actual.getNonEmptyBlockCount() == 77777,
                                    "lvl!=0 touched nonEmptyBlockCount");
                        }
                        cases++;

                        // Corrupt index boundary tests (including offsets 0,1,2,3 and tail 32764..32767)
                        if (targetLut == 1 || targetLut == 2 || targetLut == 3 || targetLut == 4 || targetLut == 256 || targetLut == 257) {
                            for (int badPos : new int[]{0, 1, 2, 3, 32764, 32765, 32766, 32767}) {
                                MemoryBuffer corrupt = serialized.copy();
                                try {
                                    // Put bad index at badPos AND also at badPos+1 (if in same quad) to verify first index wins
                                    MemoryUtil.memPutShort(corrupt.address + 16L + badPos * 2L, (short) targetLut);
                                    if ((badPos & 3) < 3) {
                                        MemoryUtil.memPutShort(corrupt.address + 16L + (badPos + 1) * 2L, (short) (targetLut + 5));
                                    }
                                    Arrays.fill(actual._unsafeGetRawDataArray(), -999L);
                                    Arrays.fill(expected._unsafeGetRawDataArray(), -999L);
                                    actual._unsafeSetNonEmptyChildren((byte) 0x5A);
                                    expected._unsafeSetNonEmptyChildren((byte) 0x5A);
                                    boolean ca = SaveLoadSystem3.deserialize(actual, corrupt);
                                    boolean ce = referenceDeserialize(expected, corrupt);
                                    check(!ca && !ce, "corrupt index accepted at pos=" + badPos + " lutSize=" + targetLut);
                                    check(actual.getNonEmptyChildren() == 0, "corrupt did not clear nonEmptyChildren");
                                    // Prefix 0 .. badPos-1 must match referenceDeserialize!
                                    long[] aArr = actual._unsafeGetRawDataArray();
                                    long[] eArr = expected._unsafeGetRawDataArray();
                                    for (int p = 0; p < badPos; p++) {
                                        check(aArr[p] == eArr[p], "corrupt prefix mismatch at " + p + " for badPos=" + badPos + " lutSize=" + targetLut);
                                    }
                                } finally {
                                    corrupt.free();
                                }
                            }
                        }
                    } finally {
                        serialized.free();
                    }
                } finally {
                    src.release(); actual.release(); expected.release();
                }
            }
        }
        System.out.println("TASK3_PASS SaveLoadSystem3 lutSize={1,2,3..256,>256} lvl={0..4} + corrupt prefix/index checks cases=" + cases);
    }

    // =========================================================================
    // Task 4: Mapper.getBlockStateOpacity + WorldConversionFactory
    // =========================================================================
    private static void checkMapperOpacityAndWorldConversion() throws Exception {
        // 4A. Mapper opacitySnapshot across resize boundaries (16 -> 32 -> 64 -> 128 -> 256 -> 512) + reload + concurrency
        var persisted = new Int2ObjectOpenHashMap<byte[]>();
        IMappingStorage memStorage = new IMappingStorage() {
            @Override public synchronized void putIdMapping(int id, ByteBuffer buffer) {
                byte[] b = new byte[buffer.remaining()];
                buffer.get(b);
                persisted.put(id, b);
            }
            @Override public synchronized Int2ObjectOpenHashMap<byte[]> getIdMappingsData() { return new Int2ObjectOpenHashMap<>(persisted); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        var allStates = new ArrayList<BlockState>();
        for (Block block : BuiltInRegistries.BLOCK) allStates.addAll(block.getStateDefinition().getPossibleStates());
        check(allStates.size() >= 300, "need >= 300 blockstates to cross 256 resize boundary");

        var mapper = new Mapper(memStorage);
        for (int i = 0; i < 300; i++) mapper.getIdForBlockState(allStates.get(i));
        Mapper.StateEntry[] entries = mapper.getStateEntries();
        check(entries.length >= 260, "expected >= 260 registered states");
        for (var e : entries) {
            check(mapper.getBlockStateOpacity(e.id) == e.opacity, "opacity mismatch for id=" + e.id);
            check(mapper.getBlockStateOpacity(Mapper.composeMappingId((byte) 0xAB, e.id, 3)) == e.opacity, "mappingId opacity mismatch for id=" + e.id);
        }

        // Reload from storage to test loadFromStorage() initialization of opacitySnapshot
        var reloaded = new Mapper(memStorage);
        for (var e : reloaded.getStateEntries()) {
            check(reloaded.getBlockStateOpacity(e.id) == e.opacity, "reloaded opacity mismatch for id=" + e.id);
        }

        // Fallback when opacitySnapshot is null or smaller than stateCount
        var fOpacitySnap = field(Mapper.class, "opacitySnapshot");
        byte[] savedOp = (byte[]) fOpacitySnap.get(reloaded);
        fOpacitySnap.set(reloaded, null);
        check(reloaded.getBlockStateOpacity(1) == reloaded.getStateEntries()[1].opacity, "null opacitySnapshot fallback failed");
        fOpacitySnap.set(reloaded, new byte[4]);
        check(reloaded.getBlockStateOpacity(200) == reloaded.getStateEntries()[200].opacity, "short opacitySnapshot OOB fallback failed");
        fOpacitySnap.set(reloaded, savedOp);

        // Concurrent registration + getBlockStateOpacity across resize boundaries
        var concMapper = new Mapper(new IMappingStorage() {
            @Override public void putIdMapping(int id, ByteBuffer d) {}
            @Override public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() { return new Int2ObjectOpenHashMap<>(); }
            @Override public void flush() {}
            @Override public void close() {}
        });
        var pool = Executors.newFixedThreadPool(4);
        try {
            var errs = new ConcurrentLinkedQueue<Throwable>();
            var start = new CountDownLatch(1);
            var done = new CountDownLatch(4);
            for (int t = 0; t < 2; t++) {
                int offset = t;
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = offset; i < 300; i += 2) {
                            int id = concMapper.getIdForBlockState(allStates.get(i));
                            var expected = new Mapper.StateEntry(id, allStates.get(i));
                            if (concMapper.getBlockStateOpacity(id) != expected.opacity) {
                                throw new AssertionError("concurrent writer opacity mismatch id=" + id);
                            }
                        }
                    } catch (Throwable ex) { errs.add(ex); } finally { done.countDown(); }
                });
            }
            for (int t = 0; t < 2; t++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int round = 0; round < 500; round++) {
                            int cnt = concMapper.getBlockStateCount();
                            for (int id = 0; id < cnt; id++) {
                                BlockState st = concMapper.getBlockStateFromBlockId(id);
                                int expected = st.getBlock() instanceof LeavesBlock ? 15 : new Mapper.StateEntry(id, st).opacity;
                                int actual = concMapper.getBlockStateOpacity(id);
                                if (actual != expected) {
                                    throw new AssertionError("concurrent reader opacity mismatch id=" + id + " actual=" + actual + " expected=" + expected);
                                }
                            }
                        }
                    } catch (Throwable ex) { errs.add(ex); } finally { done.countDown(); }
                });
            }
            start.countDown();
            check(done.await(20, TimeUnit.SECONDS), "concurrent mapper check timed out");
            if (!errs.isEmpty()) throw new AssertionError("concurrent mapper error", errs.peek());
        } finally {
            pool.shutdownNow();
        }

        // 4B. WorldConversionFactory all-air ZeroBitStorage with biomes == null and non-null biomes skip check
        var effects = new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build();
        var biome = new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.5f).downfall(.5f).specialEffects(effects)
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(BiomeGenerationSettings.EMPTY).build();
        Holder<Biome> holder = Holder.direct(biome);
        var biomeRegistry = new IdMapper<Holder<Biome>>();
        biomeRegistry.add(holder);
        var validBiomes = new PalettedContainer<>(biomeRegistry, holder, PalettedContainer.Strategy.SECTION_BIOMES);
        @SuppressWarnings("unchecked")
        PalettedContainerRO<Holder<Biome>> throwingBiomes = (PalettedContainerRO<Holder<Biome>>) java.lang.reflect.Proxy.newProxyInstance(
                PalettedContainerRO.class.getClassLoader(),
                new Class<?>[]{PalettedContainerRO.class},
                (proxy, m, a) -> { throw new AssertionError("biomeContainer." + m.getName() + " called for all-air section!"); });
        Mapper biomeGuardMapper = new Mapper(new IMappingStorage() {
            @Override public void putIdMapping(int id, ByteBuffer d) {}
            @Override public Int2ObjectOpenHashMap<byte[]> getIdMappingsData() { return new Int2ObjectOpenHashMap<>(); }
            @Override public void flush() {}
            @Override public void close() {}
        }) {
            @Override public int getIdForBiome(Holder<Biome> b) {
                throw new AssertionError("getIdForBiome called for all-air section!");
            }
        };

        var rng = new SplittableRandom(0x4B103E5L);
        for (Block airBlock : new Block[]{Blocks.AIR, Blocks.CAVE_AIR, Blocks.VOID_AIR}) {
            var airBlocks = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, airBlock.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);
            check(airBlocks.data.storage() instanceof ZeroBitStorage, "air container must use ZeroBitStorage");
            for (int lightMode = 0; lightMode < 3; lightMode++) {
                DataLayer sky = lightMode == 0 ? null : new DataLayer(lightMode == 1 ? 11 : 0);
                DataLayer blk = lightMode == 0 ? null : new DataLayer(lightMode == 1 ? 4 : 0);
                if (lightMode == 2) {
                    for (int i = 0; i < 4096; i++) {
                        sky.set(i & 15, i >> 8, (i >> 4) & 15, rng.nextInt(16));
                        blk.set(i & 15, i >> 8, (i >> 4) & 15, rng.nextInt(16));
                    }
                }
                var withNull = WorldConversionFactory.convertAndMip(VoxelizedSection.createEmpty(), biomeGuardMapper, airBlocks, null, blk, sky);
                var withThrow = WorldConversionFactory.convertAndMip(VoxelizedSection.createEmpty(), biomeGuardMapper, airBlocks, throwingBiomes, blk, sky);
                var withReal = WorldConversionFactory.convertAndMip(VoxelizedSection.createEmpty(), mapper, airBlocks, validBiomes, blk, sky);
                check(Arrays.equals(withNull.section, withReal.section) && withNull.lvl0NonAirCount == 0, "convertAndMip null biomes mismatch");
                check(Arrays.equals(withThrow.section, withReal.section), "convertAndMip throwing biomes mismatch");

                ILightingSupplier ls = (x, y, z) -> (byte) ((sky == null ? 0 : sky.get(x, y, z)) | ((blk == null ? 0 : blk.get(x, y, z)) << 4));
                var cNull = WorldConversionFactory.convert(VoxelizedSection.createEmpty(), biomeGuardMapper, airBlocks, null, ls);
                var cThrow = WorldConversionFactory.convert(VoxelizedSection.createEmpty(), biomeGuardMapper, airBlocks, throwingBiomes, ls);
                var cReal = WorldConversionFactory.convert(VoxelizedSection.createEmpty(), mapper, airBlocks, validBiomes, ls);
                check(Arrays.equals(cNull.section, cReal.section) && cNull.lvl0NonAirCount == 0, "convert null biomes mismatch");
                check(Arrays.equals(cThrow.section, cReal.section), "convert throwing biomes mismatch");
            }
        }

        // Non-air ZeroBitStorage and SimpleBitStorage with biomes == null must still fail (NPE)
        var stoneZero = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.STONE.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);
        boolean threwZeroStone = false;
        try { WorldConversionFactory.convertAndMip(VoxelizedSection.createEmpty(), mapper, stoneZero, null, null, null); }
        catch (NullPointerException expected) { threwZeroStone = true; }
        check(threwZeroStone, "non-air ZeroBitStorage with null biomes did not throw NPE");

        var simpleAir = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(), PalettedContainer.Strategy.SECTION_STATES);
        simpleAir.set(0, 0, 0, Blocks.STONE.defaultBlockState());
        simpleAir.set(0, 0, 0, Blocks.AIR.defaultBlockState()); // Remains SimpleBitStorage
        boolean threwSimple = false;
        try { WorldConversionFactory.convert(VoxelizedSection.createEmpty(), mapper, simpleAir, null, (x, y, z) -> 0); }
        catch (NullPointerException expected) { threwSimple = true; }
        check(threwSimple, "SimpleBitStorage with null biomes did not throw NPE");

        System.out.println("TASK4_PASS Mapper opacitySnapshot resize/reload/concurrency + WorldConversionFactory null-biome all-air skip");
    }

    // =========================================================================
    // Task 5: WorldUpdater.insertSectionLvlIntoWorld + RemoteLodWorld.Batch
    // =========================================================================
    private static long referenceInsertSectionLvlIntoWorld(VoxelizedSection section, WorldSection worldSection) {
        final long[] vdat = section.section;
        final int lvl = worldSection.lvl;
        final int msk = (1 << (lvl + 1)) - 1;
        final int bx = (section.x & msk) << (4 - lvl);
        final int by = (section.y & msk) << (4 - lvl);
        final int bz = (section.z & msk) << (4 - lvl);
        int airCount = 0;
        boolean didStateChange = false;
        boolean wroteNonAir = false;
        long[] secD = worldSection._unsafeGetRawDataArray();
        int baseSec = bx | (bz << 5) | (by << 10);
        if (lvl == 0) {
            final int secMsk = 0b1100 | (0xf << 5) | (0xf << 10);
            final int iSecMsk1 = (~secMsk) + 1;
            int secIdx = 0;
            for (int i = 0; i <= 0xFFF; i += 4) {
                int cSecIdx = secIdx + baseSec;
                secIdx = (secIdx + iSecMsk1) & secMsk;
                long oldId0 = secD[cSecIdx + 0]; secD[cSecIdx + 0] = vdat[i + 0];
                long oldId1 = secD[cSecIdx + 1]; secD[cSecIdx + 1] = vdat[i + 1];
                long oldId2 = secD[cSecIdx + 2]; secD[cSecIdx + 2] = vdat[i + 2];
                long oldId3 = secD[cSecIdx + 3]; secD[cSecIdx + 3] = vdat[i + 3];
                airCount += Mapper.isAir(oldId0) ? 1 : 0; didStateChange |= vdat[i + 0] != oldId0;
                airCount += Mapper.isAir(oldId1) ? 1 : 0; didStateChange |= vdat[i + 1] != oldId1;
                airCount += Mapper.isAir(oldId2) ? 1 : 0; didStateChange |= vdat[i + 2] != oldId2;
                airCount += Mapper.isAir(oldId3) ? 1 : 0; didStateChange |= vdat[i + 3] != oldId3;
            }
        } else {
            int baseVIdx = VoxelizedSection.getBaseIndexForLevel(lvl);
            int secMsk = 0xF >> lvl;
            secMsk |= (secMsk << 5) | (secMsk << 10);
            int iSecMsk1 = (~secMsk) + 1;
            int secIdx = 0;
            for (int i = baseVIdx; i <= (0xFFF >> (lvl * 3)) + baseVIdx; i++) {
                int cSecIdx = secIdx + baseSec;
                secIdx = (secIdx + iSecMsk1) & secMsk;
                long newId = vdat[i];
                long oldId = secD[cSecIdx];
                didStateChange |= newId != oldId;
                wroteNonAir |= !Mapper.isAir(newId);
                secD[cSecIdx] = newId;
            }
        }
        long status = 0;
        status |= didStateChange ? 1 : 0;
        status |= Integer.toUnsignedLong(airCount) << 1;
        status |= wroteNonAir ? WorldUpdater.WROTE_NON_AIR : 0;
        return status;
    }

    private static final class BatchWorld extends WorldEngine {
        final Map<Long, WorldSection> sections = new HashMap<>();
        int saves, dirty;
        BatchWorld() { super(null); }
        @Override public WorldSection acquire(int l, int x, int y, int z) {
            var s = this.sections.computeIfAbsent(WorldEngine.getWorldSectionId(l, x, y, z), k -> {
                var v = WorldSection._createRawUntrackedUnsafeSection(l, x, y, z);
                v.acquire();
                Arrays.fill(v._unsafeGetRawDataArray(), Mapper.AIR);
                return v;
            });
            s.acquire();
            return s;
        }
        @Override public void markDirty(WorldSection section, int flags, int neighbors) { this.dirty++; }
        @Override public boolean saveSection(WorldSection section, boolean nonBlocking, boolean acquired) {
            this.saves++;
            section.markStored();
            return true;
        }
    }

    private static void checkWorldUpdaterAndRemoteBatch() throws Exception {
        // 5A. WorldUpdater.insertSectionLvlIntoWorld vs reference bitmask oracle at lvl=0..4
        var rng = new SplittableRandom(0x1234ABCDL);
        int checked = 0;
        for (int lvl = 0; lvl <= 4; lvl++) {
            int subRange = 1 << (lvl + 1);
            for (int step = 0; step < 32; step++) {
                int sx = (step & 1) == 0 ? step % subRange : -1 - (step % subRange);
                int sy = ((step >> 1) & 1) == 0 ? (step * 3) % subRange : -1 - ((step * 3) % subRange);
                int sz = ((step >> 2) & 1) == 0 ? (step * 5) % subRange : -1 - ((step * 5) % subRange);
                var vs = VoxelizedSection.createEmpty().setPosition(sx, sy, sz);
                for (int i = 0; i < vs.section.length; i++) {
                    vs.section[i] = (step % 4 == 0) ? Mapper.AIR
                            : (rng.nextInt(3) == 0 ? Mapper.airWithLight(rng.nextInt(256))
                            : Mapper.composeMappingId((byte) rng.nextInt(256), 1 + rng.nextInt(5), rng.nextInt(4)));
                }
                var actual = WorldSection._createRawUntrackedUnsafeSection(lvl, sx >> (lvl + 1), sy >> (lvl + 1), sz >> (lvl + 1));
                var expected = WorldSection._createRawUntrackedUnsafeSection(lvl, sx >> (lvl + 1), sy >> (lvl + 1), sz >> (lvl + 1));
                actual.acquire(); expected.acquire();
                try {
                    long[] aArr = actual._unsafeGetRawDataArray();
                    long[] eArr = expected._unsafeGetRawDataArray();
                    for (int i = 0; i < aArr.length; i++) {
                        long init = (step % 4 == 0) ? Mapper.AIR
                                : (step % 4 == 1 ? vs.section[(lvl == 0 ? 0 : VoxelizedSection.getBaseIndexForLevel(lvl)) + (i % (1 << (12 - lvl * 3)))]
                                : Mapper.composeMappingId((byte) rng.nextInt(256), rng.nextInt(3), 0));
                        aArr[i] = init;
                        eArr[i] = init;
                    }
                    long aStatus = WorldUpdater.insertSectionLvlIntoWorld(vs, actual);
                    long eStatus = referenceInsertSectionLvlIntoWorld(vs, expected);
                    check(aStatus == eStatus, "WorldUpdater status mismatch lvl=" + lvl + " step=" + step + " actual=" + aStatus + " expected=" + eStatus);
                    check(Arrays.equals(aArr, eArr), "WorldUpdater data mismatch lvl=" + lvl + " step=" + step);
                    checked++;
                } finally {
                    actual.release(); expected.release();
                }
            }
        }

        // 5B. RemoteLodWorld.Batch fastutil types, unchanged air skip, same-batch solid+unchanged-air, overwrite & abort
        Path covDir = Files.createTempDirectory("noxy-jfr-batch-");
        try {
            var world = (BatchWorld) unsafe.allocateInstance(BatchWorld.class);
            field(BatchWorld.class, "sections").set(world, new HashMap<>());
            var coverage = new CoverageStore(covDir.resolve("cov"));
            coverage.remote(-32, 32, 64);
            world.setCoverage(coverage);
            try {
                var batch = new RemoteLodWorld.Batch(world);
                var fPending = field(RemoteLodWorld.Batch.class, "pending");
                var fTouched = field(RemoteLodWorld.Batch.class, "touchedPages");
                check(fPending.get(batch) instanceof Long2ObjectOpenHashMap, "Batch.pending must be Long2ObjectOpenHashMap");
                check(fTouched.get(batch) instanceof LongOpenHashSet, "Batch.touchedPages must be LongOpenHashSet");

                // 1) Unchanged AIR write on empty stored section must NOT schedule scanChildren
                var airSec = VoxelizedSection.createEmpty().setPosition(0, 0, 0);
                for (int l = 0; l <= 4; l++) {
                    var s = world.acquire(l, 0, 0, 0);
                    s.markStored();
                    s.release();
                }
                synchronized (coverage) {
                    RemoteLodWorld.insertSparse(world, airSec, 1, 10, true, batch);
                }
                var pendingMap = (Long2ObjectOpenHashMap<?>) fPending.get(batch);
                Field fScan = null, fKnown = null;
                for (Object node : pendingMap.values()) {
                    if (fScan == null) {
                        fScan = field(node.getClass(), "scanChildren");
                        fKnown = field(node.getClass(), "knownOccupied");
                    }
                    check(fScan.getInt(node) == 0, "unchanged AIR scheduled unnecessary occupancy scan");
                    check(fKnown.getInt(node) == 0, "unchanged AIR marked knownOccupied");
                }
                batch.publish();
                check(pendingMap.isEmpty(), "non-saving nodes were not removed via iterator.remove() on publish");
                for (int l = 1; l <= 4; l++) {
                    var s = world.acquire(l, 0, 0, 0);
                    check(s.getNonEmptyChildren() == 0, "unchanged AIR altered nonEmptyChildren at L" + l);
                    s.release();
                }

                // 2) Same-batch solid chunk (0,0,0) + unchanged air chunk (1,0,0) in same octant -> still knownOccupied, scanChildren==0
                var solidSec = VoxelizedSection.createEmpty().setPosition(0, 0, 0);
                Arrays.fill(solidSec.section, Mapper.composeMappingId((byte) 0xF0, 1, 0));
                solidSec.lvl0NonAirCount = 4096;
                var airNeighbor = VoxelizedSection.createEmpty().setPosition(1, 0, 0);
                synchronized (coverage) {
                    RemoteLodWorld.insertSparse(world, solidSec, 1, 11, false, batch);
                    RemoteLodWorld.insertSparse(world, airNeighbor, 1, 11, true, batch);
                }
                for (Object node : pendingMap.values()) {
                    check(fScan.getInt(node) == 0, "unchanged AIR in same batch wiped knownOccupied / triggered scan");
                    check(fKnown.getInt(node) != 0, "knownOccupied cleared by unchanged AIR");
                }
                batch.finish();
                for (int l = 1; l <= 4; l++) {
                    var s = world.acquire(l, 0, 0, 0);
                    int before = s.getNonEmptyChildren() & 255;
                    RemoteLodWorld.occupancy(s);
                    check(before != 0 && before == (s.getNonEmptyChildren() & 255), "occupancy mismatch after solid+unchanged-air batch L" + l);
                    s.release();
                }

                // 3) Overwrite non-air chunk (0,0,0) with AIR -> must clear octant bit via scanChildren
                synchronized (coverage) {
                    RemoteLodWorld.insertSparse(world, airSec, 1, 12, true, batch);
                }
                for (Object node : pendingMap.values()) {
                    check(fScan.getInt(node) != 0, "changed AIR overwrite did not mark scanChildren");
                }
                batch.finish();
                for (int l = 1; l <= 4; l++) {
                    var s = world.acquire(l, 0, 0, 0);
                    check((s.getNonEmptyChildren() & 255) == 0, "AIR overwrite did not clear nonEmptyChildren at L" + l);
                    s.release();
                }

                // 4) Abort releases touched pages and pending section refs cleanly
                synchronized (coverage) {
                    RemoteLodWorld.insertSparse(world, solidSec, 1, 13, false, batch);
                }
                batch.abort();
                check(pendingMap.isEmpty() && ((LongOpenHashSet) fTouched.get(batch)).isEmpty(), "abort left batch entries");

                for (var s : world.sections.values()) {
                    check(s.getRefCount() == 1, "Batch leaked WorldSection refCount=" + s.getRefCount());
                    s.release();
                }
            } finally {
                coverage.closeUnconfirmed();
            }
        } finally {
            try (var walk = Files.walk(covDir)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
        System.out.println("TASK5_PASS WorldUpdater oracle comparisons=" + checked + " + RemoteLodWorld.Batch fastutil/scan/occupancy");
    }
}
