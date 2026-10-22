import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Random;
import javax.imageio.ImageIO;
import me.cortex.voxy.client.core.gl.shader.*;
import me.cortex.voxy.client.core.model.ModelFactory;
import me.cortex.voxy.client.core.rendering.building.*;
import me.cortex.voxy.common.world.*;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.other.Mipper;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;
import sun.misc.Unsafe;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL46C.*;

/** Real meshing and native quad vertices: a coarse cube meets a half-height fine neighbour. */
public class LodSeamCheck {
    static Field field(Class<?> type, String name) throws Exception {
        var field = type.getDeclaredField(name); field.setAccessible(true); return field;
    }
    static class World extends WorldEngine {
        HashMap<Long, WorldSection> sections;
        int reads;
        World() { super(null); }
        @Override public WorldSection acquire(int level, int x, int y, int z) {
            reads++;
            var section = sections.computeIfAbsent(WorldEngine.getWorldSectionId(level, x, y, z),
                    key -> { var value = WorldSection._createRawUntrackedUnsafeSection(level, x, y, z); value.acquire(); Arrays.fill(value._unsafeGetRawDataArray(), Mapper.AIR); return value; });
            section.acquire(); return section;
        }
    }
    static class SolidMapper extends Mapper {
        SolidMapper() { super(null); }
        @Override public int getBlockStateOpacity(int block) { return block == 0 ? 0 : 15; }
    }
    static long stone = Mapper.composeMappingId((byte)15, 1, 0);
    static long mip(long[] children, Mapper mapper, int childSize) {
        return Mipper.mip(children[0],children[1],children[2],children[3],children[4],children[5],children[6],children[7],mapper,childSize);
    }
    static void stone(WorldSection section, int[] xyz, long voxel) {
        section._unsafeGetRawDataArray()[WorldSection.getIndex(xyz[0], xyz[1], xyz[2])] = voxel;
    }
    static void benchmark(World world, RenderDataFactory factory, Mapper mapper) {
        for (int level : new int[]{0, 1}) for (String scene : new String[]{"solid", "flat", "terrain", "terrain-seam", "legacy-terrain"}) {
            for (var section : world.sections.values()) section.release(); world.sections.clear();
            for (int[] position : new int[][]{{0,0,0},{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}}) {
                var section = world.acquire(level, position[0], position[1], position[2]); section.release();
                for (int y = 0; y < 32; y++) for (int z = 0; z < 32; z++) for (int x = 0; x < 32; x++) {
                    int gx = position[0] * 32 + x, gy = position[1] * 32 + y, gz = position[2] * 32 + z;
                    int height = scene.equals("terrain") ? 16 + (int)(7 * Math.sin(gx * .15) + 5 * Math.cos(gz * .11)) : 16;
                    if (scene.endsWith("seam") || scene.startsWith("legacy")) {
                        long[] children = new long[8];
                        for (int i = 0; i < 8; i++) {
                            int cx = gx * 2 + (i & 1), cy = gy * 2 + (i >> 2), cz = gz * 2 + ((i >> 1) & 1);
                            int top = 32 + (int)(14 * Math.sin(cx * .075) + 10 * Math.cos(cz * .055));
                            if (cy < top) children[i] = Mapper.composeMappingId((byte)15, cy == top - 1 ? 2 : 1, 0);
                        }
                        long voxel = mip(children, mapper, 1);
                        section._unsafeGetRawDataArray()[WorldSection.getIndex(x,y,z)] = scene.startsWith("legacy") ? voxel & ~127L : voxel;
                    } else if (scene.equals("solid") || gy < height) section._unsafeGetRawDataArray()[WorldSection.getIndex(x,y,z)] =
                            Mapper.composeMappingId((byte)15, scene.equals("terrain") && gy == height - 1 ? 2 : 1, 0)
                            | (level == 0 ? 0 : 127);
                }
            }
            var section = world.sections.get(WorldEngine.getWorldSectionId(level,0,0,0));
            int calls = 100, quads = -1; long[] times = new long[9];
            world.reads = 0;
            for (int round = -3; round < times.length; round++) {
                long start = System.nanoTime();
                for (int i = 0; i < calls; i++) {
                    var mesh = factory.generateMesh(section); int count = mesh.isEmpty() ? 0 : (int)mesh.geometryBuffer.size / 8;
                    if (quads != -1 && count != quads) throw new AssertionError("Unstable mesh"); quads = count; mesh.free();
                }
                if (round >= 0) times[round] = System.nanoTime() - start;
            }
            Arrays.sort(times);
            System.out.println("LOD_SEAM_BENCH level=" + level + " scene=" + scene + " quads=" + quads
                    + " neighbour_reads=" + world.reads / (calls * 12) + " median_ns=" + times[4] / calls);
            if ((scene.equals("solid") || scene.equals("flat") || scene.equals("terrain"))
                    && (quads != (scene.equals("solid") ? 0 : scene.equals("flat") ? 4 : 928)
                    || world.reads != (scene.equals("solid") ? 6 : 5) * calls * 12)
                    )
                throw new AssertionError("Fully covered boundaries lost culling or added reads");
        }
    }
    static void benchmarkMips(Mapper mapper) {
        var random = new Random(8193);
        for (String scene : new String[]{"solid-L0", "solid-parent", "terrain-L0", "terrain-parent", "mixed-L0"}) {
            long[][] inputs = new long[256][8];
            for (var input : inputs) for (int i = 0; i < 8; i++) {
                int block = scene.startsWith("solid") ? 1 : scene.startsWith("terrain") ? (i >= 4 ? 0 : 1) : random.nextInt(3);
                input[i] = Mapper.composeMappingId((byte)random.nextInt(256), block, random.nextInt(3));
                if (scene.endsWith("parent")) input[i] |= block == 0 ? 64 : 127;
            }
            int calls = 500000; long checksum = 0; long[] times = new long[9];
            for (int round = -3; round < times.length; round++) {
                long start = System.nanoTime();
                for (int i = 0; i < calls; i++) checksum += mip(inputs[i & 255], mapper, scene.endsWith("parent") ? 2 : 1) & ~127L;
                if (round >= 0) times[round] = System.nanoTime() - start;
            }
            Arrays.sort(times);
            System.out.println("LOD_MIP_BENCH scene=" + scene + " median_ns=" + times[4] / calls + " checksum=" + checksum);
        }
    }
    public static void main(String[] args) throws Exception {
        var unsafe = (Unsafe)field(Unsafe.class, "theUnsafe").get(null);
        var models = (ModelFactory)unsafe.allocateInstance(ModelFactory.class);
        field(ModelFactory.class, "renderMappings").set(models, new int[]{0, 1, 2, 3, 4});
        field(ModelFactory.class, "metadataCache").set(models, new long[]{0, (64L << 48) | 0x070707070707L,
                (64L << 48) | 0x070707070707L, (34L << 48) | 0x040404040404L, (50L << 48) | 0x040404040404L});
        field(ModelFactory.class, "fluidStateLUT").set(models, new int[5]);
        field(ModelFactory.class, "waterModels").set(models, new boolean[5]);
        field(ModelFactory.class, "sourceWaterBlocks").set(models, new byte[]{1,1,1,1,1});
        var world = (World)unsafe.allocateInstance(World.class); world.sections = new HashMap<>();
        var factory = new RenderDataFactory(world, models, false);
        var mapper = (SolidMapper)unsafe.allocateInstance(SolidMapper.class);
        if (System.getenv("LOD_SEAM_BENCHMARK") != null) {
            benchmark(world, factory, mapper); benchmarkMips(mapper);
            factory.free(); for (var section : world.sections.values()) section.release(); return;
        }
        if (!glfwInit()) throw new AssertionError("GLFW");
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4); glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 6);
        long window = glfwCreateWindow(64, 64, "LOD seam regression", 0, 0);
        if (window == 0) throw new AssertionError("GL context");
        glfwMakeContextCurrent(window); GL.createCapabilities();
        var shader = Shader.make().define("Z_AXIS_FACE_TINT", "1.0").define("X_AXIS_FACE_TINT", "1.0")
                .define("UP_FACE_TINT", "1.0").define("DOWN_FACE_TINT", "1.0").define("NO_SHADE_FACE_TINT", "1.0")
                .add(ShaderType.VERTEX, "voxy:lod/gl46/quads3.vert")
                .addSource(ShaderType.FRAGMENT, "#version 460 core\nlayout(location=0)out vec4 colour;void main(){colour=vec4(1,0,0,1);}").compile();
        var commands = Shader.make().define("TRANSLUCENT_WRITE_BASE", 1024).define("TEMPORAL_OFFSET", 32)
                .define("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 7).add(ShaderType.COMPUTE, "voxy:lod/gl46/cmdgen.comp").compile();
        var prefix = Shader.make().define("IO_BUFFER", 0).add(ShaderType.COMPUTE, "voxy:util/prefixsum/simple.comp").compile();
        var build = Shader.make().define("TRANSLUCENT_WRITE_BASE", 1024).define("TRANSLUCENT_OFFSET", 64)
                .define("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 5).add(ShaderType.COMPUTE, "voxy:lod/gl46/buildtranslucents.comp").compile();
        int[] buffers = new int[11]; for (int i = 0; i < buffers.length; i++) buffers[i] = glCreateBuffers();
        int[] modelData = new int[80]; for (int model = 1; model < 5; model++) for (int face = 0; face < 6; face++) modelData[model * 16 + face] = 0xF0F0;
        glNamedBufferData(buffers[2], modelData, GL_STATIC_DRAW);
        int[] indices = new int[32 * 6];
        for (int i = 0; i < 32; i++) for (int j = 0; j < 6; j++) indices[i * 6 + j] = i * 4 + new int[]{0, 1, 2, 3, 2, 1}[j];
        glNamedBufferData(buffers[4], indices, GL_STATIC_DRAW);
        int vao = glCreateVertexArrays(); glBindVertexArray(vao); glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffers[4]);
        int colour = glCreateTextures(GL_TEXTURE_2D); glTextureStorage2D(colour, 1, GL_RGBA8, 64, 64);
        int fb = glCreateFramebuffers(); glNamedFramebufferTexture(fb, GL_COLOR_ATTACHMENT0, colour, 0);
        glBindFramebuffer(GL_FRAMEBUFFER, fb); glViewport(0, 0, 64, 64);
        glDisable(GL_CULL_FACE); glDisable(GL_DEPTH_TEST); glDisable(GL_BLEND);
        int failures = 0;
        for (int material : new int[]{1, 3, 4}) for (int level = 1; level <= 4; level++) for (int face = 0; face < 6; face++) for (boolean legacy : new boolean[]{false, true}) {
            for (var section : world.sections.values()) section.release(); world.sections.clear();
            int axis = face >> 1, side = face & 1, sign = side == 0 ? -1 : 1;
            int u = (axis + 1) % 3, v = (axis + 2) % 3;
            int[] neighbour = new int[3]; neighbour[axis] = sign;
            var coarse = world.acquire(level, 0, 0, 0); coarse.release();
            var otherCoarse = world.acquire(level, neighbour[0], neighbour[1], neighbour[2]); otherCoarse.release();
            int[] voxel = {8, 8, 8}; voxel[axis] = side == 0 ? 0 : 31;
            long solid = Mapper.composeMappingId((byte)15, material, 0);
            stone(coarse, voxel, Mipper.withFullFaceMask(solid));
            long[] children = new long[8];
            int childBit = v == 1 ? 2 : v == 2 ? 1 : 0;
            for (int i = 0; i < 8; i++) if (((i >> childBit) & 1) == 0) children[i] = solid;
            long partial = mip(children, mapper, 1);
            for (int i = 1; i < level; i++) { Arrays.fill(children, partial); partial = mip(children, mapper, 1 << i); }
            for (int f = 0; f < 6; f++) if (Mipper.canOccludeFace(partial, f) != (f == v * 2))
                throw new AssertionError("Incorrect source coverage " + level + "/" + face + "/" + f);
            voxel = new int[]{8, 8, 8}; voxel[axis] = side == 0 ? 31 : 0;
            stone(otherCoarse, voxel, legacy ? partial & ~127L : partial);
            var persisted = WorldSection._createRawUntrackedUnsafeSection(level, neighbour[0], neighbour[1], neighbour[2]); persisted.acquire();
            if (!SaveLoadSystem3.deserialize(persisted, SaveLoadSystem3.serialize(otherCoarse))
                    || !Arrays.equals(persisted._unsafeGetRawDataArray(), otherCoarse._unsafeGetRawDataArray()))
                throw new AssertionError("Face mask did not survive cache round trip");
            world.sections.put(otherCoarse.key, persisted); otherCoarse.release();
            // The same coarse neighbour used for culling is only half full when drawn one level finer.
            neighbour[axis] = side == 0 ? -1 : 2;
            var fine = world.acquire(level - 1, neighbour[0], neighbour[1], neighbour[2]); fine.release();
            for (int i = 0; i < 2; i++) { voxel = new int[]{16, 16, 16}; voxel[axis] = side == 0 ? 31 : 0; voxel[u] += i; stone(fine, voxel, solid); }
            int scale = 1 << level;
            float[] matrix = new float[16]; matrix[u * 4] = 2f / scale; matrix[v * 4 + 1] = 2f / scale;
            // Clip away the cube's opposite face so it cannot hide a missing contact face.
            matrix[axis * 4 + 2] = 4f / scale; matrix[14] = 4f * (sign * 128 - side * 32);
            matrix[12] = matrix[13] = -17; matrix[15] = 1;
            var uniform = ByteBuffer.allocateDirect(96).order(ByteOrder.nativeOrder());
            for (float value : matrix) uniform.putFloat(value); uniform.position(96); uniform.flip();
            uniform.putInt(64 + axis * 4, sign * (4 << level)); uniform.putInt(76, 1);
            glNamedBufferData(buffers[0], uniform, GL_DYNAMIC_DRAW);
            glClearColor(0, 0, 1, 1); glClear(GL_COLOR_BUFFER_BIT);
            var meshes = new ArrayList<BuiltSection>(); meshes.add(factory.generateMesh(coarse)); meshes.add(factory.generateMesh(fine));
            int[] metadata = new int[16]; int quadStart = 0, meshIndex = 0;
            var quads = ByteBuffer.allocateDirect((int)(meshes.get(0).geometryBuffer.size + meshes.get(1).geometryBuffer.size));
            for (var mesh : meshes) {
                if (mesh.isEmpty()) throw new AssertionError("Empty fixture");
                long position = mesh.position;
                int base = meshIndex++ * 8, count = (int)mesh.geometryBuffer.size / 8;
                metadata[base] = (int)(position >>> 32); metadata[base + 1] = (int)position;
                metadata[base + 2] = mesh.aabb; metadata[base + 3] = quadStart;
                for (int i = 0; i < 8; i++) {
                    int next = i == 7 ? count : mesh.offsets[i + 1];
                    metadata[base + 4 + i / 2] |= (next - mesh.offsets[i]) << (16 * (i & 1));
                }
                quads.put(MemoryUtil.memByteBuffer(mesh.geometryBuffer.address, (int)mesh.geometryBuffer.size)); quadStart += count;
                mesh.free();
            }
            quads.flip(); glNamedBufferData(buffers[1], quads, GL_DYNAMIC_DRAW);
            glNamedBufferData(buffers[3], 16, GL_DYNAMIC_DRAW);
            glNamedBufferData(buffers[5], 128 * 20, GL_DYNAMIC_DRAW);
            glNamedBufferData(buffers[6], new int[256], GL_DYNAMIC_DRAW);
            glNamedBufferData(buffers[7], metadata, GL_DYNAMIC_DRAW);
            glNamedBufferData(buffers[8], new int[]{0x80000001, 0x80000001}, GL_DYNAMIC_DRAW);
            glNamedBufferData(buffers[9], new int[]{2, 0, 1}, GL_DYNAMIC_DRAW);
            glNamedBufferData(buffers[10], new int[1032], GL_DYNAMIC_DRAW);
            glBindBufferBase(GL_UNIFORM_BUFFER, 0, buffers[0]);
            for (int i = 1; i <= 5; i++) glBindBufferBase(GL_SHADER_STORAGE_BUFFER, i, buffers[i + 4]);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 6, buffers[3]);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 7, buffers[10]);
            commands.bind(); glDispatchCompute(1, 1, 1); glMemoryBarrier(GL_COMMAND_BARRIER_BIT | GL_SHADER_STORAGE_BARRIER_BIT);
            int[] drawCounts = new int[6]; glGetNamedBufferSubData(buffers[6], 0, drawCounts);
            if (drawCounts[3] == 0 && drawCounts[4] != 2) throw new AssertionError("Missing translucent meshes " + Arrays.toString(drawCounts));
            if (drawCounts[4] != 0) {
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, buffers[10]);
                prefix.bind(); glDispatchCompute(1, 1, 1); glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 4, buffers[9]);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 5, buffers[10]);
                build.bind(); glDispatchCompute(1, 1, 1); glMemoryBarrier(GL_COMMAND_BARRIER_BIT);
                int[] generated = new int[10]; glGetNamedBufferSubData(buffers[5], 64 * 20L, generated);
                if (generated[0] == 0 || generated[5] == 0) throw new AssertionError("Empty translucent commands " + Arrays.toString(generated));
            }
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, buffers[1]);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 3, buffers[2]);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 5, buffers[3]);
            glBindBuffer(GL_DRAW_INDIRECT_BUFFER, buffers[5]); shader.bind();
            glMultiDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_INT, 0L, drawCounts[3], 0);
            glMultiDrawElementsIndirect(GL_TRIANGLES, GL_UNSIGNED_INT, 64 * 20L, drawCounts[4], 0);
            var readback = ByteBuffer.allocateDirect(64 * 64 * 4);
            glReadPixels(0, 0, 64, 64, GL_RGBA, GL_UNSIGNED_BYTE, readback);
            byte[] pixels = new byte[readback.remaining()]; readback.get(pixels);
            int holes = 0; for (int i = 0; i < 64 * 64; i++) if (pixels[i * 4 + 2] != 0) holes++;
            System.out.println("LOD_SEAM material=" + material + " level=" + level + " face=" + face + " legacy=" + legacy + " background_pixels=" + holes);
            if (material == 1 && level == 1 && face == 1 && !legacy) {
                var picture = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
                for (int y = 0; y < 64; y++) for (int x = 0; x < 64; x++) {
                    int i = (y * 64 + x) * 4;
                    picture.setRGB(x, 63 - y, ((pixels[i] & 255) << 16) | ((pixels[i + 1] & 255) << 8) | (pixels[i + 2] & 255));
                }
                ImageIO.write(picture, "png", Path.of("lod-seam.png").toFile());
            }
            if (holes != 0) failures++;
        }
        benchmark(world, factory, mapper);
        factory.free(); for (var section : world.sections.values()) section.release();
        glDeleteBuffers(buffers); prefix.free(); build.free(); commands.free(); shader.free(); glDeleteTextures(colour); glDeleteFramebuffers(fb); glDeleteVertexArrays(vao);
        if (glGetError() != GL_NO_ERROR) throw new AssertionError("GL error"); glfwDestroyWindow(window); glfwTerminate();
        if (failures != 0) throw new AssertionError("LOD boundary holes in " + failures + "/144 scenes");
        System.out.println("LOD_SEAM_PASS 144 scenes, opaque/glass/fluid, all six directions and L1-L4, legacy caches; full-face culling unchanged");
    }
}
