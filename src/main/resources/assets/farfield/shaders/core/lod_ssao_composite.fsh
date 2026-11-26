#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>

uniform usamplerBuffer LodAo;
uniform sampler2D SceneDepth;
uniform sampler2D NativeDepth;

layout(location = 0) in vec3 vRelRay;
layout(location = 1) in float vRayW;
layout(location = 2) flat in vec4 vRelDepth;
layout(location = 3) flat in uvec4 vAoMeta;

layout(location = 0) out vec4 fragColor;

int tiledAoIndex(ivec2 q, int tilesX) {
    return 10 + (((q.y >> 3) * tilesX + (q.x >> 3)) << 6) + ((q.y & 7) << 3) + (q.x & 7);
}

void main() {
    uvec4 meta = vAoMeta;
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
    int tilesX = (size.x + 7) >> 3;
    float ao = 1.0;

    if (scale <= 1) {
        uvec2 value = texelFetch(LodAo, tiledAoIndex(pixel, tilesX)).xy;
        float depth = uintBitsToFloat(value.x);
        if (depth <= 0.0) discard;
        ao = float(value.y & 65535u) * (1.0 / 65535.0);
    } else {
        vec2 grid = (gl_FragCoord.xy - vec2(float(scale / 2) + 0.5)) / float(scale);
        ivec2 base = ivec2(floor(grid));
        vec2 blend = fract(grid);
        uvec2 cornerVals[4];
        float minCornerAo = 1.0;
        float maxCornerAo = 0.0;
        bool anyCornerValid = false;
        for (int i = 0; i < 4; i++) {
            ivec2 corner = ivec2(i & 1, i >> 1);
            ivec2 q = clamp(base + corner, ivec2(0), size - 1);
            uvec2 v = texelFetch(LodAo, tiledAoIndex(q, tilesX)).xy;
            cornerVals[i] = v;
            if (uintBitsToFloat(v.x) > 0.0) {
                anyCornerValid = true;
                float cAo = float(v.y & 65535u) * (1.0 / 65535.0);
                minCornerAo = min(minCornerAo, cAo);
                maxCornerAo = max(maxCornerAo, cAo);
            }
        }
        if (!anyCornerValid || minCornerAo >= 0.9985) discard;

        if (maxCornerAo - minCornerAo < 0.015) {
            float visibility = 0.0, weights = 0.0;
            float bestAo = 1.0, bestErr = 1.0;
            float depthTol = max(1e-12, centerDepth * 0.02);
            for (int i = 0; i < 4; i++) {
                uvec2 value = cornerVals[i];
                float depth = uintBitsToFloat(value.x);
                if (depth <= 0.0) continue;
                float sampleAo = float(value.y & 65535u) * (1.0 / 65535.0);
                float diff = abs(depth - centerDepth);
                float relErr = diff / max(1e-12, centerDepth);
                if (relErr < bestErr) {
                    bestErr = relErr;
                    bestAo = sampleAo;
                }
                if (diff > depthTol) continue;
                ivec2 corner = ivec2(i & 1, i >> 1);
                vec2 w = mix(1.0 - blend, blend, vec2(corner));
                float weight = w.x * w.y;
                visibility += sampleAo * weight;
                weights += weight;
            }
            if (weights > 1e-6) ao = visibility / weights;
            else if (bestErr < 0.02) ao = bestAo;
            else discard;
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

            float visibility = 0.0, weights = 0.0;
            float bestAo = 1.0, bestErr = 1.0;
            for (int i = 0; i < 4; i++) {
                ivec2 corner = ivec2(i & 1, i >> 1);
                ivec2 q = clamp(base + corner, ivec2(0), size - 1);
                uvec2 value = cornerVals[i];
                float depth = uintBitsToFloat(value.x);
                if (depth <= 0.0) continue;
                float sampleAo = float(value.y & 65535u) * (1.0 / 65535.0);
                vec2 center = vec2(q * scale + scale / 2) + 0.5 - vec2((value.y >> 16u) & 255u, value.y >> 24u);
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
    }

    if (ao >= 0.9985) discard;
    if (FogColor.a <= 0.0001) { fragColor = vec4(0.0, 0.0, 0.0, 1.0 - ao); return; }

    float invW = 1.0 / (vRayW + vRelDepth.w * centerDepth);
    vec3 relPos = (vRelRay + vRelDepth.xyz * centerDepth) * invW;
    float xz2 = dot(relPos.xz, relPos.xz);
    float sphericalDist = sqrt(xz2 + relPos.y * relPos.y);
    float cylindricalDist = max(sqrt(xz2), abs(relPos.y));
    float fogFactor = clamp(total_fog_value(
        sphericalDist, cylindricalDist,
        FogEnvironmentalStart, FogEnvironmentalEnd,
        FogRenderDistanceStart, FogRenderDistanceEnd), 0.0, 1.0);
    float f = fogFactor * FogColor.a;
    if (f >= 0.9999) discard;

    fragColor = vec4(FogColor.rgb * f, 1.0 - ao);
}
