#version 450 core
layout(binding = 0) uniform sampler2D objectDepth;
layout(location = 1) uniform mat4 inverseObjectProjection;
layout(location = 5) uniform mat4 sourceProjection;
layout(location = 9) uniform vec2 sourceSize;
layout(location = 10) uniform vec2 depthToNdc;
#import <voxy:util/depthutils.glsl>
vec2 objectTaaShift();
#ifndef OBJECT_TAA
vec2 objectTaaShift() { return vec2(0.0); }
#endif
void main() {
    vec2 uv = gl_FragCoord.xy / sourceSize;
    float depth = texture(objectDepth, uv).r;
    if (depth == FAR) discard;
    vec4 view = inverseObjectProjection * vec4(uv * 2.0 - 1.0 - objectTaaShift(), depth * depthToNdc.x + depthToNdc.y, 1.0);
    vec4 clip = sourceProjection * view;
    if (!(clip.w > 0.0) || isinf(clip.w)) discard;
    float projected = (clip.z / clip.w - depthToNdc.y) / depthToNdc.x;
    // Never clamp far-away objects into vanilla depth. Only protect following near-entity draws.
    if (!(projected > 0.0 && projected < 1.0)) discard;
    gl_FragDepth = projected;
}
