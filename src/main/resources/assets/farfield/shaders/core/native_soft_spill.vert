#version 460
#extension GL_EXT_buffer_reference : require
#extension GL_EXT_buffer_reference_uvec2 : require

layout(std140, set = 0, binding = BIND_PROJECTION) uniform Projection {
    mat4 ProjMat;
};

layout(std140, set = 0, binding = BIND_DYNAMIC_TRANSFORMS) uniform DynamicTransforms {
    mat4 ModelViewMat;
    mat4 TextureMat;
    vec4 ColorModulator;
    vec3 ModelOffset;
};

layout(set = 0, binding = BIND_SECTION_READINESS) uniform usamplerBuffer SectionReadiness;

#ifdef BIND_LOD_CAMERA
layout(std140, set = 0, binding = BIND_LOD_CAMERA) uniform LodCamera {
    uvec4 LodCameraBits;
    uvec4 LodCameraOptions;
};
uvec4 lodCameraBits() { return LodCameraBits; }
uvec4 lodCameraOptions() { return LodCameraOptions; }
#else
uvec4 lodCameraBits() { return texelFetch(SectionReadiness, 0); }
uvec4 lodCameraOptions() { return texelFetch(SectionReadiness, 1); }
#endif

layout(set = 0, binding = BIND_MATERIAL_FACES) uniform usamplerBuffer MaterialFaces;
layout(set = 0, binding = BIND_GEOMETRY_PAGES) uniform usamplerBuffer GeometryPages;
layout(set = 0, binding = BIND_QUAD_RECORDS_0) uniform usamplerBuffer QuadRecords0;
layout(set = 0, binding = BIND_QUAD_RECORDS_1) uniform usamplerBuffer QuadRecords1;
layout(set = 0, binding = BIND_QUAD_RECORDS_2) uniform usamplerBuffer QuadRecords2;
layout(set = 0, binding = BIND_QUAD_RECORDS_3) uniform usamplerBuffer QuadRecords3;

layout(buffer_reference, std430, buffer_reference_align = 8) readonly buffer _FfSpillBuf {
    uvec2 items[];
};
layout(buffer_reference, std430, buffer_reference_align = 4) readonly buffer _FfInstBuf {
    uint words[];
};
layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer _FfTexelBuf {
    uvec4 texels[];
};

layout(push_constant) uniform NativeSoftSpillParams {
    uvec2 spillAddr;
    uvec2 instAddr;
    uvec2 pagesAddr;
    uvec2 slab0Addr;
    uvec2 slab1Addr;
    uvec2 slab2Addr;
    uvec2 slab3Addr;
    uint flags;
    uint spillBatchEnd;
} ffParams;

layout(location = 0) out vec4 lodSolidCoordFog;
layout(location = 1) flat out uvec2 lodSolidMeta;
layout(location = 2) flat out uvec2 lodSolidAo;

const vec2 CORNER_UV[4] = vec2[4](vec2(0, 0), vec2(1, 0), vec2(1, 1), vec2(0, 1));

uvec4 ffCachedPage;
uint ffCachedPageIndex = 0xffffffffu;

