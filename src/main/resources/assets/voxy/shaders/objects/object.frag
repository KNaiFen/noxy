#version 450 core
layout(binding = 0) uniform sampler2D objectTexture;
layout(binding = 1) uniform sampler2D sourceDepth;
layout(binding = 2) uniform sampler2D terrainDepth;
layout(location = 8) uniform mat4 inverseObjectProjection;
layout(location = 12) uniform mat4 inverseSourceProjection;
layout(location = 16) uniform vec2 objectSize;
layout(location = 17) uniform vec2 sourceUvScale;
layout(location = 18) uniform vec4 objectColour;
layout(location = 19) uniform vec2 objectLight;
layout(location = 20) uniform uint objectMaterial;
layout(location = 21) uniform vec2 depthToNdc;
layout(location = 22) uniform float sourceClearDepth;
layout(location = 30) uniform int objectRichVertex;
layout(location = 0) in vec3 worldNormal;
layout(location = 1) in vec2 objectUv;
layout(location = 2) in flat vec2 objectJitter;
layout(location = 6) in vec4 fragVertexColour;
layout(location = 7) in vec2 fragVertexLight;
layout(location = 8) flat in uint fragVertexMaterial;
#ifdef OBJECT_CURVATURE
layout(location=5) in vec3 objectDisplayPosition;
#endif
#ifdef OBJECT_MOTION
layout(location = 3) in vec4 previousObjectClip;
layout(location = 4) in flat int historyValid;
layout(location = OBJECT_MOTION_LOCATION) out vec4 objectMotion;
#endif
#import <voxy:util/depthutils.glsl>

#ifdef OBJECT_PATCH
struct NoxyObjectFragmentParameters {
    vec4 sampledColour;
    vec3 normal;
    vec2 lightMap;
    uint customId;
};
void noxy_emitObjectFragment(NoxyObjectFragmentParameters parameters);
#else
layout(location = 0) out vec4 outColour;
#endif

void main() {
#ifdef OBJECT_CURVATURE
    vec3 curvedNormal = cross(dFdx(objectDisplayPosition), dFdy(objectDisplayPosition));
#endif
    vec2 uv = gl_FragCoord.xy / objectSize;
    float nearDepth = texture(sourceDepth, uv * sourceUvScale).r;
    if (nearDepth != sourceClearDepth) {
        vec2 ndc = uv * 2.0 - 1.0 - objectJitter;
        vec4 scene = inverseSourceProjection * vec4(ndc, nearDepth * depthToNdc.x + depthToNdc.y, 1.0);
        vec4 object = inverseObjectProjection * vec4(ndc, gl_FragCoord.z * depthToNdc.x + depthToNdc.y, 1.0);
        if (abs(object.w) > 1e-6 && abs(scene.w) > 1e-6) {
            vec2 depth = vec2(object.z, scene.z) / vec2(object.w, scene.w);
            if (!any(isnan(depth)) && !any(isinf(depth)) && depth.x < depth.y) discard;
        }
    }
    float farDepth = texelFetch(terrainDepth, ivec2(gl_FragCoord.xy), 0).r;
    if (farDepth != NEAR && farDepth != FAR && !DEPTH_SCALAR_COMPARE_EQUAL(gl_FragCoord.z, farDepth)) discard;
    vec4 tint = objectRichVertex != 0 ? (fragVertexColour * objectColour) : objectColour;
    vec4 colour = texture(objectTexture, objectUv) * tint;
    if (colour.a <= 0.1) discard;
    colour.a = 1.0;
    vec2 lightMap = objectRichVertex != 0 ? fragVertexLight : objectLight;
    uint materialId = (objectRichVertex != 0 && fragVertexMaterial != 0u) ? fragVertexMaterial : objectMaterial;
#ifdef OBJECT_MOTION
    bool valid = historyValid != 0 && previousObjectClip.w > 0.0;
    vec2 motion = valid ? previousObjectClip.xy / previousObjectClip.w * 0.5 + 0.5 - (uv - objectJitter * 0.5) : vec2(0.0);
    if (any(isnan(motion)) || any(isinf(motion))) {
        valid = false;
        motion = vec2(0.0);
    }
    objectMotion = vec4(motion, 0.0, valid ? 1.0 : -1.0);
#endif
    float normalLengthSquared = dot(worldNormal, worldNormal);
    vec3 normal = normalLengthSquared > 1e-12 && !isinf(normalLengthSquared)
                ? worldNormal * inversesqrt(normalLengthSquared) : vec3(0.0, 1.0, 0.0);
#ifdef OBJECT_CURVATURE
    float curvedLengthSquared = dot(curvedNormal, curvedNormal);
    if (curvedLengthSquared > 1e-12 && !isinf(curvedLengthSquared)) {
        normal = curvedNormal * inversesqrt(curvedLengthSquared);
    }
#endif
    if (!gl_FrontFacing) normal = -normal;
#ifdef OBJECT_PATCH
    noxy_emitObjectFragment(NoxyObjectFragmentParameters(colour, normal, lightMap, materialId));
#else
    float shade = 0.6 + 0.4 * max(normal.y, 0.0);
    if (objectRichVertex == 0) {
        float light = max(0.15, max(lightMap.x, lightMap.y));
        outColour = vec4(colour.rgb * shade * light, 1.0);
    } else {
        float level = max(0.15, max(lightMap.x, lightMap.y));
        vec3 warm = mix(vec3(1.0), vec3(1.0, 0.84, 0.62), lightMap.x * (1.0 - lightMap.y * 0.55));
        outColour = vec4(colour.rgb * shade * level * warm, 1.0);
    }
#endif
}
