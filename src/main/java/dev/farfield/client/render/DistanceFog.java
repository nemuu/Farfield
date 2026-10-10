package dev.farfield.client.render;

/** Pinned 26.3 atmospheric defaults; special/environment-authored fog stays authoritative. */
final class DistanceFog {
    private DistanceFog() {}

    static float environmentalEnd(boolean atmospheric, boolean weatherOrBoss, float start, float end, float lodEnd) {
        // AtmosphericFogEnvironment reads these defaults from EnvironmentAttributes.
        // Rain fading out also changes start/end, so comparing both preserves its
        // remaining fog even after the world's rain level has reached zero.
        if (!atmospheric || weatherOrBoss || start != 0.0f || end != 1024.0f || !Float.isFinite(lodEnd)) return end;
        return Math.max(end, lodEnd);
    }
}
