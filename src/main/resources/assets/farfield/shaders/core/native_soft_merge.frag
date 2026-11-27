#version 460
#extension GL_EXT_shader_explicit_arithmetic_types_int64 : require

layout(std430, set = 0, binding = 0) buffer SoftVisBuf {
    uint64_t pixels[];
} ff_softVis;

layout(std140, set = 0, binding = 3) uniform DynamicTransforms {
    mat4 ModelViewMat;
    mat4 TextureMat;
    vec4 ColorModulator;
    vec3 ModelOffset;
};

layout(std140, set = 0, binding = 4) uniform Fog {
    vec4 FogColor;
    float FogEnvironmentalStart;
    float FogEnvironmentalEnd;
    float FogRenderDistanceStart;
    float FogRenderDistanceEnd;
    float FogSkyEnd;
    float FogCloudsEnd;
};

layout(push_constant) uniform MergeParams {
    uint softStride;
    uint screenW;
    uint screenH;
    uint flags;
} ffMergePc;

layout(location = 0) in vec4 vViewRay;
layout(location = 1) flat in vec4 vViewDepth;

layout(depth_greater) out float gl_FragDepth;
layout(location = 0) out vec4 fragColor;

float linear_fog_value(float d, float s, float e) {
    if (d <= s) return 0.0;
    if (d >= e) return 1.0;
    return (d - s) / (e - s);
}

void main() {
    ivec2 pix = ivec2(gl_FragCoord.xy);
    uint idx = uint(pix.y) * ffMergePc.softStride + uint(pix.x);
    uint64_t key = ff_softVis.pixels[idx];
    if (key == 0ul) discard;
    if ((ffMergePc.flags & 1u) != 0u) {
        ff_softVis.pixels[idx] = 0ul;
    }

    float z = uintBitsToFloat(uint(key >> 32));
    gl_FragDepth = z;

    uint low = uint(key);
    vec3 rgb = vec3(float(low & 1023u), float((low >> 10u) & 1023u), float((low >> 20u) & 1023u)) * (1.0 / 1023.0);
    if ((low & (1u << 30u)) != 0u || FogColor.a <= 0.0001) {
        fragColor = vec4(rgb, 1.0);
        return;
    }

    float invW = 1.0 / (vViewRay.w + vViewDepth.w * z);
    vec3 viewPos = (vViewRay.xyz + vViewDepth.xyz * z) * invW;
    vec3 relPos = transpose(mat3(ModelViewMat)) * (viewPos - ModelViewMat[3].xyz);
    float sphDist = all(equal(ModelViewMat[3].xyz, vec3(0.0)))
            ? length(relPos)
            : length(viewPos);
    float cylDist = max(length(relPos.xz), abs(relPos.y));
    float fogValue = clamp(max(
        linear_fog_value(sphDist, FogEnvironmentalStart, FogEnvironmentalEnd),
        linear_fog_value(cylDist, FogRenderDistanceStart, FogRenderDistanceEnd)), 0.0, 1.0);
    fragColor = vec4(mix(rgb, FogColor.rgb, fogValue * FogColor.a), 1.0);
}
