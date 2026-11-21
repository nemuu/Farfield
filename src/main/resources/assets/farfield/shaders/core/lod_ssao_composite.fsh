#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:dynamictransforms.glsl>
#include <minecraft:fog.glsl>

uniform usamplerBuffer LodAo;
uniform sampler2D SceneDepth;
uniform sampler2D NativeDepth;

layout(location = 0) out vec4 fragColor;

void main() {
    uvec4 meta = texelFetch(LodAo, 0);
    if (meta.z == 0u) discard;

    ivec2 pixel = ivec2(gl_FragCoord.xy);
    ivec2 depthSize = textureSize(SceneDepth, 0);
    if (any(greaterThanEqual(pixel, depthSize))) discard;

    float centerDepth = texelFetch(SceneDepth, pixel, 0).r;
    if (centerDepth <= 0.0) discard;

    float nativeDepth = texelFetch(NativeDepth, pixel, 0).r;
    if (centerDepth <= nativeDepth) discard;

    int scale = int(meta.w);
    ivec2 size = ivec2(meta.xy);
    float ao = 1.0;

    if (scale <= 1) {
        uvec4 value = texelFetch(LodAo, 5 + pixel.y * size.x + pixel.x);
        float depth = uintBitsToFloat(value.y);
        if (depth <= 0.0) discard;
        ao = clamp(uintBitsToFloat(value.x), 0.0, 1.0);
    } else {
        float leftD = pixel.x > 0 ? texelFetch(SceneDepth, pixel + ivec2(-1, 0), 0).r : 0.0;
        float rightD = pixel.x + 1 < depthSize.x ? texelFetch(SceneDepth, pixel + ivec2(1, 0), 0).r : 0.0;
        float upD = pixel.y > 0 ? texelFetch(SceneDepth, pixel + ivec2(0, -1), 0).r : 0.0;
        float downD = pixel.y + 1 < depthSize.y ? texelFetch(SceneDepth, pixel + ivec2(0, 1), 0).r : 0.0;
        float gxL = leftD > 0.0 ? centerDepth - leftD : 1e30;
        float gxR = rightD > 0.0 ? rightD - centerDepth : 1e30;
        float gx = abs(gxL) < abs(gxR) ? gxL : gxR;
        if (abs(gx) > 1e20) gx = 0.0;
        float gyU = upD > 0.0 ? centerDepth - upD : 1e30;
        float gyD = downD > 0.0 ? downD - centerDepth : 1e30;
        float gy = abs(gyU) < abs(gyD) ? gyU : gyD;
        if (abs(gy) > 1e20) gy = 0.0;
        vec2 gradient = vec2(gx, gy);

        vec2 grid = (gl_FragCoord.xy - vec2(float(scale / 2) + 0.5)) / float(scale);
        ivec2 base = ivec2(floor(grid));
        vec2 blend = fract(grid);
        float visibility = 0.0, weights = 0.0;
        float bestAo = 1.0, bestErr = 1.0;
        for (int i = 0; i < 4; i++) {
            ivec2 corner = ivec2(i & 1, i >> 1);
            ivec2 q = clamp(base + corner, ivec2(0), size - 1);
            uvec4 value = texelFetch(LodAo, 5 + q.y * size.x + q.x);
            float depth = uintBitsToFloat(value.y);
            if (depth <= 0.0) continue;
            float sampleAo = clamp(uintBitsToFloat(value.x), 0.0, 1.0);
            vec2 center = vec2(q * scale + scale / 2) + 0.5 - vec2(value.w & 65535u, value.w >> 16u);
            float expected = centerDepth + dot(gradient, center - gl_FragCoord.xy);
            float tolerance = max(1e-12, abs(expected) * 1e-4);
            float relErr = abs(depth - centerDepth) / max(1e-12, centerDepth);
            if (relErr < bestErr) {
                bestErr = relErr;
                bestAo = sampleAo;
            }
            if (expected <= 0.0 || abs(depth - expected) > tolerance) continue;
            vec2 w = mix(1.0 - blend, blend, vec2(corner));
            float weight = w.x * w.y;
            visibility += sampleAo * weight;
            weights += weight;
        }
        if (weights > 1e-6) ao = visibility / weights;
        else if (bestErr < 0.02) ao = bestAo;
        else discard;
    }

    if (ao >= 0.9999) discard;

    mat4 invProj = mat4(
        uintBitsToFloat(texelFetch(LodAo, 1)),
        uintBitsToFloat(texelFetch(LodAo, 2)),
        uintBitsToFloat(texelFetch(LodAo, 3)),
        uintBitsToFloat(texelFetch(LodAo, 4))
    );
    vec2 uv = gl_FragCoord.xy / vec2(depthSize);
    vec4 viewH = invProj * vec4(uv * 2.0 - 1.0, centerDepth, 1.0);
    vec3 viewPos = viewH.xyz / viewH.w;
    float sphericalDist = length(viewPos);
    vec3 relPos = transpose(mat3(ModelViewMat)) * viewPos;
    float cylindricalDist = max(length(relPos.xz), abs(relPos.y));
    float fogFactor = clamp(total_fog_value(
        sphericalDist, cylindricalDist,
        FogEnvironmentalStart, FogEnvironmentalEnd,
        FogRenderDistanceStart, FogRenderDistanceEnd), 0.0, 1.0);
    float f = fogFactor * FogColor.a;
    if (f >= 0.9999) discard;

    fragColor = vec4(FogColor.rgb * f, 1.0 - ao);
}
