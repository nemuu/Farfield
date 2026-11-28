// BDA Indexed Vertex-Pulling Visibility-Buffer Vertex Shader (PackMeshOff fallback).
// Runs with zero vertex input attributes via gl_InstanceIndex + gl_VertexIndex (4 vertices/quad)
// so Visibility Buffer operates even when farfield.packMeshShader=false.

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

layout(location = 0) out vec4 ff_vtxVis;
layout(location = 1) flat out uvec2 ff_primVis;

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

vec2 ffSolidFaceCoordinates(uint face, vec3 p) {
    if (face == 0u) return p.zy;
    if (face == 1u) return vec2(-p.z, p.y);
    if (face == 2u) return vec2(-p.z, p.x);
    if (face == 3u) return p.zx;
    if (face == 4u) return vec2(-p.x, p.y);
    return p.xy;
}

void main() {
    uint inst = uint(gl_InstanceIndex);
    uint visQuad = uint(gl_VertexIndex) >> 2u;
    uint corner = uint(gl_VertexIndex) & 3u;

    mat4 vp;
    vec2 jitterScale;
    ff_packIndexedHeader(vp, jitterScale);

    uvec4 hCamBits = lodCameraBits();
    uvec4 hCamOpts = lodCameraOptions();

    uint instBase = inst * 7u;
    ivec3 hTileOrigin = ivec3(
        int(_FfInstBuf(ffParams.instAddr).words[instBase + 0u]),
        int(_FfInstBuf(ffParams.instAddr).words[instBase + 1u]),
        int(_FfInstBuf(ffParams.instAddr).words[instBase + 2u]));
    uvec2 hMaskInfo = uvec2(
        _FfInstBuf(ffParams.instAddr).words[instBase + 3u],
        _FfInstBuf(ffParams.instAddr).words[instBase + 4u]);
    uvec2 hGeomInfo = uvec2(
        _FfInstBuf(ffParams.instAddr).words[instBase + 5u],
        _FfInstBuf(ffParams.instAddr).words[instBase + 6u]);
    uvec4 transEntry = _FfTransBuf(ffParams.transAddr).entries[inst];
    uint hTransition = transEntry.x;
    uvec3 hFaceCounts = transEntry.yzw;

    int quadIndex = ffLodOriginalQuad(int(visQuad), hTransition, hFaceCounts);
    vec3 tileOffset = vec3(hTileOrigin - ivec3(hCamBits.xyz)) - uintBitsToFloat(hCamOpts.xyz);
    uint wgFormat = hGeomInfo.y & 127u;
    float cellScale = float(hMaskInfo.y & 0x1fffffffu);

    uint face = 0u;
    uint matId = 0u;
    uint color = 0xffffffffu;
    vec2 rawLightVec = vec2(0.0);
    bool shadeOne = false;
    vec3 pos = vec3(0.0);
    float inward = 0.0;

    if (wgFormat == 82u || wgFormat == 114u) {
        uvec2 record = ffGeometryPair(hGeomInfo.x + uint(quadIndex) * 2u, hGeomInfo);
        uint expBits = (hGeomInfo.y >> 8u) & 15u;
        uint grid = (record.x & 0x1ffffffu) | (expBits << 25u);
        uint metadata = record.y & 0x1fffffffu;
        face = (metadata >> 24u) & 7u;
        matId = metadata & 16383u;
        uint tintIdx = ((record.x >> 25u) & 127u) | ((record.y >> 29u) << 7u);
        if ((metadata & 16384u) != 0u) {
            uvec4 model = texelFetch(MaterialFaces, int(matId) * 7 + 4);
            if ((model.x & 33554432u) != 0u) {
                float scale = (model.x & 67108864u) != 0u ? 1.0 : cellScale;
                float rawInward = uintBitsToFloat(model.w) * scale;
                inward = (face & 1u) == 0u ? rawInward : -rawInward;
            }
        }
        pos = wgFormat == 114u ? ffGridCellPosition(grid, face, int(corner)) : ffGridPosition(grid, face, int(corner));
        pos[int(face >> 1u)] += inward;
        uint lightByte = (metadata >> 16u) & 255u;
        rawLightVec = vec2(float(lightByte & 15u), float((lightByte >> 4u) & 15u)) * (1.0 / 15.0);
        if (corner == 0u && tintIdx != 0u && (hGeomInfo.y & 128u) == 0u) {
            color = ffGeometryWord(hGeomInfo.x + (hGeomInfo.y >> 12u) + tintIdx - 1u, hGeomInfo);
            if (((metadata >> 27u) & 3u) == 0u && (metadata & 32768u) != 0u && (hGeomInfo.y >> 12u) > 0u) {
                uint pIdx = color >> 24u;
                uint ctrlOff = (hGeomInfo.y >> 12u) - 1u;
                uint ctrl = ffGeometryWord(hGeomInfo.x + ctrlOff, hGeomInfo);
                uint aoBaseOff = ctrlOff + (((ctrl & 0x7ffu) + 2u) & ~1u) + (((ctrlOff >> 1u) + 7u) >> 3u) * 2u;
                uint dir = ffGeometryWord(hGeomInfo.x + aoBaseOff + 1u + pIdx, hGeomInfo);
                color = (dir & 0xff000000u) | (color & 0x00ffffffu);
            }
        }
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
        if ((metadata & 16384u) != 0u && (metadata & (1u << 29u)) == 0u) {
            uvec4 model = texelFetch(MaterialFaces, int(matId) * 7 + 4);
            if ((model.x & 33554432u) != 0u) {
                float scale = (model.x & 67108864u) != 0u ? 1.0 : cellScale;
                float rawInward = uintBitsToFloat(model.w) * scale;
                inward = (face & 1u) == 0u ? rawInward : -rawInward;
            }
        }
        if (kind == 2u) pos = ffGridPosition(gridGeometry, face, int(corner));
        else if (kind == 1u) pos = ffRectanglePosition(first, face, int(corner));
        else if ((metadata & (1u << 29u)) != 0u) pos = ffPrecisePosition(first, second, int(corner));
        else pos = ffNormalPosition(first, second, int(corner));
        pos[int(face >> 1u)] += inward;

        uint cornerLightByte = (metadata >> 16u) & 255u;
        if (kind == 3u || (wgFormat & 8u) != 0u) {
            uint at = kind == 3u ? 12u : baseWords + colorWords;
            cornerLightByte = (ffGeometryWord(address + at, hGeomInfo) >> (corner * 8u)) & 255u;
        }
        rawLightVec = vec2(float(cornerLightByte & 15u), float((cornerLightByte >> 4u) & 15u)) * (1.0 / 15.0);
        shadeOne = (metadata & (1u << 29u)) != 0u;
        if (corner == 0u) {
            color = second.w;
            if (kind == 3u || (wgFormat & 4u) != 0u) {
                color = ffGeometryCornerColor(address, wgFormat, baseWords, 0u, second.w, hGeomInfo);
            }
        }
    }

    vec3 baseRel = pos + tileOffset + DistantOrigin.xyz;
    int cat = 0;
    bool catNeeded = dot(baseRel, baseRel) <= 16384.0;
    if (catNeeded && matId != 0u) {
        uvec4 identity = texelFetch(MaterialFaces, int(matId) * 7 + 5);
        if (identity.z != 0u) {
            cat = ff_packMeshCategory(identity.z);
        }
    }
    float initSky = rawLightVec.y;
    vec3 relPos = baseRel + (cat != 0 ? ff_packMeshWave(baseRel, cat, initSky) : vec3(0.0));
    vec4 clip = vp * vec4(relPos, 1.0);
    clip.xy += jitterScale * clip.w;
    gl_Position = clip;
    ff_vtxVis = vec4(ffSolidFaceCoordinates(face, pos) / cellScale, rawLightVec);

    if (corner == 0u) {
        uint scaleShift = uint(clamp(findLSB(max(hMaskInfo.y & 0x1fffffffu, 1u)), 0, 15));
        ff_primVis = uvec2(
            ((color & 0x00ffffffu) << 8u) | ((face & 7u) << 5u) | ((scaleShift & 15u) << 1u) | 1u,
            (matId & 0xffffu) | (shadeOne ? 0x10000u : 0u)
        );
    } else {
        ff_primVis = uvec2(0u);
    }
}
