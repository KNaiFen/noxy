#version 460 core
layout(location = 0) uniform int caster_pass;
layout(binding = 0, std140) uniform SceneUniform {
    mat4 MVP;
    ivec3 baseSectionPos;
    uint frameId;
    vec3 cameraSubPos;
};
layout(binding = 1, std140) uniform BuiltMaskUniform {
    ivec3 mask_origin;
    int mask_width;
    int mask_height;
    int mask_words;
    vec2 padding;
    float ordinary_radius;
};
layout(binding = 5, std430) readonly buffer BuiltMask { uint built_sections[]; };
in vec3 shadow_point;
flat in vec3 inward;
void main() {
    if (caster_pass == 0) return;
    vec3 relative = shadow_point - cameraSubPos;
    ivec3 cell = ivec3(floor((shadow_point + inward) / 16.0))
        + baseSectionPos * 2 - mask_origin;
    bool ordinary = false;
    if (dot(relative, relative) < ordinary_radius * ordinary_radius
        && all(greaterThanEqual(cell, ivec3(0)))
        && all(lessThan(cell, ivec3(mask_width, mask_height, mask_width)))) {
        int slot = (cell.x + cell.z * mask_width) * mask_words + (cell.y >> 5);
        ordinary = (built_sections[slot] & (1u << uint(cell.y & 31))) != 0u;
    }
    if ((caster_pass == 1 && ordinary) || (caster_pass == 2 && !ordinary)) discard;
}
