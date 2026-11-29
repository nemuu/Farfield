
#ifndef FARFIELD_ABI_LIBRARY
#include <minecraft:projection.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:sample_lightmap.glsl>
#endif
#include <farfield:lod_varying_locations.glsl>
#if defined(FARFIELD_ABI_LIBRARY) && defined(LOD_EARLY_Z_SOLID)
#define LOD_PACK_SOLID_COMPACT_IO
#elif defined(FARFIELD_ABI_LIBRARY) && defined(LOD_PACK_COMPACT_CUTOUT)
#define LOD_PACK_CUTOUT_COMPACT_IO
#elif defined(FARFIELD_ABI_LIBRARY) && defined(LOD_EARLY_Z_CLASSIC)
#define LOD_PACK_CLASSIC_COMPACT_IO
#endif
#ifndef FARFIELD_ABI_LIBRARY
invariant gl_Position;
#endif

layout(location = 0) in ivec3 TileOrigin;
layout(location = 1) in uvec2 MaskInfo;
layout(location = 2) in uvec2 GeometryInfo;
layout(location = 3) in uint TransitionInfo;
layout(location = 4) in uvec3 FaceCounts;
#ifdef LOD_PAGED_GEOMETRY
uniform usamplerBuffer GeometryPages;
uniform usamplerBuffer QuadRecords0;
uniform usamplerBuffer QuadRecords1;
uniform usamplerBuffer QuadRecords2;
uniform usamplerBuffer QuadRecords3;
uvec4 cachedGeometryPage;
uint cachedGeometryPageIndex=0xffffffffu;
uvec4 physicalGeometryTexel(uint slab,uint word) {
    int texel=int(word>>2u);
    if(slab==0u)return texelFetch(QuadRecords0,texel);
    if(slab==1u)return texelFetch(QuadRecords1,texel);
    if(slab==2u)return texelFetch(QuadRecords2,texel);
    return texelFetch(QuadRecords3,texel);
}
uvec4 geometryTexel(uint address) {
    if((GeometryInfo.x&0x80000000u)!=0u)
        return physicalGeometryTexel((GeometryInfo.x>>29u)&3u,address&0x1fffffffu);
    uint pageIndex=address>>14u;
    if(pageIndex!=cachedGeometryPageIndex){
        cachedGeometryPage=texelFetch(GeometryPages,int(pageIndex));cachedGeometryPageIndex=pageIndex;
    }
    uvec4 page=cachedGeometryPage;
    return physicalGeometryTexel(page.x,page.y+(address&16383u));
}
uint geometryWord(uint address) {return geometryTexel(address)[address&3u];}
uint geometryCornerColor(uint address,uint format,uint baseWords,uint corner,uint baseColor) {
    if((format&32u)!=0u){
        uint bit=corner*24u,word=bit>>5u,shift=bit&31u;
        uint rgb=geometryWord(address+baseWords+word)>>shift;
        if(shift>8u)rgb|=geometryWord(address+baseWords+word+1u)<<(32u-shift);
        return (baseColor&0xff000000u)|(rgb&0xffffffu);
    }
    return geometryWord(address+((format&3u)==3u?8u:baseWords)+corner);
}
uvec2 geometryPair(uint address) {
    uvec4 a=geometryTexel(address);
    return (address&2u)==0u?a.xy:a.zw;
}
uvec4 geometryFour(uint address) {
    uvec4 a=geometryTexel(address);
    uint lane=address&3u;
    if(lane==0u)return a;
    uvec4 b=geometryTexel(address+4u);
    if(lane==1u)return uvec4(a.yzw,b.x);
    if(lane==2u)return uvec4(a.zw,b.xy);
    return uvec4(a.w,b.xyz);
}
uvec4 geometryThree(uint address) {
    uvec4 a=geometryTexel(address);
    uint lane=address&3u;
    if(lane==0u)return uvec4(a.xyz,0u);
    if(lane==1u)return uvec4(a.yzw,0u);
    uvec4 b=geometryTexel(address+2u);
    return lane==2u?uvec4(a.zw,b.x,0u):uvec4(a.w,b.xy,0u);
}
#include <farfield:lod_geometry_header.glsl>
#include <farfield:lod_face_groups.glsl>
#else
uniform usamplerBuffer QuadRecords;
#endif
uniform usamplerBuffer SectionReadiness;
uniform usamplerBuffer MaterialFaces;
uniform sampler2D Lightmap;
#include <farfield:lod_camera.glsl>
#ifdef LOD_SHADER_PACK
// DistantOrigin.xyz moves camera-relative positions into the caller's frame (a light origin for shadows).
layout(std140) uniform DistantFrame { vec4 DistantFrameData; vec4 DistantOrigin; };
#endif

#ifdef LOD_SOLID_COMPACT_IO
#define LOD_COMPACT_IO_ACTIVE
#elif defined(LOD_CUTOUT_COMPACT_IO)
#define LOD_COMPACT_IO_ACTIVE
#elif defined(LOD_CLASSIC_COMPACT_IO)
#define LOD_COMPACT_IO_ACTIVE
#endif
#ifdef LOD_COMPACT_IO_ACTIVE
#ifndef LOD_DEPTH_ONLY
layout(location = LOD_LOC_0) out vec4 lodSolidCoordFog;
layout(location = LOD_LOC_1) flat out uvec2 lodSolidMeta;
#if defined(LOD_SOLID_COMPACT_IO) && defined(LOD_PAGED_GEOMETRY) && !defined(FARFIELD_ABI_LIBRARY)
layout(location = LOD_LOC_2) flat out uvec2 lodSolidAo;
#endif
#endif
#elif defined(LOD_PACK_SOLID_COMPACT_IO) || defined(LOD_PACK_CUTOUT_COMPACT_IO) || defined(LOD_PACK_CLASSIC_COMPACT_IO)
layout(location = LOD_LOC_0) out vec2 lodPackSolidUv;
layout(location = LOD_LOC_1) flat out uvec2 lodPackSolidMeta;
#else
#ifdef FARFIELD_ABI_LIBRARY
layout(location = LOD_LOC_0) out vec4 lodColor;
layout(location = LOD_LOC_1) out vec3 lodLocalPosition;
layout(location = LOD_LOC_2) flat out uvec2 maskInfo;
layout(location = LOD_LOC_3) flat out uvec3 materialInfo;
layout(location = LOD_LOC_4) out vec2 detailCorner;
layout(location = LOD_LOC_5) flat out uint lodTransition;
layout(location = LOD_LOC_6) flat out ivec3 lodTileOrigin;
vec3 lodVertexLight;
#else
layout(location = LOD_LOC_0) out vec4 lodColor;
layout(location = LOD_LOC_1) out float lodDistance;
layout(location = LOD_LOC_2) out vec3 lodLocalPosition;
layout(location = LOD_LOC_3) flat out uvec2 maskInfo;
layout(location = LOD_LOC_4) out float lodCylindricalDistance;
layout(location = LOD_LOC_5) flat out uvec3 materialInfo;
layout(location = LOD_LOC_6) out vec2 detailCorner;
layout(location = LOD_LOC_7) flat out uint lodTransition;
layout(location = LOD_LOC_8) out vec3 lodVertexLight;
layout(location = LOD_LOC_9) flat out ivec3 lodTileOrigin;
#endif
#include <farfield:corner_lighting.glsl>
#endif

