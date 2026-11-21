#include <minecraft:texture_sampling.glsl>

#ifndef FARFIELD_ABI_LIBRARY
#include <minecraft:fog.glsl>
#include <minecraft:oit.glsl>
#include <minecraft:sample_lightmap.glsl>
#endif
#include <farfield:lod_varying_locations.glsl>

#ifdef LOD_SOLID_COMPACT_IO
#ifndef LOD_DEPTH_ONLY
layout(location = LOD_LOC_0) in vec4 lodSolidCoordFog;
layout(location = LOD_LOC_1) flat in uvec2 lodSolidMeta;
#endif
#else
layout(location = LOD_LOC_0) in vec4 lodColor;
layout(location = LOD_LOC_1) in float lodDistance;
layout(location = LOD_LOC_2) in vec3 lodLocalPosition;
layout(location = LOD_LOC_3) flat in uvec2 maskInfo;
layout(location = LOD_LOC_4) in float lodCylindricalDistance;
layout(location = LOD_LOC_5) flat in uvec3 materialInfo;
layout(location = LOD_LOC_6) in vec2 detailCorner;
layout(location = LOD_LOC_7) flat in uint lodTransition;
layout(location = LOD_LOC_8) in vec3 lodVertexLight;
layout(location = LOD_LOC_9) flat in ivec3 lodTileOrigin;
#endif
#if !defined(OIT_ALPHA_ONLY) && !defined(FARFIELD_ABI_LIBRARY)
layout(location = 0) out vec4 fragColor;
#endif
uniform usamplerBuffer SectionReadiness;
uniform usamplerBuffer MaterialFaces;
uniform usamplerBuffer ExtraLayers;
uniform usamplerBuffer LodAo;
uniform sampler2D BlockAtlas;
uniform sampler2D Lightmap;
#include <farfield:lod_camera.glsl>
uniform sampler2D ModelBakeAtlas;
#ifdef LOD_EARLY_Z_SOLID
layout(early_fragment_tests) in;
#else

bool transitionRejects() {
    if ((lodTransition & 256u) == 0u) return false;
    uint alpha = lodTransition & 255u;
    bool fine = (lodTransition & 512u) != 0u;
    // Identical screen-space threshold in depth, color and OIT passes;
    // parent and child coverage are complementary even for translucent faces.
    uvec2 p = uvec2(gl_FragCoord.xy) & 7u;
    uint rank = 0u;
    for (uint bit = 0u; bit < 3u; bit++) {
        rank |= (((p.x ^ p.y) >> bit) & 1u) << (5u - bit * 2u);
        rank |= ((p.y >> bit) & 1u) << (4u - bit * 2u);
    }
    bool childPixel = (float(rank) + .5) / 64.0 < float(alpha) / 255.0;
    return fine != childPixel;
}
#endif

#if !defined(LOD_TRANSLUCENT) && !defined(LOD_NO_SSAO)
#include <farfield:ambient_visibility.glsl>
#endif

// Parametric coordinates follow QuadMesh corners 0,1,2,3 on every face.
// Absolute tile-local positions preserve a one-block texture repeat on greedy faces.
vec2 faceCoordinates(uint face, vec3 p) {
    if (face == 0u) return p.zy;
    if (face == 1u) return vec2(-p.z, p.y);
    if (face == 2u) return vec2(-p.z, p.x);
    if (face == 3u) return p.zx;
    if (face == 4u) return vec2(-p.x, p.y);
    return p.xy;
}

vec4 explicitTint(uint argb) {
    return vec4(float((argb >> 16u) & 255u), float((argb >> 8u) & 255u),
                float(argb & 255u), float((argb >> 24u) & 255u)) / 255.0;
}

