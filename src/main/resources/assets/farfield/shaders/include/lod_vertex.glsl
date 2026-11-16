
#include <minecraft:projection.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:sample_lightmap.glsl>

layout(location = 0) in vec3 Position;
layout(location = 1) in vec4 Color;
layout(location = 2) in uvec4 QuadData;
layout(location = 3) in ivec3 TileOrigin;
layout(location = 4) in uvec2 MaskInfo;
layout(location = 5) in uvec2 GeometryInfo;
layout(location = 6) in uint TransitionInfo;
uniform usamplerBuffer MaterialFaces;
uniform usamplerBuffer SectionReadiness;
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
const vec2 CORNER_UV[4] = vec2[4](vec2(0,0), vec2(1,0), vec2(1,1), vec2(0,1));

void main() {
    uint metadata = QuadData.x;
    vec3 position = Position;
    if ((metadata & 65535u) != 0u && (metadata & (1u << 29u)) == 0u) {
        uvec4 model = texelFetch(MaterialFaces, int(metadata & 65535u) * 7 + 4);
        if ((model.z & 16383u) != 0u && (model.x & 1024u) == 0u) {
            uint face = (metadata >> 24u) & 7u;
            uvec4 stateMeta = texelFetch(MaterialFaces, int(metadata & 65535u) * 7 + 5);
            float scale = (stateMeta.w & 3u) != 0u ? 1.0 : float(MaskInfo.y & 0x1fffffffu);
            float inward = uintBitsToFloat(model.w) * scale;
            position[int(face / 2u)] += (face & 1u) == 0u ? inward : -inward;
        }
    }
    uvec4 camera = lodCameraBits();
    vec3 fraction = uintBitsToFloat(lodCameraOptions().xyz);
    vec3 relativePosition = position + vec3(TileOrigin - ivec3(camera.xyz)) - fraction;
    vec4 viewPosition = ModelViewMat * vec4(relativePosition, 1.0);
    gl_Position = ProjMat * viewPosition;
#ifdef LOD_SHADER_PACK
    gl_Position.xy += DistantFrameData.xy * gl_Position.w;
#endif
    lodColor = Color;
    lodDistance = length(viewPosition.xyz);
    lodLocalPosition = position;
    lodTileOrigin = TileOrigin;
    maskInfo = MaskInfo;
    lodCylindricalDistance = max(length(relativePosition.xz), abs(relativePosition.y));
    materialInfo = uvec3(metadata & 65535u, (metadata >> 24u) & 7u,
        ((metadata >> 16u) & 255u) | (((metadata >> 27u) & 3u) << 8u)
        | (((metadata >> 29u) & 1u) << 10u) | (((metadata >> 30u) & 1u) << 11u));
    detailCorner = CORNER_UV[int(QuadData.z)];
    lodTransition = TransitionInfo;
    applyCornerLighting(QuadData.w);
}
