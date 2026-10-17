// Native DETAIL preserves the four original corner colors, tint, AO and light.
// Sample lightmap at vertices and let the same triangles interpolate the result.
void applyCornerLighting(uint light) {
#ifdef LOD_PACK_MATERIAL
    // Package programs need unfiltered block/sky light coordinates. The pack
    // applies its own light response instead of inheriting vanilla RGB light.
    lodVertexLight = vec3(float(light & 15u), float((light >> 4u) & 15u), 0.0) / 15.0;
#else
    lodVertexLight = sample_lightmap(Lightmap, ivec2(int(light & 15u), int((light >> 4u) & 15u)) * 16).rgb;
#endif
}
