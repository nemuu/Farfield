// Self-contained compact perprimitiveEXT fragment library for MakeUp distant terrain mesh-only pipelines.
// Matches the Mesh Shader outputs emitted by lod_pack_mesh.glsl under both LOD_EARLY_Z_SOLID and DISCARD modes,
// plus Visibility Buffer raster payload write and Resolve material shading helpers.

#if defined(LOD_EARLY_Z_SOLID) && defined(FF_VISIBILITY_BUFFER) && !defined(FF_VIS_RESOLVE_LIB)

layout(early_fragment_tests) in;
layout(location = 0) in vec4 ff_vtxVis;
#ifdef FF_INDEXED_VIS_PASS
layout(location = 1) flat in uvec2 ff_primVis;
#else
perprimitiveEXT layout(location = 1) flat in uvec2 ff_primVis;
#endif
layout(location = 0) out uvec4 ff_visOut;

void ff_writeVisibilityPayload() {
    vec2 fUv = fract(ff_vtxVis.xy);
    uint qU = clamp(uint(fUv.x * 65536.0), 0u, 65535u);
    uint qV = clamp(uint(fUv.y * 65536.0), 0u, 65535u);
    uint qBlk = clamp(uint(ff_vtxVis.z * 255.0 + 0.5), 0u, 255u);
    uint qSky = clamp(uint(ff_vtxVis.w * 255.0 + 0.5), 0u, 255u);
    ff_visOut = uvec4(
        ff_primVis.x,
        ff_primVis.y | (qSky << 24u),
        qBlk,
        qU | (qV << 16u)
    );
}

#else

layout(set = 0, binding = BIND_SectionReadiness) uniform usamplerBuffer SectionReadiness;

#ifdef BIND_LodCamera
layout(std140, set = 0, binding = BIND_LodCamera) uniform LodCamera {
    uvec4 LodCameraBits;
    uvec4 LodCameraOptions;
};
uvec4 lodCameraBits() { return LodCameraBits; }
uvec4 lodCameraOptions() { return LodCameraOptions; }
#else
uvec4 lodCameraBits() { return texelFetch(SectionReadiness, 0); }
uvec4 lodCameraOptions() { return texelFetch(SectionReadiness, 1); }
#endif

layout(set = 0, binding = BIND_MaterialFaces) uniform usamplerBuffer MaterialFaces;
layout(set = 0, binding = BIND_ExtraLayers) uniform usamplerBuffer ExtraLayers;
layout(set = 0, binding = BIND_BlockAtlas) uniform sampler2D BlockAtlas;
layout(set = 0, binding = BIND_ModelBakeAtlas) uniform sampler2D ModelBakeAtlas;

const vec3 FF_FACE_NORMALS[6] = vec3[6](
    vec3(-1, 0, 0), vec3(1, 0, 0),
    vec3(0, -1, 0), vec3(0, 1, 0),
    vec3(0, 0, -1), vec3(0, 0, 1)
);
const float FF_ALBEDO_SHADE[6] = float[6](0.6, 0.6, 0.5, 1.0, 0.8, 0.8);
const float FF_MIP4_THRESH[4] = float[](0.0, 0.0625, 0.25, 1.0);

vec4 ff_unpackAbgr(uint c) {
    return vec4(float(c & 255u), float((c >> 8u) & 255u), float((c >> 16u) & 255u), float(c >> 24u)) * (1.0 / 255.0);
}

vec3 ff_unpackAbgrRgb(uint c) {
    return vec3(float(c & 255u), float((c >> 8u) & 255u), float((c >> 16u) & 255u)) * (1.0 / 255.0);
}

float ff_cutoutMipAlpha(float mipAlpha, float dot2, int matBase) {
    float boost = uintBitsToFloat(texelFetch(MaterialFaces, matBase + 6).w);
    if (boost < 1.0) {
        boost = mix(2.2, 2.8, clamp((dot2 - 0.0625) * (1.0 / 0.1875), 0.0, 1.0));
    }
    return min(1.0, mipAlpha * boost);
}

vec2 ff_faceCoordinates(uint face, vec3 p) {
    if (face == 0u) return p.zy;
    if (face == 1u) return vec2(-p.z, p.y);
    if (face == 2u) return vec2(-p.z, p.x);
    if (face == 3u) return p.zx;
    if (face == 4u) return vec2(-p.x, p.y);
    return p.xy;
}

#if !defined(FF_VIS_RESOLVE_LIB) && !defined(FF_CUTOUT_VIS_PASS)
#ifdef LOD_EARLY_Z_SOLID
layout(early_fragment_tests) in;
layout(location = 0) in vec4 ff_vtxRelFog;
layout(location = 1) in vec4 ff_vtxUvLight;
perprimitiveEXT layout(location = 2) flat in uvec4 ff_primSolid;
#else
layout(location = 0) in vec4 ff_vtxRelFog;
layout(location = 1) in vec4 lodColor;
layout(location = 2) in vec4 ff_vtxLocalSky;
layout(location = 3) in vec4 ff_vtxDetailCandle;
perprimitiveEXT layout(location = 4) flat in uvec4 ff_primDisc0;
perprimitiveEXT layout(location = 5) flat in uvec4 ff_primDisc1;
perprimitiveEXT layout(location = 6) flat in uvec2 ff_primDisc2;
#endif
#endif

vec4 ff_sampleNearest(sampler2D source, vec2 uv, vec2 pixelSize, vec2 du, vec2 dv, vec2 texelScreenSize) {
    vec2 uvTexelCoords = uv / pixelSize;
    vec2 texelCenter = round(uvTexelCoords) - 0.5;
    vec2 texelOffset = uvTexelCoords - texelCenter;
    texelOffset = (texelOffset - 0.5) * pixelSize / texelScreenSize + 0.5;
    texelOffset = clamp(texelOffset, 0.0, 1.0);
    uv = (texelCenter + texelOffset) * pixelSize;
    return textureGrad(source, uv, du, dv);
}

vec4 ff_explicitTint(uint argb) {
    return vec4(
        float((argb >> 16u) & 255u),
        float((argb >> 8u) & 255u),
        float(argb & 255u),
        float((argb >> 24u) & 255u)
    ) / 255.0;
}

