#version 450 core

#import <voxy:util/depthutils.glsl>

layout(binding = 0) uniform sampler2D vanillaDepthTex;
layout(binding = 1) uniform sampler2D sourceDepthTex;
layout(location = 0) uniform float sourceClear;

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    float dVan = texelFetch(vanillaDepthTex, pixel, 0).r;
    float dNow = texelFetch(sourceDepthTex, pixel, 0).r;
    bool sourceCloser = sourceClear > 0.5 ? dNow < dVan : dNow > dVan;
    if (dVan == sourceClear || dNow == sourceClear || sourceCloser) discard;
    gl_FragDepth = NEAR;
}
