#include <minecraft:texture_sampling.glsl>

#ifndef FARFIELD_PACK_SHADE
#include <minecraft:fog.glsl>
#include <minecraft:oit.glsl>
#include <minecraft:sample_lightmap.glsl>
#else
// xy: clip-space jitter; z: FarField's configured range in blocks.
layout(std140) uniform DistantFrame { vec4 DistantFrameData; };
#endif

layout(location = 0) in vec4 lodColor;
layout(location = 1) in float lodDistance;
layout(location = 2) in vec3 lodLocalPosition;
layout(location = 3) flat in uvec2 maskInfo;
layout(location = 4) in float lodCylindricalDistance;
layout(location = 5) flat in uvec3 materialInfo;
layout(location = 6) in vec2 detailCorner;
layout(location = 7) flat in uint lodTransition;
layout(location = 8) in vec3 lodVertexLight;
layout(location = 9) flat in ivec3 lodTileOrigin;
#ifndef OIT_ALPHA_ONLY
layout(location = 0) out vec4 fragColor;
#endif
uniform usamplerBuffer SectionReadiness;
uniform usamplerBuffer MaterialFaces;
uniform usamplerBuffer ExtraLayers;
uniform usamplerBuffer LodAo;
uniform sampler2D BlockAtlas;
uniform sampler2D Lightmap;
uniform sampler2D ModelBakeAtlas;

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

float ambientVisibility() {
    uvec4 meta = texelFetch(LodAo, 0);
    if (meta.z == 0u) return 1.0;
    ivec2 pixel = clamp(ivec2(gl_FragCoord.xy) / int(meta.w), ivec2(0), ivec2(meta.xy) - 1);
    uvec4 value = texelFetch(LodAo, 1 + pixel.y * int(meta.x) + pixel.x);
    float depth = uintBitsToFloat(value.y);
    if (depth <= 0.0 || gl_FragCoord.z <= 0.0 || abs(gl_FragCoord.z - depth) > max(1e-8, abs(gl_FragCoord.z) * .02)) return 1.0;
    return clamp(uintBitsToFloat(value.x), 0.0, 1.0);
}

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
    if ((texelFetch(SectionReadiness, 1).w & 1u) == 0u) return nearest;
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
    int span = int(maskInfo.y);
    chunk = clamp(chunk, ivec2(0), ivec2(span - 1));
    ivec2 worldChunk = lodTileOrigin.xz / 16 + chunk;
    vec2 horizontal = vec2(sectionDistance(worldChunk.x, cameraInteger.x, cameraFraction.x),
                           sectionDistance(worldChunk.y, cameraInteger.z, cameraFraction.z));
    if (dot(horizontal, horizontal) >= radius * radius) return false;
    uvec4 ready = texelFetch(SectionReadiness, int(maskInfo.x) + chunk.y * span + chunk.x);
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
    uvec4 cameraBits = texelFetch(SectionReadiness, 0);
    ivec3 cameraInteger = ivec3(cameraBits.xyz);
    vec3 cameraFraction = uintBitsToFloat(texelFetch(SectionReadiness, 1).xyz);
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

// farfield.estimateUnderlay: bits 64..127 mark sections drawn by an estimate's ready descendants beneath it.
// Only tiles of at most 8 chunks carry them. A face on a section boundary belongs to the cell behind it, so an
// estimate's ground over a section real terrain owns is clipped, while its walls next to uncovered sections stay.
bool underlayCovers() {
    if (maskInfo.x == 0u || maskInfo.y > 8u) return false;
    uint face = materialInfo.y;
    vec3 inward = face == 0u ? vec3(0.01, 0.0, 0.0) : face == 1u ? vec3(-0.01, 0.0, 0.0)
                : face == 2u ? vec3(0.0, 0.01, 0.0) : face == 3u ? vec3(0.0, -0.01, 0.0)
                : face == 4u ? vec3(0.0, 0.0, 0.01) : vec3(0.0, 0.0, -0.01);
    vec3 owner = lodLocalPosition + inward;
    int span = int(maskInfo.y);
    ivec2 chunk = clamp(ivec2(floor(owner.xz / 16.0)), ivec2(0), ivec2(span - 1));
    int section = int(floor(owner.y / 16.0)) + 1;
    if (section < 0 || section >= 64) return false;
    uvec4 bits = texelFetch(SectionReadiness, int(maskInfo.x) + chunk.y * span + chunk.x);
    return ((section < 32 ? bits.z : bits.w) & (1u << uint(section & 31))) != 0u;
}

