
#include <minecraft:projection.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:sample_lightmap.glsl>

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
layout(std140) uniform DistantFrame { vec4 DistantFrameData; };
#endif

layout(location = 0) out vec4 lodColor;
layout(location = 1) out float lodDistance;
layout(location = 2) out vec3 lodLocalPosition;
layout(location = 3) flat out uvec2 maskInfo;
layout(location = 4) out float lodCylindricalDistance;
layout(location = 5) flat out uvec3 materialInfo;
layout(location = 6) out vec2 detailCorner;
layout(location = 7) flat out uint lodTransition;
layout(location = 8) out vec3 lodVertexLight;
layout(location = 9) flat out ivec3 lodTileOrigin;
#include <farfield:corner_lighting.glsl>

const int TRIANGLE_CORNERS[6] = int[6](0, 1, 2, 0, 2, 3);
const vec2 CORNER_UV[4] = vec2[4](vec2(0,0), vec2(1,0), vec2(1,1), vec2(0,1));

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
        float((packed>>15u)&31u),float((packed>>20u)&31u),float(1u<<((packed>>25u)&15u))/16.0,face,corner);
}

void main() {
#ifdef LOD_INDEXED_QUADS
    int quadIndex=gl_VertexIndex/4;
    int corner=gl_VertexIndex&3;
#else
    int quadIndex=gl_VertexIndex/6;
    int corner=TRIANGLE_CORNERS[gl_VertexIndex%6];
#endif
#ifdef LOD_PAGED_GEOMETRY
    quadIndex=lodOriginalQuad(quadIndex);
    uint format=GeometryInfo.y&127u,kind=format&3u;
    uint baseWords=kind==1u?4u:kind==2u?3u:kind==3u?16u:8u;
    uint colorWords=(format&4u)==0u?0u:(format&32u)!=0u?3u:4u;
    uint stride=(format==18u||format==66u)?2u:baseWords+colorWords+((format&8u)!=0u?1u:0u);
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
    if(kind==2u)position=gridPosition(gridGeometry,(metadata>>24u)&7u,corner);else
#endif
    position=rectangle?rectanglePosition(first,(metadata>>24u)&7u,corner):(metadata&(1u<<29u))!=0u
        ?precisePosition(first,second,corner):normalPosition(first,second,corner);
    if ((metadata & 65535u) != 0u && (metadata & (1u << 29u)) == 0u) {
        uvec4 model = texelFetch(MaterialFaces, int(metadata & 65535u) * 7 + 4);
        if ((model.z & 16383u) != 0u) {
            uint face = (metadata >> 24u) & 7u;
            float inward = uintBitsToFloat(model.w) * float(MaskInfo.y & 0x3fffffffu);
            position[int(face / 2u)] += (face & 1u) == 0u ? inward : -inward;
        }
    }
    uvec4 camera = lodCameraBits();
    vec3 fraction = uintBitsToFloat(lodCameraOptions().xyz);
    vec3 relativePosition = position + vec3(TileOrigin - ivec3(camera.xyz)) - fraction;
    vec4 viewPosition = ModelViewMat * vec4(relativePosition, 1.0);
#ifdef LOD_PACK_SHADOW
    gl_Position = farfieldShadowClip(relativePosition);
#else
    gl_Position = ProjMat * viewPosition;
#ifdef LOD_SHADER_PACK
    gl_Position.xy += DistantFrameData.xy * gl_Position.w;
#endif
#endif
    lodColor = vec4((second.w >> 16u) & 255u, (second.w >> 8u) & 255u,
        second.w & 255u, second.w >> 24u) / 255.0;
    lodDistance = length(viewPosition.xyz);
    lodLocalPosition = position;
    lodTileOrigin = TileOrigin;
    maskInfo = uvec2(MaskInfo.x, MaskInfo.y & 0x3fffffffu);
    lodCylindricalDistance = max(length(relativePosition.xz), abs(relativePosition.y));
    materialInfo = uvec3(metadata & 65535u, (metadata >> 24u) & 7u,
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
    applyCornerLighting(light);
}
