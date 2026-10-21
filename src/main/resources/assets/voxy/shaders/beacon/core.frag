#version 450 core
layout(binding=0) uniform sampler2D beam;
layout(binding=1) uniform sampler2D sourceDepth;
layout(binding=2) uniform sampler2D terrainDepth;
layout(binding=3) uniform sampler2D earlyDepth;
layout(location=4) uniform mat4 inverseSource;
layout(location=8) uniform mat4 inverseTerrain;
layout(location=12) uniform vec2 screenSize;
layout(location=16) uniform vec2 depthToNdc;
flat in vec3 segmentColour;
in float coverage;
in vec2 uv;
out vec4 colour;
void main(){
    ivec2 pixel=ivec2(gl_FragCoord.xy);vec2 ndc=gl_FragCoord.xy/screenSize*2.-1.;
    float terrain=texelFetch(terrainDepth,pixel,0).r,source=texelFetch(sourceDepth,pixel,0).r,early=texelFetch(earlyDepth,pixel,0).r;
    if(terrain!=0.&&gl_FragCoord.z>terrain)discard;
    if((terrain==0.||source!=early)&&source!=1.){
        vec4 scene=inverseSource*vec4(ndc,source*depthToNdc.x+depthToNdc.y,1.);vec4 core=inverseTerrain*vec4(ndc,gl_FragCoord.z*depthToNdc.x+depthToNdc.y,1.);
        if(core.z/core.w<scene.z/scene.w)discard;
    }
    vec4 sampled=texture(beam,uv);if(sampled.a<.5)discard;colour=vec4(sampled.rgb*segmentColour,coverage);
}
