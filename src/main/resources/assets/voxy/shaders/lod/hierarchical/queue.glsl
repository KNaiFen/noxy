#define SENTINAL_OUT_OF_BOUNDS uint(-1)
#ifndef MAX_QUEUE_SIZE
#define MAX_QUEUE_SIZE 200000u
#endif

layout(location = NODE_QUEUE_INDEX_BINDING) uniform uint queueIdx;

layout(binding = NODE_QUEUE_META_BINDING, std430) restrict buffer NodeQueueMeta {
    uvec4 nodeQueueMetadata[MAX_ITERATIONS];
};

layout(binding = NODE_QUEUE_SOURCE_BINDING, std430) restrict readonly buffer NodeQueueSource {
    uint[] nodeQueueSource;
};

layout(binding = NODE_QUEUE_SINK_BINDING, std430) restrict writeonly buffer NodeQueueSink {
    uint[] nodeQueueSink;
};

uint getCurrentNode() {
    if (min(nodeQueueMetadata[queueIdx].w, MAX_QUEUE_SIZE) <= gl_GlobalInvocationID.x) {
        return SENTINAL_OUT_OF_BOUNDS;
    }
    return nodeQueueSource[gl_GlobalInvocationID.x];
}


uint nodePushIndex = uint(-1);
bool pushNodesInit(uint nodeCount) {
    nodePushIndex = uint(-1);
    if (queueIdx >= MAX_ITERATIONS - 1u || nodeCount == 0u) {
        return false;
    }

    uint index = atomicAdd(nodeQueueMetadata[queueIdx+1].w, nodeCount);
    if (index >= MAX_QUEUE_SIZE) {
        return false;
    }
    #ifdef NOXY_COMPACT_TRAVERSAL
    uint clampedEnd = min(index + nodeCount, MAX_QUEUE_SIZE);
    uint inc = ((clampedEnd + LOCAL_SIZE - 1u) >> LOCAL_SIZE_BITS) - ((index + LOCAL_SIZE - 1u) >> LOCAL_SIZE_BITS);
    atomicAdd(nodeQueueMetadata[queueIdx+1].x, inc);
    #else
    uint inc = ((index + LOCAL_SIZE) >> LOCAL_SIZE_BITS) - (index >> LOCAL_SIZE_BITS);
    atomicAdd(nodeQueueMetadata[queueIdx+1].x, inc);
    atomicMin(nodeQueueMetadata[queueIdx+1].x, (MAX_QUEUE_SIZE + LOCAL_SIZE - 1u) >> LOCAL_SIZE_BITS);
    #endif
    nodePushIndex = index;
    return true;
}

void pushNode(uint nodeId) {
    if (nodePushIndex < MAX_QUEUE_SIZE) {
        nodeQueueSink[nodePushIndex++] = nodeId;
    }
}

#define SIMPLE_QUEUE(type, name, bindingIndex) layout(binding = bindingIndex, std430) restrict buffer name##Struct { \
    type name##Index; \
    type##[] name; \
};
