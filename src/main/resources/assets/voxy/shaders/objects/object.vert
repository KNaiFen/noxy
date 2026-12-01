#version 450 core
layout(location = 0) in vec3 position;
layout(location = 1) in vec3 normal;
layout(location = 2) in vec2 uv;
layout(location = 3) in float partIndex;
layout(location = 4) in vec4 vertexColour;
layout(location = 5) in vec2 vertexLight;
layout(location = 6) in uint vertexMaterial;
layout(location = 0) uniform mat4 objectMvp;
layout(location = 4) uniform mat3 objectNormal;
layout(location = 29) uniform int objectPartCount;
layout(location = 30) uniform int objectRichVertex;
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
layout(location = 6) out vec4 fragVertexColour;
layout(location = 7) out vec2 fragVertexLight;
layout(location = 8) out flat uint fragVertexMaterial;
#ifdef OBJECT_CURVATURE
layout(location=225) uniform mat4 objectRelativeModel;
layout(location=229) uniform mat4 objectViewProjection;
layout(location=233) uniform mat4 previousRelativeModel;
layout(location=237) uniform mat4 previousViewProjection;
layout(location=5) out vec3 objectDisplayPosition;
#define CURVATURE_PARAMETER_LOCATION 241
#import <voxy:lod/curvature.glsl>
vec3 objectBend(vec3 p){return curvatureBend(p);}
#endif
#ifdef OBJECT_MOTION
layout(location = 3) out vec4 previousObjectClip;
layout(location = 4) out flat int historyValid;
#endif
vec2 objectTaaShift();
void main() {
    int part = int(partIndex);
    gl_Position = (objectPartCount == 0 ? objectMvp : objectPartMvp[part]) * vec4(position, 1.0);
#ifdef OBJECT_CURVATURE
    objectDisplayPosition=objectBend(((objectPartCount==0?objectRelativeModel:objectPartMvp[part])*vec4(position,1.0)).xyz);
    gl_Position=objectViewProjection*vec4(objectDisplayPosition,1.0);
#endif
    objectJitter = objectTaaShift();
    gl_Position.xy += objectJitter * gl_Position.w;
    worldNormal = (objectPartCount == 0 ? objectNormal : objectPartNormal[part]) * normal;
    objectUv = uv + (objectPartCount == 0 ? vec2(0.0) : objectPartUvOffset[part]);
    fragVertexColour = objectRichVertex != 0 ? vertexColour : vec4(1.0);
    fragVertexLight = objectRichVertex != 0 ? vertexLight : vec2(0.0);
    fragVertexMaterial = objectRichVertex != 0 ? vertexMaterial : 0u;
#ifdef OBJECT_MOTION
    previousObjectClip = (objectPartCount == 0 ? previousObjectMvp : previousPartMvp[part]) * vec4(position, 1.0);
#ifdef OBJECT_CURVATURE
    previousObjectClip=previousViewProjection*vec4(objectBend(((objectPartCount==0?previousRelativeModel:previousPartMvp[part])*vec4(position,1.0)).xyz),1.0);
#endif
    historyValid = objectHistoryValid;
#endif
}
#ifndef OBJECT_TAA
vec2 objectTaaShift() { return vec2(0.0); }
#endif
