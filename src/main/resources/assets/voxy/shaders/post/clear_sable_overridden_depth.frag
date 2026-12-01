#version 450 core

layout(binding = 0) uniform usampler2D stencilTex;
layout(location = 0) uniform float sourceClear;

void main() {
    if (texelFetch(stencilTex, ivec2(gl_FragCoord.xy), 0).r != 3u) discard;
    gl_FragDepth = sourceClear;
}
