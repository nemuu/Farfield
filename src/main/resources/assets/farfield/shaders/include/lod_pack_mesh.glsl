// Shared single-warp VK_EXT_mesh_shader (Mesh-Only + perprimitiveEXT) body for adapted shader-pack
// distant opaque terrain passes. Included by TerrainAbiAdapter.opaqueMesh(...) after pack uniform bindings,
// dummy ABI globals, and ff_packMesh* callback definitions (#ifndef FF_PACK_FRAGMENT_STAGE).

layout(local_size_x = 32, local_size_y = 1, local_size_z = 1) in;
layout(triangles) out;
layout(max_vertices = 32, max_primitives = 16) out;

#ifdef LOD_EARLY_Z_SOLID
#define LOD_PACK_SOLID_COMPACT_IO
#endif
#if defined(FF_VISIBILITY_BUFFER) && (defined(LOD_PACK_SOLID_COMPACT_IO) || defined(FF_CUTOUT_VIS_PASS))
#define FF_MESH_VIS_IO 1
#endif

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
layout(set = 0, binding = BIND_GeometryPages) uniform usamplerBuffer GeometryPages;
layout(set = 0, binding = BIND_QuadRecords0) uniform usamplerBuffer QuadRecords0;
layout(set = 0, binding = BIND_QuadRecords1) uniform usamplerBuffer QuadRecords1;
layout(set = 0, binding = BIND_QuadRecords2) uniform usamplerBuffer QuadRecords2;
layout(set = 0, binding = BIND_QuadRecords3) uniform usamplerBuffer QuadRecords3;

layout(std140, set = 0, binding = BIND_DistantFrame) uniform DistantFrame {
    vec4 DistantFrameData;
    vec4 DistantOrigin;
};

layout(buffer_reference, std430, buffer_reference_align = 8) readonly buffer _FfMeshletBuf {
    uvec2 items[];
};
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer _FfPackMetaBuf {
    uvec4 entries[];
};
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer _FfTransBuf {
    uvec4 entries[];
};
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer _FfInstBuf {
    uint words[];
};
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer _FfTexelBuf {
    uvec4 texels[];
};

layout(push_constant) uniform PackMeshParams {
    uvec2 meshletAddr;
    uvec2 transAddr;
    uvec2 instAddr;
    uvec2 metaAddr;
    uint batchSlot;
    uint flags;
    uvec2 pagesAddr;
    uvec2 slab0Addr;
    uvec2 slab1Addr;
    uvec2 slab2Addr;
    uvec2 slab3Addr;
} ffParams;

#if defined(FF_MESH_VIS_IO)
layout(location = 0) out vec4 ff_vtxVis[32];
perprimitiveEXT layout(location = 1) flat out uvec2 ff_primVis[16];
#elif defined(LOD_PACK_SOLID_COMPACT_IO)
layout(location = 0) out vec4 ff_vtxRelFog[32];
layout(location = 1) out vec4 ff_vtxUvLight[32];
perprimitiveEXT layout(location = 2) flat out uvec4 ff_primSolid[16];
#else
layout(location = 0) out vec4 ff_vtxRelFog[32];
layout(location = 1) out vec4 lodColor[32];
layout(location = 2) out vec4 ff_vtxLocalSky[32];
layout(location = 3) out vec4 ff_vtxDetailCandle[32];
perprimitiveEXT layout(location = 4) flat out uvec4 ff_primDisc0[16];
perprimitiveEXT layout(location = 5) flat out uvec4 ff_primDisc1[16];
perprimitiveEXT layout(location = 6) flat out uvec2 ff_primDisc2[16];
#endif

const vec2 FF_CORNER_UV[4] = vec2[4](vec2(0, 0), vec2(1, 0), vec2(1, 1), vec2(0, 1));
const vec3 FF_FACE_NORMALS[6] = vec3[6](vec3(-1, 0, 0), vec3(1, 0, 0), vec3(0, -1, 0), vec3(0, 1, 0), vec3(0, 0, -1), vec3(0, 0, 1));
const float FF_FACE_SHADE[6] = float[6](0.6, 0.6, 0.5, 1.0, 0.8, 0.8);

uvec4 ffCachedGeometryPage;
uint ffCachedGeometryPageIndex = 0xffffffffu;

uvec4 ffPhysicalGeometryTexel(uint slab, uint word) {
    int texel = int(word >> 2u);
    if ((ffParams.flags & 8u) != 0u) {
        uvec2 addr = slab == 0u ? ffParams.slab0Addr
                   : (slab == 1u ? ffParams.slab1Addr
                   : (slab == 2u ? ffParams.slab2Addr : ffParams.slab3Addr));
        return _FfTexelBuf(addr).texels[texel];
    }
    if (slab == 0u) return texelFetch(QuadRecords0, texel);
    if (slab == 1u) return texelFetch(QuadRecords1, texel);
    if (slab == 2u) return texelFetch(QuadRecords2, texel);
    return texelFetch(QuadRecords3, texel);
}

uvec4 ffGeometryTexel(uint address, uvec2 geomInfo) {
    if ((geomInfo.x & 0x80000000u) != 0u)
        return ffPhysicalGeometryTexel((geomInfo.x >> 29u) & 3u, address & 0x1fffffffu);
    uint pageIndex = address >> 14u;
    if (pageIndex != ffCachedGeometryPageIndex) {
        ffCachedGeometryPage = ((ffParams.flags & 8u) != 0u)
            ? _FfTexelBuf(ffParams.pagesAddr).texels[pageIndex]
            : texelFetch(GeometryPages, int(pageIndex));
        ffCachedGeometryPageIndex = pageIndex;
    }
    uvec4 page = ffCachedGeometryPage;
    return ffPhysicalGeometryTexel(page.x, page.y + (address & 16383u));
}

uint ffGeometryWord(uint address, uvec2 geomInfo) {
    return ffGeometryTexel(address, geomInfo)[address & 3u];
}

uint ffGeometryCornerColor(uint address, uint format, uint baseWords, uint corner, uint baseColor, uvec2 geomInfo) {
    if ((format & 32u) != 0u) {
        uint bit = corner * 24u, word = bit >> 5u, shift = bit & 31u;
        uint rgb = ffGeometryWord(address + baseWords + word, geomInfo) >> shift;
        if (shift > 8u) rgb |= ffGeometryWord(address + baseWords + word + 1u, geomInfo) << (32u - shift);
        return (baseColor & 0xff000000u) | (rgb & 0xffffffu);
    }
    return ffGeometryWord(address + ((format & 3u) == 3u ? 8u : baseWords) + corner, geomInfo);
}

uvec2 ffGeometryPair(uint address, uvec2 geomInfo) {
    uvec4 a = ffGeometryTexel(address, geomInfo);
    return (address & 2u) == 0u ? a.xy : a.zw;
}

