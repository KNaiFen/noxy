#version 460 core
#extension GL_ARB_gpu_shader_int64 : enable
#define VISIBILITY_ACCESS

#define SECTION_METADATA_BUFFER_BINDING 1
#define VISIBILITY_BUFFER_BINDING 2
#define INDIRECT_SECTION_LOOKUP_BINDING 3

#import <voxy:lod/section.glsl>
#import <voxy:lod/gl46/bindings.glsl>
#import <voxy:util/depthutils.glsl>
#ifdef CURVATURE_WORLD
#import <voxy:lod/curvature.glsl>
#endif

flat out uint id;
flat out uint value;


#ifdef TAA
vec2 getTAA();
#endif

void main() {
    uint sid = indirectLookup[gl_InstanceID];

    SectionMeta section = sectionData[sid];

    uint detail = extractDetail(section);
    ivec3 ipos = extractPosition(section);
    ivec3 aabbOffset = extractAABBOffset(section);
    ivec3 size = extractAABBSize(section);

    //Transform ipos with respect to the vertex corner
    ivec3 pos = (((ipos<<detail)-baseSectionPos)<<5);

    //TODO maybe make the size expansion 0.5 (or maybe get rid of it all together?)
    const float EXPANSION = 1.0f;


    vec3 offset = aabbOffset-EXPANSION;
    offset += vec3(gl_VertexID&1, (gl_VertexID>>2)&1, (gl_VertexID>>1)&1)*(size+2*EXPANSION);

    #ifdef CURVATURE_WORLD
    vec3 low=vec3(pos)+vec3(aabbOffset-EXPANSION)*float(1<<detail)-cameraSubPos;
    vec3 high=vec3(pos)+vec3(aabbOffset+size+EXPANSION)*float(1<<detail)-cameraSubPos;
    curvatureBounds(low,high);
    vec3 corner=mix(low,high,bvec3((gl_VertexID&1)!=0,((gl_VertexID>>2)&1)!=0,((gl_VertexID>>1)&1)!=0));
    gl_Position=MVP*vec4(corner+cameraSubPos,1);
    #else
    gl_Position = MVP * vec4(vec3(pos)+offset*(1<<detail),1);
    #endif

    //Bring closer to camera
    gl_Position.z += (CLOSER_SIGN*0.000001f) * gl_Position.w;

    #ifdef TAA
    gl_Position.xy += getTAA()*gl_Position.w;//Apply TAA if we have it
    #endif

    //Write to the section id, to track temporal over time (litterally just need a single bit, 1 fking bit, but no)
    id = sid;

    //Me when data race condition between visibilityData in the vert shader and frag shader
    uint previous = visibilityData[sid]&0x7fffffffu;
    bool wasVisibleLastFrame = previous==(frameId-1);
    value = (frameId&0x7fffffffu)|(uint(wasVisibleLastFrame)<<31);
    #ifdef CURVATURE_WORLD
    float nearLow=1e30,nearHigh=-1e30;
    for(int vertex=0;vertex<8;vertex++) {
        vec3 p=mix(low,high,bvec3((vertex&1)!=0,((vertex>>2)&1)!=0,((vertex>>1)&1)!=0));
        vec4 clip=MVP*vec4(p+cameraSubPos,1);
        #ifdef USE_REVERSE_Z
        float distance=clip.w-clip.z;
        #elif defined(USE_ZERO_ONE_DEPTH)
        float distance=clip.z;
        #else
        float distance=clip.z+clip.w;
        #endif
        nearLow=min(nearLow,distance);nearHigh=max(nearHigh,distance);
    }
    // Clipped box surfaces cannot conservatively occlusion-test a near-plane intersection.
    if(nearLow<=0.0&&nearHigh>=0.0)visibilityData[sid]=value;
    #endif
    // A box containing the camera has no conservative rasterized front surface.
    vec3 relativeCamera = cameraSubPos - vec3(pos);
    vec3 boxMin = vec3(aabbOffset - EXPANSION) * float(1 << detail);
    vec3 boxMax = vec3(aabbOffset + size + EXPANSION) * float(1 << detail);
    #ifdef CURVATURE_WORLD
    if(all(lessThanEqual(low,vec3(0)))&&all(greaterThanEqual(high,vec3(0)))) {
    #else
    if (all(greaterThanEqual(relativeCamera, boxMin)) && all(lessThanEqual(relativeCamera, boxMax))) {
    #endif
        visibilityData[sid] = value;
    }//Encode if it was visible last frame
}


//Undefine depth stuff
#import <voxy:util/depthutils.glsl>
