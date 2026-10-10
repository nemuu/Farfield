#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:projection.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:sample_lightmap.glsl>

layout(location = 0) in vec3 TileOffset;
layout(location = 1) in uvec2 MaskInfo;
layout(location = 2) in uint TransitionInfo;
uniform usamplerBuffer QuadRecords;
uniform usamplerBuffer MaterialFaces;
uniform sampler2D Lightmap;

layout(location = 0) out vec4 lodColor;
layout(location = 1) out float lodDistance;
layout(location = 2) out vec3 lodLocalPosition;
layout(location = 3) flat out uvec2 maskInfo;
layout(location = 4) out float lodCylindricalDistance;
layout(location = 5) flat out uvec3 materialInfo;
layout(location = 6) out vec2 detailCorner;
layout(location = 7) flat out uint lodTransition;
layout(location = 8) out vec3 lodVertexLight;
#include <farfield:corner_lighting.glsl>

const int TRIANGLE_CORNERS[6] = int[6](0, 1, 2, 0, 2, 3);
const vec2 CORNER_UV[4] = vec2[4](vec2(0,0), vec2(1,0), vec2(1,1), vec2(0,1));

vec3 normalPosition(uvec4 first, uvec4 second, int corner) {
    if (corner == 0) return vec3(first.x & 65535u, first.x >> 16u, first.y & 65535u) / 16.0;
    if (corner == 1) return vec3(first.y >> 16u, first.z & 65535u, first.z >> 16u) / 16.0;
    if (corner == 2) return vec3(first.w & 65535u, first.w >> 16u, second.x & 65535u) / 16.0;
    return vec3(second.x >> 16u, second.y & 65535u, second.y >> 16u) / 16.0;
}

vec3 precisePosition(uvec4 first, uvec4 second, int corner) {
    ivec3 base = ivec3(int(first.x << 16u) >> 16, int(first.x) >> 16, int(first.y << 16u) >> 16);
    uint packed = corner == 0 ? first.z : corner == 1 ? first.w : corner == 2 ? second.x : second.y;
    vec3 local = vec3(packed & 1023u, (packed >> 10u) & 1023u, (packed >> 20u) & 1023u) / 512.0 - 0.5;
    return vec3(base) + local;
}

vec3 rectanglePosition(uvec4 record, uint face, int corner) {
    vec3 base = vec3(record.x & 1023u, (record.x >> 10u) & 1023u, (record.x >> 20u) & 1023u);
    float u = float(((record.x >> 30u) | (record.y << 2u)) & 1023u);
    float v = float((record.y >> 8u) & 1023u);
    float scale = float(1u << ((record.y >> 18u) & 15u)) / 16.0;
    vec2 st = CORNER_UV[corner];
    vec3 offset;
    if (face == 0u) offset = vec3(0, st.y * u, st.x * v);
    else if (face == 1u) offset = vec3(0, st.y * u, (1.0 - st.x) * v);
    else if (face == 2u) offset = vec3(st.y * v, 0, (1.0 - st.x) * u);
    else if (face == 3u) offset = vec3(st.y * v, 0, st.x * u);
    else if (face == 4u) offset = vec3((1.0 - st.x) * u, st.y * v, 0);
    else offset = vec3(st.x * u, st.y * v, 0);
    return (base + offset) * scale;
}

void main() {
    // The instance carries the record stride; both encodings share the same page.
    bool rectangle = (MaskInfo.y & 0x80000000u) != 0u;
    bool detailAttributes = (MaskInfo.y & 0x40000000u) != 0u;
    int record = (gl_VertexIndex / 6) * (rectangle ? 1 : detailAttributes ? 4 : 2);
    uvec4 first = texelFetch(QuadRecords, record);
    uvec4 second = rectangle ? first : texelFetch(QuadRecords, record + 1);
    uint metadata = second.z;
    int corner = TRIANGLE_CORNERS[gl_VertexIndex % 6];
    vec3 position = rectangle ? rectanglePosition(first, (metadata >> 24u) & 7u, corner) : (metadata & (1u << 29u)) != 0u
        ? precisePosition(first, second, corner) : normalPosition(first, second, corner);
    if ((metadata & 65535u) != 0u && (metadata & (1u << 29u)) == 0u) {
        uvec4 model = texelFetch(MaterialFaces, int(metadata & 65535u) * 7 + 4);
        if ((model.z & 16383u) != 0u) {
            uint face = (metadata >> 24u) & 7u;
            float inward = uintBitsToFloat(model.w) * float(MaskInfo.y & 0x3fffffffu);
            position[int(face / 2u)] += (face & 1u) == 0u ? inward : -inward;
        }
    }
    vec3 relativePosition = position + TileOffset;
    vec4 viewPosition = ModelViewMat * vec4(relativePosition, 1.0);
    gl_Position = ProjMat * viewPosition;
    lodColor = vec4((second.w >> 16u) & 255u, (second.w >> 8u) & 255u,
        second.w & 255u, second.w >> 24u) / 255.0;
    lodDistance = length(viewPosition.xyz);
    lodLocalPosition = position;
    maskInfo = uvec2(MaskInfo.x, MaskInfo.y & 0x3fffffffu);
    lodCylindricalDistance = max(length(relativePosition.xz), abs(relativePosition.y));
    materialInfo = uvec3(metadata & 65535u, (metadata >> 24u) & 7u,
        ((metadata >> 16u) & 255u) | (((metadata >> 27u) & 3u) << 8u)
        | (((metadata >> 29u) & 1u) << 10u) | (((metadata >> 30u) & 1u) << 11u));
    detailCorner = CORNER_UV[corner];
    lodTransition = TransitionInfo;
    uint light = (metadata >> 16u) & 255u;
    if (detailAttributes) {
        uint color = texelFetch(QuadRecords, record + 2)[corner];
        lodColor = vec4((color >> 16u) & 255u, (color >> 8u) & 255u, color & 255u, color >> 24u) / 255.0;
        light = (texelFetch(QuadRecords, record + 3).x >> uint(corner * 8)) & 255u;
    }
    applyCornerLighting(light);
}
