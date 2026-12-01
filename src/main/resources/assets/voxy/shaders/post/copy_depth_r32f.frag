#version 450 core

layout(binding = 0) uniform sampler2D sourceDepth;
layout(location = 0) out float depth;

void main() {
    depth = texelFetch(sourceDepth, ivec2(gl_FragCoord.xy), 0).r;
}
