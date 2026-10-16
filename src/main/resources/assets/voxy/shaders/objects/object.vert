#version 450 core
layout(location = 0) in vec3 position;
layout(location = 1) in vec3 normal;
layout(location = 2) in vec2 uv;
layout(location = 3) in float partIndex;
layout(location = 0) uniform mat4 objectMvp;
layout(location = 4) uniform mat3 objectNormal;
layout(location = 29) uniform int objectPartCount;
layout(location = 32) uniform mat4 objectPartMvp[16];
layout(location = 96) uniform mat3 objectPartNormal[16];
layout(location = 208) uniform vec2 objectPartUvOffset[16];
#ifdef OBJECT_MOTION
layout(location = 24) uniform mat4 previousObjectMvp;
layout(location = 28) uniform int objectHistoryValid;
layout(location = 144) uniform mat4 previousPartMvp[16];
#endif
layout(location = 0) out vec3 worldNormal;
layout(location = 1) out vec2 objectUv;
layout(location = 2) out flat vec2 objectJitter;
#ifdef OBJECT_MOTION
layout(location = 3) out vec4 previousObjectClip;
layout(location = 4) out flat int historyValid;
#endif
vec2 objectTaaShift();
void main() {
    int part = int(partIndex);
    gl_Position = (objectPartCount == 0 ? objectMvp : objectPartMvp[part]) * vec4(position, 1.0);
    objectJitter = objectTaaShift();
    gl_Position.xy += objectJitter * gl_Position.w;
    worldNormal = (objectPartCount == 0 ? objectNormal : objectPartNormal[part]) * normal;
    objectUv = uv + (objectPartCount == 0 ? vec2(0.0) : objectPartUvOffset[part]);
#ifdef OBJECT_MOTION
    previousObjectClip = (objectPartCount == 0 ? previousObjectMvp : previousPartMvp[part]) * vec4(position, 1.0);
    historyValid = objectHistoryValid;
#endif
}
#ifndef OBJECT_TAA
vec2 objectTaaShift() { return vec2(0.0); }
#endif