uvec4 physicalGeometryTexel(uint slab, uint word) {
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

uvec4 geometryTexel(uint address, uvec2 geomInfo) {
    if ((geomInfo.x & 0x80000000u) != 0u) {
        return physicalGeometryTexel((geomInfo.x >> 29u) & 3u, address & 0x1fffffffu);
    }
    uint pageIndex = address >> 14u;
    if (pageIndex != ffCachedPageIndex) {
        ffCachedPage = (ffParams.flags & 8u) != 0u
            ? _FfTexelBuf(ffParams.pagesAddr).texels[pageIndex]
            : texelFetch(GeometryPages, int(pageIndex));
        ffCachedPageIndex = pageIndex;
    }
    uvec4 page = ffCachedPage;
    return physicalGeometryTexel(page.x, page.y + (address & 16383u));
}

uint geometryWord(uint address, uvec2 geomInfo) {
    return geometryTexel(address, geomInfo)[address & 3u];
}

uvec4 geometryFour(uint address, uvec2 geomInfo) {
    uvec4 a = geometryTexel(address, geomInfo);
    uint lane = address & 3u;
    if (lane == 0u) return a;
    uvec4 b = geometryTexel(address + 4u, geomInfo);
    if (lane == 1u) return uvec4(a.yzw, b.x);
    if (lane == 2u) return uvec4(a.zw, b.xy);
    return uvec4(a.w, b.xyz);
}

uvec4 geometryThree(uint address, uvec2 geomInfo) {
    uvec4 a = geometryTexel(address, geomInfo);
    uint lane = address & 3u;
    if (lane == 0u) return uvec4(a.xyz, 0u);
    if (lane == 1u) return uvec4(a.yzw, 0u);
    uvec4 b = geometryTexel(address + 2u, geomInfo);
    return lane == 2u ? uvec4(a.zw, b.x, 0u) : uvec4(a.w, b.xy, 0u);
}

uvec2 geometryPair(uint address, uvec2 geomInfo) {
    uvec4 a = geometryTexel(address, geomInfo);
    return (address & 2u) == 0u ? a.xy : a.zw;
}

uint geometryCornerColor(uint address, uint format, uint baseWords, uint corner, uint baseColor, uvec2 geomInfo) {
    if ((format & 32u) != 0u) {
        uint bit = corner * 24u, word = bit >> 5u, shift = bit & 31u;
        uint rgb = geometryWord(address + baseWords + word, geomInfo) >> shift;
        if (shift > 8u) rgb |= geometryWord(address + baseWords + word + 1u, geomInfo) << (32u - shift);
        return (baseColor & 0xff000000u) | (rgb & 0xffffffu);
    }
    return geometryWord(address + ((format & 3u) == 3u ? 8u : baseWords) + corner, geomInfo);
}

vec2 solidFaceCoordinates(uint face, vec3 p) {
    if (face == 0u) return p.zy;
    if (face == 1u) return vec2(-p.z, p.y);
    if (face == 2u) return vec2(-p.z, p.x);
    if (face == 3u) return p.zx;
    if (face == 4u) return vec2(-p.x, p.y);
    return p.xy;
}

vec3 gridFacePosUv(vec3 base, float u, float v, uint face, int corner, out vec2 uv) {
    vec2 st = CORNER_UV[corner];
    vec3 p;
    if (face == 0u) {
        p = vec3(base.x, base.y + st.y * u, base.z + st.x * v);
        uv = p.zy;
    } else if (face == 1u) {
        p = vec3(base.x, base.y + st.y * u, base.z + (1.0 - st.x) * v);
        uv = vec2(-p.z, p.y);
    } else if (face == 2u) {
        p = vec3(base.x + st.y * v, base.y, base.z + (1.0 - st.x) * u);
        uv = vec2(-p.z, p.x);
    } else if (face == 3u) {
        p = vec3(base.x + st.y * v, base.y, base.z + st.x * u);
        uv = p.zx;
    } else if (face == 4u) {
        p = vec3(base.x + (1.0 - st.x) * u, base.y + st.y * v, base.z);
        uv = vec2(-p.x, p.y);
    } else {
        p = vec3(base.x + st.x * u, base.y + st.y * v, base.z);
        uv = p.xy;
    }
    float spanS = face < 2u ? v : u;
    float spanT = face < 2u ? u : v;
    uv += vec2(spanS == 1.0 ? (st.x < 0.5 ? 0.001 : -0.001) : 0.0,
               spanT == 1.0 ? (st.y < 0.5 ? 0.001 : -0.001) : 0.0);
    return p;
}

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

vec3 rectangleVertex(vec3 base, float u, float v, float scale, uint face, int corner) {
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

vec3 rectanglePosition(uvec4 record, uint face, int corner) {
    return rectangleVertex(vec3(record.x & 1023u, (record.x >> 10u) & 1023u, (record.x >> 20u) & 1023u),
        float(((record.x >> 30u) | (record.y << 2u)) & 1023u), float((record.y >> 8u) & 1023u),
        float(1u << ((record.y >> 18u) & 15u)) / 16.0, face, corner);
}

vec3 gridPosition(uint packed, uint face, int corner) {
    return rectangleVertex(vec3(packed & 31u, (packed >> 5u) & 31u, (packed >> 10u) & 31u),
        float(((packed >> 15u) & 31u) + 1u), float(((packed >> 20u) & 31u) + 1u), float(1u << ((packed >> 25u) & 15u)) / 16.0, face, corner);
}

vec3 gridCellPosition(uint packed, uint face, int corner) {
    vec3 base = vec3(packed & 31u, (packed >> 5u) & 31u, (packed >> 10u) & 31u);
    base[int(face >> 1u)] += float(face & 1u);
    return rectangleVertex(base,
        float(((packed >> 15u) & 31u) + 1u), float(((packed >> 20u) & 31u) + 1u), float(1u << ((packed >> 25u) & 15u)) / 16.0, face, corner);
}

void main() {
    if (uint(gl_InstanceIndex) >= ffParams.spillBatchEnd) {
        gl_Position = vec4(2.0, 2.0, 2.0, 1.0);
        lodSolidCoordFog = vec4(0.0);
        lodSolidMeta = uvec2(0u);
        lodSolidAo = uvec2(0u);
        return;
    }
    uvec2 sq = _FfSpillBuf(ffParams.spillAddr).items[uint(gl_InstanceIndex)];
    uint inst = sq.x;
    int quadIndex = int(sq.y);
    int corner = gl_VertexIndex & 3;

    uint baseOff = inst * 7u;
    ivec3 tileOrigin = ivec3(
        int(_FfInstBuf(ffParams.instAddr).words[baseOff + 0u]),
        int(_FfInstBuf(ffParams.instAddr).words[baseOff + 1u]),
        int(_FfInstBuf(ffParams.instAddr).words[baseOff + 2u]));
    uvec2 maskInfo = uvec2(
        _FfInstBuf(ffParams.instAddr).words[baseOff + 3u],
        _FfInstBuf(ffParams.instAddr).words[baseOff + 4u]);
    uvec2 geomInfo = uvec2(
        _FfInstBuf(ffParams.instAddr).words[baseOff + 5u],
        _FfInstBuf(ffParams.instAddr).words[baseOff + 6u]);

    uint format = geomInfo.y & 127u;
    uvec4 camera = lodCameraBits();
    vec3 fraction = uintBitsToFloat(lodCameraOptions().xyz);
    vec3 tileOffset = vec3(tileOrigin - ivec3(camera.xyz)) - fraction;

    if (format == 82u || format == 114u) {
        bool directPhys = (geomInfo.x & 0x80000000u) != 0u;
        uint physSlab = (geomInfo.x >> 29u) & 3u;
        uint physAddr = (geomInfo.x & 0x1fffffffu) + uint(quadIndex) * 2u;
        uvec4 pairTexel = directPhys ? physicalGeometryTexel(physSlab, physAddr)
                                     : geometryTexel(geomInfo.x + uint(quadIndex) * 2u, geomInfo);
        uvec2 record = (physAddr & 2u) == 0u ? pairTexel.xy : pairTexel.zw;
        uint expBits = (geomInfo.y >> 8u) & 15u;
        uint grid = (record.x & 0x1ffffffu) | (expBits << 25u);
        uint metadata = record.y & 0x1fffffffu;
        uint face = (metadata >> 24u) & 7u;
        float scale = float(1u << expBits) * 0.0625;

        vec3 gBase = vec3(grid & 31u, (grid >> 5u) & 31u, (grid >> 10u) & 31u);
        if (format == 114u) gBase[int(face >> 1u)] += float(face & 1u);
        vec2 uv;
        vec3 cellPos = gridFacePosUv(gBase, float(((grid >> 15u) & 31u) + 1u), float(((grid >> 20u) & 31u) + 1u), face, corner, uv);
        vec3 position = cellPos * scale;
        uint matId = metadata & 16383u;
        if ((metadata & 16384u) != 0u) {
            uvec4 model = texelFetch(MaterialFaces, int(matId) * 7 + 4);
            if ((model.x & 33554432u) != 0u) {
                float inwardScale = (model.x & 67108864u) != 0u ? 1.0 : float(maskInfo.y & 0x1fffffffu);
                float inward = uintBitsToFloat(model.w) * inwardScale;
                position[int(face >> 1u)] += (face & 1u) == 0u ? inward : -inward;
            }
        }
        vec3 relativePosition = position + tileOffset;
        vec3 viewPosition = mat3(ModelViewMat) * relativePosition + ModelViewMat[3].xyz;
        gl_Position = ProjMat * vec4(viewPosition, 1.0);

        uint color = 0xffffffffu;
        uvec2 solidAo = uvec2(0u);
        if (corner == 0) {
            uint tintIdx = ((record.x >> 25u) & 127u) | ((record.y >> 29u) << 7u);
            if (tintIdx != 0u && (geomInfo.y & 128u) == 0u) {
                uint basePhys = geomInfo.x & 0x1fffffffu;
                uint tintWord = basePhys + (geomInfo.y >> 12u) + tintIdx - 1u;
                color = directPhys ? physicalGeometryTexel(physSlab, tintWord)[tintWord & 3u]
                                   : geometryWord(geomInfo.x + (geomInfo.y >> 12u) + tintIdx - 1u, geomInfo);
                if (((metadata >> 27u) & 3u) == 0u && (metadata & 32768u) != 0u && (geomInfo.y >> 12u) > 0u) {
                    uint pIdx = color >> 24u;
                    uint ctrlOff = (geomInfo.y >> 12u) - 1u;
                    uint ctrlWord = basePhys + ctrlOff;
                    uint ctrl = directPhys ? physicalGeometryTexel(physSlab, ctrlWord)[ctrlWord & 3u]
                                           : geometryWord(geomInfo.x + ctrlOff, geomInfo);
                    uint aoBaseOff = ctrlOff + (((ctrl & 0x7ffu) + 2u) & ~1u) + (((ctrlOff >> 1u) + 7u) >> 3u) * 2u;
                    uint dirWord = basePhys + aoBaseOff + 1u + pIdx;
                    uint dir = directPhys ? physicalGeometryTexel(physSlab, dirWord)[dirWord & 3u]
                                          : geometryWord(geomInfo.x + aoBaseOff + 1u + pIdx, geomInfo);
                    color = (dir & 0xff000000u) | (color & 0x00ffffffu);
                    uint patchRelOff = aoBaseOff + (dir & 0xffffu);
                    uint patchAddr = directPhys ? ((geomInfo.x & 0xe0000000u) | (basePhys + patchRelOff))
                                                : (geomInfo.x + patchRelOff);
                    ivec3 ig = ivec3(grid & 31u, (grid >> 5u) & 31u, (grid >> 10u) & 31u);
                    int iu = int((grid >> 15u) & 31u) + 1;
                    int iv = int((grid >> 20u) & 31u) + 1;
                    uint spanS = face < 2u ? uint(iv) : uint(iu);
                    uint spanT = face < 2u ? uint(iu) : uint(iv);
                    ivec2 uv0 = face == 0u ? ivec2(ig.z, ig.y)
                              : (face == 1u ? ivec2(-ig.z - iv, ig.y)
                              : (face == 3u ? ivec2(ig.z, ig.x)
                              : (face == 4u ? ivec2(-ig.x - iu, ig.y)
                              : ivec2(ig.x, ig.y))));
                    solidAo = uvec2(patchAddr,
                            0x80000000u | (uint(uv0.x + 32) & 127u) | ((uint(uv0.y + 32) & 127u) << 7u)
                            | ((spanS - 1u) << 14u) | ((spanT - 1u) << 19u));
                }
            }
        }
        uint cellScaleU = maskInfo.y & 0x1fffffffu;
        if (expBits < 4u || (1u << (expBits - 4u)) != cellScaleU) uv *= scale / float(cellScaleU);
        float xz2 = dot(relativePosition.xz, relativePosition.xz);
        float sphDist = all(equal(ModelViewMat[3].xyz, vec3(0.0)))
                ? sqrt(xz2 + relativePosition.y * relativePosition.y)
                : length(viewPosition);
        lodSolidCoordFog = vec4(uv, sphDist, max(sqrt(xz2), abs(relativePosition.y)));
        uint aoLv = cellScaleU <= 1u ? 0u : (cellScaleU == 2u ? 1u : 2u);
        lodSolidMeta = uvec2(color, matId | (((metadata >> 16u) & 255u) << 14u) | (((metadata >> 27u) & 3u) << 22u) | (aoLv << 24u));
        lodSolidAo = solidAo;
        return;
    }

    if (format == 1u) {
        uint address = geomInfo.x + uint(quadIndex) * 4u;
        uvec4 record = geometryFour(address, geomInfo);
        uint metadata = record.z;
        uint face = (metadata >> 24u) & 7u;
        vec3 position = rectanglePosition(record, face, corner);
        uint matId = metadata & 16383u;
        if ((metadata & 16384u) != 0u && (metadata & (1u << 29u)) == 0u) {
            uvec4 model = texelFetch(MaterialFaces, int(matId) * 7 + 4);
            if ((model.x & 33554432u) != 0u) {
                float sc = (model.x & 67108864u) != 0u ? 1.0 : float(maskInfo.y & 0x1fffffffu);
                float inward = uintBitsToFloat(model.w) * sc;
                position[int(face >> 1u)] += (face & 1u) == 0u ? inward : -inward;
            }
        }
        vec3 relativePosition = position + tileOffset;
        vec3 viewPosition = mat3(ModelViewMat) * relativePosition + ModelViewMat[3].xyz;
        gl_Position = ProjMat * vec4(viewPosition, 1.0);
        float invCellScale = 1.0 / float(maskInfo.y & 0x1fffffffu);
        lodSolidCoordFog = vec4(
                solidFaceCoordinates(face, position) * invCellScale,
                length(viewPosition),
                max(length(relativePosition.xz), abs(relativePosition.y)));
        uint cellScaleU = maskInfo.y & 0x1fffffffu;
        uint aoLv = cellScaleU <= 1u ? 0u : (cellScaleU == 2u ? 1u : 2u);
        lodSolidMeta = uvec2(record.w, matId | (((metadata >> 16u) & 255u) << 14u) | (((metadata >> 27u) & 3u) << 22u) | (aoLv << 24u));
        lodSolidAo = uvec2(0u);
        return;
    }

    uint kind = format & 3u;
    uint baseWords = kind == 1u ? 4u : kind == 2u ? 3u : kind == 3u ? 16u : 8u;
    uint colorWords = (format & 4u) == 0u ? 0u : (format & 32u) != 0u ? 3u : 4u;
    uint stride = (format == 18u || format == 66u) ? 2u : baseWords + colorWords + ((format & 8u) != 0u ? 1u : 0u);
    uint address = geomInfo.x + uint(quadIndex) * stride;
    uvec4 first;
    if (format == 66u) {
        uvec2 rec = geometryPair(address + 4u, geomInfo);
        uint tIdx = ((rec.x >> 25u) & 127u) | ((rec.y >> 29u) << 7u);
        uint cWord = (tIdx == 0u || (geomInfo.y & 128u) != 0u)
                ? 0xffffffffu
                : geometryWord(geomInfo.x + (geomInfo.y >> 12u) + tIdx - 1u, geomInfo);
        first = uvec4(rec.x, rec.y & 0x1fffffffu, cWord, 0u);
    } else if (format == 18u) {
        uvec2 rec = geometryPair(address + 4u, geomInfo);
        uint palBase = geomInfo.x + (geomInfo.y >> 12u);
        first = uvec4(rec.x, geometryPair(palBase + rec.y * 2u, geomInfo), 0u);
    } else {
        first = kind == 2u ? geometryThree(address, geomInfo) : geometryFour(address, geomInfo);
    }
    uvec4 second;
    uint gridGeometry = first.x;
    bool rectangle = kind == 1u || kind == 2u;
    if (kind == 2u) {
        first = uvec4(0u, 0u, first.y, first.z);
        second = first;
    } else {
        second = rectangle ? first : geometryFour(address + 4u, geomInfo);
    }
    uint metadata = second.z;
    uint face = (metadata >> 24u) & 7u;
    vec3 position = kind == 2u
            ? gridPosition(gridGeometry, face, corner)
            : (kind == 1u
                ? rectanglePosition(first, face, corner)
                : ((metadata & (1u << 29u)) != 0u ? precisePosition(first, second, corner) : normalPosition(first, second, corner)));
    uint matId = metadata & 16383u;
    if ((metadata & 16384u) != 0u && (metadata & (1u << 29u)) == 0u) {
        uvec4 model = texelFetch(MaterialFaces, int(matId) * 7 + 4);
        if ((model.x & 33554432u) != 0u) {
            float sc = (model.x & 67108864u) != 0u ? 1.0 : float(maskInfo.y & 0x1fffffffu);
            float inward = uintBitsToFloat(model.w) * sc;
            position[int(face >> 1u)] += (face & 1u) == 0u ? inward : -inward;
        }
    }
    vec3 relativePosition = position + tileOffset;
    vec4 viewPosition = ModelViewMat * vec4(relativePosition, 1.0);
    gl_Position = ProjMat * viewPosition;
    uint color = second.w;
    if (kind == 3u || (format & 4u) != 0u) {
        color = geometryCornerColor(address, format, baseWords, uint(corner), second.w, geomInfo);
    }
    float cellScale = float(maskInfo.y & 0x1fffffffu);
    lodSolidCoordFog = vec4(
            solidFaceCoordinates(face, position) / cellScale,
            length(viewPosition.xyz),
            max(length(relativePosition.xz), abs(relativePosition.y)));
    uint cellScaleU = maskInfo.y & 0x1fffffffu;
    uint aoLv = cellScaleU <= 1u ? 0u : (cellScaleU == 2u ? 1u : 2u);
    lodSolidMeta = uvec2(color, matId | (((metadata >> 16u) & 255u) << 14u) | (((metadata >> 27u) & 3u) << 22u) | (aoLv << 24u));
    lodSolidAo = uvec2(0u);
}