uvec4 ffGeometryFour(uint address, uvec2 geomInfo) {
    uvec4 a = ffGeometryTexel(address, geomInfo);
    uint lane = address & 3u;
    if (lane == 0u) return a;
    uvec4 b = ffGeometryTexel(address + 4u, geomInfo);
    if (lane == 1u) return uvec4(a.yzw, b.x);
    if (lane == 2u) return uvec4(a.zw, b.xy);
    return uvec4(a.w, b.xyz);
}

uvec4 ffGeometryThree(uint address, uvec2 geomInfo) {
    uvec4 a = ffGeometryTexel(address, geomInfo);
    uint lane = address & 3u;
    if (lane == 0u) return uvec4(a.xyz, 0u);
    if (lane == 1u) return uvec4(a.yzw, 0u);
    uvec4 b = ffGeometryTexel(address + 2u, geomInfo);
    return lane == 2u ? uvec4(a.zw, b.x, 0u) : uvec4(a.w, b.xy, 0u);
}

uint ffLodGeometryPaletteBase(uvec2 geomInfo) {
    uint offset = geomInfo.y >> 8u;
    return geomInfo.x + (offset != 0u ? offset : ffGeometryWord(geomInfo.x, geomInfo));
}

uint ffLodGeometryInlineTint(uvec2 record, uvec2 geomInfo) {
    if ((geomInfo.y & 128u) != 0u) return 0xff000000u | (geomInfo.y >> 8u);
    return ffGeometryWord(ffLodGeometryPaletteBase(geomInfo) + (record.y >> 29u), geomInfo);
}

int ffLodOriginalQuad(int visible, uint transition, uvec3 faceCounts) {
    if ((transition & 1024u) != 0u) {
        uint v = uint(visible);
        uint t0 = faceCounts.x & 32767u;
        uint t1 = faceCounts.y & 32767u;
        uint off = v < t0 ? ((faceCounts.x >> 15u) & 32767u)
                 : (v < t1 ? ((faceCounts.y >> 15u) & 32767u) : (faceCounts.z & 32767u));
        return visible + int(off);
    }
    return visible;
}

#ifndef LOD_PACK_SOLID_COMPACT_IO
float ffSectionOffset(int section, int cameraInteger, float cameraFraction) {
    int lower = section * 16 - cameraInteger - 1;
    int upper = lower + 18;
    return float(lower > 0 ? lower : min(upper, 0)) - cameraFraction;
}

bool ffColumnCovers(ivec2 chunk, int firstSection, int lastSection, int span,
                    ivec3 cameraInteger, vec3 cameraFraction, float radius,
                    ivec3 tileOrigin, uint maskBase) {
    ivec2 worldChunk = tileOrigin.xz / 16 + chunk;
    vec2 horizontal = vec2(ffSectionOffset(worldChunk.x, cameraInteger.x, cameraFraction.x),
                           ffSectionOffset(worldChunk.y, cameraInteger.z, cameraFraction.z));
    if (dot(horizontal, horizontal) >= radius * radius) return false;
    uvec4 ready = texelFetch(SectionReadiness, int(maskBase) + (chunk.y * span + chunk.x) * 2);
    int brickSection = tileOrigin.y / 16 - 1;
    for (int section = firstSection; section <= lastSection; section++) {
        if (section < 0 || section >= 128 || (ready[section >> 5] & (1u << uint(section & 31))) == 0u
                || abs(ffSectionOffset(brickSection + section, cameraInteger.y, cameraFraction.y)) >= radius) return false;
    }
    return true;
}

bool ffQuadMayBeDiscarded(vec3 cornerPos, ivec3 tileOrigin, uvec2 mInfo, uvec4 cameraBits, uvec4 cameraOptions) {
    vec3 relative = cornerPos + vec3(tileOrigin - ivec3(cameraBits.xyz)) - uintBitsToFloat(cameraOptions.xyz);
    float horizontal = length(relative.xz), visible = float(((cameraOptions.w >> 1u) & 0x7FFFFFu)) - 48.0;
    if (horizontal > visible || abs(relative.y) > visible) return true;
    float native = uintBitsToFloat(cameraBits.w) + 48.0;
    return mInfo.x != 0u && horizontal < native && abs(relative.y) < native;
}

bool ffQuadDiscarded(vec3 low, vec3 high, ivec3 tileOrigin, uvec2 mInfo, uvec4 cameraBits, uvec4 cameraOptions) {
    ivec3 cameraInteger = ivec3(cameraBits.xyz);
    vec3 cameraFraction = uintBitsToFloat(cameraOptions.xyz);
    vec3 offset = vec3(tileOrigin - cameraInteger) - cameraFraction;
    vec3 relativeLow = low + offset, relativeHigh = high + offset;
    float visible = float(((cameraOptions.w >> 1u) & 0x7FFFFFu)) + 0.5;
    vec2 nearest = clamp(vec2(0), relativeLow.xz, relativeHigh.xz);
    if (dot(nearest, nearest) > visible * visible || relativeLow.y > visible || relativeHigh.y < -visible) return true;
    if (mInfo.x == 0u) return false;
    int span = int((mInfo.y & 0x1fffffffu) << ((mInfo.y >> 29u) & 1u));
    ivec2 firstChunk = clamp(ivec2(floor((low.xz - 0.01) / 16.0)), ivec2(0), ivec2(span - 1));
    ivec2 lastChunk = clamp(ivec2(floor((high.xz + 0.01) / 16.0)), ivec2(0), ivec2(span - 1));
    int firstSection = int(floor((low.y - 0.01) / 16.0)) + 1, lastSection = int(floor((high.y + 0.01) / 16.0)) + 1;
    if (any(greaterThan(lastChunk - firstChunk, ivec2(2))) || lastSection - firstSection > 3) return false;
    float radius = uintBitsToFloat(cameraBits.w);
    for (int z = firstChunk.y; z <= lastChunk.y; z++)
        for (int x = firstChunk.x; x <= lastChunk.x; x++)
            if (!ffColumnCovers(ivec2(x, z), firstSection, lastSection, span, cameraInteger, cameraFraction, radius, tileOrigin, mInfo.x))
                return false;
    return true;
}
#endif

vec3 ffNormalPosition(uvec4 first, uvec4 second, int corner) {
    if (corner == 0) return vec3(first.x & 65535u, first.x >> 16u, first.y & 65535u) / 16.0;
    if (corner == 1) return vec3(first.y >> 16u, first.z & 65535u, first.z >> 16u) / 16.0;
    if (corner == 2) return vec3(first.w & 65535u, first.w >> 16u, second.x & 65535u) / 16.0;
    return vec3(second.x >> 16u, second.y & 65535u, second.y >> 16u) / 16.0;
}

vec3 ffPrecisePosition(uvec4 first, uvec4 second, int corner) {
    ivec3 base = ivec3(int(first.x << 16u) >> 16, int(first.x) >> 16, int(first.y << 16u) >> 16);
    uint packed = corner == 0 ? first.z : corner == 1 ? first.w : corner == 2 ? second.x : second.y;
    vec3 local = vec3(packed & 1023u, (packed >> 10u) & 1023u, (packed >> 20u) & 1023u) / 512.0 - 0.5;
    return vec3(base) + local;
}

