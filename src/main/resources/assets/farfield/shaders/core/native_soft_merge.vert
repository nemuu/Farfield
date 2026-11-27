#version 460

layout(std430, set = 0, binding = 1) readonly buffer SoftBoundsBuf {
    uint count;
    uint minY;
    uint maxY;
    uint spillOverflow;
} ff_softBounds;

layout(std140, set = 0, binding = 2) uniform Projection {
    mat4 ProjMat;
};

layout(push_constant) uniform MergeParams {
    uint softStride;
    uint screenW;
    uint screenH;
    uint flags;
} ffMergePc;

layout(location = 0) out vec4 vViewRay;
layout(location = 1) flat out vec4 vViewDepth;

void main() {
    if (ff_softBounds.count == 0u || ff_softBounds.minY > ff_softBounds.maxY || ffMergePc.screenH == 0u) {
        gl_Position = vec4(2.0, 2.0, 0.0, 1.0);
        vViewRay = vec4(0.0, 0.0, 0.0, 1.0);
        vViewDepth = vec4(0.0);
        return;
    }
    float y0 = float(ff_softBounds.minY) / float(ffMergePc.screenH) * 2.0 - 1.0;
    float y1 = float(min(ff_softBounds.maxY + 1u, ffMergePc.screenH)) / float(ffMergePc.screenH) * 2.0 - 1.0;
    const vec2 corners[6] = vec2[6](
        vec2(-1.0, y0), vec2(1.0, y0), vec2(1.0, y1),
        vec2(-1.0, y0), vec2(1.0, y1), vec2(-1.0, y1)
    );
    vec2 ndc = corners[gl_VertexIndex];
    gl_Position = vec4(ndc, 0.0, 1.0);
    mat4 invProj = inverse(ProjMat);
    vViewRay = invProj[0] * ndc.x + invProj[1] * ndc.y + invProj[3];
    vViewDepth = invProj[2];
}
