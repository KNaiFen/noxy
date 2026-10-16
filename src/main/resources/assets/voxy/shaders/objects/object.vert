#version 450 core
layout(location = 0) in vec3 position;
layout(location = 1) in vec3 normal;
layout(location = 2) in vec2 uv;
layout(location = 0) uniform mat4 objectMvp;
layout(location = 4) uniform mat3 objectNormal;
layout(location = 0) out vec3 worldNormal;
layout(location = 1) out vec2 objectUv;
layout(location = 2) out flat vec2 objectJitter;
vec2 objectTaaShift();
void main() {
    gl_Position = objectMvp * vec4(position, 1.0);
    objectJitter = objectTaaShift();
    gl_Position.xy += objectJitter * gl_Position.w;
    worldNormal = objectNormal * normal;
    objectUv = uv;
}
#ifndef OBJECT_TAA
vec2 objectTaaShift() { return vec2(0.0); }
#endif
