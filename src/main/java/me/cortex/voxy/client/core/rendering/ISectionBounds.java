package me.cortex.voxy.client.core.rendering;

/** Occlusion computed from the same immutable snapshot as the uploaded chunk mesh. */
public interface ISectionBounds {
    boolean voxy$isFullyOpaque();
    void voxy$setFullyOpaque(boolean opaque);
}
