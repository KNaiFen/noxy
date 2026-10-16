#version 450 core
layout(binding = 0) uniform sampler2D objectDepth;
#import <voxy:util/depthutils.glsl>
void main() {
    float depth = texelFetch(objectDepth, ivec2(gl_FragCoord.xy), 0).r;
    if (depth == FAR) discard;
    gl_FragDepth = depth;
}
