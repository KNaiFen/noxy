package me.cortex.voxy.client.iris;

public interface IGetIrisVoxyPipelineData {
    IrisVoxyRenderPipelineData voxy$getPipelineData();
    VoxySamplers voxy$getSamplers();
    default boolean voxy$awaitingBlockIds() { return false; }
}
