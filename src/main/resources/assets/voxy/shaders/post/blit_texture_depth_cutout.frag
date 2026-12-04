#version 450 core

layout(binding = 0) uniform sampler2D depthTex;
layout(location = 1) uniform mat4 invProjMat;
layout(location = 2) uniform mat4 projMat;
#ifdef OBJECT_DEPTH
layout(binding = 4) uniform sampler2D objectDepthTex;
layout(location = 9) uniform bool objectDepthActive;
layout(location = 10) uniform vec2 objectDepthToNdc;
layout(location = 11) uniform float objectSourceClear;
#ifdef BEACON_CORE
layout(binding = 5) uniform sampler2D beaconDepthTex;
layout(location = 12) uniform bool beaconDepthActive;
#endif
#endif

#ifdef EMIT_COLOUR
layout(binding = 3) uniform sampler2D colourTex;
#ifdef USE_ENV_FOG
layout(location = 4) uniform vec2 fogParams;//.x=fogStart,.y=fogEnd
layout(location = 5) uniform vec4 fogColor;
layout(location = 6) uniform int fogShape;
layout(location = 7) uniform float fogIntensity;
layout(location = 8) uniform float fogDensity;
#endif
#endif

#import <voxy:util/depthutils.glsl>
// #import <sodium:include/fog.glsl>

out vec4 colour;
in vec2 UV;

vec3 rev3d(vec3 clip) {
    vec4 view = invProjMat * vec4(SCREEN2NDC(clip),1.0f);
    return view.xyz/view.w;
}

float projDepth(vec3 pos) {
    vec4 view = projMat * vec4(pos, 1);
    return view.z/view.w;
}

// sodium, include didnt work for some reason

const int FOG_SHAPE_SPHERICAL = 0;
const int FOG_SHAPE_CYLINDRICAL = 1;

vec4 _linearFog(vec4 fragColor, float fragDistance, vec4 fogColor, float fogStart, float fogEnd) {
#ifdef USE_FOG
    if (fragDistance <= fogStart) {
        return fragColor;
    }
    float factor = fragDistance < fogEnd ? smoothstep(fogStart, fogEnd, fragDistance) : 1.0; // alpha value of fog is used as a weight
    vec3 blended = mix(fragColor.rgb, fogColor.rgb, factor * fogColor.a);

    return vec4(blended, fragColor.a); // alpha value of fragment cannot be modified
#else
    return fragColor;
#endif
}

float getFragDistance(int fogShape, vec3 position) {
    // Use the maximum of the horizontal and vertical distance to get cylindrical fog if fog shape is cylindrical
    switch (fogShape) {
        case FOG_SHAPE_SPHERICAL: return length(position);
        case FOG_SHAPE_CYLINDRICAL: return max(length(position.xz), abs(position.y));
        default: return length(position); // This shouldn't be possible to get, but return a sane value just in case
    }
}

void main() {
    float depth = texture(depthTex, UV.xy).r;
    if (depth == 0.0f || depth == 1.0f) {
        discard;
    }

    vec3 point = rev3d(vec3(UV.xy, depth));
#ifdef OBJECT_DEPTH
    float objectDepth = objectDepthActive ? texture(objectDepthTex, UV.xy).r : FAR;
    bool objectSurface = objectDepth != FAR && abs(objectDepth - depth) <= 2.0 / 16777215.0;
#ifdef BEACON_CORE
    float beaconDepth = beaconDepthActive ? texture(beaconDepthTex, UV.xy).r : FAR;
    objectSurface = objectSurface || (beaconDepth != FAR && abs(beaconDepth - depth) <= 2.0 / 16777215.0);
#endif
    if (objectSurface) {
        vec4 view = invProjMat * vec4(UV.xy * 2.0 - 1.0, depth * objectDepthToNdc.x + objectDepthToNdc.y, 1.0);
        point = view.xyz / view.w;
    }
#endif
    depth = projDepth(point);
    //TODO: HERE make an option/define to emit the output depth as something other then the input (i.e. if voxy is reverse z and vanilla isnt, transform and emit as not reverrse z)
    depth = REDUCTION2(FAR+CLOSER_SIGN*(2.0f/((1<<24)-1)), depth);
    depth = NDC2SCREEN_DEPTH(depth);
#ifdef OBJECT_DEPTH
    if (objectSurface) {
        depth = (projDepth(point) - objectDepthToNdc.y) / objectDepthToNdc.x;
        // The source bridge may already contain this surface; bias one D24 step toward the camera.
        depth = objectSourceClear == 1.0
            ? max(0.0, min(depth, 1.0 - 2.0 / 16777215.0) - 1.0 / 16777215.0)
            : min(1.0, max(depth, 2.0 / 16777215.0) + 1.0 / 16777215.0);
    }
#endif

    depth = gl_DepthRange.diff * depth + gl_DepthRange.near;//TODO: dont think this is right at all so should fix this

    gl_FragDepth = depth;

    #ifdef EMIT_COLOUR
    colour = texture(colourTex, UV.xy);
    if (colour.a == 0.0) {
        discard;
    }
    #ifdef USE_ENV_FOG
    if (fogIntensity > 0.0){
        float dist = getFragDistance(fogShape, point.xyz);
        float fogLerp = smoothstep(fogParams.x, fogParams.y, dist);
        if (fogDensity > 0.0) fogLerp = (exp(fogDensity * fogLerp) - 1.0) / (exp(fogDensity) - 1.0);
        colour.rgb = mix(colour.rgb, fogColor.rgb * colour.a, clamp(fogLerp * fogIntensity, 0.0, 1.0));
    }
    #endif
    #else
    colour = vec4(0);
    #endif

}