vec3 ffRectangleVertex(vec3 base, float u, float v, float scale, uint face, int corner) {
    vec2 st = FF_CORNER_UV[corner];
    vec3 offset;
    if (face == 0u) offset = vec3(0, st.y * u, st.x * v);
    else if (face == 1u) offset = vec3(0, st.y * u, (1.0 - st.x) * v);
    else if (face == 2u) offset = vec3(st.y * v, 0, (1.0 - st.x) * u);
    else if (face == 3u) offset = vec3(st.y * v, 0, st.x * u);
    else if (face == 4u) offset = vec3((1.0 - st.x) * u, st.y * v, 0);
    else offset = vec3(st.x * u, st.y * v, 0);
    return (base + offset) * scale;
}

vec3 ffRectanglePosition(uvec4 record, uint face, int corner) {
    return ffRectangleVertex(
        vec3(record.x & 1023u, (record.x >> 10u) & 1023u, (record.x >> 20u) & 1023u),
        float(((record.x >> 30u) | (record.y << 2u)) & 1023u),
        float((record.y >> 8u) & 1023u),
        float(1u << ((record.y >> 18u) & 15u)) / 16.0,
        face, corner);
}

vec3 ffGridPosition(uint packed, uint face, int corner) {
    return ffRectangleVertex(
        vec3(packed & 31u, (packed >> 5u) & 31u, (packed >> 10u) & 31u),
        float(((packed >> 15u) & 31u) + 1u),
        float(((packed >> 20u) & 31u) + 1u),
        float(1u << ((packed >> 25u) & 15u)) / 16.0,
        face, corner);
}

vec3 ffGridCellPosition(uint packed, uint face, int corner) {
    vec3 base = vec3(packed & 31u, (packed >> 5u) & 31u, (packed >> 10u) & 31u);
    base[int(face >> 1u)] += float(face & 1u);
    return ffRectangleVertex(
        base,
        float(((packed >> 15u) & 31u) + 1u),
        float(((packed >> 20u) & 31u) + 1u),
        float(1u << ((packed >> 25u) & 15u)) / 16.0,
        face, corner);
}

#if defined(FF_MESH_VIS_IO)
vec2 ffSolidFaceCoordinates(uint face, vec3 p) {
    if (face == 0u) return p.zy;
    if (face == 1u) return vec2(-p.z, p.y);
    if (face == 2u) return vec2(-p.z, p.x);
    if (face == 3u) return p.zx;
    if (face == 4u) return vec2(-p.x, p.y);
    return p.xy;
}
#elif defined(LOD_PACK_SOLID_COMPACT_IO)
vec2 ffSolidFaceCoordinates(uint face, vec3 p) {
    if (face == 0u) return p.zy;
    if (face == 1u) return vec2(-p.z, p.y);
    if (face == 2u) return vec2(-p.z, p.x);
    if (face == 3u) return p.zx;
    if (face == 4u) return vec2(-p.x, p.y);
    return p.xy;
}
#endif

uint ffOutcode(vec4 clip) {
    uint c = 0u;
    if (clip.x < -clip.w) c |= 1u;
    if (clip.x > clip.w)  c |= 2u;
    if (clip.y < -clip.w) c |= 4u;
    if (clip.y > clip.w)  c |= 8u;
    if (clip.z < 0.0)     c |= 16u;
    if (clip.z > clip.w)  c |= 32u;
    if (clip.w <= 0.0)    c |= 64u;
    return c;
}