const int TRIANGLE_CORNERS[6] = int[6](0, 1, 2, 0, 2, 3);
const vec2 CORNER_UV[4] = vec2[4](vec2(0,0), vec2(1,0), vec2(1,1), vec2(0,1));

#if ((defined(LOD_SOLID_COMPACT_IO) || defined(LOD_CUTOUT_COMPACT_IO) || defined(LOD_CLASSIC_COMPACT_IO)) && !defined(LOD_DEPTH_ONLY)) || defined(LOD_PACK_SOLID_COMPACT_IO) || defined(LOD_PACK_CUTOUT_COMPACT_IO) || defined(LOD_PACK_CLASSIC_COMPACT_IO)
vec2 solidFaceCoordinates(uint face, vec3 p) {
    if (face == 0u) return p.zy;
    if (face == 1u) return vec2(-p.z, p.y);
    if (face == 2u) return vec2(-p.z, p.x);
    if (face == 3u) return p.zx;
    if (face == 4u) return vec2(-p.x, p.y);
    return p.xy;
}
#endif
#if (defined(LOD_SOLID_COMPACT_IO) || defined(LOD_CUTOUT_COMPACT_IO) || defined(LOD_CLASSIC_COMPACT_IO)) && !defined(LOD_DEPTH_ONLY)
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
#endif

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
    return rectangleVertex(vec3(record.x&1023u,(record.x>>10u)&1023u,(record.x>>20u)&1023u),
        float(((record.x>>30u)|(record.y<<2u))&1023u),float((record.y>>8u)&1023u),
        float(1u<<((record.y>>18u)&15u))/16.0,face,corner);
}
vec3 gridPosition(uint packed, uint face, int corner) {
    return rectangleVertex(vec3(packed&31u,(packed>>5u)&31u,(packed>>10u)&31u),
        float(((packed>>15u)&31u)+1u),float(((packed>>20u)&31u)+1u),float(1u<<((packed>>25u)&15u))/16.0,face,corner);
}
vec3 gridCellPosition(uint packed, uint face, int corner) {
    vec3 base = vec3(packed&31u,(packed>>5u)&31u,(packed>>10u)&31u);
    base[int(face>>1u)] += float(face&1u);
    return rectangleVertex(base,
        float(((packed>>15u)&31u)+1u),float(((packed>>20u)&31u)+1u),float(1u<<((packed>>25u)&15u))/16.0,face,corner);
}

#if defined(LOD_SHADER_PACK) && !defined(LOD_PACK_SHADOW)
// Early rejection (farfield.earlyReject, DistantFrame.w): pack fragment programs discard, so a quad whose every
// fragment farfieldDiscards() would remove is still rasterized and shaded up to that test. These are the same native
// coverage and range rules, applied to the quad's bounds: when they remove all of it, the quad collapses to one point.
// Shadow programs skip it: they draw six vertices per quad and their saved fragments are cheap (+0.1 ms measured).
float farfieldSectionOffset(int section, int cameraInteger, float cameraFraction) {
    int lower = section * 16 - cameraInteger - 1;
    int upper = lower + 18;
    return float(lower > 0 ? lower : min(upper, 0)) - cameraFraction;
}
bool farfieldColumnCovers(ivec2 chunk, int firstSection, int lastSection, int span, ivec3 cameraInteger, vec3 cameraFraction, float radius) {
    ivec2 worldChunk = TileOrigin.xz / 16 + chunk;
    vec2 horizontal = vec2(farfieldSectionOffset(worldChunk.x, cameraInteger.x, cameraFraction.x),
                           farfieldSectionOffset(worldChunk.y, cameraInteger.z, cameraFraction.z));
    if (dot(horizontal, horizontal) >= radius * radius) return false;
    uvec4 ready = texelFetch(SectionReadiness, int(MaskInfo.x) + (chunk.y * span + chunk.x) * 2);
    int brickSection = TileOrigin.y / 16 - 1;
    for (int section = firstSection; section <= lastSection; section++) {
        if (section < 0 || section >= 128 || (ready[section >> 5] & (1u << uint(section & 31))) == 0u
                || abs(farfieldSectionOffset(brickSection + section, cameraInteger.y, cameraFraction.y)) >= radius) return false;
    }
    return true;
}
/**
 * False when this corner alone proves the quad keeps a fragment: it lies well inside the visible range and outside
 * native coverage (no ready column can contain it). Every corner of a quad that is rejected passes this, so all four
 * still agree, and most quads skip decoding the other corners.
 */
bool farfieldQuadMayBeDiscarded(vec3 corner) {
    uvec4 cameraBits = lodCameraBits(), cameraOptions = lodCameraOptions();
    vec3 relative = corner + vec3(TileOrigin - ivec3(cameraBits.xyz)) - uintBitsToFloat(cameraOptions.xyz);
    float horizontal = length(relative.xz), visible = float(((cameraOptions.w >> 1u) & 0x7FFFFFu)) - 48.0;
    if (horizontal > visible || abs(relative.y) > visible) return true;
    float native = uintBitsToFloat(cameraBits.w) + 48.0;
    return MaskInfo.x != 0u && horizontal < native && abs(relative.y) < native;
}
/** True when farfieldDiscards() removes every fragment inside these local bounds. */
bool farfieldQuadDiscarded(vec3 low, vec3 high) {
    uvec4 cameraBits = lodCameraBits(), cameraOptions = lodCameraOptions();
    ivec3 cameraInteger = ivec3(cameraBits.xyz);
    vec3 cameraFraction = uintBitsToFloat(cameraOptions.xyz);
    vec3 offset = vec3(TileOrigin - cameraInteger) - cameraFraction;
    vec3 relativeLow = low + offset, relativeHigh = high + offset;
    float visible = float(((cameraOptions.w >> 1u) & 0x7FFFFFu)) + 0.5;
    vec2 nearest = clamp(vec2(0), relativeLow.xz, relativeHigh.xz);
    if (dot(nearest, nearest) > visible * visible || relativeLow.y > visible || relativeHigh.y < -visible) return true;
    if (MaskInfo.x == 0u) return false;
    // Bit 29 marks a mesh-group owner: its readiness mask spans twice its cell scale.
    int span = int((MaskInfo.y & 0x1fffffffu) << ((MaskInfo.y >> 29u) & 1u));
    // Widened bounds take in the neighbour columns and sections a boundary fragment also requires.
    ivec2 firstChunk = clamp(ivec2(floor((low.xz - 0.01) / 16.0)), ivec2(0), ivec2(span - 1));
    ivec2 lastChunk = clamp(ivec2(floor((high.xz + 0.01) / 16.0)), ivec2(0), ivec2(span - 1));
    int firstSection = int(floor((low.y - 0.01) / 16.0)) + 1, lastSection = int(floor((high.y + 0.01) / 16.0)) + 1;
    if (any(greaterThan(lastChunk - firstChunk, ivec2(2))) || lastSection - firstSection > 3) return false;
    float radius = uintBitsToFloat(cameraBits.w);
    for (int z = firstChunk.y; z <= lastChunk.y; z++)
        for (int x = firstChunk.x; x <= lastChunk.x; x++)
            if (!farfieldColumnCovers(ivec2(x, z), firstSection, lastSection, span, cameraInteger, cameraFraction, radius)) return false;
    return true;
}
#endif

