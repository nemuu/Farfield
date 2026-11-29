// 64-bit Atomic Compute Software Rasterizer for Distant Micro-Quads.
// Rasterizes sub-2x2 voxel quads into softVisBuf (uint64_t = (floatBitsToUint(depth) << 32) | (payloadIdx + 1))
// with exact half-integer Vulkan pixel-center fill rule and Early-Z against Hardware VisDepth.
// Upgraded with Subgroup32 barrier-free setup, incremental clip projection, 24.8 fixed-point 4-edge affine-Z
// rasterization, non-coherent L1 prechecks, and workgroup minY/maxY reduction.

#ifdef FARFIELD_SUBGROUP_32
layout(local_size_x = 32, local_size_y = 1, local_size_z = 1) in;
#else
layout(local_size_x = 64, local_size_y = 1, local_size_z = 1) in;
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

layout(set = 0, binding = BIND_VisDepth) uniform sampler2D FF_VisDepth;
layout(std430, set = 0, binding = BIND_SoftVisBuffer) buffer FF_SoftVisBuf {
    uint64_t pixels[];
} ff_softVis;
layout(std430, set = 0, binding = BIND_SoftPayloads) writeonly buffer FF_SoftPayloadBuf {
    uvec4 items[];
} ff_softPayloads;
layout(std430, set = 0, binding = BIND_SoftCounter) coherent buffer FF_SoftCounterBuf {
    uint count;
    uint minY;
    uint maxY;
    uint pad;
} ff_softCounter;

