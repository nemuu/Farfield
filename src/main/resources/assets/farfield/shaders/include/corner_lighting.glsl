// Native DETAIL preserves the four original corner colors, tint, AO and light.
// Sample lightmap at vertices and let the same triangles interpolate the result.
void applyCornerLighting(uint light) {
    lodVertexLight = sample_lightmap(Lightmap, ivec2(int(light & 15u), int((light >> 4u) & 15u)) * 16).rgb;
}
