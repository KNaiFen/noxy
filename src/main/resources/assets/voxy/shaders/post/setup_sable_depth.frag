#version 450 core

#import <voxy:util/depthutils.glsl>

layout(binding = 0) uniform sampler2D vanillaDepthTex;
layout(binding = 1) uniform sampler2D sourceDepthTex;
layout(location = 0) uniform float sourceClear;
layout(location = 1) uniform vec2 sourceDepthToNdc;
layout(location = 2) uniform vec2 screenSize;
layout(location = 3) uniform mat4 inverseSourceProjection;
layout(location = 4) uniform mat4 voxyProjection;

/* SABLE_TAA_FUNCTION */
#ifndef SABLE_TAA
vec2 sableTaaShift() { return vec2(0.0); }
#endif

void main() {
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    float dVan = texelFetch(vanillaDepthTex, pixel, 0).r;
    float dNow = texelFetch(sourceDepthTex, pixel, 0).r;
    bool sourceCloser = sourceClear > 0.5 ? dNow < dVan : dNow > dVan;
    if (dNow == sourceClear || (dVan != sourceClear && !sourceCloser)) discard;

    vec2 ndc = gl_FragCoord.xy / screenSize * 2.0 - 1.0 - sableTaaShift();
    float srcZWin = (dNow - gl_DepthRange.near) / gl_DepthRange.diff;
    float srcZNdc = srcZWin * sourceDepthToNdc.x + sourceDepthToNdc.y;
    vec4 view = inverseSourceProjection * vec4(ndc, srcZNdc, 1.0);
    float projected = NEAR;
    if (view.w != 0.0) {
        vec4 voxyClip = voxyProjection * vec4(view.xyz / view.w, 1.0);
        if (voxyClip.w > 0.0) {
            projected = clamp(NDC2SCREEN_DEPTH(voxyClip.z / voxyClip.w), 0.0, 1.0);
        }
    }
    gl_FragDepth = gl_DepthRange.diff * projected + gl_DepthRange.near;
}
