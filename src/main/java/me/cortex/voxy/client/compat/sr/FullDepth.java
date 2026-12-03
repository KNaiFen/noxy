package me.cortex.voxy.client.compat.sr;

import me.cortex.voxy.common.config.NoxyRenderConfig;
import me.cortex.voxy.client.core.util.IrisUtil;
import io.homo.superresolution.common.minecraft.MinecraftUtils;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.service.MixinService;

import java.io.IOException;
import java.util.Collections;
import java.util.WeakHashMap;
import java.util.function.Supplier;

/** Photon inverse clip-W contract. No optional SR classes are linked before adoption. */
public final class FullDepth {
    private static final org.slf4j.Logger LOGGER = LoggerFactory.getLogger("Noxy");
    private static volatile boolean available;
    private static final ThreadLocal<boolean[]> compiling = new ThreadLocal<>();
    private static final java.util.Set<IrisRenderingPipeline> adopted =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    public static void initialize() {
        available = false;
        if (!NoxyRenderConfig.CONFIG.fullDistanceDepth) return;
        try {
            available = method(node("io/homo/superresolution/shadercompat/ShaderCompatSRWorkModeProvider"), "getState", "()Lio/homo/superresolution/common/workmode/SRWorkModeState;")
                    && method(node("io/homo/superresolution/common/workmode/SRWorkModeState"), "initializationDescription", "()Lio/homo/superresolution/api/InitializationDescription;")
                    && method(node("io/homo/superresolution/api/InitializationDescription"), "setDepthInverted", "(Z)Lio/homo/superresolution/api/InitializationDescription;")
                    && method(node("io/homo/superresolution/common/minecraft/MinecraftUtils"), "getCameraNear", "()F")
                    && method(node("net/irisshaders/iris/gl/program/ProgramBuilder"), "build", "()Lnet/irisshaders/iris/gl/program/Program;")
                    && method(node("net/irisshaders/iris/gl/program/Program"), "getProgramId", "()I")
                    && method(node("io/homo/superresolution/common/framegeneration/constants/FGConstantsBuilder"), "build", "(Lio/homo/superresolution/common/framegeneration/constants/FGConstantsBuilder$CameraFrame;Lio/homo/superresolution/common/framegeneration/constants/FGConstantsBuilder$CameraFrame;ZZZFFFF)Lio/homo/superresolution/common/framegeneration/constants/FrameGenerationConstants;")
                    && method(node("io/homo/superresolution/shadercompat/IrisShaderCompatUpscaleDispatcher"), "getDispatchResource", "(Lio/homo/irisapi/ICompositeRendererAccessor;FLio/homo/superresolution/core/graphics/impl/texture/ITexture;Lorg/joml/Vector2f;ZZZ)Lio/homo/superresolution/common/upscale/DispatchResource;")
                    && dispatchApi(node("io/homo/superresolution/common/upscale/DispatchResource"))
                    && method(node("io/homo/superresolution/common/framegeneration/constants/FrameGenerationConstants"),
                            "<init>", "(" + "[F".repeat(5) + "F".repeat(23) + "B".repeat(7) + "F)V")
                    && node("io/homo/superresolution/common/upscale/algo/dlss/DLSS").methods.stream()
                    .filter(m -> m.name.equals("createNgxFeatureFlags") && m.desc.equals("(Lio/homo/superresolution/api/InitializationDescription;)I"))
                    .flatMap(m -> java.util.stream.StreamSupport.stream(m.instructions.spliterator(), false))
                    .anyMatch(i -> i instanceof MethodInsnNode call && call.owner.equals("io/homo/superresolution/api/InitializationDescription")
                            && call.name.equals("isDepthInverted") && call.desc.equals("()Z"));
            LOGGER.info("Full-distance SR depth: {}", available ? "API detected" : "incompatible API; disabled");
        } catch (ClassNotFoundException | IOException | RuntimeException | LinkageError e) {
            available = false;
            LOGGER.info("Full-distance SR depth unavailable: {}", e.getMessage());
        }
    }

    private static boolean dispatchApi(ClassNode node) {
        String vector = "Lorg/joml/Vector2f;", matrix = "Lorg/joml/Matrix4f;";
        String resources = "Lio/homo/superresolution/api/InputResourceSet;";
        if (!method(node, "<init>", "(II" + vector + "II" + vector + "IFFFFF" + vector + "I"
                + matrix.repeat(8) + "F" + resources + ")V")) return false;
        var getters = java.util.Map.of(
                "I", "renderWidth renderHeight screenWidth screenHeight frameCount jitterSequenceLength",
                "F", "frameTimeDelta verticalFov horizontalFov cameraNear preExposure",
                vector, "renderSize screenSize jitterOffset",
                matrix, "modelViewMatrix projectionMatrix viewMatrix lastModelViewMatrix lastProjectionMatrix lastViewMatrix",
                resources, "resources");
        for (var entry : getters.entrySet()) {
            for (String name : entry.getValue().split(" ")) {
                if (!method(node, name, "()" + entry.getKey())) return false;
            }
        }
        return true;
    }

    private static ClassNode node(String name) throws ClassNotFoundException, IOException {
        return MixinService.getService().getBytecodeProvider().getClassNode(name);
    }

    private static boolean method(ClassNode node, String name, String descriptor) {
        return node.methods.stream().anyMatch(m -> m.name.equals(name) && m.desc.equals(descriptor));
    }

    public static boolean available() { return available; }
    public static synchronized void disableAfterFailure(Throwable failure) {
        if (!available) return;
        available = false;
        LOGGER.warn("Full-distance SR depth failed at runtime; integration disabled", failure);
    }

    public static boolean active() {
        return available && NoxyRenderConfig.CONFIG.fullDistanceDepth && IrisUtil.irisShaderPackEnabled()
                && Iris.getPipelineManager().getPipelineNullable() instanceof IrisRenderingPipeline pipeline
                && adopted.contains(pipeline);
    }

    public static IrisRenderingPipeline trackCompilation(Supplier<IrisRenderingPipeline> constructor) {
        if (!available) return constructor.get();
        var adoption = new boolean[1];
        compiling.set(adoption);
        try {
            // Iris publishes the pipeline only after its constructor finishes linking programs.
            var pipeline = constructor.get();
            if (adoption[0]) adopted.add(pipeline);
            return pipeline;
        } finally {
            compiling.remove();
        }
    }

    public static void adopt() {
        var adoption = compiling.get();
        if (adoption != null) adoption[0] = true;
    }

    public static void clear(IrisRenderingPipeline pipeline) { adopted.remove(pipeline); }
    public static float near() { return MinecraftUtils.getCameraNear(); }

    public static Matrix4f projection(Matrix4fc original) {
        // SR may supply an identity matrix before it has a previous camera frame.
        if ((original.properties() & Matrix4fc.PROPERTY_AFFINE) != 0) return new Matrix4f(original);
        return new Matrix4f(original).m02(-original.m03()).m12(-original.m13())
                .m22(-original.m23()).m32(2 * near() - original.m33());
    }
}