vec4 ff_sampleLayerData(vec4 first, vec4 second, vec2 coordinates, vec2 dx, vec2 dy, bool detail) {
    vec2 uv00 = first.xy, uv10 = first.zw, uv11 = second.xy, uv01 = second.zw;
    vec2 uv, alongS, alongT;
    if (detail) {
        if (coordinates.x >= coordinates.y) {
            alongS = uv10 - uv00;
            alongT = uv11 - uv10;
        } else {
            alongS = uv11 - uv01;
            alongT = uv01 - uv00;
        }
        uv = uv00 + alongS * coordinates.x + alongT * coordinates.y;
    } else {
        vec2 repeated = fract(coordinates);
        uv = mix(mix(uv00, uv10, repeated.x), mix(uv01, uv11, repeated.x), repeated.y);
        alongS = mix(uv10 - uv00, uv11 - uv01, repeated.y);
        alongT = mix(uv01 - uv00, uv11 - uv10, repeated.x);
    }
    vec2 du = alongS * dx.x + alongT * dx.y, dv = alongS * dy.x + alongT * dy.y;
    vec2 pixelSize = 1.0 / vec2(textureSize(BlockAtlas, 0));
    float minPixel = min(pixelSize.x, pixelSize.y);
    vec2 screenSize = max(sqrt(du * du + dv * dv), vec2(1e-12));
    float blend = smoothstep(minPixel, 2.0 * minPixel, max(screenSize.x, screenSize.y));
    if ((lodCameraOptions().w & 1u) == 0u || blend <= 0.0) {
        return ff_sampleNearest(BlockAtlas, uv, pixelSize, du, dv, screenSize);
    }
    float mip = max(0.0, log2(sqrt(length(du) * length(dv)) / minPixel));
    float mipFract = fract(mip);
    float maxMip = max(0.0, float(textureQueryLevels(BlockAtlas) - 1));
    float lowMip = min(floor(mip), maxMip);
    bool singleMip = lowMip >= maxMip || mipFract <= 1.0e-4;
    // Distant mip >= 2.0 already integrates >= 4x4 atlas texels per screen pixel; collapse 4-8 tap RGSS to 1-2 taps unless debug bit 16 forces full RGSS.
    if (lowMip >= 2.0 && ((lodCameraOptions().w >> 24u) & 16u) == 0u) {
        if (singleMip || (lowMip >= 3.0 && mipFract <= 0.0625)) {
            return textureLod(BlockAtlas, uv, lowMip);
        }
        return mix(
            textureLod(BlockAtlas, uv, lowMip),
            textureLod(BlockAtlas, uv, lowMip + 1.0),
            mipFract
        );
    }
    vec2 offsets[4] = vec2[](vec2(0.125, 0.375), vec2(-0.125, -0.375), vec2(0.375, -0.125), vec2(-0.375, 0.125));
    vec4 rgss;
    if (singleMip) {
        vec4 low = vec4(0);
        for (int i = 0; i < 4; i++) {
            low += textureLod(BlockAtlas, uv + offsets[i] * pixelSize, lowMip);
        }
        rgss = low * 0.25;
    } else {
        vec4 low = vec4(0), high = vec4(0);
        for (int i = 0; i < 4; i++) {
            vec2 sampleUv = uv + offsets[i] * pixelSize;
            low += textureLod(BlockAtlas, sampleUv, lowMip);
            high += textureLod(BlockAtlas, sampleUv, lowMip + 1.0);
        }
        rgss = mix(low, high, mipFract) * 0.25;
    }
    if (blend >= 1.0) return rgss;
    return mix(ff_sampleNearest(BlockAtlas, uv, pixelSize, du, dv, screenSize), rgss, blend);
}

vec4 ff_sampleLayer(int base, vec2 coordinates, vec2 dx, vec2 dy, bool detail) {
    return ff_sampleLayerData(
        uintBitsToFloat(texelFetch(MaterialFaces, base)),
        uintBitsToFloat(texelFetch(MaterialFaces, base + 1)),
        coordinates, dx, dy, detail);
}

vec4 ff_sampleExtraLayer(int base, vec2 coordinates, vec2 dx, vec2 dy, bool detail) {
    return ff_sampleLayerData(
        uintBitsToFloat(texelFetch(ExtraLayers, base)),
        uintBitsToFloat(texelFetch(ExtraLayers, base + 1)),
        coordinates, dx, dy, detail);
}

#if defined(FF_CUTOUT_VIS_PASS) && defined(FF_VISIBILITY_BUFFER) && !defined(FF_VIS_RESOLVE_LIB)

layout(location = 0) in vec4 ff_vtxVis;
#ifdef FF_INDEXED_VIS_PASS
layout(location = 1) flat in uvec2 ff_primVis;
#else
perprimitiveEXT layout(location = 1) flat in uvec2 ff_primVis;
#endif
layout(location = 0) out uvec4 ff_visOut;

