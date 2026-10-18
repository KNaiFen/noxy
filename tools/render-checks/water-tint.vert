#version 460 core
layout(std430,binding=0) readonly buffer Colours { uvec4 colours[]; };
// x: colour uvec4 base, y: original quad start, z: screen tile start.
layout(std430,binding=1) readonly buffer Sections { uvec4 sections[]; };
layout(location=0) smooth out vec3 tint;
layout(location=1) flat out uint valid;
void main() {
    uvec4 section=sections[gl_BaseInstance];
    uint quad=uint(gl_VertexID)>>2;
    uint localQuad=quad-section.y;
    uint corner=uint(gl_VertexID)&3u;
    uvec4 data=colours[section.x+localQuad];
    // Production corners are binary (x=bit1,y=bit0), while this tile uses perimeter order.
    uint productionCorner=uint[](0u,2u,3u,1u)[corner];
    vec4 rgba=unpackUnorm4x8(data[productionCorner]);
    tint=rgba.rgb;
    valid=(data.x>>24)&(data.y>>24)&(data.z>>24)&(data.w>>24);
    vec2 p=vec2[](vec2(0,0),vec2(1,0),vec2(1,1),vec2(0,1))[corner];
    float tile=float(section.z+localQuad);
    gl_Position=vec4((tile+p.x)/4.0*2.0-1.0,p.y*2.0-1.0,0,1);
}