layout(buffer_reference, std430, buffer_reference_align = 8) readonly buffer _FfSoftTileBuf {
    uvec2 items[];
};
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer _FfSoftMetaBuf {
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

layout(push_constant) uniform PackSoftParams {
    uvec2 tilesAddr;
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
    uint softStride;
    uint maxPayloads;
    uint packedRenderMin;
    uint packedRenderMax;
} ffParams;

const vec2 FF_CORNER_UV[4] = vec2[4](vec2(0, 0), vec2(1, 0), vec2(1, 1), vec2(0, 1));
const vec3 FF_FACE_NORMALS[6] = vec3[6](vec3(-1, 0, 0), vec3(1, 0, 0), vec3(0, -1, 0), vec3(0, 1, 0), vec3(0, 0, -1), vec3(0, 0, 1));
const float FF_FACE_SHADE[6] = float[6](0.6, 0.6, 0.5, 1.0, 0.8, 0.8);

#ifndef FARFIELD_SUBGROUP_32
shared uvec2 sTileSlice;
shared uvec2 sTileItem;
shared uvec4 sHeaderWords[3];
shared mat4 sVpJit;
shared vec2 sScreenSize;
shared uvec4 sCamBits;
shared uvec4 sCamOpts;
shared uint sWgMinY;
shared uint sWgMaxY;
#endif

uvec4 ffCachedGeometryPage;
uint ffCachedGeometryPageIndex = 0xffffffffu;

uvec2 ffSelectSlabAddr(uint slab) {
    return slab == 0u ? ffParams.slab0Addr
         : (slab == 1u ? ffParams.slab1Addr
         : (slab == 2u ? ffParams.slab2Addr : ffParams.slab3Addr));
}

uvec4 ffSlabTexel(uvec2 slabAddr, uint word) {
    return _FfTexelBuf(slabAddr).texels[int(word >> 2u)];
}

uvec4 ffPhysicalGeometryTexel(uint slab, uint word) {
    int texel = int(word >> 2u);
    if ((ffParams.flags & 8u) != 0u) {
        return ffSlabTexel(ffSelectSlabAddr(slab), word);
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

vec2 ffSolidFaceCoordinates(uint face, vec3 p) {
    if (face == 0u) return p.zy;
    if (face == 1u) return vec2(-p.z, p.y);
    if (face == 2u) return vec2(-p.z, p.x);
    if (face == 3u) return p.zx;
    if (face == 4u) return vec2(-p.x, p.y);
    return p.xy;
}

uint ffOutcode(vec4 clip) {
    uint c = 0u;
    if (clip.x < -clip.w) c |= 1u;
    if (clip.x > clip.w)  c |= 2u;
    if (clip.y < -clip.w) c |= 4u;
    if (clip.y > clip.w)  c |= 8u;
    if (clip.z < 0.0)     c |= 16u;
    if (clip.z > clip.w)  c |= 32u;
    if (clip.w <= 1.0e-4) c |= 64u;
    return c;
}

bool ffIsTopLeftEdge(int dx, int dy) {
    return (dy < 0) || (dy == 0 && dx > 0);
}

int ffEdgeBias(int dx, int dy) {
    return ((dx == 0 && dy == 0) || ffIsTopLeftEdge(dx, dy)) ? 0 : -1;
}

uint ffAllocPayload(
        uint wgFormat, bool directPhys, uvec2 wgSlabAddr, uvec2 geomInfo, uvec2 maskInfo,
        uint tintIdx, uint baseColor, uint face, uint matId, uint lightByte, bool shadeOne,
        vec3 relShift, float cellScale, uint pyMin, uint pyMax, out bool overflowed) {
    overflowed = false;
    uint idx = atomicAdd(ff_softCounter.count, 1u);
    if (idx >= ffParams.maxPayloads) {
        overflowed = true;
        return 0u;
    }
    uint color = baseColor;
    if ((wgFormat == 82u || wgFormat == 114u) && tintIdx != 0u && (geomInfo.y & 128u) == 0u) {
        uint wordIdx = (geomInfo.x & 0x1fffffffu) + (geomInfo.y >> 12u) + tintIdx - 1u;
        color = directPhys
                ? ffSlabTexel(wgSlabAddr, wordIdx)[wordIdx & 3u]
                : ffGeometryWord(geomInfo.x + (geomInfo.y >> 12u) + tintIdx - 1u, geomInfo);
    }
    vec2 rawLight = vec2(float(lightByte & 15u), float((lightByte >> 4u) & 15u)) * (1.0 / 15.0);
    uint scaleShift = uint(clamp(findLSB(max(maskInfo.y & 0x1fffffffu, 1u)), 0, 15));
    uint qBlk = clamp(uint(rawLight.x * 255.0 + 0.5), 0u, 255u);
    uint qSky = clamp(uint(rawLight.y * 255.0 + 0.5), 0u, 255u);
    vec2 phase = fract(ffSolidFaceCoordinates(face, -relShift) / cellScale);
    uint qPhU = clamp(uint(round(phase.x * 65536.0)), 0u, 65535u);
    uint qPhV = clamp(uint(round(phase.y * 65536.0)), 0u, 65535u);
    ff_softPayloads.items[idx] = uvec4(
        ((color & 0x00ffffffu) << 8u) | ((face & 7u) << 5u) | ((scaleShift & 15u) << 1u) | 1u,
        (matId & 0xffffu) | (shadeOne ? 0x10000u : 0u) | (qSky << 24u),
        qBlk,
        qPhU | (qPhV << 16u)
    );
    return idx + 1u;
}

void main() {
    uint lane = gl_LocalInvocationIndex;
    uint hitMinY = 0xffffffffu;
    uint hitMaxY = 0u;

#ifdef FARFIELD_SUBGROUP_32
    uvec2 slice = uvec2(0u);
    mat4 vpJit = mat4(0.0);
    vec2 screen = vec2(0.0);
    uvec4 sCamBits = uvec4(0u);
    uvec4 sCamOpts = uvec4(0u);
    if (lane == 0u) {
        slice = _FfSoftMetaBuf(ffParams.metaAddr).entries[1u + ffParams.batchSlot * 2u + 1u].xy;
        vec2 jitter;
        ff_packSoftHeader(vpJit, jitter, screen);
        for (int c = 0; c < 4; c++) {
            vpJit[c].xy += jitter * vpJit[c].w;
        }
        sCamBits = lodCameraBits();
        sCamOpts = lodCameraOptions();
    }
    slice = subgroupBroadcastFirst(slice);
    screen = subgroupBroadcastFirst(screen);
    if (slice.y == 0u || screen.x <= 0.0 || screen.y <= 0.0) return;

    vec4 vp0 = subgroupBroadcastFirst(vpJit[0]);
    vec4 vp1 = subgroupBroadcastFirst(vpJit[1]);
    vec4 vp2 = subgroupBroadcastFirst(vpJit[2]);
    vec4 vp3 = subgroupBroadcastFirst(vpJit[3]);
    sCamBits = subgroupBroadcastFirst(sCamBits);
    sCamOpts = subgroupBroadcastFirst(sCamOpts);
#else
    if (lane == 0u) {
        sTileSlice = _FfSoftMetaBuf(ffParams.metaAddr).entries[1u + ffParams.batchSlot * 2u + 1u].xy;
        mat4 vpRaw;
        vec2 jitter;
        ff_packSoftHeader(vpRaw, jitter, sScreenSize);
        for (int c = 0; c < 4; c++) {
            vpRaw[c].xy += jitter * vpRaw[c].w;
        }
        sVpJit = vpRaw;
        sCamBits = lodCameraBits();
        sCamOpts = lodCameraOptions();
        sWgMinY = 0xffffffffu;
        sWgMaxY = 0u;
    }
    barrier();

    uvec2 slice = sTileSlice;
    vec2 screen = sScreenSize;
    if (slice.y == 0u || screen.x <= 0.0 || screen.y <= 0.0) return;

    vec4 vp0 = sVpJit[0];
    vec4 vp1 = sVpJit[1];
    vec4 vp2 = sVpJit[2];
    vec4 vp3 = sVpJit[3];
#endif

    ivec2 renderMin = ivec2(ffParams.packedRenderMin & 0xffffu, ffParams.packedRenderMin >> 16u);
    ivec2 renderMax = ivec2(ffParams.packedRenderMax & 0xffffu, ffParams.packedRenderMax >> 16u);
    uint wgStride = gl_NumWorkGroups.x;
    bool allowBda = (ffParams.flags & 8u) != 0u;

    for (uint t = gl_WorkGroupID.y * wgStride + gl_WorkGroupID.x; t < slice.y; t += wgStride * gl_NumWorkGroups.y) {
#ifdef FARFIELD_SUBGROUP_32
        uvec2 item = uvec2(0u);
        if (lane == 0u) {
            item = _FfSoftTileBuf(ffParams.tilesAddr).items[slice.x + t];
        }
        item = subgroupBroadcastFirst(item);
        uint inst = item.x;
        uint instW = 0u;
        if (lane < 7u) {
            instW = _FfInstBuf(ffParams.instAddr).words[inst * 7u + lane];
        } else if (lane < 11u) {
            instW = _FfTransBuf(ffParams.transAddr).entries[inst][lane - 7u];
        }
        ivec3 hTileOrigin = ivec3(
            int(subgroupBroadcast(instW, 0u)),
            int(subgroupBroadcast(instW, 1u)),
            int(subgroupBroadcast(instW, 2u)));
        uvec2 hMaskInfo = uvec2(subgroupBroadcast(instW, 3u), subgroupBroadcast(instW, 4u));
        uvec2 hGeomInfo = uvec2(subgroupBroadcast(instW, 5u), subgroupBroadcast(instW, 6u));
        uint hTransition = subgroupBroadcast(instW, 7u);
        uvec3 hFaceCounts = uvec3(
            subgroupBroadcast(instW, 8u),
            subgroupBroadcast(instW, 9u),
            subgroupBroadcast(instW, 10u));
#else
        if (lane == 0u) {
            sTileItem = _FfSoftTileBuf(ffParams.tilesAddr).items[slice.x + t];
        }
        barrier();

        uvec2 item = sTileItem;
        uint inst = item.x;
        if (lane < 7u) {
            sHeaderWords[lane >> 2u][lane & 3u] = _FfInstBuf(ffParams.instAddr).words[inst * 7u + lane];
        } else if (lane < 11u) {
            sHeaderWords[lane >> 2u][lane & 3u] = _FfTransBuf(ffParams.transAddr).entries[inst][lane - 7u];
        }
        barrier();

        ivec3 hTileOrigin = ivec3(int(sHeaderWords[0].x), int(sHeaderWords[0].y), int(sHeaderWords[0].z));
        uvec2 hMaskInfo = uvec2(sHeaderWords[0].w, sHeaderWords[1].x);
        uvec2 hGeomInfo = uvec2(sHeaderWords[1].y, sHeaderWords[1].z);
        uint hTransition = sHeaderWords[1].w;
        uvec3 hFaceCounts = sHeaderWords[2].xyz;
#endif

        uint qStart = item.y & 0x00ffffffu;
        uint qCount = item.y >> 24u;

        do {
            if (lane >= qCount) break;

            int quadIndex = ffLodOriginalQuad(int(qStart + lane), hTransition, hFaceCounts);
            vec3 tileOffset = vec3(hTileOrigin - ivec3(sCamBits.xyz)) - uintBitsToFloat(sCamOpts.xyz);
            vec3 relShift = tileOffset + DistantOrigin.xyz;
            uint wgFormat = hGeomInfo.y & 127u;
            bool directPhys = allowBda && (hGeomInfo.x & 0x80000000u) != 0u;
            uvec2 wgSlabAddr = ffSelectSlabAddr((hGeomInfo.x >> 29u) & 3u);
            float cellScale = float(hMaskInfo.y & 0x1fffffffu);

            uint face = 0u;
            uint matId = 0u;
            uint tintIdx = 0u;
            uint baseColor = 0xffffffffu;
            uint lightByte = 0u;
            bool shadeOne = false;
            vec4 c0, c1, c2, c3;

            if (wgFormat == 82u || wgFormat == 114u) {
                uint physAddr = (hGeomInfo.x & 0x1fffffffu) + uint(quadIndex) * 2u;
                uvec4 pairTexel = directPhys
                        ? ffSlabTexel(wgSlabAddr, physAddr)
                        : ffGeometryTexel(hGeomInfo.x + uint(quadIndex) * 2u, hGeomInfo);
                uvec2 record = (physAddr & 2u) == 0u ? pairTexel.xy : pairTexel.zw;
                uint expBits = (hGeomInfo.y >> 8u) & 15u;
                float expScale = float(1u << expBits) * 0.0625;
                float invScale = 16.0 / float(1u << expBits);
                uint grid = (record.x & 0x1ffffffu) | (expBits << 25u);
                uint metadata = record.y & 0x1fffffffu;
                face = (metadata >> 24u) & 7u;
                matId = metadata & 16383u;
                tintIdx = ((record.x >> 25u) & 127u) | ((record.y >> 29u) << 7u);
                lightByte = (metadata >> 16u) & 255u;

                vec3 gBase = vec3(grid & 31u, (grid >> 5u) & 31u, (grid >> 10u) & 31u);
                int ax = int(face >> 1u);
                if (wgFormat == 114u) gBase[ax] += float(face & 1u);

                float inward = 0.0;
                if ((metadata & 16384u) != 0u) {
                    uvec4 model = texelFetch(MaterialFaces, int(matId) * 7 + 4);
                    if ((model.x & 33554432u) != 0u) {
                        float scale = (model.x & 67108864u) != 0u ? 1.0 : cellScale;
                        float rawInward = uintBitsToFloat(model.w) * scale;
                        inward = (face & 1u) == 0u ? rawInward : -rawInward;
                    }
                }

                float planePos = gBase[ax] * expScale + inward + relShift[ax];
                if (face < 6u && (((face & 1u) == 0u && planePos < -1.0e-3)
                        || ((face & 1u) != 0u && planePos > 1.0e-3))) {
                    break;
                }

                float uCells = float(((grid >> 15u) & 31u) + 1u);
                float vCells = float(((grid >> 20u) & 31u) + 1u);
                vec4 brickOriginClip = vp0 * relShift.x + vp1 * relShift.y + vp2 * relShift.z + vp3;
                vec4 stepX = vp0 * expScale;
                vec4 stepY = vp1 * expScale;
                vec4 stepZ = vp2 * expScale;
                vec4 cBase = brickOriginClip + gBase.x * stepX + gBase.y * stepY + gBase.z * stepZ;
                if (inward != 0.0) {
                    float inGrid = inward * invScale;
                    cBase += (ax == 0 ? stepX : (ax == 1 ? stepY : stepZ)) * inGrid;
                }
                vec4 d1, d3;
                if (face == 0u)      { c0 = cBase;                  d1 =  vCells * stepZ; d3 = uCells * stepY; }
                else if (face == 1u) { c0 = cBase + vCells * stepZ; d1 = -vCells * stepZ; d3 = uCells * stepY; }
                else if (face == 2u) { c0 = cBase + uCells * stepZ; d1 = -uCells * stepZ; d3 = vCells * stepX; }
                else if (face == 3u) { c0 = cBase;                  d1 =  uCells * stepZ; d3 = vCells * stepX; }
                else if (face == 4u) { c0 = cBase + uCells * stepX; d1 = -uCells * stepX; d3 = vCells * stepY; }
                else                 { c0 = cBase;                  d1 =  uCells * stepX; d3 = vCells * stepY; }
                c1 = c0 + d1;
                c3 = c0 + d3;
                c2 = c1 + d3;
            } else {
                uint kind = wgFormat & 3u;
                uint baseWords = kind == 1u ? 4u : kind == 2u ? 3u : kind == 3u ? 16u : 8u;
                uint colorWords = (wgFormat & 4u) == 0u ? 0u : (wgFormat & 32u) != 0u ? 3u : 4u;
                uint stride = (wgFormat == 18u || wgFormat == 66u) ? 2u : baseWords + colorWords + ((wgFormat & 8u) != 0u ? 1u : 0u);
                uint address = hGeomInfo.x + uint(quadIndex) * stride;
                uvec4 first;
                if (wgFormat == 66u) {
                    uvec2 record = ffGeometryPair(address + 4u, hGeomInfo);
                    uint inlineColor = ffLodGeometryInlineTint(record, hGeomInfo);
                    first = uvec4(record.x, record.y & 0x1fffffffu, inlineColor, 0u);
                } else if (wgFormat == 18u) {
                    uvec2 record = ffGeometryPair(address + 4u, hGeomInfo);
                    uint attributes = ffLodGeometryPaletteBase(hGeomInfo) + record.y * 2u;
                    first = uvec4(record.x, ffGeometryPair(attributes, hGeomInfo), 0u);
                } else {
                    first = kind == 2u ? ffGeometryThree(address, hGeomInfo) : ffGeometryFour(address, hGeomInfo);
                }
                uint gridGeometry = first.x;
                bool rectangle = kind == 1u || kind == 2u;
                if (kind == 2u) first = uvec4(0u, 0u, first.y, first.z);
                uvec4 second = kind == 2u ? first : (rectangle ? first : ffGeometryFour(address + 4u, hGeomInfo));
                uint metadata = second.z;
                face = (metadata >> 24u) & 7u;
                matId = metadata & 16383u;
                lightByte = (metadata >> 16u) & 255u;
                if (kind == 3u || (wgFormat & 8u) != 0u) {
                    uint at = kind == 3u ? 12u : baseWords + colorWords;
                    lightByte = ffGeometryWord(address + at, hGeomInfo) & 255u;
                }
                shadeOne = (metadata & (1u << 29u)) != 0u;
                baseColor = second.w;
                if (kind == 3u || (wgFormat & 4u) != 0u) {
                    baseColor = ffGeometryCornerColor(address, wgFormat, baseWords, 0u, second.w, hGeomInfo);
                }
                float inward = 0.0;
                if ((metadata & 16384u) != 0u && (metadata & (1u << 29u)) == 0u) {
                    uvec4 model = texelFetch(MaterialFaces, int(matId) * 7 + 4);
                    if ((model.x & 33554432u) != 0u) {
                        float scale = (model.x & 67108864u) != 0u ? 1.0 : cellScale;
                        float rawInward = uintBitsToFloat(model.w) * scale;
                        inward = (face & 1u) == 0u ? rawInward : -rawInward;
                    }
                }
                vec3 p0, p1, p2, p3;
                if (kind == 2u) {
                    p0 = ffGridPosition(gridGeometry, face, 0);
                    p1 = ffGridPosition(gridGeometry, face, 1);
                    p2 = ffGridPosition(gridGeometry, face, 2);
                    p3 = ffGridPosition(gridGeometry, face, 3);
                } else if (kind == 1u) {
                    p0 = ffRectanglePosition(first, face, 0);
                    p1 = ffRectanglePosition(first, face, 1);
                    p2 = ffRectanglePosition(first, face, 2);
                    p3 = ffRectanglePosition(first, face, 3);
                } else if ((metadata & (1u << 29u)) != 0u) {
                    p0 = ffPrecisePosition(first, second, 0);
                    p1 = ffPrecisePosition(first, second, 1);
                    p2 = ffPrecisePosition(first, second, 2);
                    p3 = ffPrecisePosition(first, second, 3);
                } else {
                    p0 = ffNormalPosition(first, second, 0);
                    p1 = ffNormalPosition(first, second, 1);
                    p2 = ffNormalPosition(first, second, 2);
                    p3 = ffNormalPosition(first, second, 3);
                }
                p0[int(face >> 1u)] += inward;
                p1[int(face >> 1u)] += inward;
                p2[int(face >> 1u)] += inward;
                p3[int(face >> 1u)] += inward;

                vec3 r0 = p0 + relShift;
                if ((face == 0u && r0.x < -1.0e-3) || (face == 1u && r0.x > 1.0e-3)
                        || (face == 2u && r0.y < -1.0e-3) || (face == 3u && r0.y > 1.0e-3)
                        || (face == 4u && r0.z < -1.0e-3) || (face == 5u && r0.z > 1.0e-3)) {
                    break;
                }
                c0 = vp0 * r0.x + vp1 * r0.y + vp2 * r0.z + vp3;
                vec3 r1 = p1 + relShift; c1 = vp0 * r1.x + vp1 * r1.y + vp2 * r1.z + vp3;
                vec3 r2 = p2 + relShift; c2 = vp0 * r2.x + vp1 * r2.y + vp2 * r2.z + vp3;
                vec3 r3 = p3 + relShift; c3 = vp0 * r3.x + vp1 * r3.y + vp2 * r3.z + vp3;
            }

            uint oc = ffOutcode(c0) & ffOutcode(c1) & ffOutcode(c2) & ffOutcode(c3);
            if (oc != 0u || c0.w <= 1.0e-4 || c1.w <= 1.0e-4 || c2.w <= 1.0e-4 || c3.w <= 1.0e-4) {
                break;
            }

            float iw0 = 1.0 / c0.w, iw1 = 1.0 / c1.w, iw2 = 1.0 / c2.w, iw3 = 1.0 / c3.w;
            vec2 q0 = (c0.xy * iw0 * 0.5 + 0.5) * screen;
            vec2 q1 = (c1.xy * iw1 * 0.5 + 0.5) * screen;
            vec2 q2 = (c2.xy * iw2 * 0.5 + 0.5) * screen;
            vec2 q3 = (c3.xy * iw3 * 0.5 + 0.5) * screen;

            float z0 = c0.z * iw0;
            float z1 = c1.z * iw1;
            float z2 = c2.z * iw2;
            float z3 = c3.z * iw3;
            float maxZ = clamp(max(max(z0, z1), max(z2, z3)), 0.0, 1.0);
            if (maxZ <= 0.0) break;

            vec2 bbMin = min(min(q0, q1), min(q2, q3));
            vec2 bbMax = max(max(q0, q1), max(q2, q3));
            ivec2 pMin = max(ivec2(ceil(bbMin - 0.5)), renderMin);
            ivec2 pMax = min(ivec2(floor(bbMax - 0.5)), renderMax);
            if (pMin.x > pMax.x || pMin.y > pMax.y) break;

            if ((pMax.x - pMin.x + 1) * (pMax.y - pMin.y + 1) > 4096) {
                pMax = min(pMax, pMin + ivec2(63, 63));
            }

            vec2 spanF = bbMax - bbMin;
            bool usedFixedPoint = false;
            if (spanF.x <= 31.0 && spanF.y <= 31.0) {
                ivec2 fp0 = ivec2(round(q0 * 256.0));
                ivec2 fp1 = ivec2(round(q1 * 256.0));
                ivec2 fp2 = ivec2(round(q2 * 256.0));
                ivec2 fp3 = ivec2(round(q3 * 256.0));
                ivec2 e01 = fp1 - fp0, e12 = fp2 - fp1, e23 = fp3 - fp2, e30 = fp0 - fp3;
                int a0 = e01.x * e12.y - e01.y * e12.x;
                int a1 = e12.x * e23.y - e12.y * e23.x;
                int a2 = e23.x * e30.y - e23.y * e30.x;
                int a3 = e30.x * e01.y - e30.y * e01.x;
                int areaSum = a0 + a2;
                bool cPos = (a0 >= 0 && a1 >= 0 && a2 >= 0 && a3 >= 0);
                bool cNeg = (a0 <= 0 && a1 <= 0 && a2 <= 0 && a3 <= 0);
                if (areaSum != 0 && (cPos || cNeg)) {
                    usedFixedPoint = true;
                    if (cNeg) {
                        ivec2 tmp = fp1;
                        fp1 = fp3;
                        fp3 = tmp;
                    }
                    int dx0 = fp1.x - fp0.x, dy0 = fp1.y - fp0.y;
                    int dx1 = fp2.x - fp1.x, dy1 = fp2.y - fp1.y;
                    int dx2 = fp3.x - fp2.x, dy2 = fp3.y - fp2.y;
                    int dx3 = fp0.x - fp3.x, dy3 = fp0.y - fp3.y;

                    int sx = pMin.x * 256 + 128;
                    int sy = pMin.y * 256 + 128;
                    int r0 = dx0 * (sy - fp0.y) - dy0 * (sx - fp0.x) + ffEdgeBias(dx0, dy0);
                    int r1 = dx1 * (sy - fp1.y) - dy1 * (sx - fp1.x) + ffEdgeBias(dx1, dy1);
                    int r2 = dx2 * (sy - fp2.y) - dy2 * (sx - fp2.x) + ffEdgeBias(dx2, dy2);
                    int r3 = dx3 * (sy - fp3.y) - dy3 * (sx - fp3.x) + ffEdgeBias(dx3, dy3);

                    float minZ = max(min(min(z0, z1), min(z2, z3)), 0.0);
                    vec2 te1a = q1 - q0, te2a = q2 - q0;
                    float detA = te1a.x * te2a.y - te1a.y * te2a.x;
                    vec2 te1b = q2 - q0, te2b = q3 - q0;
                    float detB = te1b.x * te2b.y - te1b.y * te2b.x;
                    bool useTri012 = abs(detA) >= abs(detB);
                    vec2 te1 = useTri012 ? te1a : te1b;
                    vec2 te2 = useTri012 ? te2a : te2b;
                    float det = useTri012 ? detA : detB;
                    float dzdx = 0.0, dzdy = 0.0;
                    float zRow = 0.25 * (z0 + z1 + z2 + z3);
                    if (abs(det) > 1.0e-8) {
                        float invDet = 1.0 / det;
                        float dz1 = (useTri012 ? z1 : z2) - z0;
                        float dz2 = (useTri012 ? z2 : z3) - z0;
                        dzdx = (dz1 * te2.y - dz2 * te1.y) * invDet;
                        dzdy = (te1.x * dz2 - te2.x * dz1) * invDet;
                        zRow = z0 + dzdx * (float(pMin.x) + 0.5 - q0.x) + dzdy * (float(pMin.y) + 0.5 - q0.y);
                    }

                    uint payloadToken = 0xffffffffu;
                    bool aborted = false;
                    if (pMin.x == pMax.x && pMin.y == pMax.y) {
                        if ((r0 | r1 | r2 | r3) >= 0) {
                            float zSample = clamp(zRow, minZ, maxZ);
                            if (zSample > 0.0) {
                                uint zBits = floatBitsToUint(zSample);
                                uint pixIdx = uint(pMin.y) * ffParams.softStride + uint(pMin.x);
                                if (zBits > uint(ff_softVis.pixels[pixIdx] >> 32)) {
                                    if (zSample > texelFetch(FF_VisDepth, pMin, 0).r) {
                                        payloadToken = ffAllocPayload(
                                                wgFormat, directPhys, wgSlabAddr, hGeomInfo, hMaskInfo,
                                                tintIdx, baseColor, face, matId, lightByte, shadeOne,
                                                relShift, cellScale, uint(pMin.y), uint(pMax.y), aborted);
                                        if (!aborted) {
                                            atomicMax(ff_softVis.pixels[pixIdx], (uint64_t(zBits) << 32) | uint64_t(payloadToken));
                                            hitMinY = min(hitMinY, uint(pMin.y));
                                            hitMaxY = max(hitMaxY, uint(pMin.y));
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        int stepX0 = -dy0 * 256, stepY0 = dx0 * 256;
                        int stepX1 = -dy1 * 256, stepY1 = dx1 * 256;
                        int stepX2 = -dy2 * 256, stepY2 = dx2 * 256;
                        int stepX3 = -dy3 * 256, stepY3 = dx3 * 256;
                        uint rowIdxBase = uint(pMin.y) * ffParams.softStride + uint(pMin.x);
                        for (int py = pMin.y; py <= pMax.y && !aborted; py++) {
                            int e0 = r0, e1 = r1, e2 = r2, e3 = r3;
                            float zCur = zRow;
                            uint pixIdx = rowIdxBase;
                            for (int px = pMin.x; px <= pMax.x; px++) {
                                if ((e0 | e1 | e2 | e3) >= 0) {
                                    float zSample = clamp(zCur, minZ, maxZ);
                                    if (zSample > 0.0) {
                                        uint zBits = floatBitsToUint(zSample);
                                        if (zBits > uint(ff_softVis.pixels[pixIdx] >> 32)) {
                                            if (zSample > texelFetch(FF_VisDepth, ivec2(px, py), 0).r) {
                                                if (payloadToken == 0xffffffffu) {
                                                    payloadToken = ffAllocPayload(
                                                            wgFormat, directPhys, wgSlabAddr, hGeomInfo, hMaskInfo,
                                                            tintIdx, baseColor, face, matId, lightByte, shadeOne,
                                                            relShift, cellScale, uint(pMin.y), uint(pMax.y), aborted);
                                                    if (aborted) break;
                                                }
                                                atomicMax(ff_softVis.pixels[pixIdx], (uint64_t(zBits) << 32) | uint64_t(payloadToken));
                                                hitMinY = min(hitMinY, uint(py));
                                                hitMaxY = max(hitMaxY, uint(py));
                                            }
                                        }
                                    }
                                }
                                e0 += stepX0; e1 += stepX1; e2 += stepX2; e3 += stepX3;
                                zCur += dzdx;
                                pixIdx++;
                            }
                            r0 += stepY0; r1 += stepY1; r2 += stepY2; r3 += stepY3;
                            zRow += dzdy;
                            rowIdxBase += ffParams.softStride;
                        }
                    }
                }
            }

            if (!usedFixedPoint) {
                float area0 = (q1.x - q0.x) * (q2.y - q0.y) - (q1.y - q0.y) * (q2.x - q0.x);
                float area1 = (q2.x - q0.x) * (q3.y - q0.y) - (q2.y - q0.y) * (q3.x - q0.x);
                float absArea0 = abs(area0);
                float absArea1 = abs(area1);
                if (absArea0 <= 1.0e-6 && absArea1 <= 1.0e-6) break;

                float sgn0 = area0 >= 0.0 ? 1.0 : -1.0;
                float sgn1 = area1 >= 0.0 ? 1.0 : -1.0;
                uint payloadToken = 0xffffffffu;
                bool aborted = false;

                for (int py = pMin.y; py <= pMax.y && !aborted; py++) {
                    float sy = float(py) + 0.5;
                    for (int px = pMin.x; px <= pMax.x; px++) {
                        float sx = float(px) + 0.5;
                        float zSample = -1.0;
                        if (absArea0 > 1.0e-6) {
                            float e0 = ((q2.x - q1.x) * (sy - q1.y) - (q2.y - q1.y) * (sx - q1.x)) * sgn0;
                            float e1 = ((q0.x - q2.x) * (sy - q2.y) - (q0.y - q2.y) * (sx - q2.x)) * sgn0;
                            float e2 = ((q1.x - q0.x) * (sy - q0.y) - (q1.y - q0.y) * (sx - q0.x)) * sgn0;
                            if (e0 >= 0.0 && e1 >= 0.0 && e2 >= 0.0) {
                                zSample = clamp((e0 * z0 + e1 * z1 + e2 * z2) / absArea0, 0.0, 1.0);
                            }
                        }
                        if (zSample < 0.0 && absArea1 > 1.0e-6) {
                            float e0 = ((q3.x - q2.x) * (sy - q2.y) - (q3.y - q2.y) * (sx - q2.x)) * sgn1;
                            float e1 = ((q0.x - q3.x) * (sy - q3.y) - (q0.y - q3.y) * (sx - q3.x)) * sgn1;
                            float e2 = ((q2.x - q0.x) * (sy - q0.y) - (q2.y - q0.y) * (sx - q0.x)) * sgn1;
                            if (e0 >= 0.0 && e1 >= 0.0 && e2 >= 0.0) {
                                zSample = clamp((e0 * z0 + e1 * z2 + e2 * z3) / absArea1, 0.0, 1.0);
                            }
                        }
                        if (zSample <= 0.0) continue;

                        uint zBits = floatBitsToUint(zSample);
                        uint pixIdx = uint(py) * ffParams.softStride + uint(px);
                        uint64_t existing = ff_softVis.pixels[pixIdx];
                        if (zBits <= uint(existing >> 32)) continue;
                        if (zSample <= texelFetch(FF_VisDepth, ivec2(px, py), 0).r) continue;

                        if (payloadToken == 0xffffffffu) {
                            payloadToken = ffAllocPayload(
                                    wgFormat, directPhys, wgSlabAddr, hGeomInfo, hMaskInfo,
                                    tintIdx, baseColor, face, matId, lightByte, shadeOne,
                                    relShift, cellScale, uint(pMin.y), uint(pMax.y), aborted);
                            if (aborted) break;
                        }

                        uint64_t key64 = (uint64_t(zBits) << 32) | uint64_t(payloadToken);
                        atomicMax(ff_softVis.pixels[pixIdx], key64);
                        hitMinY = min(hitMinY, uint(py));
                        hitMaxY = max(hitMaxY, uint(py));
                    }
                }
            }
        } while (false);
#ifndef FARFIELD_SUBGROUP_32
        barrier();
#endif
    }

#ifdef FARFIELD_SUBGROUP_32
    uint wgMinY = subgroupMin(hitMinY);
    uint wgMaxY = subgroupMax(hitMaxY);
    if (lane == 0u && wgMinY <= wgMaxY) {
        if (wgMinY < ff_softCounter.minY) atomicMin(ff_softCounter.minY, wgMinY);
        if (wgMaxY > ff_softCounter.maxY) atomicMax(ff_softCounter.maxY, wgMaxY);
    }
#else
    if (hitMinY <= hitMaxY) {
        atomicMin(sWgMinY, hitMinY);
        atomicMax(sWgMaxY, hitMaxY);
    }
    barrier();
    if (lane == 0u && sWgMinY <= sWgMaxY) {
        uint wgMinY = sWgMinY;
        uint wgMaxY = sWgMaxY;
        if (wgMinY < ff_softCounter.minY) atomicMin(ff_softCounter.minY, wgMinY);
        if (wgMaxY > ff_softCounter.maxY) atomicMax(ff_softCounter.maxY, wgMaxY);
    }
#endif
}
