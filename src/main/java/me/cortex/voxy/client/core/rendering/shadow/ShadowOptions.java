package me.cortex.voxy.client.core.rendering.shadow;

/** Shader-pack settings. Field names are the existing Photon JSON contract. */
public class ShadowOptions {
    public int lodShadowResolution;
    public int lodShadowNearResolution;
    public float lodShadowDistance;
    public int lodShadowInterval = 4;
    public float lodShadowQuality = 1;
    public int lodShadowNearVoxel = 4;
    public int lodShadowFarVoxel = 16;
    public int lodShadowNearPadding = 64;

    public int nearResolution() {
        return this.lodShadowNearResolution == 0 ? this.lodShadowResolution : this.lodShadowNearResolution;
    }

    public String validateShadows() {
        if (lodShadowResolution != 0 && (lodShadowResolution < 512 || lodShadowResolution > 8192
                || Integer.bitCount(lodShadowResolution) != 1
                || !Float.isFinite(lodShadowDistance) || (lodShadowDistance != 0 && lodShadowDistance < 128)
                || lodShadowInterval < 1 || lodShadowInterval > 16 || Integer.bitCount(lodShadowInterval) != 1
                || (lodShadowNearResolution != 0 && (lodShadowNearResolution < 512 || lodShadowNearResolution > 8192
                    || Integer.bitCount(lodShadowNearResolution) != 1))
                || (lodShadowQuality != 0.5f && lodShadowQuality != 1 && lodShadowQuality != 2)
                || (lodShadowNearVoxel != 2 && lodShadowNearVoxel != 4 && lodShadowNearVoxel != 8)
                || (lodShadowFarVoxel != 4 && lodShadowFarVoxel != 8 && lodShadowFarVoxel != 16)
                || lodShadowNearPadding < 32 || lodShadowNearPadding > 256)) {
            return "Invalid LOD shadow resolution, range, geometry quality or update interval";
        }
        return null;
    }
}
