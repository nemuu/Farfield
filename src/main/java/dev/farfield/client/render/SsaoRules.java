package dev.farfield.client.render;

/** Bounded SSAO sizing and contact sampling parameters, independent of a GPU. */
final class SsaoRules {
    static final int HEADER_RECORDS = 5, FILTERED_HEADER_RECORDS = 10, MAX_PIXELS = 1_048_576, SAMPLES = 12;
    // Distant LOD geometry begins beyond native render distance, so scale contact radius smoothly with distance.
    static final float MIN_RADIUS = 1.15f, MAX_RADIUS = 24.0f, DISTANCE_SCALE = 0.014f, BIAS_SCALE = .025f;
    static final float REFERENCE_INV_TAN_HALF_FOV = 1.428148f; // 1 / tan(35 deg), 70 deg reference FOV
    record Plan(int width, int height, int downsample) {
        long bytesPerBuffer() { return ((long) width * height + HEADER_RECORDS) * 16; }
        long filteredBytes() {
            long tilesX = (width + 7L) >> 3;
            long tilesY = (height + 7L) >> 3;
            return (tilesX * tilesY * 64L + FILTERED_HEADER_RECORDS) * 8L;
        }
    }
    private SsaoRules() {}

    static Plan plan(int width, int height, long maxRecords) {
        if (width < 1 || height < 1 || width > 32768 || height > 32768 || maxRecords < HEADER_RECORDS + 1)
            throw new IllegalArgumentException("Unsupported SSAO surface or texel-buffer limit");
        long pixels = Math.min(MAX_PIXELS, maxRecords - HEADER_RECORDS);
        int scale = 1;
        while ((long) ceilDiv(width, scale) * ceilDiv(height, scale) > pixels) scale *= 2;
        return new Plan(ceilDiv(width, scale), ceilDiv(height, scale), scale);
    }
    private static int ceilDiv(int value, int divisor) { return (value + divisor - 1) / divisor; }
    static float zoomScale(float invProj11) {
        if (!Float.isFinite(invProj11)) return 1.0f;
        return Math.clamp(Math.abs(invProj11) * REFERENCE_INV_TAN_HALF_FOV, 0.05f, 1.5f);
    }
    static float radius(float viewDepth) { return Math.clamp(viewDepth * DISTANCE_SCALE, MIN_RADIUS, MAX_RADIUS); }
    static float radius(float viewDepth, float invProj11) { return radius(viewDepth * zoomScale(invProj11)); }
    static float bias(float viewDepth) { return radius(viewDepth) * BIAS_SCALE; }
    static float strength(float strength) { return Float.isFinite(strength) ? Math.clamp(strength, 0, 1) : 0; }

    /**
     * Window depth is affine across a projected plane, including reverse Z.
     * Compare the sample against that plane at its own pixel, not the fragment's
     * depth. Mirrored by ambient_visibility.glsl for edge-aware upsampling.
     */
    static boolean sameSurface(float fragmentDepth, float sampledDepth,
                               float depthDx, float depthDy, float offsetX, float offsetY) {
        float expected = fragmentDepth + depthDx * offsetX + depthDy * offsetY;
        return fragmentDepth > 0 && sampledDepth > 0 && expected > 0
                && Math.abs(expected - sampledDepth) <= Math.max(1e-12f, Math.abs(expected) * 1e-4f);
    }
}