vec4 sampleLayerData(vec4 first, vec4 second, vec2 coordinates, vec2 dx, vec2 dy, bool detail) {
    vec2 uv00 = first.xy, uv10 = first.zw, uv11 = second.xy, uv01 = second.zw;
    vec2 uv, alongS, alongT;
    if (detail) {
        // Native quads use triangle-affine interpolation of their original four
        // corners, including sloped fluid tops and partial block faces. Do not
        // repeat or normalize their already-cropped sprite UVs a second time.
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
    // Differentiate the unwrapped coordinates, not fract(), to keep mip selection
    // continuous at repeats and preserve rotated/resource-pack UV quadrilaterals.
    vec2 du = alongS * dx.x + alongT * dx.y, dv = alongS * dy.x + alongT * dy.y;
    vec2 pixelSize = 1.0 / vec2(textureSize(BlockAtlas, 0));
    vec2 screenSize = max(sqrt(du * du + dv * dv), vec2(1e-12));
    vec4 nearest = sampleNearest(BlockAtlas, uv, pixelSize, du, dv, screenSize);
    if ((lodCameraOptions().w & 1u) == 0u) return nearest;
    // Native RGSS, using unwrapped derivatives also across greedy repeats.
    float mip = max(0.0, log2(sqrt(length(du) * length(dv)) / min(pixelSize.x, pixelSize.y)));
    vec2 offsets[4] = vec2[](vec2(.125,.375),vec2(-.125,-.375),vec2(.375,-.125),vec2(-.375,.125));
    vec4 low = vec4(0), high = vec4(0);
    for (int i=0;i<4;i++) {
        vec2 sampleUv = uv + offsets[i] * pixelSize;
        low += textureLod(BlockAtlas, sampleUv, floor(mip));
        high += textureLod(BlockAtlas, sampleUv, floor(mip)+1.0);
    }
    float blend = smoothstep(min(pixelSize.x,pixelSize.y), 2.0*min(pixelSize.x,pixelSize.y), max(screenSize.x,screenSize.y));
    return mix(nearest, mix(low,high,fract(mip))*.25, blend);
}

vec4 sampleLayer(int base, vec2 coordinates, vec2 dx, vec2 dy, bool detail) {
    return sampleLayerData(uintBitsToFloat(texelFetch(MaterialFaces, base)),
        uintBitsToFloat(texelFetch(MaterialFaces, base + 1)), coordinates, dx, dy, detail);
}

vec4 sampleExtraLayer(int base, vec2 coordinates, vec2 dx, vec2 dy, bool detail) {
    return sampleLayerData(uintBitsToFloat(texelFetch(ExtraLayers, base)),
        uintBitsToFloat(texelFetch(ExtraLayers, base + 1)), coordinates, dx, dy, detail);
}

#ifdef LOD_EARLY_Z_SOLID
#ifdef LOD_DEPTH_ONLY
void main() {}
#else
#ifdef LOD_SOLID_COMPACT_IO
vec3 solidBaseColor() {
    uint c = lodSolidMeta.x;
    return vec3(float((c >> 16u) & 255u), float((c >> 8u) & 255u), float(c & 255u)) / 255.0;
}
#endif
vec3 solidSurfaceAlbedo(vec3 baseRgb, uint matId, vec2 coordinates, vec2 dx, vec2 dy, out float shade) {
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
            rgb = sampleLayerData(vec4(low, high.x, low.y), vec4(high, low.x, high.y), coordinates, dx, dy, false).rgb;
            if ((metadata.x & 1u) != 0u) rgb *= baseRgb;
            shade = uintBitsToFloat(metadata.y);
            return rgb;
        }
        uint baked = metadata.z & 16383u;
        bool bakedColor = baked != 0u && (metadata.x & 16u) != 0u;
        if (baked != 0u && (fragDbg & 32u) != 0u) { shade = uintBitsToFloat(metadata.y); return baseRgb; }
        if (bakedColor && (fragDbg & 64u) == 0u) {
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
        vec4 color = sampleLayer(base, coordinates, dx, dy, false);
        if ((metadata.x & 1u) != 0u) {
            if ((metadata.x & 128u) != 0u) color *= explicitTint(texelFetch(MaterialFaces, base + 5).x);
            else color.rgb *= baseRgb;
        }
        if ((metadata.x & 2u) != 0u) {
            vec4 overlay = sampleLayer(base + 2, coordinates, dx, dy, false);
            if ((metadata.x & 4u) != 0u) {
                if ((metadata.x & 128u) != 0u) overlay *= explicitTint(texelFetch(MaterialFaces, base + 5).y);
                else overlay.rgb *= baseRgb;
            }
            float alpha = overlay.a + color.a * (1.0 - overlay.a);
            color.rgb = (overlay.rgb * overlay.a + color.rgb * color.a * (1.0 - overlay.a)) / max(alpha, 0.0001);
            color.a = alpha;
        }
        uvec4 extras = texelFetch(MaterialFaces, base + 6);
        for (uint index = 0u; index < extras.y; index++) {
            int extraBase = int(extras.x + index * 3u);
            vec4 next = sampleExtraLayer(extraBase, coordinates, dx, dy, false);
            uvec4 extraMeta = texelFetch(ExtraLayers, extraBase + 2);
            if (extraMeta.y != 0u) {
                if ((metadata.x & 128u) != 0u) next *= explicitTint(extraMeta.x);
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
void main() {
    uint fragDebug = lodCameraOptions().w >> 24u;
#ifdef LOD_SOLID_COMPACT_IO
    vec3 baseRgb = solidBaseColor();
    if ((fragDebug & 16u) != 0u) { fragColor = vec4(baseRgb, 1.0); return; }
    uint matId = lodSolidMeta.y & 16383u;
    uint packedLight = (lodSolidMeta.y >> 14u) & 255u;
    vec2 coordinates = lodSolidCoordFog.xy;
    float dist = lodSolidCoordFog.z;
    float cylDist = lodSolidCoordFog.w;
#else
    vec3 baseRgb = lodColor.rgb;
    if ((fragDebug & 16u) != 0u) { fragColor = vec4(baseRgb, 1.0); return; }
    uint matId = materialInfo.x;
    uint packedLight = materialInfo.z;
    vec2 coordinates = faceCoordinates(materialInfo.y, lodLocalPosition) / float(maskInfo.y & 0x1fffffffu);
    float dist = lodDistance;
    float cylDist = lodCylindricalDistance;
#endif
    vec2 dx = dFdx(coordinates), dy = dFdy(coordinates);
    float shade = 1.0;
    vec3 rgb = (fragDebug & 4u) != 0u ? baseRgb : solidSurfaceAlbedo(baseRgb, matId, coordinates, dx, dy, shade);
    if (matId != 0u) {
        ivec2 light = ivec2(int(packedLight & 15u), int((packedLight >> 4u) & 15u)) * 16;
        rgb *= shade * sample_lightmap(Lightmap, light).rgb;
    }
#ifndef LOD_NO_SSAO
    if ((fragDebug & 2u) == 0u) rgb *= ambientVisibility();
#endif
    vec4 color = vec4(rgb, 1.0);
    if ((fragDebug & 8u) != 0u) { fragColor = color; return; }
    fragColor = apply_fog(color, dist, cylDist,
        FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);
}
#endif
#else

float sectionDistance(int section, int cameraInteger, float cameraFraction) {
    int lower = section * 16 - cameraInteger - 1;
    int upper = lower + 18;
    return float(lower > 0 ? lower : min(upper, 0)) - cameraFraction;
}

bool sectionIsReady(uvec4 ready, int section, int firstSectionY,
                    int cameraY, float cameraFractionY, float radius) {
    return section >= 0 && section < 128
        && (ready[section >> 5] & (1u << uint(section & 31))) != 0u
        && abs(sectionDistance(firstSectionY + section, cameraY, cameraFractionY)) < radius;
}

bool columnIsReady(ivec2 chunk, ivec3 cameraInteger, vec3 cameraFraction, float radius) {
    int span = int((maskInfo.y & 0x1fffffffu) << ((maskInfo.y >> 29u) & 1u));
    chunk = clamp(chunk, ivec2(0), ivec2(span - 1));
    ivec2 worldChunk = lodTileOrigin.xz / 16 + chunk;
    vec2 horizontal = vec2(sectionDistance(worldChunk.x, cameraInteger.x, cameraFraction.x),
                           sectionDistance(worldChunk.y, cameraInteger.z, cameraFraction.z));
    if (dot(horizontal, horizontal) >= radius * radius) return false;
    uvec4 ready = texelFetch(SectionReadiness, int(maskInfo.x) + (chunk.y * span + chunk.x) * 2);
    // A boundary may be either a top or a bottom face. With no mesh normals,
    // require both neighbours ready so clipping never removes the only surface.
    float sectionY = lodLocalPosition.y / 16.0;
    // Readiness includes one section below the brick, so its bottom boundary can
    // require both native neighbours without leaving a duplicate LOD surface.
    int firstSectionY = lodTileOrigin.y / 16 - 1;
    int section = int(floor(sectionY)) + 1;
    bool covered = sectionIsReady(ready, section, firstSectionY,
                                  cameraInteger.y, cameraFraction.y, radius);
    if (fract(sectionY) < 0.0001) {
        covered = covered && sectionIsReady(ready, section - 1, firstSectionY,
                                            cameraInteger.y, cameraFraction.y, radius);
    } else if (fract(sectionY) > 0.9999) {
        covered = covered && sectionIsReady(ready, section + 1, firstSectionY,
                                            cameraInteger.y, cameraFraction.y, radius);
    }
    return covered;
}

bool nativeTerrainCovers() {
    if (maskInfo.x == 0u) return false;
    uvec4 cameraBits = lodCameraBits();
    ivec3 cameraInteger = ivec3(cameraBits.xyz);
    vec3 cameraFraction = uintBitsToFloat(lodCameraOptions().xyz);
    float radius = uintBitsToFloat(cameraBits.w);
    vec2 position = lodLocalPosition.xz / 16.0;
    ivec2 chunk = ivec2(floor(position));
    ivec2 neighbour = chunk;
    if (fract(position.x) < 0.0001) neighbour.x--;
    else if (fract(position.x) > 0.9999) neighbour.x++;
    if (fract(position.y) < 0.0001) neighbour.y--;
    else if (fract(position.y) > 0.9999) neighbour.y++;
    // Greedy parent quads may span many chunks. Resolve readiness per fragment;
    // internal boundaries require both sides, never a parent-wide approximation.
    if (!columnIsReady(chunk, cameraInteger, cameraFraction, radius)) return false;
    if (neighbour.x != chunk.x && !columnIsReady(ivec2(neighbour.x, chunk.y), cameraInteger, cameraFraction, radius)) return false;
    if (neighbour.y != chunk.y && !columnIsReady(ivec2(chunk.x, neighbour.y), cameraInteger, cameraFraction, radius)) return false;
    return neighbour == chunk || columnIsReady(neighbour, cameraInteger, cameraFraction, radius);
}

// Progressive coverage uses a separate 128-bit plane for current ready descendants at every stored level. A face on a section boundary belongs to the cell behind it, so an
// estimate's ground over a section real terrain owns is clipped, while its walls next to uncovered sections stay.
bool underlayCovers() {
    // Traversal selected this underlay without its descendants (bit 0 without the fade bit): draw it whole.
    if (maskInfo.x == 0u || (lodTransition & 257u) == 1u) return false;
    uint face = materialInfo.y;
    vec3 inward = face == 0u ? vec3(0.01, 0.0, 0.0) : face == 1u ? vec3(-0.01, 0.0, 0.0)
                : face == 2u ? vec3(0.0, 0.01, 0.0) : face == 3u ? vec3(0.0, -0.01, 0.0)
                : face == 4u ? vec3(0.0, 0.0, 0.01) : vec3(0.0, 0.0, -0.01);
    vec3 owner = lodLocalPosition + inward;
    int span = int((maskInfo.y & 0x1fffffffu) << ((maskInfo.y >> 29u) & 1u));
    ivec2 chunk = clamp(ivec2(floor(owner.xz / 16.0)), ivec2(0), ivec2(span - 1));
    int section = int(floor(owner.y / 16.0));
    if (section < 0 || section >= 128) return false;
    uvec4 bits = texelFetch(SectionReadiness, int(maskInfo.x) + (chunk.y * span + chunk.x) * 2 + 1);
    return (bits[section >> 5] & (1u << uint(section & 31))) != 0u;
}

/** Fragment-level clipping shared by every FarField surface program: range, transitions, layer and native coverage. */
bool farfieldDiscards() {
    // Large parent quads may cross the boundary with all corners outside it.
    // Evaluate position per fragment, never interpolate vertex distances for clipping.
#ifndef LOD_PACK_SHADOW
    uvec4 viewCamera = lodCameraBits(), viewOptions = lodCameraOptions();
    vec3 viewRelative = lodLocalPosition + vec3(lodTileOrigin - ivec3(viewCamera.xyz)) - uintBitsToFloat(viewOptions.xyz);
    float visibleRadius = float((viewOptions.w >> 1u) & 0x7FFFFFu);
    if (dot(viewRelative.xz,viewRelative.xz) > visibleRadius*visibleRadius || abs(viewRelative.y) > visibleRadius) return true;
#endif
    if ((lodCameraOptions().w >> 24u & 1u) == 0u && transitionRejects()) return true;
    uint layer = (materialInfo.z >> 8u) & 3u;
#ifdef LOD_TRANSLUCENT
    if (layer != 2u) return true;
#else
    if (layer == 2u) return true;
#endif
    // farfield.fragDebug bit 1 (measurement only): skip the per-fragment coverage lookups.
    if ((lodCameraOptions().w >> 24u & 1u) != 0u) return false;
    return nativeTerrainCovers() || underlayCovers();
}

// Each higher-level voxel carries one projected block model, so its shape
// and texture repeat scale together with the brick's cell size.
vec2 surfaceCoordinates(bool detail) {
    return detail ? detailCorner : faceCoordinates(materialInfo.y, lodLocalPosition) / float(maskInfo.y & 0x1fffffffu);
}

/** Material color with captured tint and alpha, before light; shade receives the descriptor shade (1 for DETAIL). */
vec4 surfaceAlbedo(vec2 coordinates, vec2 dx, vec2 dy, bool detail, out float shade) {
    vec4 color = lodColor;
    shade = 1.0;
    if (materialInfo.x != 0u) {
        int base = int(materialInfo.x) * 7;
        uvec4 metadata = texelFetch(MaterialFaces, base + 4);
        // Fast path for opaque full-square projected faces (bakedColor & ALPHA_ONE & FULL_BOUNDS & !FAST):
        // skips empty check, bounds clipping, level-0 alpha fetch, and premul alpha division.
        if (!detail && (metadata.x & (16u | 4194304u | 16777216u | 1024u)) == (16u | 4194304u | 16777216u)
                && ((lodCameraOptions().w >> 24u) & 96u) == 0u) {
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
        // Fast path for TINT_ONLY full-square cutout faces (leaves): tint.a carries base.a at every mip level,
        // reducing 3 ModelBakeAtlas fetches (mip-0 alpha + base + tint) to 1 fetch when distant (or 2 up close).
        if (!detail && (metadata.x & (16u | 8388608u | 16777216u | 1024u)) == (16u | 8388608u | 16777216u)
                && ((lodCameraOptions().w >> 24u) & 96u) == 0u) {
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
        // farfield.fragDebug bit 128 (measurement only) takes the full layout even for fast descriptors.
        if (!detail && (metadata.x & 1024u) != 0u && ((lodCameraOptions().w >> 24u) & 128u) == 0u) {
            // Fast descriptor (MaterialTable.FAST): one axis-aligned base layer whose exact corners are in this texel.
            vec2 scale = 1.0 / vec2(float(1u << ((metadata.x >> 11u) & 31u)), float(1u << ((metadata.x >> 16u) & 31u)));
            vec2 low = vec2(float(metadata.z & 65535u), float(metadata.z >> 16u)) * scale;
            vec2 high = vec2(float(metadata.w & 65535u), float(metadata.w >> 16u)) * scale;
            color = sampleLayerData(vec4(low, high.x, low.y), vec4(high, low.x, high.y), coordinates, dx, dy, false);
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
        // farfield.fragDebug bit 32 (measurement only): projected-model faces skip their samples and draw the vertex colour.
        if (!detail && baked != 0u && ((lodCameraOptions().w >> 24u) & 32u) != 0u) { shade = uintBitsToFloat(metadata.y); return vec4(lodColor.rgb, 1.0); }
        if (!detail && baked != 0u) {
            if ((metadata.x & 64u) != 0u) discard;
            vec2 repeated = fract(coordinates);
            vec2 minimum = vec2((metadata.z >> 14u) & 15u, (metadata.z >> 18u) & 15u) / 16.0;
            vec2 maximum = (vec2((metadata.z >> 22u) & 15u, (metadata.z >> 26u) & 15u) + 1.0) / 16.0;
            if (any(lessThan(repeated, minimum)) || any(greaterThan(repeated, maximum))) discard;
            uint slot = baked - 1u;
            vec2 origin = vec2((slot % 64u) * 32u, (slot / 64u) * 16u);
            vec2 pixel = clamp(repeated * 16.0, vec2(.5), vec2(15.5));
            vec2 tintUv = (origin + vec2(16,0) + pixel) / 2048.0;
            if (bakedColor && (metadata.x & 8388608u) != 0u && ((lodCameraOptions().w >> 24u) & 96u) == 0u) {
                vec4 tintSample = textureGrad(ModelBakeAtlas, tintUv, dx / 128.0, dy / 128.0);
                projectedAlpha = (metadata.x & 4194304u) != 0u ? 1.0
                        : max(dot(dx, dx), dot(dy, dy)) < 0.0625 ? textureLod(ModelBakeAtlas, tintUv, 0.0).a : tintSample.a;
                projectedBase = vec4(0.0, 0.0, 0.0, tintSample.a);
                projectedTint = tintSample.rgb;
            } else {
                // MaterialTable.ALPHA_ONE: every level-0 texel is opaque, so this nearest sample would return exactly 1.0.
                // farfield.fragDebug bit 64 (measurement only) samples it anyway.
                projectedAlpha = (metadata.x & 4194304u) != 0u && ((lodCameraOptions().w >> 24u) & 64u) == 0u ? 1.0 : textureLod(ModelBakeAtlas, (origin + pixel) / 2048.0, 0.0).a;
                projectedBase = textureGrad(ModelBakeAtlas, (origin + pixel) / 2048.0, dx / 128.0, dy / 128.0);
                // MaterialTable.UNTINTED: zero tint at every mip, so skipping the sample leaves base + tint * colour unchanged.
                projectedTint = (metadata.x & 2097152u) != 0u ? vec3(0.0)
                        : textureGrad(ModelBakeAtlas, tintUv, dx / 128.0, dy / 128.0).rgb;
            }
            // Also required for opaque models: their projected silhouette is
            // not necessarily a full square, regardless of render layer.
            if (projectedAlpha < .01) discard;
        }
        if (bakedColor) color = vec4((projectedBase.rgb + projectedTint * lodColor.rgb) / max(projectedBase.a,.0001), projectedAlpha);
        else color = sampleLayer(base, coordinates, dx, dy, detail);
        // DETAIL colors already contain native tint, directional shade and AO;
        // their descriptor shade is one, so apply the captured RGB exactly once.
        if (!bakedColor && (detail || (metadata.x & 1u) != 0u)) {
            if (!detail && (metadata.x & 128u) != 0u) color *= explicitTint(texelFetch(MaterialFaces, base + 5).x);
            else color.rgb *= lodColor.rgb;
        }
        if (!bakedColor && (metadata.x & 2u) != 0u) {
            vec4 overlay = sampleLayer(base + 2, coordinates, dx, dy, detail);
            if (detail || (metadata.x & 4u) != 0u) {
                if (!detail && (metadata.x & 128u) != 0u) overlay *= explicitTint(texelFetch(MaterialFaces, base + 5).y);
                else overlay.rgb *= lodColor.rgb;
            }
            float alpha = overlay.a + color.a * (1.0 - overlay.a);
            color.rgb = (overlay.rgb * overlay.a + color.rgb * color.a * (1.0 - overlay.a)) / max(alpha, 0.0001);
            color.a = alpha;
        }
        if (!bakedColor) {
            uvec4 extras=texelFetch(MaterialFaces,base+6);
            for(uint index=0u;index<extras.y;index++) {
                int extraBase=int(extras.x+index*3u);
                vec4 next=sampleExtraLayer(extraBase,coordinates,dx,dy,detail);
                uvec4 extraMeta=texelFetch(ExtraLayers,extraBase+2);
                if(extraMeta.y!=0u) {
                    if((metadata.x & 128u)!=0u)next*=explicitTint(extraMeta.x);
                    else next.rgb*=lodColor.rgb;
                }
                float alpha=next.a+color.a*(1.0-next.a);
                color.rgb=(next.rgb*next.a+color.rgb*color.a*(1.0-next.a))/max(alpha,0.0001);
                color.a=alpha;
            }
        }
        // Custom fluids may supply tint alpha even when their texture is untinted.
        color.a *= lodColor.a;
        if (!detail) shade = uintBitsToFloat(metadata.y);
    }
    return color;
}

#ifdef FARFIELD_ABI_LIBRARY
const float FARFIELD_ALBEDO_SHADE[6] = float[6](0.6, 0.6, 0.5, 1.0, 0.8, 0.8);
/**
 * Unlit surface color for a shader-pack program, after farfieldDiscards. Directional shade and captured AO are
 * left out (the vertex reports them), so DETAIL colors, which already contain vanilla shade, are divided by it.
 */
vec4 farfieldAlbedo() {
    bool detail = (materialInfo.z & (1u << 10u)) != 0u;
    vec2 coordinates = surfaceCoordinates(detail);
    float shade;
    vec4 color = surfaceAlbedo(coordinates, dFdx(coordinates), dFdy(coordinates), detail, shade);
    if (detail) color.rgb /= FARFIELD_ALBEDO_SHADE[min(materialInfo.y, 5u)];
    uint layer = (materialInfo.z >> 8u) & 3u;
    if (layer == 1u && color.a < 0.5) discard;
    if (layer == 0u) color.a = 1.0;
    if (color.a < 0.01) discard;
    return color;
}
#else
void main() {
    if (farfieldDiscards()) discard;
    bool detail = (materialInfo.z & (1u << 10u)) != 0u;
    vec2 coordinates = surfaceCoordinates(detail);
    vec2 dx = dFdx(coordinates), dy = dFdy(coordinates);
    uint layer = (materialInfo.z >> 8u) & 3u;
#ifdef LOD_DEPTH_ONLY
    // The depth pass needs the same silhouette as the color pass, but no RGB,
    // lightmap, AO, overlay color, or fog work. Most distant opaque faces stop
    // here, before sampling a texture at all.
    if (materialInfo.x == 0u) {
        if (layer == 1u && lodColor.a < 0.5) discard;
        return;
    }
    int depthBase = int(materialInfo.x) * 7;
    uvec4 depthMetadata = texelFetch(MaterialFaces, depthBase + 4);
    uint depthBaked = (depthMetadata.x & 1024u) != 0u ? 0u : depthMetadata.z & 16383u;
    bool depthBakedColor = !detail && depthBaked != 0u && (depthMetadata.x & 16u) != 0u;
    float depthProjectedAlpha = 1.0;
    if (!detail && depthBaked != 0u && (depthMetadata.x & (4194304u | 16777216u)) != (4194304u | 16777216u)) {
        if ((depthMetadata.x & 64u) != 0u) discard;
        vec2 repeated = fract(coordinates);
        vec2 minimum = vec2((depthMetadata.z >> 14u) & 15u, (depthMetadata.z >> 18u) & 15u) / 16.0;
        vec2 maximum = (vec2((depthMetadata.z >> 22u) & 15u, (depthMetadata.z >> 26u) & 15u) + 1.0) / 16.0;
        if (any(lessThan(repeated, minimum)) || any(greaterThan(repeated, maximum))) discard;
        uint slot = depthBaked - 1u;
        vec2 origin = vec2((slot % 64u) * 32u, (slot / 64u) * 16u);
        vec2 pixel = clamp(repeated * 16.0, vec2(.5), vec2(15.5));
        if (depthBakedColor && (depthMetadata.x & 8388608u) != 0u && ((lodCameraOptions().w >> 24u) & 96u) == 0u) {
            vec2 tintUv = (origin + vec2(16.0, 0.0) + pixel) * (1.0 / 2048.0);
            depthProjectedAlpha = (depthMetadata.x & 4194304u) != 0u ? 1.0
                    : max(dot(dx, dx), dot(dy, dy)) < 0.0625
                            ? textureLod(ModelBakeAtlas, tintUv, 0.0).a
                            : textureGrad(ModelBakeAtlas, tintUv, dx * (1.0 / 128.0), dy * (1.0 / 128.0)).a;
        } else {
            depthProjectedAlpha = (depthMetadata.x & 4194304u) != 0u ? 1.0 : textureLod(ModelBakeAtlas, (origin + pixel) / 2048.0, 0.0).a;
        }
        if (depthProjectedAlpha < .01) discard;
    }
    if (layer == 1u) {
        float alpha = depthBakedColor ? depthProjectedAlpha : sampleLayer(depthBase, coordinates, dx, dy, detail).a;
        if (!depthBakedColor && (depthMetadata.x & 129u) == 129u)
            alpha *= explicitTint(texelFetch(MaterialFaces, depthBase + 5).x).a;
        if (!depthBakedColor && (depthMetadata.x & 2u) != 0u) {
            float overlay = sampleLayer(depthBase + 2, coordinates, dx, dy, detail).a;
            if ((depthMetadata.x & 132u) == 132u)
                overlay *= explicitTint(texelFetch(MaterialFaces, depthBase + 5).y).a;
            alpha = overlay + alpha * (1.0 - overlay);
        }
        if (!depthBakedColor) {
            uvec4 extras = texelFetch(MaterialFaces, depthBase + 6);
            for (uint index=0u;index<extras.y;index++) {
                int extraBase=int(extras.x+index*3u);
                float nextAlpha=sampleExtraLayer(extraBase,coordinates,dx,dy,detail).a;
                uvec4 extraMeta=texelFetch(ExtraLayers,extraBase+2);
                if ((depthMetadata.x & 128u) != 0u && extraMeta.y != 0u)
                    nextAlpha*=explicitTint(extraMeta.x).a;
                alpha=nextAlpha+alpha*(1.0-nextAlpha);
            }
        }
        if (alpha * lodColor.a < 0.5) discard;
    }
    return;
#endif
    // farfield.fragDebug (measurement only, 0 = normal): 16 flat colour, 4 no material sampling, 2 no AO, 8 no fog.
    uint fragDebug = lodCameraOptions().w >> 24u;
#if !defined(LOD_TRANSLUCENT) && !defined(OIT_ALPHA_ONLY)
    if ((fragDebug & 16u) != 0u) { fragColor = vec4(lodColor.rgb, 1.0); return; }
#endif
    float shade = 1.0;
    vec4 color = (fragDebug & 4u) != 0u ? vec4(lodColor.rgb, 1.0) : surfaceAlbedo(coordinates, dx, dy, detail, shade);
    if (materialInfo.x != 0u) {
        ivec2 light = ivec2(int(materialInfo.z & 15u), int((materialInfo.z >> 4u) & 15u)) * 16;
        color.rgb *= detail ? lodVertexLight : shade
            * ((materialInfo.z & (1u << 11u)) != 0u ? lodVertexLight : sample_lightmap(Lightmap, light).rgb);
    }
    if (layer == 1u && color.a < 0.5) discard;
    if (layer == 0u) color.a = 1.0;
    if (color.a < 0.01) discard;
#if !defined(LOD_TRANSLUCENT) && !defined(LOD_NO_SSAO)
    // Native terrain has already been shaded. DETAIL captures native AO; only
    // shared model faces use SSAO, including level zero. Transparent passes never consume it.
    if (!detail && (fragDebug & 2u) == 0u) color.rgb *= ambientVisibility();
#endif
#if defined(OIT_ALPHA_ONLY)
    executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
#else
#ifdef OIT_ACCUMULATE
    color = sampleColorForAccumulation(color);
    vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
#else
    vec4 fogColor = FogColor;
#endif
    if ((fragDebug & 8u) != 0u) { fragColor = color; return; }
    fragColor = apply_fog(color, lodDistance, lodCylindricalDistance,
        FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
#endif
}
#endif
#endif
