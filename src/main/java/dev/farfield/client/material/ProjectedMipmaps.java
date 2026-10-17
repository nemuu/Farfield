package dev.farfield.client.material;

/** Independent 16x16 coefficient tiles; no atlas neighbour participates in a mip. */
public final class ProjectedMipmaps {
    public static final int LEVELS = 5;
    private ProjectedMipmaps() {}
    public record Level(int size, int[] base, int[] tint) {}
    public static Level[] create(int[] base, int[] tint) {
        if (base.length != 256 || tint.length != 256) throw new IllegalArgumentException("Expected 16x16 projected face");
        Level[] levels = new Level[LEVELS];
        levels[0] = new Level(16, base.clone(), tint.clone());
        for (int level = 1; level < LEVELS; level++) {
            Level source = levels[level - 1]; int size = source.size / 2;
            int[] nextBase = new int[size * size], nextTint = new int[size * size];
            for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) {
                int alpha = 0; boolean baseOnly = true, tintOnly = true;
                for (int dy = 0; dy < 2; dy++) for (int dx = 0; dx < 2; dx++) {
                    int index = x * 2 + dx + (y * 2 + dy) * source.size;
                    alpha += source.base[index] >>> 24;
                    baseOnly &= (source.tint[index] & 0xffffff) == 0;
                    tintOnly &= (source.base[index] & 0xffffff) == 0;
                }
                int out = x + y * size, averageAlpha = (alpha + 2) / 4;
                nextBase[out] = averageAlpha << 24;
                for (int shift = 0; shift <= 16; shift += 8) {
                    // Pure base or tint follows the native sRGB mip conversion tables.
                    // Mixed coefficients must stay linear in world tint; gamma applied
                    // independently to both terms would create energy and bright fringes.
                    double b = 0, t = 0;
                    for (int dy = 0; dy < 2; dy++) for (int dx = 0; dx < 2; dx++) {
                        int index = x * 2 + dx + (y * 2 + dy) * source.size;
                        int a = source.base[index] >>> 24;
                        int bc = source.base[index] >>> shift & 255, tc = source.tint[index] >>> shift & 255;
                        if (baseOnly || tintOnly) {
                            if (a != 0) { b += linear(bc, a) * a; t += linear(tc, a) * a; }
                        } else { b += bc; t += tc; }
                    }
                    int bc = baseOnly || tintOnly ? gamma(b, alpha, averageAlpha) : (int) Math.round(b / 4);
                    int tc = baseOnly || tintOnly ? gamma(t, alpha, averageAlpha) : (int) Math.round(t / 4);
                    nextBase[out] |= Math.clamp(bc, 0, averageAlpha) << shift;
                    nextTint[out] |= Math.clamp(tc, 0, averageAlpha) << shift;
                }
            }
            levels[level] = new Level(size, nextBase, nextTint);
        }
        return levels;
    }
    private static float linear(int coefficient, int alpha) {
        return net.minecraft.util.ARGB.srgbToLinearChannel(Math.clamp(Math.round(coefficient * 255f / alpha), 0, 255));
    }
    private static int gamma(double total, int alpha, int averageAlpha) {
        return alpha == 0 ? 0 : Math.round(net.minecraft.util.ARGB.linearToSrgbChannel((float) Math.clamp(total / alpha, 0, 1)) * averageAlpha / 255f);
    }
}
