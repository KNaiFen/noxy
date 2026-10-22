#ifndef NOXY_CURVATURE
#define NOXY_CURVATURE
#ifndef CURVATURE_PARAMETER_LOCATION
#define CURVATURE_PARAMETER_LOCATION 20
#endif
layout(location=CURVATURE_PARAMETER_LOCATION) uniform vec4 curvatureParameters; // d0, 1/(2R), enabled, reserved
float curvatureDrop(float radius) {
    float distance=max(radius-curvatureParameters.x,0.0);
    return distance*distance*curvatureParameters.y*curvatureParameters.z;
}
vec3 curvatureBend(vec3 point) {
    point.y-=curvatureDrop(length(point.xz));
    return point;
}
// Camera height above a horizontal surface's tangent plane after the y shear.
// F(p).y+gradient(drop).xz dot p.xz = originalY-tangentHeight(radius).
float curvatureTangentHeight(float radius) {
    if(radius<=curvatureParameters.x)return 0.0;
    return (curvatureParameters.x*curvatureParameters.x-radius*radius)*curvatureParameters.y*curvatureParameters.z;
}
// Input/output are camera-relative; the radial extremum may lie inside a box edge.
void curvatureBounds(inout vec3 low,inout vec3 high) {
    vec2 closest=max(low.xz,vec2(0))+min(high.xz,vec2(0));
    vec2 farthest=max(abs(low.xz),abs(high.xz));
    low.y-=curvatureDrop(length(farthest));
    high.y-=curvatureDrop(length(closest));
}
#endif
