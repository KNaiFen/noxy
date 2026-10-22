#version 450 core
layout(binding=0) uniform sampler2D beam;
layout(binding=1) uniform sampler2D sourceDepth;
layout(binding=2) uniform sampler2D terrainDepth;
#ifndef OBJECT_PATCH
layout(binding=3) uniform sampler2D earlyDepth;
#endif
layout(location=4) uniform mat4 inverseSource;
layout(location=8) uniform mat4 inverseTerrain;
layout(location=12) uniform vec2 screenSize;
layout(location=15) uniform vec2 depthToNdc;
#ifdef OBJECT_PATCH
layout(location=16) uniform float coverageFrame;
#endif
flat in vec3 segmentColour;
in vec2 uv;
in vec3 beamNormal;
flat in vec2 beamJitter;
in float coverage;
#ifdef OBJECT_PATCH
struct NoxyObjectFragmentParameters {vec4 sampledColour;vec3 normal;vec2 lightMap;uint customId;};
void noxy_emitObjectFragment(NoxyObjectFragmentParameters parameters);
#else
out vec4 colour;
#endif
void main(){
    ivec2 pixel=ivec2(gl_FragCoord.xy);vec2 ndc=gl_FragCoord.xy/screenSize*2.-1.-beamJitter;
    float terrain=texelFetch(terrainDepth,pixel,0).r,source=texelFetch(sourceDepth,pixel,0).r;
    if(terrain!=0.&&gl_FragCoord.z>terrain)discard;
#ifdef OBJECT_PATCH
    // Photon keeps native opaque depth separate from LOD depth.
    if(source!=1.){
#else
    float early=texelFetch(earlyDepth,pixel,0).r;
    if((terrain==0.||source!=early)&&source!=1.){
#endif
        vec4 scene=inverseSource*vec4(ndc,source*depthToNdc.x+depthToNdc.y,1.);vec4 core=inverseTerrain*vec4(ndc,gl_FragCoord.z*depthToNdc.x+depthToNdc.y,1.);
        if(core.z/core.w<scene.z/scene.w)discard;
    }
    vec4 sampled=texture(beam,uv);if(sampled.a<.5)discard;
#ifdef OBJECT_PATCH
    float threshold=fract(52.9829189*fract(dot(floor(gl_FragCoord.xy),vec2(.06711056,.00583715))+coverageFrame*.61803398875));
    if(threshold>=coverage)discard;
    vec3 normal=normalize(beamNormal);if(!gl_FrontFacing)normal=-normal;
    noxy_emitObjectFragment(NoxyObjectFragmentParameters(vec4(sampled.rgb*segmentColour,1),normal,vec2(1),10032u));
#else
    colour=vec4(sampled.rgb*segmentColour,coverage);
#endif
}
