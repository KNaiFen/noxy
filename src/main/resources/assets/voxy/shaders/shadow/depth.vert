#version 460 core
#extension GL_ARB_gpu_shader_int64 : require
#define QUAD_DATA_USE_64_BIT
#define PATCHED_SHADER
#define QUAD_BUFFER_BINDING 1
#define SECTION_METADATA_BUFFER_BINDING 2
#define MODEL_BUFFER_BINDING 3
#define MODEL_COLOUR_BUFFER_BINDING 4
#import <voxy:lod/quad_format.glsl>
#import <voxy:lod/block_model.glsl>
#import <voxy:lod/section.glsl>
#import <voxy:lod/gl46/bindings.glsl>
#import <voxy:lod/quad_util.glsl>
#ifdef CURVATURE_WORLD
#import <voxy:lod/curvature.glsl>
#endif
out vec3 shadow_point;
flat out vec3 inward;
void main() {
    QuadData quad;
    setupQuad(quad, quadData[uint(gl_VertexID) / 4u], extractRawPos(sectionData[gl_BaseInstance]), false);
    uint corner = uint(gl_VertexID) & 3u;
    vec2 mask = vec2((corner >> 1) & 1u, corner & 1u) * quad.lodScale;
    shadow_point = quad.basePoint + swizzelDataAxis(quad.axis,
        vec3(quad.quadSizeAddin * mask, 0));
    uint face = extractFace(quadData[uint(gl_VertexID) / 4u]);
    inward = swizzelDataAxis(quad.axis, vec3(0, 0, (face & 1u) == 0u ? 0.01 : -0.01));
    #ifdef CURVATURE_WORLD
    gl_Position=MVP*vec4(curvatureBend(shadow_point-cameraSubPos)+cameraSubPos,1);
    #else
    gl_Position = MVP * vec4(shadow_point, 1);
    #endif
}
