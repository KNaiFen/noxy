package me.cortex.voxy.client.mixin.sr;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import me.cortex.voxy.client.compat.sr.FullDepth;
import io.homo.superresolution.common.framegeneration.constants.FGConstantsBuilder;
import io.homo.superresolution.common.framegeneration.constants.FrameGenerationConstants;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = FGConstantsBuilder.class, remap = false)
public class MixinDepthConstants {
    @ModifyExpressionValue(method = "build", at = @At(value = "NEW", target = "io/homo/superresolution/common/framegeneration/constants/FrameGenerationConstants"))
    private static FrameGenerationConstants voxy$srDepthConstants(FrameGenerationConstants c) {
        try {
            if (c == null || !FullDepth.active()) return c;
            return new FrameGenerationConstants(c.cameraViewToClip(), c.clipToCameraView(), c.clipToLensClip(),
                    c.clipToPrevClip(), c.prevClipToClip(), c.jitterOffsetX(), c.jitterOffsetY(),
                    c.motionVectorScaleX(), c.motionVectorScaleY(), c.cameraPinholeOffsetX(), c.cameraPinholeOffsetY(),
                    c.cameraPosX(), c.cameraPosY(), c.cameraPosZ(), c.cameraUpX(), c.cameraUpY(), c.cameraUpZ(),
                    c.cameraRightX(), c.cameraRightY(), c.cameraRightZ(), c.cameraFwdX(), c.cameraFwdY(), c.cameraFwdZ(),
                    c.cameraNear(), Float.POSITIVE_INFINITY, c.cameraFov(), c.cameraAspectRatio(),
                    c.motionVectorsInvalidValue(), (byte) 1, c.cameraMotionIncluded(), c.motionVectors3D(), c.reset(),
                    c.orthographicProjection(), c.motionVectorsDilated(), c.motionVectorsJittered(),
                    c.minRelativeLinearDepthObjectSeparation());
        } catch (RuntimeException | LinkageError e) {
            FullDepth.disableAfterFailure(e);
            return c;
        }
    }
}