bool ff_cutoutAlphaTestPasses(uint matId, uint layer, float baseAlpha, vec2 coordinates, vec2 dx, vec2 dy) {
    float alphaCutoff = layer == 1u ? 0.5 : 0.01;
    if (matId == 0u) {
        return baseAlpha >= alphaCutoff;
    }
    int base = int(matId) * 7;
    uvec4 metadata = texelFetch(MaterialFaces, base + 4);
    uint fragDbg = lodCameraOptions().w >> 24u;
    if ((metadata.x & (16u | 4194304u | 16777216u | 1024u)) == (16u | 4194304u | 16777216u)
            && (fragDbg & 96u) == 0u) {
        return baseAlpha >= alphaCutoff;
    }
    if ((metadata.x & (16u | 8388608u | 16777216u | 1024u)) == (16u | 8388608u | 16777216u)
            && (fragDbg & 96u) == 0u) {
        float dot2 = max(dot(dx, dx), dot(dy, dy));
        float alpha;
        if ((metadata.x & 536870912u) != 0u && dot2 >= min(FF_MIP4_THRESH[metadata.z >> 30u], 0.5)) {
            alpha = ff_cutoutMipAlpha(ff_unpackAbgr(metadata.w).a, dot2, base);
        } else {
            uint slot = (metadata.z & 16383u) - 1u;
            vec2 origin = vec2((slot & 63u) * 32u, (slot >> 6u) * 16u);
            vec2 pixel = clamp(fract(coordinates) * 16.0, vec2(0.5), vec2(15.5));
            vec2 tintUv = (origin + vec2(16.0, 0.0) + pixel) * (1.0 / 2048.0);
            if (dot2 < 0.0625) {
                alpha = textureLod(ModelBakeAtlas, tintUv, 0.0).a;
            } else {
                vec2 ddx = dx * (1.0 / 128.0), ddy = dy * (1.0 / 128.0);
                alpha = ff_cutoutMipAlpha(textureGrad(ModelBakeAtlas, tintUv, ddx, ddy).a, dot2, base);
            }
        }
        return (alpha * baseAlpha) >= alphaCutoff;
    }
    if ((metadata.x & 1024u) != 0u && (fragDbg & 128u) == 0u) {
        vec2 scale = 1.0 / vec2(float(1u << ((metadata.x >> 11u) & 31u)), float(1u << ((metadata.x >> 16u) & 31u)));
        vec2 low = vec2(float(metadata.z & 65535u), float(metadata.z >> 16u)) * scale;
        vec2 high = vec2(float(metadata.w & 65535u), float(metadata.w >> 16u)) * scale;
        float alpha = ff_sampleLayerData(vec4(low, high.x, low.y), vec4(high, low.x, high.y), coordinates, dx, dy, false).a * baseAlpha;
        if (layer == 1u && alpha < 0.5) return false;
        return layer == 0u || alpha >= 0.01;
    }
    uint baked = metadata.z & 16383u;
    bool bakedColor = baked != 0u && (metadata.x & 16u) != 0u;
    if (baked != 0u && (fragDbg & 32u) != 0u) {
        return true;
    }
    if (baked != 0u) {
        if ((metadata.x & 64u) != 0u) return false;
        vec2 repeated = fract(coordinates);
        vec2 minimum = vec2((metadata.z >> 14u) & 15u, (metadata.z >> 18u) & 15u) * (1.0 / 16.0);
        vec2 maximum = (vec2((metadata.z >> 22u) & 15u, (metadata.z >> 26u) & 15u) + 1.0) * (1.0 / 16.0);
        if (any(lessThan(repeated, minimum)) || any(greaterThan(repeated, maximum))) return false;
        uint slot = baked - 1u;
        vec2 origin = vec2((slot & 63u) * 32u, (slot >> 6u) * 16u);
        vec2 pixel = clamp(repeated * 16.0, vec2(0.5), vec2(15.5));
        float dot2 = max(dot(dx, dx), dot(dy, dy));
        float projectedAlpha;
        if ((metadata.x & 4194304u) != 0u && (fragDbg & 64u) == 0u) {
            projectedAlpha = 1.0;
        } else if (bakedColor && (fragDbg & 96u) == 0u && (metadata.x & 536870912u) != 0u
                && dot2 >= min(FF_MIP4_THRESH[metadata.z >> 30u], 0.5)) {
            projectedAlpha = ff_cutoutMipAlpha(ff_unpackAbgr(metadata.w).a, dot2, base);
        } else {
            bool useTintAlpha = bakedColor && (metadata.x & 8388608u) != 0u && (fragDbg & 96u) == 0u;
            vec2 alphaUv = (origin + (useTintAlpha ? vec2(16.0, 0.0) : vec2(0.0)) + pixel) * (1.0 / 2048.0);
            if (dot2 < 0.0625) {
                projectedAlpha = textureLod(ModelBakeAtlas, alphaUv, 0.0).a;
            } else {
                projectedAlpha = ff_cutoutMipAlpha(
                        textureGrad(ModelBakeAtlas, alphaUv, dx * (1.0 / 128.0), dy * (1.0 / 128.0)).a, dot2, base);
            }
        }
        if (projectedAlpha * baseAlpha < alphaCutoff) return false;
        if (bakedColor) {
            float alpha = projectedAlpha * baseAlpha;
            if (layer == 1u && alpha < 0.5) return false;
            return layer == 0u || alpha >= 0.01;
        }
    }
    vec4 color = ff_sampleLayer(base, coordinates, dx, dy, false);
    if ((metadata.x & 1u) != 0u && (metadata.x & 128u) != 0u) {
        color.a *= ff_explicitTint(texelFetch(MaterialFaces, base + 5).x).a;
    }
    if ((metadata.x & 2u) != 0u) {
        float ovA = ff_sampleLayer(base + 2, coordinates, dx, dy, false).a;
        if ((metadata.x & 4u) != 0u && (metadata.x & 128u) != 0u) {
            ovA *= ff_explicitTint(texelFetch(MaterialFaces, base + 5).y).a;
        }
        color.a = ovA + color.a * (1.0 - ovA);
    }
    if ((metadata.x & 134217728u) != 0u) {
        uvec4 extras = texelFetch(MaterialFaces, base + 6);
        for (uint index = 0u; index < extras.y; index++) {
            int extraBase = int(extras.x + index * 3u);
            float exA = ff_sampleExtraLayer(extraBase, coordinates, dx, dy, false).a;
            uvec4 extraMeta = texelFetch(ExtraLayers, extraBase + 2);
            if (extraMeta.y != 0u && (metadata.x & 128u) != 0u) {
                exA *= ff_explicitTint(extraMeta.x).a;
            }
            color.a = exA + color.a * (1.0 - exA);
        }
    }
    float alpha = color.a * baseAlpha;
    if (layer == 1u && alpha < 0.5) return false;
    return layer == 0u || alpha >= 0.01;
}

void ff_writeVisibilityPayload() {
    vec2 uv = ff_vtxVis.xy;
    vec2 dx = dFdx(uv);
    vec2 dy = dFdy(uv);
    uint matId = ff_primVis.y & 0xffffu;
    uint layer = (ff_primVis.y >> 18u) & 3u;
    float baseAlpha = float(((ff_primVis.y >> 20u) & 15u) * 17u) * (1.0 / 255.0);
    if (!ff_cutoutAlphaTestPasses(matId, layer, baseAlpha, uv, dx, dy)) discard;
    vec2 fUv = fract(uv);
    uint qU = clamp(uint(fUv.x * 65536.0), 0u, 65535u);
    uint qV = clamp(uint(fUv.y * 65536.0), 0u, 65535u);
    uint qBlk = clamp(uint(ff_vtxVis.z * 255.0 + 0.5), 0u, 255u);
    uint qSky = clamp(uint(ff_vtxVis.w * 255.0 + 0.5), 0u, 255u);
    ff_visOut = uvec4(
        ff_primVis.x,
        (ff_primVis.y & 0x00ffffffu) | (qSky << 24u),
        qBlk,
        qU | (qV << 16u)
    );
}

#elif defined(LOD_EARLY_Z_SOLID)

