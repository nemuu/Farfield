#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:dynamictransforms.glsl>

uniform usamplerBuffer LodAo;

layout(location = 0) out vec3 vRelRay;
layout(location = 1) out float vRayW;
layout(location = 2) flat out vec4 vRelDepth;
layout(location = 3) flat out uvec4 vAoMeta;

void main() {
    vec2 uv = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    vec2 ndc = uv * 2.0 - 1.0;
    gl_Position = vec4(ndc, 0.0, 1.0);
    vAoMeta = uvec4(texelFetch(LodAo, 0).xy, texelFetch(LodAo, 1).xy);
    mat4 invProj = mat4(
        vec4(uintBitsToFloat(texelFetch(LodAo, 2).xy), uintBitsToFloat(texelFetch(LodAo, 3).xy)),
        vec4(uintBitsToFloat(texelFetch(LodAo, 4).xy), uintBitsToFloat(texelFetch(LodAo, 5).xy)),
        vec4(uintBitsToFloat(texelFetch(LodAo, 6).xy), uintBitsToFloat(texelFetch(LodAo, 7).xy)),
        vec4(uintBitsToFloat(texelFetch(LodAo, 8).xy), uintBitsToFloat(texelFetch(LodAo, 9).xy))
    );
    mat3 invMv = transpose(mat3(ModelViewMat));
    vec4 rayH = invProj[0] * ndc.x + invProj[1] * ndc.y + invProj[3];
    vRelRay = invMv * rayH.xyz;
    vRayW = rayH.w;
    vRelDepth = vec4(invMv * invProj[2].xyz, invProj[2].w);
}
