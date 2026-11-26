// Reconstruct the sample's depth on this fragment's plane. Comparing two raw
// depths rejects the same sloping face, and accepting a relative depth band
// leaks foreground AO onto unrelated geometry. Window depth is affine on a plane.
int tiledAoIndex(ivec2 q, int tilesX) {
    return 10 + (((q.y >> 3) * tilesX + (q.x >> 3)) << 6) + ((q.y & 7) << 3) + (q.x & 7);
}

float ambientVisibility() {
    uvec4 meta = uvec4(texelFetch(LodAo, 0).xy, texelFetch(LodAo, 1).xy);
    if (meta.z == 0u || gl_FragCoord.z <= 0.0) return 1.0;
    int scale = int(meta.w);
    ivec2 size = ivec2(meta.xy);
    int tilesX = (size.x + 7) >> 3;
    vec2 gradient = vec2(dFdx(gl_FragCoord.z), dFdy(gl_FragCoord.z));
    vec2 grid = (gl_FragCoord.xy - vec2(float(scale / 2) + .5)) / float(scale);
    ivec2 base = ivec2(floor(grid));
    vec2 blend = fract(grid);
    float visibility = 0.0, weights = 0.0;
    // At full resolution the fragment and AO sample have identical centers.
    // Avoid four redundant reads on the usual 1080p path.
    int taps = scale == 1 ? 1 : 4;
    for (int i = 0; i < taps; i++) {
        ivec2 corner = ivec2(i & 1, i >> 1);
        ivec2 q = clamp(base + corner, ivec2(0), size - 1);
        uvec2 value = texelFetch(LodAo, tiledAoIndex(q, tilesX)).xy;
        float depth = uintBitsToFloat(value.x);
        // z/w in the header retain the enabled flag and downsample factor;
        // border tiles may have their center clamped to the last depth pixel.
        // The viewport is the depth attachment's full extent.
        vec2 center = vec2(q * scale + scale / 2) + .5;
        // The last partial tile is clamped in the compute pass. Store its
        // actual offset in the filtered record rather than assuming a full tile.
        uvec2 offset = uvec2((value.y >> 16u) & 255u, value.y >> 24u);
        center -= vec2(offset);
        float expected = gl_FragCoord.z + dot(gradient, center - gl_FragCoord.xy);
        float tolerance = max(1e-12, abs(expected) * 1e-4);
        if (depth <= 0.0 || expected <= 0.0 || abs(depth - expected) > tolerance) continue;
        vec2 w = mix(1.0 - blend, blend, vec2(corner));
        float weight = taps == 1 ? 1.0 : w.x * w.y;
        visibility += (float(value.y & 65535u) * (1.0 / 65535.0)) * weight;
        weights += weight;
    }
    return weights > 1e-6 ? visibility / weights : 1.0;
}
