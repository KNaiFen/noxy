import java.util.Arrays;
import me.cortex.voxy.client.core.gl.shader.Shader;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.gl.shader.ShaderType;
import me.cortex.voxy.client.core.rendering.util.PrintfDebugUtil;
import me.cortex.voxy.common.config.NoxyRenderConfig;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.GL46C.*;

/** Runs the production capacity guards with small buffers and in-bounds canaries. */
public class RenderCapacityCheck {
    private static final int CANARY = 0x5a6b7c8d;

    private static int buffer(int... values) {
        int id = glCreateBuffers();
        glNamedBufferData(id, values, GL_DYNAMIC_DRAW);
        return id;
    }

    private static int[] marked(int size) {
        int[] values = new int[size];
        Arrays.fill(values, CANARY);
        return values;
    }

    private static int[] read(int buffer, int size) {
        int[] values = new int[size];
        glMemoryBarrier(GL_BUFFER_UPDATE_BARRIER_BIT);
        glGetNamedBufferSubData(buffer, 0, values);
        return values;
    }

    private static void guard(int[] values, int from, int to) {
        for (int i = from; i < to; i++) {
            if (values[i] != CANARY) throw new AssertionError("Canary overwritten at word " + i);
        }
    }

    private static void ssbo(int index, int buffer) {
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, index, buffer);
    }

    private static void dispatch(int groups) {
        glDispatchCompute(groups, 1, 1);
        glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT | GL_COMMAND_BARRIER_BIT);
    }

    private static void traversal(boolean compact) {
        NoxyRenderConfig.CONFIG.compactTraversal = compact;
        String queue = ShaderLoader.parse("voxy:lod/hierarchical/queue.glsl");
        int program = compile("""
                #version 460 core
                #define LOCAL_SIZE 32
                #define LOCAL_SIZE_BITS 5
                #define MAX_ITERATIONS 2
                #define MAX_QUEUE_SIZE 65u
                #define NODE_QUEUE_INDEX_BINDING 0
                #define NODE_QUEUE_META_BINDING 0
                #define NODE_QUEUE_SOURCE_BINDING 1
                #define NODE_QUEUE_SINK_BINDING 2
                """ + queue.substring(queue.indexOf('\n') + 1) + "\n" + """
                layout(local_size_x=32) in;
                void main() {
                    uint id = getCurrentNode();
                    if (id == SENTINAL_OUT_OF_BOUNDS) return;
                    if (pushNodesInit(3u)) for (uint i=0u; i<3u; i++) pushNode(id*3u+i);
                }
                """);
        int[] source = marked(96);
        for (int i = 0; i < 65; i++) source[i] = i;
        int metadata = buffer(0, 0, 0, 96, 0, 0, 0, 0, CANARY, CANARY, CANARY, CANARY);
        int input = buffer(source), sink = buffer(marked(73));
        ssbo(0, metadata);
        ssbo(1, input);
        ssbo(2, sink);
        glUseProgram(program);
        glUniform1ui(0, 0);
        dispatch(3);
        int[] meta = read(metadata, 12);
        if (meta[4] != 3 || meta[7] != 195) throw new AssertionError(Arrays.toString(meta));
        guard(meta, 8, 12);
        int[] queueData = read(sink, 73);
        boolean[] seen = new boolean[195];
        for (int i = 0; i < 65; i++) {
            int value = queueData[i];
            if (value < 0 || value >= seen.length || seen[value]) throw new AssertionError("Invalid child " + value);
            seen[value] = true;
        }
        guard(queueData, 65, 73);
        glUniform1ui(0, 1);
        dispatch(3);
        if (!Arrays.equals(meta, read(metadata, 12)) || !Arrays.equals(queueData, read(sink, 73))) {
            throw new AssertionError("Final traversal level enqueued children");
        }
        for (int id : new int[]{metadata, input, sink}) glDeleteBuffers(id);
        glDeleteProgram(program);
    }

    private static void parentFallback() {
        var shader = Shader.make(PrintfDebugUtil.PRINTF_processor)
                .define("LOD_SHADOW_TRAVERSAL").define("MAX_ITERATIONS", 2).define("MAX_QUEUE_SIZE", "2u")
                .define("LOCAL_SIZE_BITS", 5).define("MAX_REQUEST_QUEUE_SIZE", 1).define("HIZ_BINDING", 0)
                .define("SCENE_UNIFORM_BINDING", 0).define("NODE_QUEUE_INDEX_BINDING", 0)
                .define("NODE_QUEUE_META_BINDING", 0).define("NODE_QUEUE_SOURCE_BINDING", 1)
                .define("NODE_QUEUE_SINK_BINDING", 2).define("NODE_DATA_BINDING", 3)
                .define("REQUEST_QUEUE_BINDING", 4).define("RENDER_QUEUE_BINDING", 5)
                .define("RENDER_TRACKER_BINDING", 6)
                .add(ShaderType.COMPUTE, "voxy:lod/hierarchical/traversal_dev.comp").compile();
        int[] scene = new int[64];
        scene[48] = 1; // renderQueueMaxSize
        scene[49] = 42; // frameId
        scene[51] = Float.floatToIntBits(-1); // renderDistance
        int uniform = buffer(scene);
        int metadata = buffer(1, 1, 1, 2, 1, 1, 1, 2);
        int source = buffer(0, 1), sink = buffer(marked(4));
        int nodes = buffer(1 << 28, 0, 51, 2, 1 << 28, 0, 52, 2);
        int requests = buffer(0, 0, CANARY, CANARY);
        int render = buffer(0, CANARY, CANARY), tracker = buffer(marked(3));
        glBindBufferBase(GL_UNIFORM_BUFFER, 0, uniform);
        int[] inputs = {metadata, source, sink, nodes, requests, render, tracker};
        for (int i = 0; i < inputs.length; i++) ssbo(i, inputs[i]);
        shader.bind();
        glUniform1ui(0, 0);
        dispatch(1);
        guard(read(sink, 4), 0, 4);
        int[] draws = read(render, 3);
        if (draws[1] != 51 && draws[1] != 52) throw new AssertionError("Parent fallback missing");
        guard(draws, 2, 3);
        int[] frames = read(tracker, 3);
        int drawn = draws[1] - 51;
        if (frames[drawn] != 42 || frames[1 - drawn] != CANARY || frames[2] != CANARY) {
            throw new AssertionError("Tracker updated for a rejected render entry");
        }
        shader.free();
        for (int id : inputs) glDeleteBuffers(id);
        glDeleteBuffers(uniform);
    }

    private static int compile(String source) {
        int shader = glCreateShader(GL_COMPUTE_SHADER);
        glShaderSource(shader, source);
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) == 0) throw new AssertionError(glGetShaderInfoLog(shader));
        int program = glCreateProgram();
        glAttachShader(program, shader);
        glLinkProgram(program);
        glDeleteShader(shader);
        if (glGetProgrami(program, GL_LINK_STATUS) == 0) throw new AssertionError(glGetProgramInfoLog(program));
        return program;
    }

    private static void commands() {
        int[] lookup = new int[257];
        lookup[0] = 256;
        int visible = buffer(lookup), counts = buffer(new int[20]), uniform = buffer(new int[24]);
        int commands = buffer(marked(16 * 5)), positions = buffer(marked(256 * 2));
        int metadata = buffer(0, 0, 0, 0, 0x10001, 0x10001, 0x10001, 0x10001);
        int visibility = buffer(0);
        int[] initial = new int[1032];
        Arrays.fill(initial, 1024, initial.length, CANARY);
        int distances = buffer(initial);
        glBindBufferBase(GL_UNIFORM_BUFFER, 0, uniform);
        var prep = Shader.make().define("MAX_RENDER_SECTIONS", "4u")
                .add(ShaderType.COMPUTE, "voxy:lod/gl46/prep.comp").compile();
        ssbo(1, counts);
        ssbo(2, visible);
        prep.bind();
        dispatch(1);
        int[] prepared = read(counts, 20);
        if (prepared[0] != 1 || prepared[7] != 4) throw new AssertionError("Visible section guard");
        prep.free();

        var gen = Shader.make().define("MAX_RENDER_SECTIONS", "4u")
                .define("OPAQUE_DRAW_COUNT", "5u").define("TEMPORAL_DRAW_COUNT", "3u")
                .define("TEMPORAL_OFFSET", 10).define("TRANSLUCENT_DRAW_COUNT", "2u")
                .define("TRANSLUCENT_WRITE_BASE", 1024).define("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 7)
                .add(ShaderType.COMPUTE, "voxy:lod/gl46/cmdgen.comp").compile();
        ssbo(1, commands);
        ssbo(2, counts);
        ssbo(3, metadata);
        ssbo(4, visibility);
        ssbo(5, visible);
        ssbo(6, positions);
        ssbo(7, distances);
        gen.bind();
        dispatch(2);
        gen.free();
        int[] generated = read(counts, 20);
        if (generated[3] != 28 || generated[4] != 4 || generated[5] != 28) {
            throw new AssertionError("Four sections should reserve 28/4/28 commands");
        }
        int[] positionData = read(positions, 512);
        guard(positionData, 8, 512);
        for (int i = 0; i < 8; i++) if (positionData[i] != 0) throw new AssertionError("Visible position missing");
        int[] distanceData = read(distances, 1032);
        if (distanceData[1023] != 2) throw new AssertionError("Distance bucket counted dropped entries");
        for (int i = 1024; i < 1026; i++) {
            if (distanceData[i] < 0 || distanceData[i] >= 4) throw new AssertionError("Translucent index missing");
        }
        guard(distanceData, 1026, 1032);
        int[] draws = read(commands, 80);
        for (int i : new int[]{0, 1, 2, 3, 4, 10, 11, 12}) {
            if (draws[i * 5] != 6) throw new AssertionError("Opaque or temporal draw missing");
        }
        guard(draws, 25, 50);
        guard(draws, 65, 80);

        NoxyRenderConfig.CONFIG.compactTranslucent = true;
        glNamedBufferSubData(counts, 16, new int[]{256});
        for (String file : new String[]{"simple.comp", "inital3.comp"}) {
            glNamedBufferSubData(distances, 0, distanceData);
            var prefix = Shader.make().define("IO_BUFFER", 0).define("TRANSLUCENT_DRAW_COUNT", "2u")
                    .add(ShaderType.COMPUTE, "voxy:util/prefixsum/" + file).compile();
            ssbo(0, distances);
            ssbo(1, counts);
            prefix.bind();
            dispatch(1);
            if (read(counts, 20)[16] != 1) throw new AssertionError("Prefix dispatch overflow: " + file);
            prefix.free();
        }

        // The bucket begins at the last valid slot. Only one of the two accepted entries fits.
        glNamedBufferSubData(distances, 1023L * 4, new int[]{1});
        var build = Shader.make().define("TRANSLUCENT_DRAW_COUNT", "2u")
                .define("TRANSLUCENT_OFFSET", 6).define("TRANSLUCENT_WRITE_BASE", 1024)
                .define("TRANSLUCENT_DISTANCE_BUFFER_BINDING", 5)
                .add(ShaderType.COMPUTE, "voxy:lod/gl46/buildtranslucents.comp").compile();
        // Pad the indices with valid values so an erroneous scan increments the bucket
        // instead of doing an unrelated out-of-bounds metadata read.
        glNamedBufferSubData(distances, 1026L * 4, new int[6]);
        glNamedBufferSubData(counts, 16, new int[]{4});
        ssbo(1, commands);
        ssbo(2, counts);
        ssbo(3, metadata);
        ssbo(4, visible);
        ssbo(5, distances);
        build.bind();
        dispatch(1);
        build.free();
        draws = read(commands, 80);
        if (read(distances, 1024)[1023] != 3 || draws[7 * 5] != 6) {
            throw new AssertionError("Translucent build did not limit reads and writes");
        }
        guard(draws, 25, 35);
        guard(draws, 40, 50);
        guard(draws, 65, 80);
        for (int id : new int[]{visible, counts, uniform, commands, positions, metadata, visibility, distances}) {
            glDeleteBuffers(id);
        }
    }

    private static void cleaner() {
        int flag = Integer.MIN_VALUE;
        int visibility = buffer(3, 10, 2, 1, 20, 0, 0, 0);
        int output = buffer(flag, flag | 1, flag | 4, flag | 4, CANARY);
        int nodes = buffer(new int[8 * 4]);
        var shader = Shader.make(PrintfDebugUtil.PRINTF_processor)
                .define("WORK_SIZE", 1).define("ELEMS_PER_THREAD", 8).define("OUTPUT_SIZE", 4)
                .define("MAX_NODE_COUNT", "5u").define("VISIBILITY_BUFFER_BINDING", 1)
                .define("OUTPUT_BUFFER_BINDING", 2).define("NODE_DATA_BINDING", 3)
                .add(ShaderType.COMPUTE, "voxy:lod/hierarchical/cleaner/sort_visibility.comp").compile();
        ssbo(1, visibility);
        ssbo(2, output);
        ssbo(3, nodes);
        shader.bind();
        dispatch(1);
        int[] result = read(output, 5);
        for (int i = 0; i < 4; i++) result[i] &= Integer.MAX_VALUE;
        if (!Arrays.equals(result, new int[]{3, 2, 0, 1, CANARY})) {
            throw new AssertionError("Cleaner output: " + Arrays.toString(result));
        }
        shader.free();
        for (int id : new int[]{visibility, output, nodes}) glDeleteBuffers(id);
    }

    public static void main(String[] args) {
        if (!GLFW.glfwInit()) throw new AssertionError("GLFW");
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MAJOR, 4);
        GLFW.glfwWindowHint(GLFW.GLFW_CONTEXT_VERSION_MINOR, 6);
        long window = GLFW.glfwCreateWindow(32, 32, "Render capacity", 0, 0);
        if (window == 0) throw new AssertionError("GL context");
        GLFW.glfwMakeContextCurrent(window);
        GL.createCapabilities();
        try {
            traversal(false);
            traversal(true);
            parentFallback();
            commands();
            cleaner();
            int error = glGetError();
            if (error != GL_NO_ERROR) throw new AssertionError("GL error " + error);
            System.out.println("RENDER_CAPACITY_PASS traversal, commands and cleaner canaries");
        } finally {
            GLFW.glfwDestroyWindow(window);
            GLFW.glfwTerminate();
        }
    }
}