vec3 ff_solidSurfaceAlbedo(vec3 baseRgb, uint matId, vec2 coordinates, vec2 dx, vec2 dy, out float shade) {
    vec3 rgb = baseRgb;
    shade = 1.0;
    if (matId != 0u) {
        int base = int(matId) * 7;
        uvec4 metadata = texelFetch(MaterialFaces, base + 4);
        uint fragDbg = lodCameraOptions().w >> 24u;
        if ((metadata.x & 1024u) != 0u && (fragDbg & 128u) == 0u) {
            vec2 scale = 1.0 / vec2(float(1u << ((metadata.x >> 11u) & 31u)), float(1u << ((metadata.x >> 16u) & 31u)));
            vec2 low = vec2(float(metadata.z & 65535u), float(metadata.z >> 16u)) * scale;
            vec2 high = vec2(float(metadata.w & 65535u), float(metadata.w >> 16u)) * scale;
            rgb = ff_sampleLayerData(vec4(low, high.x, low.y), vec4(high, low.x, high.y), coordinates, dx, dy, false).rgb;
            if ((metadata.x & 1u) != 0u) rgb *= baseRgb;
            shade = uintBitsToFloat(metadata.y);
            return rgb;
        }
        uint baked = metadata.z & 16383u;
        bool bakedColor = baked != 0u && (metadata.x & 16u) != 0u;
        if (baked != 0u && (fragDbg & 32u) != 0u) { shade = uintBitsToFloat(metadata.y); return baseRgb; }
        if (bakedColor && (fragDbg & 64u) == 0u) {
            shade = uintBitsToFloat(metadata.y);
            if ((metadata.x & 536870912u) != 0u && max(dot(dx, dx), dot(dy, dy)) >= FF_MIP4_THRESH[metadata.z >> 30u]) {
                if ((metadata.x & 8388608u) != 0u) return ff_unpackAbgrRgb(metadata.w) * baseRgb;
                vec3 baseSample = ff_unpackAbgrRgb(metadata.w);
                if ((metadata.x & 2097152u) != 0u) return baseSample;
                vec3 tintSample = ff_unpackAbgrRgb(texelFetch(MaterialFaces, base + 6).z);
                return baseSample + tintSample * baseRgb;
            }
            uint slot = baked - 1u;
            vec2 origin = vec2((slot & 63u) * 32u, (slot >> 6u) * 16u);
            vec2 pixel = clamp(fract(coordinates) * 16.0, vec2(0.5), vec2(15.5));
            vec2 ddx = dx * (1.0 / 128.0), ddy = dy * (1.0 / 128.0);
            shade = uintBitsToFloat(metadata.y);
            if ((metadata.x & 8388608u) != 0u) {
                vec3 tintSample = textureGrad(ModelBakeAtlas, (origin + vec2(16.0, 0.0) + pixel) * (1.0 / 2048.0), ddx, ddy).rgb;
                return tintSample * baseRgb;
            }
            vec3 baseSample = textureGrad(ModelBakeAtlas, (origin + pixel) * (1.0 / 2048.0), ddx, ddy).rgb;
            if ((metadata.x & 2097152u) != 0u) return baseSample;
            vec3 tintSample = textureGrad(ModelBakeAtlas, (origin + vec2(16.0, 0.0) + pixel) * (1.0 / 2048.0), ddx, ddy).rgb;
            return baseSample + tintSample * baseRgb;
        }
        vec4 color = ff_sampleLayer(base, coordinates, dx, dy, false);
        if ((metadata.x & 1u) != 0u) {
            if ((metadata.x & 128u) != 0u) color *= ff_explicitTint(texelFetch(MaterialFaces, base + 5).x);
            else color.rgb *= baseRgb;
        }
        if ((metadata.x & 2u) != 0u) {
            vec4 overlay = ff_sampleLayer(base + 2, coordinates, dx, dy, false);
            if ((metadata.x & 4u) != 0u) {
                if ((metadata.x & 128u) != 0u) overlay *= ff_explicitTint(texelFetch(MaterialFaces, base + 5).y);
                else overlay.rgb *= baseRgb;
            }
            float alpha = overlay.a + color.a * (1.0 - overlay.a);
            color.rgb = (overlay.rgb * overlay.a + color.rgb * color.a * (1.0 - overlay.a)) / max(alpha, 0.0001);
            color.a = alpha;
        }
        uvec4 extras = texelFetch(MaterialFaces, base + 6);
        for (uint index = 0u; index < extras.y; index++) {
            int extraBase = int(extras.x + index * 3u);
            vec4 next = ff_sampleExtraLayer(extraBase, coordinates, dx, dy, false);
            uvec4 extraMeta = texelFetch(ExtraLayers, extraBase + 2);
            if (extraMeta.y != 0u) {
                if ((metadata.x & 128u) != 0u) next *= ff_explicitTint(extraMeta.x);
                else next.rgb *= baseRgb;
            }
            float alpha = next.a + color.a * (1.0 - next.a);
            color.rgb = (next.rgb * next.a + color.rgb * color.a * (1.0 - next.a)) / max(alpha, 0.0001);
            color.a = alpha;
        }
        rgb = color.rgb;
        shade = uintBitsToFloat(metadata.y);
    }
    return rgb;
}

