#version 450 core
layout(location=0) uniform mat4 mvp;
layout(location=13) uniform vec2 animation;
layout(location=14) uniform uint segmentBase;
layout(location=12) uniform vec2 screenSize;
struct Segment {vec4 heights;vec4 colour;};
layout(binding=8,std430) readonly buffer Descriptions {Segment segments[];};
out vec2 uv;
flat out vec3 segmentColour;
out vec3 beamNormal;
flat out vec2 beamJitter;
out float coverage;
vec2 objectTaaShift();
#ifndef OBJECT_TAA
vec2 objectTaaShift(){return vec2(0);}
#endif
#ifdef BEACON_CURVATURE
layout(location=17) uniform vec3 beamOrigin;
#import <voxy:lod/curvature.glsl>
#endif
vec4 beamClip(vec3 position){
#ifdef BEACON_CURVATURE
    position.y-=curvatureDrop(length(position.xz+beamOrigin.xz));
#endif
    return mvp*vec4(position,1);
}
void main(){
    Segment segment=segments[segmentBase+uint(gl_InstanceID)];vec2 heights=segment.heights.xy;segmentColour=segment.colour.rgb;
    const int corners[6]=int[6](0,1,2,2,1,3);
    int side=gl_VertexID/6,corner=corners[gl_VertexID%6];
    float angle=-animation.x+float(side+(corner&1))*1.57079632679;
    vec3 position=vec3(cos(angle)*.2,mix(heights.x,heights.y,float(corner>>1)),sin(angle)*.2);
    uv=vec2(float(corner&1),(position.y-heights.x)*2.5+animation.y);
    gl_Position=beamClip(position);
    vec4 axis=beamClip(vec3(0,position.y,0));
    bool allInFront = axis.w > 0.0 && gl_Position.w > 0.0;
    float left=1e30,right=-1e30;
    for(int i=0;i<4;i++){
        float a=-animation.x+float(i)*1.57079632679;
        vec4 clip=beamClip(vec3(cos(a)*.2,position.y,sin(a)*.2));
        if (!(clip.w > 0.0)) {
            allInFront = false;
            break;
        }
        float x=clip.x/clip.w;left=min(left,x);right=max(right,x);
    }
    coverage = 1.0;
    if (allInFront) {
        float width = (right-left)*screenSize.x*.5;
        coverage = clamp(width, 0.0, 1.0);
        if (width > 1e-6 && width < 1.0) {
            float center=(left+right)*.5;
            gl_Position.x=(center+(gl_Position.x/gl_Position.w-center)/width)*gl_Position.w;
        }
    }
    beamNormal=vec3(cos(-animation.x+(float(side)+.5)*1.57079632679),0,sin(-animation.x+(float(side)+.5)*1.57079632679));
    beamJitter=objectTaaShift();gl_Position.xy+=beamJitter*gl_Position.w;
}
