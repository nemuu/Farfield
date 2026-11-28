package dev.farfield.client.material;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.util.ARGB;

/**
 * Stable shared leaf proxies. Texture perforations become deep canopy-interior shadows while
 * authored quad geometry and opaque pixels remain intact.
 */
final class FoliageProjection {
    static final float DEFAULT_HOLE_SHADOW_LINEAR = 0.08f;
    private static final float[] UNIT_UV = {0f, 0f, 0f, 1f, 1f, 1f, 1f, 0f};
    private static final int[] WHITE_COLORS = {-1, -1, -1, -1};
    private static final ProjectedModel.Texture OPAQUE_WHITE = new ProjectedModel.Texture(1, 1, new int[]{-1});

    private FoliageProjection() {}

    static float holeShadowLinear() {
        String raw = System.getProperty("farfield.foliageHoleShadow");
        if (raw == null || raw.isBlank()) return DEFAULT_HOLE_SHADOW_LINEAR;
        try {
            float parsed = Float.parseFloat(raw.trim());
            return Float.isFinite(parsed) ? Math.clamp(parsed, 0.0f, 1.0f) : DEFAULT_HOLE_SHADOW_LINEAR;
        } catch (NumberFormatException ignored) {
            return DEFAULT_HOLE_SHADOW_LINEAR;
        }
    }

    static boolean supported(boolean leaves, boolean animated, List<ProjectedModel.Surface> surfaces) {
        return leaves && !animated && !surfaces.isEmpty() && surfaces.stream().noneMatch(surface -> surface.layer() == 2);
    }

    static ProjectedModel.Face[] bake(List<ProjectedModel.Surface> surfaces) {
        return bake(surfaces, holeShadowLinear());
    }

    static ProjectedModel.Face[] bake(List<ProjectedModel.Surface> surfaces, float holeShadowLinear) {
        float shadow = Float.isFinite(holeShadowLinear)
                ? Math.clamp(holeShadowLinear, 0.0f, 1.0f)
                : DEFAULT_HOLE_SHADOW_LINEAR;
        ProjectedModel.Face[] raw = ProjectedModel.bake(surfaces);
        ProjectedModel.Face[] mask = ProjectedModel.bake(geometryMask(surfaces));
        ProjectedModel.Face[] result = new ProjectedModel.Face[6];
        for (int face = 0; face < 6; face++) {
            result[face] = solidifyFace(raw[face], mask[face], shadow);
        }
        return result;
    }

    private static List<ProjectedModel.Surface> geometryMask(List<ProjectedModel.Surface> surfaces) {
        var result = new ArrayList<ProjectedModel.Surface>(surfaces.size());
        for (var surface : surfaces) {
            result.add(new ProjectedModel.Surface(surface.positions(), UNIT_UV, WHITE_COLORS, OPAQUE_WHITE, false, 0));
        }
        return result;
    }

    private static ProjectedModel.Face solidifyFace(ProjectedModel.Face rawFace, ProjectedModel.Face maskFace, float shadow) {
        if (rawFace.empty() || maskFace.empty()) return rawFace;
        int[] rawBase = rawFace.base();
        int[] rawTint = rawFace.tint();
        int[] maskBase = maskFace.base();

        long totalAlpha = 0;
        boolean anyBase = false;
        boolean anyTint = false;
        double bR = 0, bG = 0, bB = 0;
        double tR = 0, tG = 0, tB = 0;
        for (int i = 0; i < rawBase.length; i++) {
            int basePixel = rawBase[i];
            int a = basePixel >>> 24;
            if (a == 0) continue;
            totalAlpha += a;
            if ((basePixel & 0xffffff) != 0) {
                anyBase = true;
                bR += linearUnpremul((basePixel >>> 16) & 255, a) * a;
                bG += linearUnpremul((basePixel >>> 8) & 255, a) * a;
                bB += linearUnpremul(basePixel & 255, a) * a;
            }
            int tintPixel = rawTint[i];
            if ((tintPixel & 0xffffff) != 0) {
                anyTint = true;
                tR += linearUnpremul((tintPixel >>> 16) & 255, a) * a;
                tG += linearUnpremul((tintPixel >>> 8) & 255, a) * a;
                tB += linearUnpremul(tintPixel & 255, a) * a;
            }
        }
        if (totalAlpha == 0) return rawFace;

        float fbR = anyBase ? (float) (bR / totalAlpha) * shadow : 0f;
        float fbG = anyBase ? (float) (bG / totalAlpha) * shadow : 0f;
        float fbB = anyBase ? (float) (bB / totalAlpha) * shadow : 0f;
        float ftR = anyTint ? (float) (tR / totalAlpha) * shadow : 0f;
        float ftG = anyTint ? (float) (tG / totalAlpha) * shadow : 0f;
        float ftB = anyTint ? (float) (tB / totalAlpha) * shadow : 0f;

        int fillBaseRgb = anyBase ? packLinearRgb(fbR, fbG, fbB) : 0;
        int fillTintRgb = anyTint ? packLinearRgb(ftR, ftG, ftB) : 0;

        int[] outBase = new int[rawBase.length];
        int[] outTint = new int[rawTint.length];
        for (int i = 0; i < rawBase.length; i++) {
            if ((maskBase[i] >>> 24) == 0) continue;
            int basePixel = rawBase[i];
            int tintPixel = rawTint[i];
            int a = basePixel >>> 24;
            if (a == 255) {
                outBase[i] = basePixel;
                outTint[i] = tintPixel;
            } else if (a == 0) {
                outBase[i] = 0xff000000 | fillBaseRgb;
                outTint[i] = fillTintRgb;
            } else {
                float fa = a / 255f;
                float inv = 1f - fa;
                int baseRgb = anyBase ? packLinearRgb(
                        fa * linearUnpremul((basePixel >>> 16) & 255, a) + inv * fbR,
                        fa * linearUnpremul((basePixel >>> 8) & 255, a) + inv * fbG,
                        fa * linearUnpremul(basePixel & 255, a) + inv * fbB) : 0;
                int tintRgb = anyTint ? packLinearRgb(
                        fa * linearUnpremul((tintPixel >>> 16) & 255, a) + inv * ftR,
                        fa * linearUnpremul((tintPixel >>> 8) & 255, a) + inv * ftG,
                        fa * linearUnpremul(tintPixel & 255, a) + inv * ftB) : 0;
                outBase[i] = 0xff000000 | baseRgb;
                outTint[i] = tintRgb;
            }
        }
        return new ProjectedModel.Face(outBase, outTint, maskFace.depth(), maskFace.bounds(), 0, maskFace.occludes(), false);
    }

    private static float linearUnpremul(int premul, int alpha) {
        return ARGB.srgbToLinearChannel(Math.clamp(Math.round(premul * 255f / alpha), 0, 255));
    }

    private static int packLinearRgb(float r, float g, float b) {
        return (ARGB.linearToSrgbChannel(Math.clamp(r, 0f, 1f)) << 16)
                | (ARGB.linearToSrgbChannel(Math.clamp(g, 0f, 1f)) << 8)
                | ARGB.linearToSrgbChannel(Math.clamp(b, 0f, 1f));
    }
}