#ifdef FF_VIS_RESOLVE_LIB
vec4 ff_cutoutResolveAlbedo(vec3 baseRgb, uint matId, uint layer, float baseAlpha, vec2 coordinates, vec2 dx, vec2 dy, out float shade) {
    vec4 color = vec4(baseRgb, baseAlpha);
    shade = 1.0;
    if (matId != 0u) {
        int base = int(matId) * 7;
        uvec4 metadata = texelFetch(MaterialFaces, base + 4);
        uint fragDbg = lodCameraOptions().w >> 24u;
        if ((metadata.x & (16u | 4194304u | 16777216u | 1024u)) == (16u | 4194304u | 16777216u)
                && (fragDbg & 96u) == 0u) {
            shade = uintBitsToFloat(metadata.y);
            if ((metadata.x & 536870912u) != 0u && max(dot(dx, dx), dot(dy, dy)) >= FF_MIP4_THRESH[metadata.z >> 30u]) {
                if ((metadata.x & 8388608u) != 0u) return vec4(ff_unpackAbgrRgb(metadata.w) * baseRgb, layer == 0u ? 1.0 : baseAlpha);
                vec3 baseSample = ff_unpackAbgrRgb(metadata.w);
                if ((metadata.x & 2097152u) != 0u) return vec4(baseSample, layer == 0u ? 1.0 : baseAlpha);
                vec3 tintSample = ff_unpackAbgrRgb(texelFetch(MaterialFaces, base + 6).z);
                return vec4(baseSample + tintSample * baseRgb, layer == 0u ? 1.0 : baseAlpha);
            }
            uint slot = (metadata.z & 16383u) - 1u;
            vec2 origin = vec2((slot & 63u) * 32u, (slot >> 6u) * 16u);
            vec2 pixel = clamp(fract(coordinates) * 16.0, vec2(0.5), vec2(15.5));
            vec2 ddx = dx * (1.0 / 128.0), ddy = dy * (1.0 / 128.0);
            if ((metadata.x & 8388608u) != 0u) {
                vec3 tintSample = textureGrad(ModelBakeAtlas, (origin + vec2(16.0, 0.0) + pixel) * (1.0 / 2048.0), ddx, ddy).rgb;
                return vec4(tintSample * baseRgb, layer == 0u ? 1.0 : baseAlpha);
            }
            vec3 baseSample = textureGrad(ModelBakeAtlas, (origin + pixel) * (1.0 / 2048.0), ddx, ddy).rgb;
            if ((metadata.x & 2097152u) != 0u) return vec4(baseSample, layer == 0u ? 1.0 : baseAlpha);
            vec3 tintSample = textureGrad(ModelBakeAtlas, (origin + vec2(16.0, 0.0) + pixel) * (1.0 / 2048.0), ddx, ddy).rgb;
            return vec4(baseSample + tintSample * baseRgb, layer == 0u ? 1.0 : baseAlpha);
        }
        if ((metadata.x & (16u | 8388608u | 16777216u | 1024u)) == (16u | 8388608u | 16777216u)
                && (fragDbg & 96u) == 0u) {
            float dot2 = max(dot(dx, dx), dot(dy, dy));
            vec4 tintSample;
            if ((metadata.x & 536870912u) != 0u && dot2 >= min(FF_MIP4_THRESH[metadata.z >> 30u], 0.5)) {
                tintSample = ff_unpackAbgr(metadata.w);
            } else {
                uint slot = (metadata.z & 16383u) - 1u;
                vec2 origin = vec2((slot & 63u) * 32u, (slot >> 6u) * 16u);
                vec2 pixel = clamp(fract(coordinates) * 16.0, vec2(0.5), vec2(15.5));
                vec2 ddx = dx * (1.0 / 128.0), ddy = dy * (1.0 / 128.0);
                tintSample = textureGrad(ModelBakeAtlas, (origin + vec2(16.0, 0.0) + pixel) * (1.0 / 2048.0), ddx, ddy);
            }
            float alpha = dot2 < 0.0625 && (metadata.x & 536870912u) == 0u
                    ? tintSample.a : ff_cutoutMipAlpha(tintSample.a, dot2, base);
            shade = uintBitsToFloat(metadata.y);
            float outA = layer == 0u ? 1.0 : alpha * baseAlpha;
            return vec4((tintSample.rgb * baseRgb) / max(tintSample.a, 0.0001), outA);
        }
        if ((metadata.x & 1024u) != 0u && (fragDbg & 128u) == 0u) {
            vec2 scale = 1.0 / vec2(float(1u << ((metadata.x >> 11u) & 31u)), float(1u << ((metadata.x >> 16u) & 31u)));
            vec2 low = vec2(float(metadata.z & 65535u), float(metadata.z >> 16u)) * scale;
            vec2 high = vec2(float(metadata.w & 65535u), float(metadata.w >> 16u)) * scale;
            color = ff_sampleLayerData(vec4(low, high.x, low.y), vec4(high, low.x, high.y), coordinates, dx, dy, false);
            if ((metadata.x & 1u) != 0u) color.rgb *= baseRgb;
            color.a = layer == 0u ? 1.0 : color.a * baseAlpha;
            shade = uintBitsToFloat(metadata.y);
            return color;
        }
        uint baked = metadata.z & 16383u;
        bool bakedColor = baked != 0u && (metadata.x & 16u) != 0u;
        if (baked != 0u && (fragDbg & 32u) != 0u) {
            shade = uintBitsToFloat(metadata.y);
            return vec4(baseRgb, 1.0);
        }
        if (bakedColor) {
            uint slot = baked - 1u;
            vec2 origin = vec2((slot & 63u) * 32u, (slot >> 6u) * 16u);
            vec2 pixel = clamp(fract(coordinates) * 16.0, vec2(0.5), vec2(15.5));
            float dot2 = max(dot(dx, dx), dot(dy, dy));
            vec4 projectedBase;
            vec3 projectedTint;
            float projectedAlpha;
            if ((fragDbg & 96u) == 0u && (metadata.x & 536870912u) != 0u
                    && dot2 >= min(FF_MIP4_THRESH[metadata.z >> 30u], 0.5)) {
                if ((metadata.x & 8388608u) != 0u) {
                    vec4 ts = ff_unpackAbgr(metadata.w);
                    projectedAlpha = (metadata.x & 4194304u) != 0u ? 1.0 : ff_cutoutMipAlpha(ts.a, dot2, base);
                    projectedBase = vec4(0.0, 0.0, 0.0, ts.a);
                    projectedTint = ts.rgb;
                } else {
                    projectedBase = ff_unpackAbgr(metadata.w);
                    projectedAlpha = (metadata.x & 4194304u) != 0u ? 1.0 : ff_cutoutMipAlpha(projectedBase.a, dot2, base);
                    projectedTint = (metadata.x & 2097152u) != 0u ? vec3(0.0) : ff_unpackAbgrRgb(texelFetch(MaterialFaces, base + 6).z);
                }
            } else if ((metadata.x & 8388608u) != 0u && (fragDbg & 96u) == 0u) {
                vec2 tintUv = (origin + vec2(16.0, 0.0) + pixel) * (1.0 / 2048.0);
                vec4 ts = textureGrad(ModelBakeAtlas, tintUv, dx * (1.0 / 128.0), dy * (1.0 / 128.0));
                projectedAlpha = (metadata.x & 4194304u) != 0u ? 1.0
                        : (dot2 < 0.0625 ? textureLod(ModelBakeAtlas, tintUv, 0.0).a : ff_cutoutMipAlpha(ts.a, dot2, base));
                projectedBase = vec4(0.0, 0.0, 0.0, ts.a);
                projectedTint = ts.rgb;
            } else {
                vec2 baseUv = (origin + pixel) * (1.0 / 2048.0);
                vec2 tintUv = (origin + vec2(16.0, 0.0) + pixel) * (1.0 / 2048.0);
                projectedBase = textureGrad(ModelBakeAtlas, baseUv, dx * (1.0 / 128.0), dy * (1.0 / 128.0));
                projectedAlpha = ((metadata.x & 4194304u) != 0u && (fragDbg & 64u) == 0u) ? 1.0
                        : (dot2 < 0.0625 ? textureLod(ModelBakeAtlas, baseUv, 0.0).a : ff_cutoutMipAlpha(projectedBase.a, dot2, base));
                projectedTint = (metadata.x & 2097152u) != 0u ? vec3(0.0)
                        : textureGrad(ModelBakeAtlas, tintUv, dx * (1.0 / 128.0), dy * (1.0 / 128.0)).rgb;
            }
            shade = uintBitsToFloat(metadata.y);
            return vec4((projectedBase.rgb + projectedTint * baseRgb) / max(projectedBase.a, 0.0001),
                    layer == 0u ? 1.0 : projectedAlpha * baseAlpha);
        }
        color = ff_sampleLayer(base, coordinates, dx, dy, false);
        if ((metadata.x & 1u) != 0u) {
            if ((metadata.x & 128u) != 0u) color *= ff_explicitTint(texelFetch(MaterialFaces, base + 5).x);
            else color.rgb *= baseRgb;
        }
        if ((metadata.x & 2u) != 0u) {
            vec4 overlay = ff_sampleLayer(base + 2, coordinates, dx, dy, false);
            if ((metadata.x & 4u) != 0u) {
                if ((metadata.x & 128u) != 0u) overlay *= ff_explicitTint(texelFetch(MaterialFaces, base + 5).y);
                else overlay.rgb *= baseRgb;
            }
            float alpha = overlay.a + color.a * (1.0 - overlay.a);
            color.rgb = (overlay.rgb * overlay.a + color.rgb * color.a * (1.0 - overlay.a)) / max(alpha, 0.0001);
            color.a = alpha;
        }
        if ((metadata.x & 134217728u) != 0u) {
            uvec4 extras = texelFetch(MaterialFaces, base + 6);
            for (uint index = 0u; index < extras.y; index++) {
                int extraBase = int(extras.x + index * 3u);
                vec4 next = ff_sampleExtraLayer(extraBase, coordinates, dx, dy, false);
                uvec4 extraMeta = texelFetch(ExtraLayers, extraBase + 2);
                if (extraMeta.y != 0u) {
                    if ((metadata.x & 128u) != 0u) next *= ff_explicitTint(extraMeta.x);
                    else next.rgb *= baseRgb;
                }
                float alpha = next.a + color.a * (1.0 - next.a);
                color.rgb = (next.rgb * next.a + color.rgb * color.a * (1.0 - next.a)) / max(alpha, 0.0001);
                color.a = alpha;
            }
        }
        shade = uintBitsToFloat(metadata.y);
        color.a = layer == 0u ? 1.0 : color.a * baseAlpha;
        return color;
    }
    return vec4(baseRgb, layer == 0u ? 1.0 : baseAlpha);
}
#endif