void main() {
    uint lane = gl_LocalInvocationIndex;

    uvec2 slice0 = uvec2(0u);
    uvec2 item0 = uvec2(0u);
    if (lane == 0u) {
        slice0 = _FfPackMetaBuf(ffParams.metaAddr).entries[1u + ffParams.batchSlot * 2u + 1u].xy;
        uint m = gl_WorkGroupID.y * gl_NumWorkGroups.x + gl_WorkGroupID.x;
        if (m < slice0.y) {
            item0 = _FfMeshletBuf(ffParams.meshletAddr).items[slice0.x + m];
        } else {
            item0.y = 0xffffffffu;
        }
    }

    mat4 vp;
    vec2 jitterScale;
    vec2 screenSize;
    ff_packMeshHeader(lane, vp, jitterScale, screenSize);

    uvec4 camBits1 = uvec4(0u);
    uvec4 camOpts1 = uvec4(0u);
    if (lane == 1u) {
        camBits1 = lodCameraBits();
        camOpts1 = lodCameraOptions();
    }

    uvec2 item = subgroupBroadcast(item0, 0u);
    if (item.y == 0xffffffffu) {
        SetMeshOutputsEXT(0u, 0u);
        return;
    }

    uvec4 hCamBits = subgroupBroadcast(camBits1, 1u);
    uvec4 hCamOpts = subgroupBroadcast(camOpts1, 1u);
    uint inst = item.x;
    uint qStart = item.y & 0x00ffffffu;
    uint outQuads = item.y >> 24u;

    uint instWord = 0u;
    if (lane < 7u) {
        instWord = _FfInstBuf(ffParams.instAddr).words[inst * 7u + lane];
    } else if (lane < 11u) {
        instWord = _FfTransBuf(ffParams.transAddr).entries[inst][lane - 7u];
    }

    ivec3 hTileOrigin = ivec3(
        int(subgroupBroadcast(instWord, 0u)),
        int(subgroupBroadcast(instWord, 1u)),
        int(subgroupBroadcast(instWord, 2u)));
    uvec2 hMaskInfo = uvec2(subgroupBroadcast(instWord, 3u), subgroupBroadcast(instWord, 4u));
    uvec2 hGeomInfo = uvec2(subgroupBroadcast(instWord, 5u), subgroupBroadcast(instWord, 6u));
    uint hTransition = subgroupBroadcast(instWord, 7u);
    uvec3 hFaceCounts = uvec3(
        subgroupBroadcast(instWord, 8u),
        subgroupBroadcast(instWord, 9u),
        subgroupBroadcast(instWord, 10u));

    uint baseIdx0 = qStart;
    bool contiguous0 = true;
    if (lane == 0u && (hTransition & 1024u) != 0u) {
        uint raw0 = uint(ffLodOriginalQuad(int(qStart), hTransition, hFaceCounts));
        uint raw1 = outQuads > 1u
                ? uint(ffLodOriginalQuad(int(qStart + outQuads - 1u), hTransition, hFaceCounts))
                : raw0;
        contiguous0 = (raw1 - raw0) == (outQuads - 1u);
        if (contiguous0) baseIdx0 = raw0;
    }
    uint baseIdx = subgroupBroadcast(baseIdx0, 0u);
    bool meshletContiguous = subgroupBroadcast(contiguous0, 0u);

    vec3 tileOffset = vec3(hTileOrigin - ivec3(hCamBits.xyz)) - uintBitsToFloat(hCamOpts.xyz);
    uint flags = ffParams.flags;
    uint wgFormat = hGeomInfo.y & 127u;

    uint qLocal = lane >> 2u;
    uint corner = lane & 3u;
    bool isLeader = (corner == 0u);
    uint sgLeader = gl_SubgroupInvocationID & ~3u;
    bool qValid = qLocal < outQuads;

    // Dedicated DIRECT_8B (82) / DIRECT_8B_CELL (114) fast path:
    // coalesce record reads, run pre-cull before MaterialFaces/palette/lighting, and emit perprimitiveEXT outputs.
    if (wgFormat == 82u || wgFormat == 114u) {
        bool meshletNoInward = false;
        if ((flags & 4u) != 0u && meshletContiguous && (baseIdx & 7u) == 0u && (hGeomInfo.y >> 12u) > 0u) {
            uvec2 mDesc0 = uvec2(0u);
            if (lane == 0u) {
                uint tailStart = hGeomInfo.x + (hGeomInfo.y >> 12u) - 1u;
                uint ctrl = ffGeometryWord(tailStart, hGeomInfo);
                if ((ctrl & 0x00100000u) != 0u) {
                    uint meshletBase = tailStart + (((ctrl & 0x7ffu) + 2u) & ~1u);
                    mDesc0 = ffGeometryPair(meshletBase + (baseIdx >> 3u) * 2u, hGeomInfo);
                }
            }
            uvec2 mDesc = subgroupBroadcast(mDesc0, 0u);
            if ((mDesc.y & 0x80000000u) != 0u) {
                meshletNoInward = (mDesc.y & (1u << 14u)) != 0u;
                uint expBitsM = (hGeomInfo.y >> 8u) & 15u;
                float mScale = float(1u << expBitsM) / 16.0;
                vec3 mBase = tileOffset + DistantOrigin.xyz;
                vec3 mMin = vec3(mDesc.x & 63u, (mDesc.x >> 6u) & 63u, (mDesc.x >> 12u) & 63u) * mScale + mBase;
                vec3 mMax = vec3((mDesc.x >> 18u) & 63u, (mDesc.x >> 24u) & 63u, mDesc.y & 63u) * mScale + mBase;
                if ((flags & 2u) != 0u) {
                    vec3 nearM = clamp(vec3(0.0), mMin, mMax);
                    bool farM = dot(nearM, nearM) > 17424.0;
                    if (farM && dot(DistantOrigin.xyz, DistantOrigin.xyz) == 0.0) {
                        uint faceMask = ((mDesc.x >> 30u) & 3u) | (((mDesc.y >> 6u) & 15u) << 2u);
                        uint visFaces = (mMax.x >= -1e-3 ? 1u : 0u) | (mMin.x <= 1e-3 ? 2u : 0u)
                                      | (mMax.y >= -1e-3 ? 4u : 0u) | (mMin.y <= 1e-3 ? 8u : 0u)
                                      | (mMax.z >= -1e-3 ? 16u : 0u) | (mMin.z <= 1e-3 ? 32u : 0u);
                        if ((faceMask & visFaces) == 0u) {
                            SetMeshOutputsEXT(0u, 0u);
                            return;
                        }
                    } else {
                        mMin -= vec3(0.5);
                        mMax += vec3(0.5);
                    }
                    if (farM) {
                        mMin -= vec3(0.0625);
                        mMax += vec3(0.0625);
                    }
                    uint mOc = 0u;
                    if (lane < 8u) {
                        vec3 cPos = vec3((lane & 1u) != 0u ? mMax.x : mMin.x,
                                         (lane & 2u) != 0u ? mMax.y : mMin.y,
                                         (lane & 4u) != 0u ? mMax.z : mMin.z);
                        vec4 mClip = vp * vec4(cPos, 1.0);
                        mClip.xy += jitterScale * mClip.w;
                        mOc = ffOutcode(mClip);
                    }
                    mOc &= subgroupShuffleXor(mOc, 1u);
                    mOc &= subgroupShuffleXor(mOc, 2u);
                    mOc &= subgroupShuffleXor(mOc, 4u);
                    if (subgroupBroadcast(mOc, 0u) != 0u) {
                        SetMeshOutputsEXT(0u, 0u);
                        return;
                    }
                }
            }
        }
        uint grid = 0u;
        uint metadata = 0u;
        float inward = 0.0;
        uint tintIdx = 0u;

        if (isLeader && qValid) {
            int quadIndex = meshletContiguous
                    ? int(baseIdx + qLocal)
                    : ffLodOriginalQuad(int(baseIdx + qLocal), hTransition, hFaceCounts);
            uvec2 record = ffGeometryPair(hGeomInfo.x + uint(quadIndex) * 2u, hGeomInfo);
            uint expBits = (hGeomInfo.y >> 8u) & 15u;
            grid = (record.x & 0x1ffffffu) | (expBits << 25u);
            metadata = record.y & 0x1fffffffu;
            uint face = (metadata >> 24u) & 7u;
            uint matId = metadata & 16383u;
            tintIdx = ((record.x >> 25u) & 127u) | ((record.y >> 29u) << 7u);

            if (!meshletNoInward && (metadata & 16384u) != 0u) {
                uvec4 model = texelFetch(MaterialFaces, int(matId) * 7 + 4);
                if ((model.x & 33554432u) != 0u) {
                    float scale = (model.x & 67108864u) != 0u ? 1.0 : float(hMaskInfo.y & 0x1fffffffu);
                    float rawInward = uintBitsToFloat(model.w) * scale;
                    inward = (face & 1u) == 0u ? rawInward : -rawInward;
                }
            }

            if ((flags & 2u) != 0u && dot(DistantOrigin.xyz, DistantOrigin.xyz) == 0.0) {
                vec3 p0 = wgFormat == 114u ? ffGridCellPosition(grid, face, 0) : ffGridPosition(grid, face, 0);
                p0[int(face >> 1u)] += inward;
                vec3 rel0 = p0 + tileOffset;
                if (dot(rel0, rel0) > 17424.0) {
                    if ((face == 0u && rel0.x < -1e-3) || (face == 1u && rel0.x > 1e-3)
                            || (face == 2u && rel0.y < -1e-3) || (face == 3u && rel0.y > 1e-3)
                            || (face == 4u && rel0.z < -1e-3) || (face == 5u && rel0.z > 1e-3)) {
                        qValid = false;
                    }
                }
            }
#ifdef FF_CUTOUT_VIS_PASS
            if (qValid && ((metadata >> 27u) & 3u) == 1u && (metadata & 32768u) != 0u) {
                float expScaleD = float(1u << ((hGeomInfo.y >> 8u) & 15u)) * 0.0625;
                vec3 gBaseD = vec3(grid & 31u, (grid >> 5u) & 31u, (grid >> 10u) & 31u);
                if (wgFormat == 114u) gBaseD[int(face >> 1u)] += float(face & 1u);
                vec3 cellCenter = (gBaseD + vec3(0.5)) * expScaleD + tileOffset + DistantOrigin.xyz;
                float centerDepth = -(mat3(ModelViewMat) * cellCenter + ModelViewMat[3].xyz).z;
                if (centerDepth > 1.0 && abs(ProjMat[1][1]) < centerDepth * 0.00296) {
                    qValid = false;
                }
            }
#endif
#if !defined(LOD_PACK_SOLID_COMPACT_IO) && !defined(FF_CUTOUT_VIS_PASS)
            if (qValid && DistantFrameData.w > 0.5) {
                vec3 p0 = wgFormat == 114u ? ffGridCellPosition(grid, face, 0) : ffGridPosition(grid, face, 0);
                p0[int(face >> 1u)] += inward;
                if (ffQuadMayBeDiscarded(p0, hTileOrigin, hMaskInfo, hCamBits, hCamOpts)) {
                    vec3 point = wgFormat == 114u ? ffGridCellPosition(grid, face, 2) : ffGridPosition(grid, face, 2);
                    point[int(face >> 1u)] += inward;
                    if (ffQuadDiscarded(min(p0, point), max(p0, point), hTileOrigin, hMaskInfo, hCamBits, hCamOpts)) {
                        qValid = false;
                    }
                }
            }
#endif
            if (qValid) grid |= 0x80000000u;
        }

        grid = subgroupShuffle(grid, sgLeader);
        metadata = subgroupShuffle(metadata, sgLeader);
        if (any(notEqual(subgroupBallot(inward != 0.0), uvec4(0u)))) {
            inward = subgroupShuffle(inward, sgLeader);
        } else {
            inward = 0.0;
        }

        qValid = (grid & 0x80000000u) != 0u;
        uint face = (metadata >> 24u) & 7u;
        uint matId = metadata & 16383u;

        vec3 pos = vec3(0.0);
        vec3 baseRel = vec3(0.0);
        if (qValid) {
            uint gridClean = grid & 0x7fffffffu;
            pos = wgFormat == 114u ? ffGridCellPosition(gridClean, face, int(corner)) : ffGridPosition(gridClean, face, int(corner));
            pos[int(face >> 1u)] += inward;
            baseRel = pos + tileOffset + DistantOrigin.xyz;
        }

        int cat = 0;
        uint hasState = 0u;
        bool catFetched = false;
        vec3 relPos = baseRel;
        if (any(notEqual(subgroupBallot(qValid && dot(baseRel, baseRel) <= 16384.0), uvec4(0u)))) {
            if (isLeader && qValid && matId != 0u) {
                uvec4 identity = texelFetch(MaterialFaces, int(matId) * 7 + 5);
                if (identity.z != 0u) {
                    hasState = 1u;
                    cat = ff_packMeshCategory(identity.z);
                }
            }
            cat = subgroupShuffle(cat, sgLeader);
            hasState = subgroupShuffle(hasState, sgLeader);
            catFetched = true;
            if (qValid) {
                uint metaLight = (metadata >> 16u) & 255u;
                float sky = float((metaLight >> 4u) & 15u) / 15.0;
                relPos += ff_packMeshWave(baseRel, cat, sky);
            }
        }

        vec4 clip = vec4(0.0);
        uint oc = 0xffffffffu;
        if (qValid) {
            clip = vp * vec4(relPos, 1.0);
            clip.xy += jitterScale * clip.w;
            oc = ffOutcode(clip);
        }

        bool alive = qValid;
        if ((flags & 2u) != 0u) {
            oc &= subgroupShuffleXor(oc, 1u);
            oc &= subgroupShuffleXor(oc, 2u);
            alive = alive && (oc == 0u);
            if ((flags & 1u) != 0u && screenSize.x > 0.0) {
                bool farPosW = alive && clip.w > 0.0 && dot(baseRel, baseRel) > 17424.0;
                farPosW = farPosW && subgroupShuffleXor(farPosW, 1u);
                farPosW = farPosW && subgroupShuffleXor(farPosW, 2u);
                if (farPosW) {
                    vec2 px = (clip.xy / clip.w * 0.5 + 0.5) * screenSize;
                    vec2 mn = min(px, subgroupShuffleXor(px, 1u));
                    mn = min(mn, subgroupShuffleXor(mn, 2u));
                    vec2 mx = max(px, subgroupShuffleXor(px, 1u));
                    mx = max(mx, subgroupShuffleXor(mx, 2u));
                    if (floor(mn.x - 0.504) == floor(mx.x - 0.496)
                            || floor(mn.y - 0.504) == floor(mx.y - 0.496)) {
                        alive = false;
                    }
                }
            }
            alive = subgroupShuffle(alive, sgLeader);
        }

        uvec4 aliveMask = subgroupBallot(alive && isLeader);
        uint culledOutQuads = subgroupBallotBitCount(aliveMask);
        uint dstQuad = subgroupShuffle(subgroupBallotExclusiveBitCount(aliveMask), sgLeader);
        SetMeshOutputsEXT(culledOutQuads * 4u, culledOutQuads * 2u);
        if (!alive) return;

        uint color = 0xffffffffu;
        vec2 fastRawLight = vec2(0.0);
        float ff_skyLight = 0.0;
        float ff_candle = 0.0;
        float ff_vis = 0.0;

        if (isLeader) {
            if (tintIdx != 0u && (hGeomInfo.y & 128u) == 0u) {
                color = ffGeometryWord(hGeomInfo.x + (hGeomInfo.y >> 12u) + tintIdx - 1u, hGeomInfo);
#if !defined(FF_MESH_VIS_IO)
                if (((metadata >> 27u) & 3u) == 0u && (metadata & 32768u) != 0u && (hGeomInfo.y >> 12u) > 0u) {
                    uint pIdx = color >> 24u;
                    uint ctrlOff = (hGeomInfo.y >> 12u) - 1u;
                    uint ctrl = ffGeometryWord(hGeomInfo.x + ctrlOff, hGeomInfo);
                    uint aoBaseOff = ctrlOff + (((ctrl & 0x7ffu) + 2u) & ~1u) + (((ctrlOff >> 1u) + 7u) >> 3u) * 2u;
                    uint dir = ffGeometryWord(hGeomInfo.x + aoBaseOff + 1u + pIdx, hGeomInfo);
                    color = (dir & 0xff000000u) | (color & 0x00ffffffu);
                }
#endif
            }
            uint lightByte = (metadata >> 16u) & 255u;
            fastRawLight = vec2(float(lightByte & 15u), float((lightByte >> 4u) & 15u)) * (1.0 / 15.0);
            uint prim0 = dstQuad * 2u;
#if defined(FF_MESH_VIS_IO)
            uint scaleShift = uint(clamp(findLSB(max(hMaskInfo.y & 0x1fffffffu, 1u)), 0, 15));
            bool shadeOne = (metadata & (1u << 29u)) != 0u;
#ifdef FF_CUTOUT_VIS_PASS
            uint cutBits = 0x20000u | (((metadata >> 27u) & 3u) << 18u) | ((color >> 28u) << 20u);
#else
            uint cutBits = 0u;
#endif
            uvec2 pVis = uvec2(
                ((color & 0x00ffffffu) << 8u) | ((face & 7u) << 5u) | ((scaleShift & 15u) << 1u) | 1u,
                (matId & 0xffffu) | (shadeOne ? 0x10000u : 0u) | cutBits
            );
            ff_primVis[prim0] = pVis;
            ff_primVis[prim0 + 1u] = pVis;
#else
            if (!catFetched && matId != 0u) {
                uvec4 identity = texelFetch(MaterialFaces, int(matId) * 7 + 5);
                if (identity.z != 0u) {
                    hasState = 1u;
                    cat = ff_packMeshCategory(identity.z);
                }
            }
            vec3 norm = FF_FACE_NORMALS[min(face, 5u)];
            float shade = FF_FACE_SHADE[min(face, 5u)];
            float ff_tint = 1.0;
            float ff_strength = 0.0;
            ff_packMeshQuadLight(norm, fastRawLight, shade, hasState, cat, clip, ff_tint, ff_skyLight, ff_candle, ff_strength, ff_vis);
#ifdef LOD_PACK_SOLID_COMPACT_IO
            uint packedId = (matId & 0xffffu) | ((face & 7u) << 16u) | (uint(cat & 255) << 20u);
            uvec4 pSol = uvec4(color, packedId, floatBitsToUint(ff_tint), floatBitsToUint(ff_strength));
            ff_primSolid[prim0] = pSol;
            ff_primSolid[prim0 + 1u] = pSol;
#else
            uint packedId = (matId & 0xffffu) | ((face & 7u) << 16u) | (uint(cat & 255) << 20u);
            uint matZ = ((metadata >> 16u) & 255u) | (((metadata >> 27u) & 3u) << 8u);
            uvec4 pD0 = uvec4(packedId, matZ, floatBitsToUint(ff_tint), floatBitsToUint(ff_strength));
            uvec4 pD1 = uvec4(hMaskInfo.x, hMaskInfo.y & 0x3fffffffu, hTransition, uint(hTileOrigin.x));
            uvec2 pD2 = uvec2(uint(hTileOrigin.y), uint(hTileOrigin.z));
            ff_primDisc0[prim0] = pD0;
            ff_primDisc0[prim0 + 1u] = pD0;
            ff_primDisc1[prim0] = pD1;
            ff_primDisc1[prim0 + 1u] = pD1;
            ff_primDisc2[prim0] = pD2;
            ff_primDisc2[prim0 + 1u] = pD2;
#endif
#endif
        }

        uint vi = dstQuad * 4u + corner;
        gl_MeshVerticesEXT[vi].gl_Position = clip;
#if defined(FF_MESH_VIS_IO)
        float cellScale = float(hMaskInfo.y & 0x1fffffffu);
        fastRawLight = subgroupShuffle(fastRawLight, sgLeader);
        ff_vtxVis[vi] = vec4(ffSolidFaceCoordinates(face, pos) / cellScale, fastRawLight);
#elif defined(LOD_PACK_SOLID_COMPACT_IO)
        float cellScale = float(hMaskInfo.y & 0x1fffffffu);
        ff_skyLight = subgroupShuffle(ff_skyLight, sgLeader);
        ff_candle = subgroupShuffle(ff_candle, sgLeader);
        ff_vis = subgroupShuffle(ff_vis, sgLeader);
        float ff_fog = ff_packMeshVertexFog(length(relPos), ff_vis, ff_candle);
        ff_vtxRelFog[vi] = vec4(relPos, ff_fog);
        ff_vtxUvLight[vi] = vec4(ffSolidFaceCoordinates(face, pos) / cellScale, ff_skyLight, ff_candle);
#else
        ff_skyLight = subgroupShuffle(ff_skyLight, sgLeader);
        ff_candle = subgroupShuffle(ff_candle, sgLeader);
        ff_vis = subgroupShuffle(ff_vis, sgLeader);
        color = subgroupShuffle(color, sgLeader);
        float ff_fog = ff_packMeshVertexFog(length(relPos), ff_vis, ff_candle);
        ff_vtxRelFog[vi] = vec4(relPos, ff_fog);
        lodColor[vi] = vec4((color >> 16u) & 255u, (color >> 8u) & 255u, color & 255u, color >> 24u) / 255.0;
        ff_vtxLocalSky[vi] = vec4(pos, ff_skyLight);
        ff_vtxDetailCandle[vi] = vec4(FF_CORNER_UV[corner], ff_candle, 0.0);
#endif

        if (corner < 2u) {
            uint vBase = dstQuad * 4u;
            gl_PrimitiveTriangleIndicesEXT[dstQuad * 2u + corner] = (corner == 0u)
                    ? uvec3(vBase + 0u, vBase + 1u, vBase + 2u)
                    : uvec3(vBase + 0u, vBase + 2u, vBase + 3u);
        }
        return;
    }

    // Generic fallback for RECT (1), INLINE_TINT (66), DICTIONARY (18), and legacy formats.
    uvec4 first = uvec4(0u);
    uvec4 second = uvec4(0u);
    uint gridGeometry = 0u;
    uint address = 0u;
    float inward = 0.0;

    if (isLeader && qValid) {
        int quadIndex = meshletContiguous
                ? int(baseIdx + qLocal)
                : ffLodOriginalQuad(int(baseIdx + qLocal), hTransition, hFaceCounts);
        uint kind = wgFormat & 3u;
        uint baseWords = kind == 1u ? 4u : kind == 2u ? 3u : kind == 3u ? 16u : 8u;
        uint colorWords = (wgFormat & 4u) == 0u ? 0u : (wgFormat & 32u) != 0u ? 3u : 4u;
        uint stride = (wgFormat == 18u || wgFormat == 66u) ? 2u : baseWords + colorWords + ((wgFormat & 8u) != 0u ? 1u : 0u);
        address = hGeomInfo.x + uint(quadIndex) * stride;
        if (wgFormat == 66u) {
            uvec2 record = ffGeometryPair(address + 4u, hGeomInfo);
            uint color = ffLodGeometryInlineTint(record, hGeomInfo);
            first = uvec4(record.x, record.y & 0x1fffffffu, color, 0u);
        } else if (wgFormat == 18u) {
            uvec2 record = ffGeometryPair(address + 4u, hGeomInfo);
            uint attributes = ffLodGeometryPaletteBase(hGeomInfo) + record.y * 2u;
            first = uvec4(record.x, ffGeometryPair(attributes, hGeomInfo), 0u);
        } else {
            first = kind == 2u ? ffGeometryThree(address, hGeomInfo) : ffGeometryFour(address, hGeomInfo);
        }
        gridGeometry = first.x;
        bool rectangle = kind == 1u || kind == 2u;
        if (kind == 2u) {
            first = uvec4(0u, 0u, first.y, first.z);
            second = first;
        } else {
            second = rectangle ? first : ffGeometryFour(address + 4u, hGeomInfo);
        }

        uint metadata = second.z;
        uint face = (metadata >> 24u) & 7u;
        uint matId = metadata & 16383u;
        if ((metadata & 16384u) != 0u && (metadata & (1u << 29u)) == 0u) {
            uvec4 model = texelFetch(MaterialFaces, int(matId) * 7 + 4);
            if ((model.x & 33554432u) != 0u) {
                float scale = (model.x & 67108864u) != 0u ? 1.0 : float(hMaskInfo.y & 0x1fffffffu);
                float rawInward = uintBitsToFloat(model.w) * scale;
                inward = (face & 1u) == 0u ? rawInward : -rawInward;
            }
        }

        vec3 p0 = vec3(0.0);
        if (rectangle) {
            p0 = kind == 2u
                    ? ffGridPosition(gridGeometry, face, 0)
                    : ffRectanglePosition(first, face, 0);
            p0[int(face >> 1u)] += inward;
            if ((flags & 2u) != 0u && dot(DistantOrigin.xyz, DistantOrigin.xyz) == 0.0) {
                vec3 rel0 = p0 + tileOffset;
                if (dot(rel0, rel0) > 17424.0) {
                    if ((face == 0u && rel0.x < -1e-3) || (face == 1u && rel0.x > 1e-3)
                            || (face == 2u && rel0.y < -1e-3) || (face == 3u && rel0.y > 1e-3)
                            || (face == 4u && rel0.z < -1e-3) || (face == 5u && rel0.z > 1e-3)) {
                        qValid = false;
                    }
                }
            }
        } else {
            p0 = (metadata & (1u << 29u)) != 0u ? ffPrecisePosition(first, second, 0) : ffNormalPosition(first, second, 0);
            p0[int(face >> 1u)] += inward;
        }

#if !defined(LOD_PACK_SOLID_COMPACT_IO) && !defined(FF_CUTOUT_VIS_PASS)
        if (qValid && DistantFrameData.w > 0.5
                && ffQuadMayBeDiscarded(p0, hTileOrigin, hMaskInfo, hCamBits, hCamOpts)) {
            vec3 low = p0, high = p0;
            vec3 inwardShift = vec3(0.0);
            inwardShift[int(face >> 1u)] = inward;
            if (rectangle) {
                vec3 point = (kind == 2u
                        ? ffGridPosition(gridGeometry, face, 2)
                        : ffRectanglePosition(first, face, 2)) + inwardShift;
                low = min(low, point);
                high = max(high, point);
            } else {
                for (int other = 1; other < 4; other++) {
                    vec3 point = ((metadata & (1u << 29u)) != 0u
                            ? ffPrecisePosition(first, second, other)
                            : ffNormalPosition(first, second, other)) + inwardShift;
                    low = min(low, point);
                    high = max(high, point);
                }
            }
            if (ffQuadDiscarded(low, high, hTileOrigin, hMaskInfo, hCamBits, hCamOpts)) {
                qValid = false;
            }
        }
#endif
    }

    qValid = subgroupShuffle(qValid, sgLeader);
    first = subgroupShuffle(first, sgLeader);
    second = subgroupShuffle(second, sgLeader);
    gridGeometry = subgroupShuffle(gridGeometry, sgLeader);
    address = subgroupShuffle(address, sgLeader);
    inward = subgroupShuffle(inward, sgLeader);

    uint kind = wgFormat & 3u;
    uint metadata = second.z;
    uint face = (metadata >> 24u) & 7u;
    uint matId = metadata & 16383u;

    vec3 pos = vec3(0.0);
    vec3 baseRel = vec3(0.0);
    uint cornerLightByte = (metadata >> 16u) & 255u;
    bool perCornerLight = (kind == 3u || (wgFormat & 8u) != 0u);
    if (qValid) {
        if (kind == 2u) pos = ffGridPosition(gridGeometry, face, int(corner));
        else if (kind == 1u) pos = ffRectanglePosition(first, face, int(corner));
        else if ((metadata & (1u << 29u)) != 0u) pos = ffPrecisePosition(first, second, int(corner));
        else pos = ffNormalPosition(first, second, int(corner));
        pos[int(face >> 1u)] += inward;
        baseRel = pos + tileOffset + DistantOrigin.xyz;
        if (perCornerLight) {
            uint baseWords = kind == 1u ? 4u : kind == 2u ? 3u : kind == 3u ? 16u : 8u;
            uint colorWords = (wgFormat & 4u) == 0u ? 0u : (wgFormat & 32u) != 0u ? 3u : 4u;
            uint at = kind == 3u ? 12u : baseWords + colorWords;
            cornerLightByte = (ffGeometryWord(address + at, hGeomInfo) >> (corner * 8u)) & 255u;
        }
    }

    int cat = 0;
    uint hasState = 0u;
    bool catFetched = false;
    vec3 relPos = baseRel;
    if (any(notEqual(subgroupBallot(qValid && dot(baseRel, baseRel) <= 16384.0), uvec4(0u)))) {
        if (isLeader && qValid && matId != 0u) {
            uvec4 identity = texelFetch(MaterialFaces, int(matId) * 7 + 5);
            if (identity.z != 0u) {
                hasState = 1u;
                cat = ff_packMeshCategory(identity.z);
            }
        }
        cat = subgroupShuffle(cat, sgLeader);
        hasState = subgroupShuffle(hasState, sgLeader);
        catFetched = true;
        if (qValid) {
            float sky = float((cornerLightByte >> 4u) & 15u) / 15.0;
            relPos += ff_packMeshWave(baseRel, cat, sky);
        }
    }

    vec4 clip = vec4(0.0);
    uint oc = 0xffffffffu;
    if (qValid) {
        clip = vp * vec4(relPos, 1.0);
        clip.xy += jitterScale * clip.w;
        oc = ffOutcode(clip);
    }

    bool alive = qValid;
    if ((flags & 2u) != 0u) {
        oc &= subgroupShuffleXor(oc, 1u);
        oc &= subgroupShuffleXor(oc, 2u);
        alive = alive && (oc == 0u);
        if ((flags & 1u) != 0u && screenSize.x > 0.0) {
            bool farPosW = alive && clip.w > 0.0 && dot(baseRel, baseRel) > 17424.0;
            farPosW = farPosW && subgroupShuffleXor(farPosW, 1u);
            farPosW = farPosW && subgroupShuffleXor(farPosW, 2u);
            if (farPosW) {
                vec2 px = (clip.xy / clip.w * 0.5 + 0.5) * screenSize;
                vec2 mn = min(px, subgroupShuffleXor(px, 1u));
                mn = min(mn, subgroupShuffleXor(mn, 2u));
                vec2 mx = max(px, subgroupShuffleXor(px, 1u));
                mx = max(mx, subgroupShuffleXor(mx, 2u));
                if (floor(mn.x - 0.504) == floor(mx.x - 0.496)
                        || floor(mn.y - 0.504) == floor(mx.y - 0.496)) {
                    alive = false;
                }
            }
        }
        alive = subgroupShuffle(alive, sgLeader);
    }

    uvec4 aliveMask = subgroupBallot(alive && isLeader);
    uint culledOutQuads = subgroupBallotBitCount(aliveMask);
    uint dstQuad = subgroupShuffle(subgroupBallotExclusiveBitCount(aliveMask), sgLeader);
    SetMeshOutputsEXT(culledOutQuads * 4u, culledOutQuads * 2u);
    if (!alive) return;

    vec2 rawLightVec = vec2(float(cornerLightByte & 15u), float((cornerLightByte >> 4u) & 15u)) * (1.0 / 15.0);
#if defined(FF_MESH_VIS_IO)
#else
    float ff_tint = 1.0;
    float ff_skyLight = 0.0;
    float ff_candle = 0.0;
    float ff_strength = 0.0;
    float ff_vis = 0.0;
    if (!catFetched) {
        if (isLeader && matId != 0u) {
            uvec4 identity = texelFetch(MaterialFaces, int(matId) * 7 + 5);
            if (identity.z != 0u) {
                hasState = 1u;
                cat = ff_packMeshCategory(identity.z);
            }
        }
        cat = subgroupShuffle(cat, sgLeader);
        hasState = subgroupShuffle(hasState, sgLeader);
    }
    if (isLeader || perCornerLight) {
        vec3 norm = FF_FACE_NORMALS[min(face, 5u)];
#ifdef LOD_PACK_SOLID_COMPACT_IO
        float shade = (metadata & (1u << 29u)) != 0u ? 1.0 : FF_FACE_SHADE[min(face, 5u)];
#else
        float shade = FF_FACE_SHADE[min(face, 5u)];
#endif
        ff_packMeshQuadLight(norm, rawLightVec, shade, hasState, cat, clip, ff_tint, ff_skyLight, ff_candle, ff_strength, ff_vis);
    }
    if (!perCornerLight) {
        ff_skyLight = subgroupShuffle(ff_skyLight, sgLeader);
        ff_candle = subgroupShuffle(ff_candle, sgLeader);
        ff_vis = subgroupShuffle(ff_vis, sgLeader);
    }
#endif

    uint color = second.w;
#if defined(FF_MESH_VIS_IO)
    if (isLeader) {
        if (kind == 3u || (wgFormat & 4u) != 0u) {
            uint baseWords = kind == 1u ? 4u : kind == 2u ? 3u : kind == 3u ? 16u : 8u;
            color = ffGeometryCornerColor(address, wgFormat, baseWords, 0u, second.w, hGeomInfo);
        }
        uint prim0 = dstQuad * 2u;
        uint scaleShift = uint(clamp(findLSB(max(hMaskInfo.y & 0x1fffffffu, 1u)), 0, 15));
        uint shadeOne = (metadata & (1u << 29u)) != 0u ? 0x10000u : 0u;
#ifdef FF_CUTOUT_VIS_PASS
        uint cutBits = 0x20000u | (((metadata >> 27u) & 3u) << 18u) | ((color >> 28u) << 20u);
#else
        uint cutBits = 0u;
#endif
        uvec2 pVis = uvec2(
            ((color & 0x00ffffffu) << 8u) | ((face & 7u) << 5u) | ((scaleShift & 15u) << 1u) | 1u,
            (matId & 0xffffu) | shadeOne | cutBits
        );
        ff_primVis[prim0] = pVis;
        ff_primVis[prim0 + 1u] = pVis;
    }
#elif defined(LOD_PACK_SOLID_COMPACT_IO)
    if (isLeader) {
        if (kind == 3u || (wgFormat & 4u) != 0u) {
            uint baseWords = kind == 1u ? 4u : kind == 2u ? 3u : kind == 3u ? 16u : 8u;
            color = ffGeometryCornerColor(address, wgFormat, baseWords, 0u, second.w, hGeomInfo);
        }
        uint prim0 = dstQuad * 2u;
        uint packedId = (matId & 0xffffu) | ((face & 7u) << 16u) | (uint(cat & 255) << 20u);
        uvec4 pSol = uvec4(color, packedId, floatBitsToUint(ff_tint), floatBitsToUint(ff_strength));
        ff_primSolid[prim0] = pSol;
        ff_primSolid[prim0 + 1u] = pSol;
    }
#else
    if (kind == 3u || (wgFormat & 4u) != 0u) {
        uint baseWords = kind == 1u ? 4u : kind == 2u ? 3u : kind == 3u ? 16u : 8u;
        color = ffGeometryCornerColor(address, wgFormat, baseWords, corner, second.w, hGeomInfo);
    }
    if (isLeader) {
        uint packedId = (matId & 0xffffu) | ((face & 7u) << 16u) | (uint(cat & 255) << 20u);
        uint matZ = ((metadata >> 16u) & 255u)
                | (((metadata >> 27u) & 3u) << 8u)
                | (((metadata >> 29u) & 1u) << 10u)
                | (((metadata >> 30u) & 1u) << 11u);
        uint prim0 = dstQuad * 2u;
        uvec4 pD0 = uvec4(packedId, matZ, floatBitsToUint(ff_tint), floatBitsToUint(ff_strength));
        uvec4 pD1 = uvec4(hMaskInfo.x, hMaskInfo.y & 0x3fffffffu, hTransition, uint(hTileOrigin.x));
        uvec2 pD2 = uvec2(uint(hTileOrigin.y), uint(hTileOrigin.z));
        ff_primDisc0[prim0] = pD0;
        ff_primDisc0[prim0 + 1u] = pD0;
        ff_primDisc1[prim0] = pD1;
        ff_primDisc1[prim0 + 1u] = pD1;
        ff_primDisc2[prim0] = pD2;
        ff_primDisc2[prim0 + 1u] = pD2;
    }
#endif

    uint vi = dstQuad * 4u + corner;
    gl_MeshVerticesEXT[vi].gl_Position = clip;
#if defined(FF_MESH_VIS_IO)
    float cellScale = float(hMaskInfo.y & 0x1fffffffu);
    ff_vtxVis[vi] = vec4(ffSolidFaceCoordinates(face, pos) / cellScale, rawLightVec);
#elif defined(LOD_PACK_SOLID_COMPACT_IO)
    float cellScale = float(hMaskInfo.y & 0x1fffffffu);
    float ff_fog = ff_packMeshVertexFog(length(relPos), ff_vis, ff_candle);
    ff_vtxRelFog[vi] = vec4(relPos, ff_fog);
    ff_vtxUvLight[vi] = vec4(ffSolidFaceCoordinates(face, pos) / cellScale, ff_skyLight, ff_candle);
#else
    float ff_fog = ff_packMeshVertexFog(length(relPos), ff_vis, ff_candle);
    ff_vtxRelFog[vi] = vec4(relPos, ff_fog);
    lodColor[vi] = vec4((color >> 16u) & 255u, (color >> 8u) & 255u, color & 255u, color >> 24u) / 255.0;
    ff_vtxLocalSky[vi] = vec4(pos, ff_skyLight);
    ff_vtxDetailCandle[vi] = vec4(FF_CORNER_UV[corner], ff_candle, 0.0);
#endif

    if (corner < 2u) {
        uint vBase = dstQuad * 4u;
        gl_PrimitiveTriangleIndicesEXT[dstQuad * 2u + corner] = (corner == 0u)
                ? uvec3(vBase + 0u, vBase + 1u, vBase + 2u)
                : uvec3(vBase + 0u, vBase + 2u, vBase + 3u);
    }
}