void main() {
    // Large parent quads may cross the boundary with all corners outside it.
    // Evaluate position per fragment, never interpolate vertex distances for clipping.
#ifndef LOD_PACK_SHADOW
    uvec4 viewCamera = texelFetch(SectionReadiness, 0), viewOptions = texelFetch(SectionReadiness, 1);
    vec3 viewRelative = lodLocalPosition + vec3(lodTileOrigin - ivec3(viewCamera.xyz)) - uintBitsToFloat(viewOptions.xyz);
    float visibleRadius = float(viewOptions.w >> 1u);
    if (dot(viewRelative.xz,viewRelative.xz) > visibleRadius*visibleRadius || abs(viewRelative.y) > visibleRadius) discard;
#endif
    if (transitionRejects()) discard;
    bool detail = (materialInfo.z & (1u << 10u)) != 0u;
    // Each higher-level voxel carries one projected block model, so its shape
    // and texture repeat scale together with the brick's cell size.
    vec2 coordinates = detail ? detailCorner : faceCoordinates(materialInfo.y, lodLocalPosition) / float(maskInfo.y);
    vec2 dx = dFdx(coordinates), dy = dFdy(coordinates);
    uint layer = (materialInfo.z >> 8u) & 3u;
#ifdef LOD_TRANSLUCENT
    if (layer != 2u) discard;
#else
    if (layer == 2u) discard;
#endif
    if (nativeTerrainCovers() || underlayCovers()) {
        discard;
    }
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
    uint depthBaked = depthMetadata.z & 16383u;
    bool depthBakedColor = !detail && depthBaked != 0u && (depthMetadata.x & 16u) != 0u;
    float depthProjectedAlpha = 1.0;
    if (!detail && depthBaked != 0u) {
        if ((depthMetadata.x & 64u) != 0u) discard;
        vec2 repeated = fract(coordinates);
        vec2 minimum = vec2((depthMetadata.z >> 14u) & 15u, (depthMetadata.z >> 18u) & 15u) / 16.0;
        vec2 maximum = (vec2((depthMetadata.z >> 22u) & 15u, (depthMetadata.z >> 26u) & 15u) + 1.0) / 16.0;
        if (any(lessThan(repeated, minimum)) || any(greaterThan(repeated, maximum))) discard;
        uint slot = depthBaked - 1u;
        vec2 origin = vec2((slot % 64u) * 32u, (slot / 64u) * 16u);
        vec2 pixel = clamp(repeated * 16.0, vec2(.5), vec2(15.5));
        depthProjectedAlpha = textureLod(ModelBakeAtlas, (origin + pixel) / 2048.0, 0.0).a;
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
    vec4 color = lodColor;
    if (materialInfo.x != 0u) {
        int base = int(materialInfo.x) * 7;
        uvec4 metadata = texelFetch(MaterialFaces, base + 4);
        uint baked = metadata.z & 16383u;
        bool bakedColor = !detail && baked != 0u && (metadata.x & 16u) != 0u;
        vec4 projectedBase = vec4(0);
        vec3 projectedTint = vec3(0);
        float projectedAlpha = 1.0;
        if (!detail && baked != 0u) {
            if ((metadata.x & 64u) != 0u) discard;
            vec2 repeated = fract(coordinates);
            vec2 minimum = vec2((metadata.z >> 14u) & 15u, (metadata.z >> 18u) & 15u) / 16.0;
            vec2 maximum = (vec2((metadata.z >> 22u) & 15u, (metadata.z >> 26u) & 15u) + 1.0) / 16.0;
            if (any(lessThan(repeated, minimum)) || any(greaterThan(repeated, maximum))) discard;
            uint slot = baked - 1u;
            vec2 origin = vec2((slot % 64u) * 32u, (slot / 64u) * 16u);
            vec2 pixel = clamp(repeated * 16.0, vec2(.5), vec2(15.5));
            projectedAlpha = textureLod(ModelBakeAtlas, (origin + pixel) / 2048.0, 0.0).a;
            projectedBase = textureGrad(ModelBakeAtlas, (origin + pixel) / 2048.0, dx / 128.0, dy / 128.0);
            projectedTint = textureGrad(ModelBakeAtlas, (origin + vec2(16,0) + pixel) / 2048.0, dx / 128.0, dy / 128.0).rgb;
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
        ivec2 light = ivec2(int(materialInfo.z & 15u), int((materialInfo.z >> 4u) & 15u)) * 16;
#ifdef FARFIELD_PACK_SHADE
        // The authored pack receives albedo, captured tint and static AO, then
        // applies its own block/sky light and atmospheric response.
        color.rgb *= detail ? vec3(1) : vec3(uintBitsToFloat(metadata.y));
#else
        color.rgb *= detail ? lodVertexLight : uintBitsToFloat(metadata.y)
            * ((materialInfo.z & (1u << 11u)) != 0u ? lodVertexLight : sample_lightmap(Lightmap, light).rgb);
#endif
    }
    if (layer == 1u && color.a < 0.5) discard;
    if (layer == 0u) color.a = 1.0;
    if (color.a < 0.01) discard;
#if !defined(LOD_TRANSLUCENT) && !defined(FARFIELD_PACK_SHADE)
    // Native terrain has already been shaded. DETAIL captures native AO; only
    // coarse proxies use additional SSAO. Transparent passes never consume it.
    if (!detail) color.rgb *= ambientVisibility();
#endif
#ifdef FARFIELD_PACK_SHADE
    uvec4 camera = texelFetch(SectionReadiness, 0);
    vec3 cameraFraction = uintBitsToFloat(texelFetch(SectionReadiness, 1).xyz);
    vec3 relative = lodLocalPosition + vec3(lodTileOrigin - ivec3(camera.xyz)) - cameraFraction;
    vec3 normal = materialInfo.y == 0u ? vec3(-1,0,0) : materialInfo.y == 1u ? vec3(1,0,0)
                : materialInfo.y == 2u ? vec3(0,-1,0) : materialInfo.y == 3u ? vec3(0,1,0)
                : materialInfo.y == 4u ? vec3(0,0,-1) : vec3(0,0,1);
    vec2 lm = detail ? lodVertexLight.xy : vec2(float(materialInfo.z & 15u), float((materialInfo.z >> 4u) & 15u)) / 15.0;
    uint stateId = materialInfo.x == 0u ? 0u : texelFetch(MaterialFaces, int(materialInfo.x) * 7 + 5).z;
    fragColor = farfieldPackShade(color, relative, normal, lm, stateId, lodDistance);
#elif defined(OIT_ALPHA_ONLY)
    executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
#else
#ifdef OIT_ACCUMULATE
    color = sampleColorForAccumulation(color);
    vec4 fogColor = vec4(FogColor.rgb * color.a, FogColor.a);
#else
    vec4 fogColor = FogColor;
#endif
    fragColor = apply_fog(color, lodDistance, lodCylindricalDistance,
        FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, fogColor);
#endif
}