#ifndef FF_VIS_RESOLVE_LIB
vec4 farfieldAlbedo() {
    uint c = ff_primSolid.x;
    uint matId = ff_primSolid.y & 0xffffu;
    vec3 baseRgb = vec3(float((c >> 16u) & 255u), float((c >> 8u) & 255u), float(c & 255u)) / 255.0;
    float shade;
    vec2 uv = ff_vtxUvLight.xy;
    vec3 rgb = ff_solidSurfaceAlbedo(baseRgb, matId, uv, dFdx(uv), dFdy(uv), shade);
    return vec4(rgb, 1.0);
}
#endif

#else // !LOD_EARLY_Z_SOLID (DISCARD)

bool ff_transitionRejects(uint lodTransition) {
    if ((lodTransition & 256u) == 0u) return false;
    uint alpha = lodTransition & 255u;
    bool fine = (lodTransition & 512u) != 0u;
    uvec2 p = uvec2(gl_FragCoord.xy) & 7u;
    uint rank = 0u;
    for (uint bit = 0u; bit < 3u; bit++) {
        rank |= (((p.x ^ p.y) >> bit) & 1u) << (5u - bit * 2u);
        rank |= ((p.y >> bit) & 1u) << (4u - bit * 2u);
    }
    bool childPixel = (float(rank) + 0.5) / 64.0 < float(alpha) / 255.0;
    return fine != childPixel;
}

float ff_sectionDistance(int section, int cameraInteger, float cameraFraction) {
    int lower = section * 16 - cameraInteger - 1;
    int upper = lower + 18;
    return float(lower > 0 ? lower : min(upper, 0)) - cameraFraction;
}

bool ff_sectionIsReady(uvec4 ready, int section, int firstSectionY,
                       int cameraY, float cameraFractionY, float radius) {
    return section >= 0 && section < 128
        && (ready[section >> 5] & (1u << uint(section & 31))) != 0u
        && abs(ff_sectionDistance(firstSectionY + section, cameraY, cameraFractionY)) < radius;
}

bool ff_columnIsReady(ivec2 chunk, ivec3 cameraInteger, vec3 cameraFraction, float radius,
                      ivec3 tileOrigin, uvec2 maskInfo) {
    int span = int((maskInfo.y & 0x1fffffffu) << ((maskInfo.y >> 29u) & 1u));
    chunk = clamp(chunk, ivec2(0), ivec2(span - 1));
    ivec2 worldChunk = tileOrigin.xz / 16 + chunk;
    vec2 horizontal = vec2(
        ff_sectionDistance(worldChunk.x, cameraInteger.x, cameraFraction.x),
        ff_sectionDistance(worldChunk.y, cameraInteger.z, cameraFraction.z));
    if (dot(horizontal, horizontal) >= radius * radius) return false;
    uvec4 ready = texelFetch(SectionReadiness, int(maskInfo.x) + (chunk.y * span + chunk.x) * 2);
    float sectionY = ff_vtxLocalSky.y / 16.0;
    int firstSectionY = tileOrigin.y / 16 - 1;
    int section = int(floor(sectionY)) + 1;
    bool covered = ff_sectionIsReady(ready, section, firstSectionY, cameraInteger.y, cameraFraction.y, radius);
    if (fract(sectionY) < 0.0001) {
        covered = covered && ff_sectionIsReady(ready, section - 1, firstSectionY, cameraInteger.y, cameraFraction.y, radius);
    } else if (fract(sectionY) > 0.9999) {
        covered = covered && ff_sectionIsReady(ready, section + 1, firstSectionY, cameraInteger.y, cameraFraction.y, radius);
    }
    return covered;
}

