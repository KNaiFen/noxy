#version 450 core
layout(location=0) uniform mat4 mvp;
layout(location=13) uniform vec2 animation;
layout(location=14) uniform vec2 heights;
out vec2 uv;
void main(){
    const int corners[6]=int[6](0,1,2,2,1,3);
    int side=gl_VertexID/6,corner=corners[gl_VertexID%6];
    float angle=-animation.x+float(side+(corner&1))*1.57079632679;
    vec3 position=vec3(cos(angle)*.2,mix(heights.x,heights.y,float(corner>>1)),sin(angle)*.2);
    uv=vec2(float(corner&1),(position.y-heights.x)*2.5+animation.y);
    gl_Position=mvp*vec4(position,1);
}