#ifdef FARFIELD_ABI_LIBRARY
/**
 * One distant vertex in loader-neutral terms. relative is camera-relative (plus DistantOrigin); light is
 * block/sky light in 0..1; shade is the face's directional shade times captured AO, which farfieldAlbedo leaves out;
 * flags hold FarField material flags (1 water, 2 lava, emission in bits 4..7).
 */
struct FarfieldVertex { vec3 relative; vec3 normal; vec2 light; float shade; uint stateId; uint flags; vec2 spriteCenter; };
const vec3 FARFIELD_FACE_NORMALS[6] = vec3[6](vec3(-1,0,0), vec3(1,0,0), vec3(0,-1,0), vec3(0,1,0), vec3(0,0,-1), vec3(0,0,1));
// Vanilla directional shade per face; DETAIL colors already contain it.
const float FARFIELD_FACE_SHADE[6] = float[6](0.6, 0.6, 0.5, 1.0, 0.8, 0.8);
float voxelAoAverage(uint packedColor) {
    uint aoByte = packedColor >> 24u;
    if (aoByte == 255u) return 1.0;
    const float BASE_DROP[4] = float[4](0.34, 0.22, 0.10, 0.0);
    float d = BASE_DROP[aoByte & 3u] + BASE_DROP[(aoByte >> 2u) & 3u]
            + BASE_DROP[(aoByte >> 4u) & 3u] + BASE_DROP[(aoByte >> 6u) & 3u];
    return 1.0 - 0.25 * d;
}
FarfieldVertex farfieldVertex() {
#else
void main() {
#endif
#ifdef LOD_INDEXED_QUADS
    int quadIndex=gl_VertexIndex/4;
    int corner=gl_VertexIndex&3;
#else
    int quadIndex=gl_VertexIndex/6;
    int corner=TRIANGLE_CORNERS[gl_VertexIndex%6];
#endif
#ifdef LOD_PAGED_GEOMETRY
    quadIndex=lodOriginalQuad(quadIndex);
    uint format=GeometryInfo.y&127u;
#if !defined(LOD_SHADER_PACK) && !defined(FARFIELD_ABI_LIBRARY)
    if(format==82u||format==114u){
        bool directPhys=(GeometryInfo.x&0x80000000u)!=0u;
        uint physSlab=(GeometryInfo.x>>29u)&3u;
        uint physAddr=(GeometryInfo.x&0x1fffffffu)+uint(quadIndex)*2u;
        uvec4 pairTexel=directPhys?physicalGeometryTexel(physSlab,physAddr):geometryTexel(GeometryInfo.x+uint(quadIndex)*2u);
        uvec2 record=(physAddr&2u)==0u?pairTexel.xy:pairTexel.zw;
        uint expBits=(GeometryInfo.y>>8u)&15u;
        uint grid=(record.x&0x1ffffffu)|(expBits<<25u);
        uint metadata=record.y&0x1fffffffu;
        uint face=(metadata>>24u)&7u;
        float scale=float(1u<<expBits)*0.0625;
        uvec4 camera=lodCameraBits();
        vec3 fraction=uintBitsToFloat(lodCameraOptions().xyz);
        vec3 tileOffset=vec3(TileOrigin-ivec3(camera.xyz))-fraction;
#ifndef LOD_TRANSLUCENT
        if(face<6u&&((TransitionInfo&(1024u|131072u))==0u||((TransitionInfo>>(11u+(face^1u)))&1u)!=0u)){
            int axis=int(face>>1u);
            float baseCoord=float((grid>>(uint(axis)*5u))&31u)+(format==114u?float(face&1u):0.0);
            float relAxis=baseCoord*scale+tileOffset[axis];
            float bfPad=max(float(MaskInfo.y&0x1fffffffu),2.0)+0.05;
            if(((face&1u)==0u&&relAxis<-bfPad)||((face&1u)!=0u&&relAxis>bfPad)){
                gl_Position=vec4(0.0,0.0,0.0,-1.0);
                return;
            }
        }
#endif
        vec3 gBase=vec3(grid&31u,(grid>>5u)&31u,(grid>>10u)&31u);
        if(format==114u)gBase[int(face>>1u)]+=float(face&1u);
        if(((metadata>>27u)&3u)==1u&&(metadata&32768u)!=0u){
            vec3 cellCenter=(gBase+vec3(0.5))*scale+tileOffset;
            float centerDepth=-(mat3(ModelViewMat)*cellCenter+ModelViewMat[3].xyz).z;
            if(centerDepth>1.0&&(abs(ProjMat[1][1])/centerDepth)<0.00296){
                gl_Position=vec4(0.0,0.0,0.0,-1.0);
                return;
            }
        }
#if (defined(LOD_SOLID_COMPACT_IO) || defined(LOD_CUTOUT_COMPACT_IO) || defined(LOD_CLASSIC_COMPACT_IO)) && !defined(LOD_DEPTH_ONLY)
        vec2 uv;
        vec3 cellPos=gridFacePosUv(gBase,float(((grid>>15u)&31u)+1u),float(((grid>>20u)&31u)+1u),face,corner,uv);
#else
        vec3 cellPos=rectangleVertex(gBase,float(((grid>>15u)&31u)+1u),float(((grid>>20u)&31u)+1u),1.0,face,corner);
#endif
        vec3 position=cellPos*scale;
        uint matId=metadata&16383u;
        if((metadata&16384u)!=0u){
            uvec4 model=texelFetch(MaterialFaces,int(matId)*7+4);
            if((model.x&33554432u)!=0u){
                float inwardScale=(model.x&67108864u)!=0u?1.0:float(MaskInfo.y&0x1fffffffu);
                float inward=uintBitsToFloat(model.w)*inwardScale;
                position[int(face>>1u)]+=(face&1u)==0u?inward:-inward;
            }
        }
        vec3 relativePosition=position+tileOffset;
        vec3 viewPosition=mat3(ModelViewMat)*relativePosition+ModelViewMat[3].xyz;
        gl_Position=ProjMat*vec4(viewPosition,1.0);
#if defined(LOD_SOLID_COMPACT_IO) || defined(LOD_CUTOUT_COMPACT_IO) || defined(LOD_CLASSIC_COMPACT_IO)
#ifndef LOD_DEPTH_ONLY
        uint color=0xffffffffu;
        uvec2 solidAo=uvec2(0u);
        if(corner==0){
            uint tintIdx=((record.x>>25u)&127u)|((record.y>>29u)<<7u);
            if(tintIdx!=0u&&(GeometryInfo.y&128u)==0u){
                uint tintWord=(GeometryInfo.x&0x1fffffffu)+(GeometryInfo.y>>12u)+tintIdx-1u;
                color=directPhys?physicalGeometryTexel(physSlab,tintWord)[tintWord&3u]
                        :geometryWord(GeometryInfo.x+(GeometryInfo.y>>12u)+tintIdx-1u);
                if(((metadata>>27u)&3u)==0u&&(metadata&32768u)!=0u&&(GeometryInfo.y>>12u)>0u){
                    uint pIdx=color>>24u;
                    uint ctrlOff=(GeometryInfo.y>>12u)-1u;
                    uint ctrlWord=(GeometryInfo.x&0x1fffffffu)+ctrlOff;
                    uint ctrl=directPhys?physicalGeometryTexel(physSlab,ctrlWord)[ctrlWord&3u]
                            :geometryWord(GeometryInfo.x+ctrlOff);
                    uint aoBaseOff=ctrlOff+(((ctrl&0x7ffu)+2u)&~1u)+(((ctrlOff>>1u)+7u)>>3u)*2u;
                    uint dirWord=(GeometryInfo.x&0x1fffffffu)+aoBaseOff+1u+pIdx;
                    uint dir=directPhys?physicalGeometryTexel(physSlab,dirWord)[dirWord&3u]
                            :geometryWord(GeometryInfo.x+aoBaseOff+1u+pIdx);
                    color=(dir&0xff000000u)|(color&0x00ffffffu);
#if defined(LOD_SOLID_COMPACT_IO) && defined(LOD_PAGED_GEOMETRY)
                    uint patchRelOff=aoBaseOff+(dir&0xffffu);
                    uint patchAddr=directPhys?((GeometryInfo.x&0xe0000000u)|((GeometryInfo.x&0x1fffffffu)+patchRelOff))
                            :(GeometryInfo.x+patchRelOff);
                    ivec3 ig=ivec3(grid&31u,(grid>>5u)&31u,(grid>>10u)&31u);
                    int iu=int((grid>>15u)&31u)+1;
                    int iv=int((grid>>20u)&31u)+1;
                    uint spanS=face<2u?uint(iv):uint(iu);
                    uint spanT=face<2u?uint(iu):uint(iv);
                    ivec2 uv0=face==0u?ivec2(ig.z,ig.y)
                            :(face==1u?ivec2(-ig.z-iv,ig.y)
                            :(face==3u?ivec2(ig.z,ig.x)
                            :(face==4u?ivec2(-ig.x-iu,ig.y)
                            :ivec2(ig.x,ig.y))));
                    solidAo=uvec2(patchAddr,
                            0x80000000u|(uint(uv0.x+32)&127u)|((uint(uv0.y+32)&127u)<<7u)
                            |((spanS-1u)<<14u)|((spanT-1u)<<19u));
#endif
                }
            }
        }
        uint cellScaleU=MaskInfo.y&0x1fffffffu;
        if(expBits<4u||(1u<<(expBits-4u))!=cellScaleU) uv*=scale/float(cellScaleU);
        float xz2=dot(relativePosition.xz,relativePosition.xz);
        float sphDist=all(equal(ModelViewMat[3].xyz,vec3(0.0)))
                ?sqrt(xz2+relativePosition.y*relativePosition.y)
                :length(viewPosition);
        lodSolidCoordFog=vec4(uv,sphDist,max(sqrt(xz2),abs(relativePosition.y)));
        uint aoLv=cellScaleU<=1u?0u:(cellScaleU==2u?1u:2u);
        lodSolidMeta=uvec2(color,matId|(((metadata>>16u)&255u)<<14u)|(((metadata>>27u)&3u)<<22u)|(aoLv<<24u));
#if defined(LOD_SOLID_COMPACT_IO) && defined(LOD_PAGED_GEOMETRY)
        lodSolidAo=solidAo;
#endif
#endif
        return;
#else
        uint tintIdx=((record.x>>25u)&127u)|((record.y>>29u)<<7u);
        uint color=0xffffffffu;
        if(tintIdx!=0u&&(GeometryInfo.y&128u)==0u){
            uint tintWord=(GeometryInfo.x&0x1fffffffu)+(GeometryInfo.y>>12u)+tintIdx-1u;
            color=directPhys?physicalGeometryTexel(physSlab,tintWord)[tintWord&3u]
                    :geometryWord(GeometryInfo.x+(GeometryInfo.y>>12u)+tintIdx-1u);
            if(((metadata>>27u)&3u)==0u&&(metadata&32768u)!=0u&&(GeometryInfo.y>>12u)>0u){
                uint pIdx=color>>24u;
                uint ctrlOff=(GeometryInfo.y>>12u)-1u;
                uint ctrlWord=(GeometryInfo.x&0x1fffffffu)+ctrlOff;
                uint ctrl=directPhys?physicalGeometryTexel(physSlab,ctrlWord)[ctrlWord&3u]
                        :geometryWord(GeometryInfo.x+ctrlOff);
                uint aoBaseOff=ctrlOff+(((ctrl&0x7ffu)+2u)&~1u)+(((ctrlOff>>1u)+7u)>>3u)*2u;
                uint dirWord=(GeometryInfo.x&0x1fffffffu)+aoBaseOff+1u+pIdx;
                uint dir=directPhys?physicalGeometryTexel(physSlab,dirWord)[dirWord&3u]
                        :geometryWord(GeometryInfo.x+aoBaseOff+1u+pIdx);
                color=(dir&0xff000000u)|(color&0x00ffffffu);
            }
        }
        lodColor=vec4((color>>16u)&255u,(color>>8u)&255u,color&255u,color>>24u)/255.0;
        lodLocalPosition=position;
        lodTileOrigin=TileOrigin;
        maskInfo=uvec2(MaskInfo.x,MaskInfo.y&0x3fffffffu);
        materialInfo=uvec3(matId,face,((metadata>>16u)&255u)|(((metadata>>27u)&3u)<<8u));
        detailCorner=CORNER_UV[corner];
        lodTransition=TransitionInfo;
#ifdef LOD_DEPTH_ONLY
        lodDistance=0.0;
        lodCylindricalDistance=0.0;
#else
        float xz2=dot(relativePosition.xz,relativePosition.xz);
        lodDistance=all(equal(ModelViewMat[3].xyz,vec3(0.0)))
                ?sqrt(xz2+relativePosition.y*relativePosition.y)
                :length(viewPosition);
        lodCylindricalDistance=max(sqrt(xz2),abs(relativePosition.y));
#endif
        lodVertexLight=vec3(0.0);
        return;
#endif
    }else if(format==1u){
        uint address=GeometryInfo.x+uint(quadIndex)*4u;
        uvec4 record=geometryFour(address);
        uint metadata=record.z;
        uint face=(metadata>>24u)&7u;
        uvec4 camera=lodCameraBits();
        vec3 fraction=uintBitsToFloat(lodCameraOptions().xyz);
        vec3 tileOffset=vec3(TileOrigin-ivec3(camera.xyz))-fraction;
#ifndef LOD_TRANSLUCENT
        if(face<6u&&((TransitionInfo&(1024u|131072u))==0u||((TransitionInfo>>(11u+(face^1u)))&1u)!=0u)){
            int axis=int(face>>1u);
            float rScale=float(1u<<((record.y>>18u)&15u))*0.0625;
            float baseCoord=float((record.x>>(uint(axis)*10u))&1023u);
            float relAxis=baseCoord*rScale+tileOffset[axis];
            float bfPad=max(float(MaskInfo.y&0x1fffffffu),2.0)+0.05;
            if(((face&1u)==0u&&relAxis<-bfPad)||((face&1u)!=0u&&relAxis>bfPad)){
                gl_Position=vec4(0.0,0.0,0.0,-1.0);
                return;
            }
        }
#endif
        vec3 position=rectanglePosition(record,face,corner);
        uint matId=metadata&16383u;
        if((metadata&16384u)!=0u&&(metadata&(1u<<29u))==0u){
            uvec4 model=texelFetch(MaterialFaces,int(matId)*7+4);
            if((model.x&33554432u)!=0u){
                float scale=(model.x&67108864u)!=0u?1.0:float(MaskInfo.y&0x1fffffffu);
                float inward=uintBitsToFloat(model.w)*scale;
                position[int(face>>1u)]+=(face&1u)==0u?inward:-inward;
            }
        }
        vec3 relativePosition=position+tileOffset;
        vec3 viewPosition=mat3(ModelViewMat)*relativePosition+ModelViewMat[3].xyz;
        gl_Position=ProjMat*vec4(viewPosition,1.0);
#if defined(LOD_SOLID_COMPACT_IO) || defined(LOD_CUTOUT_COMPACT_IO) || defined(LOD_CLASSIC_COMPACT_IO)
#ifndef LOD_DEPTH_ONLY
        float invCellScale=1.0/float(MaskInfo.y&0x1fffffffu);
        lodSolidCoordFog=vec4(
                solidFaceCoordinates(face,position)*invCellScale,
                length(viewPosition),
                max(length(relativePosition.xz),abs(relativePosition.y)));
        uint cellScaleU=MaskInfo.y&0x1fffffffu;
        uint aoLv=cellScaleU<=1u?0u:(cellScaleU==2u?1u:2u);
        lodSolidMeta=uvec2(record.w,matId|(((metadata>>16u)&255u)<<14u)|(((metadata>>27u)&3u)<<22u)|(aoLv<<24u));
#if defined(LOD_SOLID_COMPACT_IO) && defined(LOD_PAGED_GEOMETRY)
        lodSolidAo=uvec2(0u);
#endif
#endif
        return;
#else
        uint color=record.w;
        lodColor=vec4((color>>16u)&255u,(color>>8u)&255u,color&255u,color>>24u)/255.0;
        lodLocalPosition=position;
        lodTileOrigin=TileOrigin;
        maskInfo=uvec2(MaskInfo.x,MaskInfo.y&0x3fffffffu);
        materialInfo=uvec3(matId,face,
                ((metadata>>16u)&255u)|(((metadata>>27u)&3u)<<8u)
                |(((metadata>>29u)&1u)<<10u)|(((metadata>>30u)&1u)<<11u));
        detailCorner=CORNER_UV[corner];
        lodTransition=TransitionInfo;
#ifdef LOD_DEPTH_ONLY
        lodDistance=0.0;
        lodCylindricalDistance=0.0;
        lodVertexLight=vec3(0.0);
#else
        lodDistance=length(viewPosition);
        lodCylindricalDistance=max(length(relativePosition.xz),abs(relativePosition.y));
        if((metadata&0x60000000u)!=0u)applyCornerLighting((metadata>>16u)&255u);
        else lodVertexLight=vec3(0.0);
#endif
        return;
#endif
    }
#endif
#if defined(LOD_PACK_SOLID_COMPACT_IO) || defined(LOD_PACK_CUTOUT_COMPACT_IO) || defined(LOD_PACK_CLASSIC_COMPACT_IO)
    if(format==82u||format==114u){
        uint address=GeometryInfo.x+uint(quadIndex)*2u;
        uvec2 record=geometryPair(address);
        uint expBits=(GeometryInfo.y>>8u)&15u;
        uint grid=(record.x&0x1ffffffu)|(expBits<<25u);
        uint metadata=record.y&0x1fffffffu;
        uint face=(metadata>>24u)&7u;
        uint matId=metadata&16383u;
        vec3 position=format==114u?gridCellPosition(grid,face,corner):gridPosition(grid,face,corner);
        if((metadata&16384u)!=0u){
            uvec4 model=texelFetch(MaterialFaces,int(matId)*7+4);
            if((model.x&33554432u)!=0u){
                float scale=(model.x&67108864u)!=0u?1.0:float(MaskInfo.y&0x1fffffffu);
                float inward=uintBitsToFloat(model.w)*scale;
                position[int(face>>1u)]+=(face&1u)==0u?inward:-inward;
            }
        }
#if defined(LOD_SHADER_PACK) && !defined(LOD_PACK_SHADOW) && !defined(LOD_EARLY_Z_SOLID) && !defined(LOD_PACK_COMPACT_CUTOUT)
        if(DistantFrameData.w>0.5&&farfieldQuadMayBeDiscarded(position)){
            int opposite=corner^2;
            vec3 point=format==114u?gridCellPosition(grid,face,opposite):gridPosition(grid,face,opposite);
            if((metadata&16384u)!=0u){
                uvec4 model=texelFetch(MaterialFaces,int(matId)*7+4);
                if((model.x&33554432u)!=0u){
                    float scale=(model.x&67108864u)!=0u?1.0:float(MaskInfo.y&0x1fffffffu);
                    float inward=uintBitsToFloat(model.w)*scale;
                    point[int(face>>1u)]+=(face&1u)==0u?inward:-inward;
                }
            }
            if(farfieldQuadDiscarded(min(position,point),max(position,point))){
                lodPackSolidUv=vec2(0.0);
                lodPackSolidMeta=uvec2(0u);
                FarfieldVertex result;
                result.relative=vec3(0.0,-1.0e7,0.0)+DistantOrigin.xyz;
                result.normal=FARFIELD_FACE_NORMALS[min(face,5u)];
                result.light=vec2(0.0);
                result.shade=1.0;
                result.stateId=0u;
                result.flags=0u;
                result.spriteCenter=vec2(0.0);
                return result;
            }
        }
#endif
        uvec4 camera=lodCameraBits();
        vec3 fraction=uintBitsToFloat(lodCameraOptions().xyz);
        vec3 relativePosition=position+vec3(TileOrigin-ivec3(camera.xyz))-fraction;
        uint tintIdx=((record.x>>25u)&127u)|((record.y>>29u)<<7u);
        uint color=(tintIdx==0u||(GeometryInfo.y&128u)!=0u)?0xffffffffu
                :geometryWord(GeometryInfo.x+(GeometryInfo.y>>12u)+tintIdx-1u);
        if(tintIdx!=0u&&(GeometryInfo.y&128u)==0u&&((metadata>>27u)&3u)==0u&&(metadata&32768u)!=0u&&(GeometryInfo.y>>12u)>0u){
            uint pIdx=color>>24u;
            uint ctrlOff=(GeometryInfo.y>>12u)-1u;
            uint ctrl=geometryWord(GeometryInfo.x+ctrlOff);
            uint aoBaseOff=ctrlOff+(((ctrl&0x7ffu)+2u)&~1u)+(((ctrlOff>>1u)+7u)>>3u)*2u;
            uint dir=geometryWord(GeometryInfo.x+aoBaseOff+1u+pIdx);
            color=(dir&0xff000000u)|(color&0x00ffffffu);
        }
        float cellScale=float(MaskInfo.y&0x1fffffffu);
        lodPackSolidUv=solidFaceCoordinates(face,position)/cellScale;
#if defined(LOD_PACK_CUTOUT_COMPACT_IO) || defined(LOD_PACK_CLASSIC_COMPACT_IO)
        lodPackSolidMeta=uvec2(color,matId|(((metadata>>27u)&3u)<<16u));
#else
        lodPackSolidMeta=uvec2(color,matId);
#endif
        uint light=(metadata>>16u)&255u;
        FarfieldVertex result;
        result.relative=relativePosition+DistantOrigin.xyz;
        result.normal=FARFIELD_FACE_NORMALS[min(face,5u)];
        result.light=vec2(float(light&15u),float((light>>4u)&15u))/15.0;
        result.shade=FARFIELD_FACE_SHADE[min(face,5u)]*(((metadata>>27u)&3u)==0u?voxelAoAverage(color):1.0);
        result.stateId=0u;
        result.flags=0u;
        result.spriteCenter=vec2(0);
        if(matId!=0u){
            int base=int(matId)*7;
            uvec4 identity=texelFetch(MaterialFaces,base+5);
            result.stateId=identity.z;
            result.flags=identity.w;
        }
        return result;
    }
#elif defined(FARFIELD_ABI_LIBRARY) && !defined(LOD_PACK_SHADOW)
    if(format==82u||format==114u){
        uint address=GeometryInfo.x+uint(quadIndex)*2u;
        uvec2 record=geometryPair(address);
        uint expBits=(GeometryInfo.y>>8u)&15u;
        uint grid=(record.x&0x1ffffffu)|(expBits<<25u);
        uint metadata=record.y&0x1fffffffu;
        uint face=(metadata>>24u)&7u;
        uint matId=metadata&16383u;
        vec3 position=format==114u?gridCellPosition(grid,face,corner):gridPosition(grid,face,corner);
        vec3 inwardShift=vec3(0.0);
        if((metadata&16384u)!=0u){
            uvec4 model=texelFetch(MaterialFaces,int(matId)*7+4);
            if((model.x&33554432u)!=0u){
                float scale=(model.x&67108864u)!=0u?1.0:float(MaskInfo.y&0x1fffffffu);
                float inward=uintBitsToFloat(model.w)*scale;
                float signedInward=(face&1u)==0u?inward:-inward;
                position[int(face>>1u)]+=signedInward;
                inwardShift[int(face>>1u)]=signedInward;
            }
        }
        if(DistantFrameData.w>0.5&&farfieldQuadMayBeDiscarded(position)){
            int opposite=corner^2;
            vec3 point=(format==114u?gridCellPosition(grid,face,opposite):gridPosition(grid,face,opposite))+inwardShift;
            if(farfieldQuadDiscarded(min(position,point),max(position,point))){
                lodColor=vec4(1.0);
                lodLocalPosition=vec3(0.0);
                lodTileOrigin=ivec3(0);
                maskInfo=uvec2(0u);
                materialInfo=uvec3(0u);
                detailCorner=vec2(0.0);
                lodTransition=0u;
                FarfieldVertex result;
                result.relative=vec3(0.0,-1.0e7,0.0)+DistantOrigin.xyz;
                result.normal=FARFIELD_FACE_NORMALS[min(face,5u)];
                result.light=vec2(0.0);
                result.shade=1.0;
                result.stateId=0u;
                result.flags=0u;
                result.spriteCenter=vec2(0.0);
                return result;
            }
        }
        uvec4 camera=lodCameraBits();
        vec3 fraction=uintBitsToFloat(lodCameraOptions().xyz);
        vec3 relativePosition=position+vec3(TileOrigin-ivec3(camera.xyz))-fraction;
        uint tintIdx=((record.x>>25u)&127u)|((record.y>>29u)<<7u);
        uint color=(tintIdx==0u||(GeometryInfo.y&128u)!=0u)?0xffffffffu
                :geometryWord(GeometryInfo.x+(GeometryInfo.y>>12u)+tintIdx-1u);
        if(tintIdx!=0u&&(GeometryInfo.y&128u)==0u&&((metadata>>27u)&3u)==0u&&(metadata&32768u)!=0u&&(GeometryInfo.y>>12u)>0u){
            uint pIdx=color>>24u;
            uint ctrlOff=(GeometryInfo.y>>12u)-1u;
            uint ctrl=geometryWord(GeometryInfo.x+ctrlOff);
            uint aoBaseOff=ctrlOff+(((ctrl&0x7ffu)+2u)&~1u)+(((ctrlOff>>1u)+7u)>>3u)*2u;
            uint dir=geometryWord(GeometryInfo.x+aoBaseOff+1u+pIdx);
            color=(dir&0xff000000u)|(color&0x00ffffffu);
        }
        lodColor=vec4((color>>16u)&255u,(color>>8u)&255u,color&255u,color>>24u)/255.0;
        lodLocalPosition=position;
        lodTileOrigin=TileOrigin;
        maskInfo=uvec2(MaskInfo.x,MaskInfo.y&0x3fffffffu);
        materialInfo=uvec3(matId,face,((metadata>>16u)&255u)|(((metadata>>27u)&3u)<<8u));
        detailCorner=CORNER_UV[corner];
        lodTransition=TransitionInfo;
        uint light=(metadata>>16u)&255u;
        FarfieldVertex result;
        result.relative=relativePosition+DistantOrigin.xyz;
        result.normal=FARFIELD_FACE_NORMALS[min(face,5u)];
        result.light=vec2(float(light&15u),float((light>>4u)&15u))/15.0;
        result.shade=FARFIELD_FACE_SHADE[min(face,5u)]*(((metadata>>27u)&3u)==0u?voxelAoAverage(color):1.0);
        result.stateId=0u;
        result.flags=0u;
        result.spriteCenter=vec2(0.0);
        if(matId!=0u){
            int base=int(matId)*7;
            uvec4 identity=texelFetch(MaterialFaces,base+5);
            result.stateId=identity.z;
            result.flags=identity.w;
        }
        return result;
    }
#endif
    uint kind=format&3u;
    uint baseWords=kind==1u?4u:kind==2u?3u:kind==3u?16u:8u;
    uint colorWords=(format&4u)==0u?0u:(format&32u)!=0u?3u:4u;
    uint stride=(format==18u||format==66u||format==82u||format==114u)?2u:baseWords+colorWords+((format&8u)!=0u?1u:0u);
    uint address=GeometryInfo.x+uint(quadIndex)*stride;
    uvec4 first;
    if(format==66u){
        uvec2 record=geometryPair(address+4u);
        uint color=lodGeometryInlineTint(record);
        first=uvec4(record.x,record.y&0x1fffffffu,color,0u);
    }else if(format==18u){
        uvec2 record=geometryPair(address+4u);
        uint attributes=lodGeometryPaletteBase()+record.y*2u;
        first=uvec4(record.x,geometryPair(attributes),0u);
    }else if(format==82u||format==114u){
        uvec2 record=geometryPair(address);
        uint expBits=(GeometryInfo.y>>8u)&15u;
        uint grid=(record.x&0x1ffffffu)|(expBits<<25u);
        uint md82=record.y&0x1fffffffu;
        uint tintIdx=((record.x>>25u)&127u)|((record.y>>29u)<<7u);
        uint color=(tintIdx==0u||(GeometryInfo.y&128u)!=0u)?0xffffffffu
                :geometryWord(GeometryInfo.x+(GeometryInfo.y>>12u)+tintIdx-1u);
        if(tintIdx!=0u&&(GeometryInfo.y&128u)==0u&&((md82>>27u)&3u)==0u&&(md82&32768u)!=0u&&(GeometryInfo.y>>12u)>0u){
            uint pIdx=color>>24u;
            uint ctrlOff=(GeometryInfo.y>>12u)-1u;
            uint ctrl=geometryWord(GeometryInfo.x+ctrlOff);
            uint aoBaseOff=ctrlOff+(((ctrl&0x7ffu)+2u)&~1u)+(((ctrlOff>>1u)+7u)>>3u)*2u;
            uint dir=geometryWord(GeometryInfo.x+aoBaseOff+1u+pIdx);
            color=(dir&0xff000000u)|(color&0x00ffffffu);
        }
        first=uvec4(grid,md82,color,0u);
    }else first=kind==2u?geometryThree(address):geometryFour(address);
    uvec4 second;
    uint gridGeometry=first.x;
    bool rectangle=kind==1u||kind==2u;
    if(kind==2u){
        first=uvec4(0u,0u,first.y,first.z);
        second=first;
    }else second=rectangle?first:geometryFour(address+4u);
#else
    // The instance carries the record stride; both encodings share the same page.
    bool rectangle = (MaskInfo.y & 0x80000000u) != 0u;
    bool detailAttributes = (MaskInfo.y & 0x40000000u) != 0u;
    int record = quadIndex * (rectangle ? 1 : detailAttributes ? 4 : 2);
    uvec4 first = texelFetch(QuadRecords, record);
    uvec4 second = rectangle ? first : texelFetch(QuadRecords, record + 1);
#endif
    uint metadata = second.z;
    vec3 position;
#ifdef LOD_PAGED_GEOMETRY
    if(kind==2u)position=format==114u?gridCellPosition(gridGeometry,(metadata>>24u)&7u,corner):gridPosition(gridGeometry,(metadata>>24u)&7u,corner);else
#endif
    position=rectangle?rectanglePosition(first,(metadata>>24u)&7u,corner):(metadata&(1u<<29u))!=0u
        ?precisePosition(first,second,corner):normalPosition(first,second,corner);
    vec3 inwardShift = vec3(0);
    uint matId = metadata & 16383u;
    if ((metadata & 16384u) != 0u && (metadata & (1u << 29u)) == 0u) {
        uvec4 cachedModel = texelFetch(MaterialFaces, int(matId) * 7 + 4);
        if ((cachedModel.x & 33554432u) != 0u) {
            uint face = (metadata >> 24u) & 7u;
            float scale = (cachedModel.x & 67108864u) != 0u ? 1.0 : float(MaskInfo.y & 0x1fffffffu);
            float inward = uintBitsToFloat(cachedModel.w) * scale;
            position[int(face / 2u)] += (face & 1u) == 0u ? inward : -inward;
            inwardShift[int(face / 2u)] = (face & 1u) == 0u ? inward : -inward;
        }
    }
#if defined(LOD_SHADER_PACK) && !defined(LOD_PACK_SHADOW) && !defined(LOD_EARLY_Z_SOLID) && !defined(LOD_PACK_COMPACT_CUTOUT)
    bool rejected = false;
    if (DistantFrameData.w > 0.5 && farfieldQuadMayBeDiscarded(position)) {
        vec3 low = position, high = position;
        if (rectangle) {
            int opposite = corner ^ 2;
            vec3 point;
#ifdef LOD_PAGED_GEOMETRY
            if(kind==2u)point=format==114u?gridCellPosition(gridGeometry,(metadata>>24u)&7u,opposite):gridPosition(gridGeometry,(metadata>>24u)&7u,opposite);else
#endif
            point=rectanglePosition(first,(metadata>>24u)&7u,opposite);
            point += inwardShift;
            low = min(low, point);high = max(high, point);
        } else {
            for (int other = 0; other < 4; other++) {
                if (other == corner) continue;
                vec3 point = (metadata&(1u<<29u))!=0u
                    ?precisePosition(first,second,other):normalPosition(first,second,other);
                point += inwardShift;
                low = min(low, point);high = max(high, point);
            }
        }
        rejected = farfieldQuadDiscarded(low, high);
    }
#endif
    uvec4 camera = lodCameraBits();
    vec3 fraction = uintBitsToFloat(lodCameraOptions().xyz);
    vec3 relativePosition = position + vec3(TileOrigin - ivec3(camera.xyz)) - fraction;
#if defined(LOD_SHADER_PACK) && !defined(LOD_PACK_SHADOW) && !defined(LOD_EARLY_Z_SOLID) && !defined(LOD_PACK_COMPACT_CUTOUT)
    // Every corner of a rejected quad lands on one point far below the camera: no area, beyond the far plane.
    if (rejected) relativePosition = vec3(0.0, -1.0e7, 0.0);
#endif
#ifndef FARFIELD_ABI_LIBRARY
    vec4 viewPosition = ModelViewMat * vec4(relativePosition, 1.0);
    gl_Position = ProjMat * viewPosition;
#ifdef LOD_SHADER_PACK
    gl_Position.xy += DistantFrameData.xy * gl_Position.w;
#endif
#if defined(LOD_SOLID_COMPACT_IO) || defined(LOD_CUTOUT_COMPACT_IO) || defined(LOD_CLASSIC_COMPACT_IO)
#ifndef LOD_DEPTH_ONLY
    uint face = (metadata >> 24u) & 7u;
    uint color = second.w;
#ifdef LOD_PAGED_GEOMETRY
    if (kind == 3u || (format & 4u) != 0u) {
        color = geometryCornerColor(address, format, baseWords, uint(corner), second.w);
    }
#endif
    uint cellScaleU = MaskInfo.y & 0x1fffffffu;
    float cellScale = float(cellScaleU);
    lodSolidCoordFog = vec4(
            solidFaceCoordinates(face, position) / cellScale,
            length(viewPosition.xyz),
            max(length(relativePosition.xz), abs(relativePosition.y)));
    uint aoLv = cellScaleU <= 1u ? 0u : (cellScaleU == 2u ? 1u : 2u);
    lodSolidMeta = uvec2(color, matId | (((metadata >> 16u) & 255u) << 14u) | (((metadata >> 27u) & 3u) << 22u) | (aoLv << 24u));
#if defined(LOD_SOLID_COMPACT_IO) && defined(LOD_PAGED_GEOMETRY)
    lodSolidAo = uvec2(0u);
#endif
#endif
    return;
#else
#ifdef LOD_DEPTH_ONLY
    lodDistance = 0.0;
#else
    lodDistance = length(viewPosition.xyz);
#endif
#endif
#endif
#if !defined(LOD_SOLID_COMPACT_IO) && !defined(LOD_CUTOUT_COMPACT_IO) && !defined(LOD_CLASSIC_COMPACT_IO) && !defined(LOD_PACK_SOLID_COMPACT_IO) && !defined(LOD_PACK_CUTOUT_COMPACT_IO) && !defined(LOD_PACK_CLASSIC_COMPACT_IO)
    lodColor = vec4((second.w >> 16u) & 255u, (second.w >> 8u) & 255u,
        second.w & 255u, second.w >> 24u) / 255.0;
    lodLocalPosition = position;
    lodTileOrigin = TileOrigin;
    maskInfo = uvec2(MaskInfo.x, MaskInfo.y & 0x3fffffffu);
#ifndef FARFIELD_ABI_LIBRARY
#ifdef LOD_DEPTH_ONLY
    lodCylindricalDistance = 0.0;
#else
    lodCylindricalDistance = max(length(relativePosition.xz), abs(relativePosition.y));
#endif
#endif
    materialInfo = uvec3(matId, (metadata >> 24u) & 7u,
        ((metadata >> 16u) & 255u) | (((metadata >> 27u) & 3u) << 8u)
        | (((metadata >> 29u) & 1u) << 10u) | (((metadata >> 30u) & 1u) << 11u));
    detailCorner = CORNER_UV[corner];
    lodTransition = TransitionInfo;
    uint light = (metadata >> 16u) & 255u;
#ifdef LOD_PAGED_GEOMETRY
    if(kind==3u||(format&4u)!=0u){
        uint color=geometryCornerColor(address,format,baseWords,uint(corner),second.w);
        lodColor=vec4((color>>16u)&255u,(color>>8u)&255u,color&255u,color>>24u)/255.0;
    }
    if(kind==3u||(format&8u)!=0u){
        uint at=kind==3u?12u:baseWords+colorWords;
        light=(geometryWord(address+at)>>uint(corner*8))&255u;
    }
#else
    if (detailAttributes) {
        uint color = texelFetch(QuadRecords, record + 2)[corner];
        lodColor = vec4((color >> 16u) & 255u, (color >> 8u) & 255u, color & 255u, color >> 24u) / 255.0;
        light = (texelFetch(QuadRecords, record + 3).x >> uint(corner * 8)) & 255u;
    }
#endif
#ifdef FARFIELD_ABI_LIBRARY
    if ((metadata & (1u << 29u)) != 0u) applyCornerLighting(light);
    else lodVertexLight = vec3(0.0);
#elif defined(LOD_DEPTH_ONLY)
    lodVertexLight = vec3(0.0);
#else
    if ((metadata & 0x60000000u) != 0u) applyCornerLighting(light);
    else lodVertexLight = vec3(0.0);
#endif
#endif
#ifdef FARFIELD_ABI_LIBRARY
#if defined(LOD_PACK_SOLID_COMPACT_IO) || defined(LOD_PACK_CUTOUT_COMPACT_IO) || defined(LOD_PACK_CLASSIC_COMPACT_IO)
    uint face = (metadata >> 24u) & 7u;
    uint color = second.w;
    uint light = (metadata >> 16u) & 255u;
#ifdef LOD_PAGED_GEOMETRY
    if (kind == 3u || (format & 4u) != 0u) {
        color = geometryCornerColor(address, format, baseWords, uint(corner), second.w);
    }
    if (kind == 3u || (format & 8u) != 0u) {
        uint at = kind == 3u ? 12u : baseWords + colorWords;
        light = (geometryWord(address + at) >> uint(corner * 8)) & 255u;
    }
#else
    if (detailAttributes) {
        color = texelFetch(QuadRecords, record + 2)[corner];
        light = (texelFetch(QuadRecords, record + 3).x >> uint(corner * 8)) & 255u;
    }
#endif
    float cellScale = float(MaskInfo.y & 0x1fffffffu);
    lodPackSolidUv = solidFaceCoordinates(face, position) / cellScale;
#if defined(LOD_PACK_CUTOUT_COMPACT_IO) || defined(LOD_PACK_CLASSIC_COMPACT_IO)
    lodPackSolidMeta = uvec2(color, matId | (((metadata >> 27u) & 3u) << 16u));
#else
    lodPackSolidMeta = uvec2(color, matId);
#endif
    FarfieldVertex result;
    result.relative = relativePosition + DistantOrigin.xyz;
    result.normal = FARFIELD_FACE_NORMALS[min(face, 5u)];
    result.light = vec2(float(light & 15u), float((light >> 4u) & 15u)) / 15.0;
    result.shade = (metadata & (1u << 29u)) != 0u ? 1.0 : FARFIELD_FACE_SHADE[min(face, 5u)];
    result.stateId = 0u;
    result.flags = 0u;
    result.spriteCenter = vec2(0);
    if (matId != 0u) {
        int base = int(matId) * 7;
        uvec4 identity = texelFetch(MaterialFaces, base + 5);
        result.stateId = identity.z;
        result.flags = identity.w;
    }
    return result;
#else
    FarfieldVertex result;
    uint face = materialInfo.y;
    bool detail = (materialInfo.z & (1u << 10u)) != 0u;
    result.relative = relativePosition + DistantOrigin.xyz;
    result.normal = FARFIELD_FACE_NORMALS[min(face, 5u)];
    result.light = detail ? lodVertexLight.xy : vec2(float(light & 15u), float((light >> 4u) & 15u)) / 15.0;
    result.shade = FARFIELD_FACE_SHADE[min(face, 5u)];
    result.stateId = 0u;
    result.flags = 0u;
    result.spriteCenter = vec2(0);
    if (materialInfo.x != 0u) {
        int base = int(materialInfo.x) * 7;
        uvec4 identity = texelFetch(MaterialFaces, base + 5);
        result.stateId = identity.z;
        result.flags = identity.w;
    }
    return result;
#endif
#endif
}