bool ff_nativeTerrainCovers(ivec3 tileOrigin, uvec2 maskInfo) {
    if (maskInfo.x == 0u) return false;
    uvec4 cameraBits = lodCameraBits();
    ivec3 cameraInteger = ivec3(cameraBits.xyz);
    vec3 cameraFraction = uintBitsToFloat(lodCameraOptions().xyz);
    float radius = uintBitsToFloat(cameraBits.w);
    vec2 position = ff_vtxLocalSky.xz / 16.0;
    ivec2 chunk = ivec2(floor(position));
    ivec2 neighbour = chunk;
    if (fract(position.x) < 0.0001) neighbour.x--;
    else if (fract(position.x) > 0.9999) neighbour.x++;
    if (fract(position.y) < 0.0001) neighbour.y--;
    else if (fract(position.y) > 0.9999) neighbour.y++;
    if (!ff_columnIsReady(chunk, cameraInteger, cameraFraction, radius, tileOrigin, maskInfo)) return false;
    if (neighbour.x != chunk.x && !ff_columnIsReady(ivec2(neighbour.x, chunk.y), cameraInteger, cameraFraction, radius, tileOrigin, maskInfo)) return false;
    if (neighbour.y != chunk.y && !ff_columnIsReady(ivec2(chunk.x, neighbour.y), cameraInteger, cameraFraction, radius, tileOrigin, maskInfo)) return false;
    return neighbour == chunk || ff_columnIsReady(neighbour, cameraInteger, cameraFraction, radius, tileOrigin, maskInfo);
}

bool ff_underlayCovers(uint face, uvec2 maskInfo, uint lodTransition) {
    if (maskInfo.x == 0u || (lodTransition & 257u) == 1u) return false;
    vec3 inward = face == 0u ? vec3(0.01, 0.0, 0.0) : face == 1u ? vec3(-0.01, 0.0, 0.0)
                : face == 2u ? vec3(0.0, 0.01, 0.0) : face == 3u ? vec3(0.0, -0.01, 0.0)
                : face == 4u ? vec3(0.0, 0.0, 0.01) : vec3(0.0, 0.0, -0.01);
    vec3 owner = ff_vtxLocalSky.xyz + inward;
    int span = int((maskInfo.y & 0x1fffffffu) << ((maskInfo.y >> 29u) & 1u));
    ivec2 chunk = clamp(ivec2(floor(owner.xz / 16.0)), ivec2(0), ivec2(span - 1));
    int section = int(floor(owner.y / 16.0));
    if (section < 0 || section >= 128) return false;
    uvec4 bits = texelFetch(SectionReadiness, int(maskInfo.x) + (chunk.y * span + chunk.x) * 2 + 1);
    return (bits[section >> 5] & (1u << uint(section & 31))) != 0u;
}

bool farfieldDiscards() {
    uvec4 viewCamera = lodCameraBits(), viewOptions = lodCameraOptions();
    ivec3 tileOrigin = ivec3(int(ff_primDisc1.w), int(ff_primDisc2.x), int(ff_primDisc2.y));
    vec3 viewRelative = ff_vtxLocalSky.xyz + vec3(tileOrigin - ivec3(viewCamera.xyz)) - uintBitsToFloat(viewOptions.xyz);
    float visibleRadius = float((viewOptions.w >> 1u) & 0x7FFFFFu);
    if (dot(viewRelative.xz, viewRelative.xz) > visibleRadius * visibleRadius || abs(viewRelative.y) > visibleRadius) return true;
    uint lodTransition = ff_primDisc1.z;
    if (((viewOptions.w >> 24u) & 1u) == 0u && ff_transitionRejects(lodTransition)) return true;
    uint layer = (ff_primDisc0.y >> 8u) & 3u;
    if (layer == 2u) return true;
    if (((viewOptions.w >> 24u) & 1u) != 0u) return false;
    uvec2 maskInfo = ff_primDisc1.xy;
    uint face = (ff_primDisc0.x >> 16u) & 7u;
    return ff_nativeTerrainCovers(tileOrigin, maskInfo) || ff_underlayCovers(face, maskInfo, lodTransition);
}

