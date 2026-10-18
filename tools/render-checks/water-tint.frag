#version 460 core
layout(location=0) smooth in vec3 tint;
layout(location=1) flat in uint valid;
layout(location=0) out vec4 colour;
void main() {
    colour=vec4(valid==255u?tint:vec3(0.2,0.4,0.6),0.35);
}
