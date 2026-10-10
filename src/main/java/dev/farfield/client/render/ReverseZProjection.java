package dev.farfield.client.render;

/** Pure perspective depth math, independent of Minecraft and the GPU device. */
final class ReverseZProjection {
    private ReverseZProjection() {}

    /**
     * Only the two depth coefficients are returned; focal lengths, aspect ratio
     * and all other matrix entries must remain unchanged in the caller.
     * Returns null for an invalid perspective near plane or requested range.
     */
    static DepthCoefficients extend(float m22, float m32, float currentFar, float requestedFar, boolean zeroToOne) {
        if (requestedFar <= currentFar) {
            return new DepthCoefficients(m22, m32);
        }
        float nearPlane = m32 / (m22 + 1.0f);
        if (!(nearPlane > 0.0f) || !Float.isFinite(nearPlane)
                || !Float.isFinite(requestedFar) || requestedFar <= nearPlane) {
            return null;
        }
        float span = requestedFar - nearPlane;
        return new DepthCoefficients(
                zeroToOne ? nearPlane / span : (requestedFar + nearPlane) / span,
                (zeroToOne ? 1.0f : 2.0f) * requestedFar * nearPlane / span);
    }

    record DepthCoefficients(float m22, float m32) {}
}