vec4 ff_surfaceAlbedo(uint matId, vec2 coordinates, vec2 dx, vec2 dy, bool detail, out float shade) {
    vec4 color = lodColor;
    shade = 1.0;
    if (matId != 0u) {
        int base = int(matId) * 7;
        uvec4 metadata = texelFetch(MaterialFaces, base + 4);
        uint fragDbg = lodCameraOptions().w >> 24u;
        if (!detail && (metadata.x & (16u | 4194304u | 16777216u | 1024u)) == (16u | 4194304u | 16777216u)
                && (fragDbg & 96u) == 0u) {
            uint slot = (metadata.z & 16383u) - 1u;
            vec2 origin = vec2((slot & 63u) * 32u, (slot >> 6u) * 16u);
            vec2 pixel = clamp(fract(coordinates) * 16.0, vec2(0.5), vec2(15.5));
            vec2 ddx = dx * (1.0 / 128.0), ddy = dy * (1.0 / 128.0);
            shade = uintBitsToFloat(metadata.y);
            if ((metadata.x & 8388608u) != 0u) {
                vec3 tintSample = textureGrad(ModelBakeAtlas, (origin + vec2(16.0, 0.0) + pixel) * (1.0 / 2048.0), ddx, ddy).rgb;
                return vec4(tintSample * lodColor.rgb, lodColor.a);
            }
            vec3 baseSample = textureGrad(ModelBakeAtlas, (origin + pixel) * (1.0 / 2048.0), ddx, ddy).rgb;
            if ((metadata.x & 2097152u) != 0u) return vec4(baseSample, lodColor.a);
            vec3 tintSample = textureGrad(ModelBakeAtlas, (origin + vec2(16.0, 0.0) + pixel) * (1.0 / 2048.0), ddx, ddy).rgb;
            return vec4(baseSample + tintSample * lodColor.rgb, lodColor.a);
        }
        if (!detail && (metadata.x & (16u | 8388608u | 16777216u | 1024u)) == (16u | 8388608u | 16777216u)
                && (fragDbg & 96u) == 0u) {
            uint slot = (metadata.z & 16383u) - 1u;
            vec2 origin = vec2((slot & 63u) * 32u, (slot >> 6u) * 16u);
            vec2 pixel = clamp(fract(coordinates) * 16.0, vec2(0.5), vec2(15.5));
            vec2 ddx = dx * (1.0 / 128.0), ddy = dy * (1.0 / 128.0);
            vec2 tintUv = (origin + vec2(16.0, 0.0) + pixel) * (1.0 / 2048.0);
            vec4 tintSample = textureGrad(ModelBakeAtlas, tintUv, ddx, ddy);
            float alpha = max(dot(dx, dx), dot(dy, dy)) < 0.0625
                    ? textureLod(ModelBakeAtlas, tintUv, 0.0).a
                    : tintSample.a;
            if (alpha < 0.01) discard;
            shade = uintBitsToFloat(metadata.y);
            return vec4((tintSample.rgb * lodColor.rgb) / max(tintSample.a, 0.0001), alpha * lodColor.a);
        }
        if (!detail && (metadata.x & 1024u) != 0u && (fragDbg & 128u) == 0u) {
            vec2 scale = 1.0 / vec2(float(1u << ((metadata.x >> 11u) & 31u)), float(1u << ((metadata.x >> 16u) & 31u)));
            vec2 low = vec2(float(metadata.z & 65535u), float(metadata.z >> 16u)) * scale;
            vec2 high = vec2(float(metadata.w & 65535u), float(metadata.w >> 16u)) * scale;
            color = ff_sampleLayerData(vec4(low, high.x, low.y), vec4(high, low.x, high.y), coordinates, dx, dy, false);
            if ((metadata.x & 1u) != 0u) color.rgb *= lodColor.rgb;
            color.a *= lodColor.a;
            shade = uintBitsToFloat(metadata.y);
            return color;
        }
        uint baked = (metadata.x & 1024u) != 0u ? 0u : metadata.z & 16383u;
        bool bakedColor = !detail && baked != 0u && (metadata.x & 16u) != 0u;
        vec4 projectedBase = vec4(0);
        vec3 projectedTint = vec3(0);
        float projectedAlpha = 1.0;
        if (!detail && baked != 0u && (fragDbg & 32u) != 0u) { shade = uintBitsToFloat(metadata.y); return vec4(lodColor.rgb, 1.0); }
        if (!detail && baked != 0u) {
            if ((metadata.x & 64u) != 0u) discard;
            vec2 repeated = fract(coordinates);
            vec2 minimum = vec2((metadata.z >> 14u) & 15u, (metadata.z >> 18u) & 15u) / 16.0;
            vec2 maximum = (vec2((metadata.z >> 22u) & 15u, (metadata.z >> 26u) & 15u) + 1.0) / 16.0;
            if (any(lessThan(repeated, minimum)) || any(greaterThan(repeated, maximum))) discard;
            uint slot = baked - 1u;
            vec2 origin = vec2((slot % 64u) * 32u, (slot / 64u) * 16u);
            vec2 pixel = clamp(repeated * 16.0, vec2(0.5), vec2(15.5));
            vec2 tintUv = (origin + vec2(16, 0) + pixel) / 2048.0;
            if (bakedColor && (metadata.x & 8388608u) != 0u && (fragDbg & 96u) == 0u) {
                vec4 tintSample = textureGrad(ModelBakeAtlas, tintUv, dx / 128.0, dy / 128.0);
                projectedAlpha = (metadata.x & 4194304u) != 0u ? 1.0
                        : max(dot(dx, dx), dot(dy, dy)) < 0.0625 ? textureLod(ModelBakeAtlas, tintUv, 0.0).a : tintSample.a;
                projectedBase = vec4(0.0, 0.0, 0.0, tintSample.a);
                projectedTint = tintSample.rgb;
            } else {
                projectedAlpha = (metadata.x & 4194304u) != 0u && (fragDbg & 64u) == 0u ? 1.0
                        : textureLod(ModelBakeAtlas, (origin + pixel) / 2048.0, 0.0).a;
                projectedBase = textureGrad(ModelBakeAtlas, (origin + pixel) / 2048.0, dx / 128.0, dy / 128.0);
                projectedTint = (metadata.x & 2097152u) != 0u ? vec3(0.0)
                        : textureGrad(ModelBakeAtlas, tintUv, dx / 128.0, dy / 128.0).rgb;
            }
            if (projectedAlpha < 0.01) discard;
        }
        if (bakedColor) color = vec4((projectedBase.rgb + projectedTint * lodColor.rgb) / max(projectedBase.a, 0.0001), projectedAlpha);
        else color = ff_sampleLayer(base, coordinates, dx, dy, detail);
        if (!bakedColor && (detail || (metadata.x & 1u) != 0u)) {
            if (!detail && (metadata.x & 128u) != 0u) color *= ff_explicitTint(texelFetch(MaterialFaces, base + 5).x);
            else color.rgb *= lodColor.rgb;
        }
        if (!bakedColor && (metadata.x & 2u) != 0u) {
            vec4 overlay = ff_sampleLayer(base + 2, coordinates, dx, dy, detail);
            if (detail || (metadata.x & 4u) != 0u) {
                if (!detail && (metadata.x & 128u) != 0u) overlay *= ff_explicitTint(texelFetch(MaterialFaces, base + 5).y);
                else overlay.rgb *= lodColor.rgb;
            }
            float alpha = overlay.a + color.a * (1.0 - overlay.a);
            color.rgb = (overlay.rgb * overlay.a + color.rgb * color.a * (1.0 - overlay.a)) / max(alpha, 0.0001);
            color.a = alpha;
        }
        if (!bakedColor) {
            uvec4 extras = texelFetch(MaterialFaces, base + 6);
            for (uint index = 0u; index < extras.y; index++) {
                int extraBase = int(extras.x + index * 3u);
                vec4 next = ff_sampleExtraLayer(extraBase, coordinates, dx, dy, detail);
                uvec4 extraMeta = texelFetch(ExtraLayers, extraBase + 2);
                if (extraMeta.y != 0u) {
                    if ((metadata.x & 128u) != 0u) next *= ff_explicitTint(extraMeta.x);
                    else next.rgb *= lodColor.rgb;
                }
                float alpha = next.a + color.a * (1.0 - next.a);
                color.rgb = (next.rgb * next.a + color.rgb * color.a * (1.0 - next.a)) / max(alpha, 0.0001);
                color.a = alpha;
            }
        }
        color.a *= lodColor.a;
        if (!detail) shade = uintBitsToFloat(metadata.y);
    }
    return color;
}

vec4 farfieldAlbedo() {
    uint matId = ff_primDisc0.x & 0xffffu;
    uint face = (ff_primDisc0.x >> 16u) & 7u;
    uint matZ = ff_primDisc0.y;
    bool detail = (matZ & (1u << 10u)) != 0u;
    vec2 coordinates = detail
            ? ff_vtxDetailCandle.xy
            : ff_faceCoordinates(face, ff_vtxLocalSky.xyz) / float(ff_primDisc1.y & 0x1fffffffu);
    float shade;
    vec4 color = ff_surfaceAlbedo(matId, coordinates, dFdx(coordinates), dFdy(coordinates), detail, shade);
    if (detail) color.rgb /= FF_ALBEDO_SHADE[min(face, 5u)];
    uint layer = (matZ >> 8u) & 3u;
    if (layer == 1u && color.a < 0.5) discard;
    if (layer == 0u) color.a = 1.0;
    if (color.a < 0.01) discard;
    return color;
}

#endif // !LOD_EARLY_Z_SOLID

#endif // !(LOD_EARLY_Z_SOLID && FF_VISIBILITY_BUFFER && !FF_VIS_RESOLVE_LIB)
