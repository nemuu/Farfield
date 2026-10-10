package dev.farfield.client;

import dev.farfield.FarField;
import net.caffeinemc.mods.sodium.client.SodiumClientMod;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.caffeinemc.mods.sodium.client.render.viewport.CameraTransform;
import net.caffeinemc.mods.sodium.client.util.FogStorage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import java.util.concurrent.atomic.AtomicLong;

/** Integration with the pinned Sodium 0.9.2 renderer, independent of its GPU backend. */
public final class SodiumBridge {
    private static boolean versionLogged;
    private static boolean unavailableLogged;
    private static final AtomicLong READINESS_REVISION = new AtomicLong();

    private SodiumBridge() {}

    /** Called when Sodium installs or removes a built section. */
    public static void sectionReadinessChanged() { READINESS_REVISION.incrementAndGet(); }

    public static void logVersion() {
        if (!versionLogged) {
            versionLogged = true;
            FarField.LOGGER.info("FarField Sodium bridge active: Sodium {}, Minecraft 26.3; section readiness checks enabled",
                    SodiumClientMod.getVersion());
        }
    }

    /**
     * Call during render preparation, after Sodium has processed its build/upload results.
     * Bit i permits hiding LOD fragments in section minSectionY+i; four ints cover 128 sections.
     * No mutable client chunk data is read: empty sections are also marked built by Sodium.
     * Readiness means a mesh has been built, not that it is visible through occlusion or in the camera frustum.
     */
    public static int[] readySectionMasks(ClientLevel level, int chunkX, int chunkZ, int minSectionY) {
        return readinessSnapshot(level).readySectionMasks(chunkX, chunkZ, minSectionY);
    }

    /** Capture camera, fog and Sodium state once per render preparation. */
    public static ReadinessSnapshot readinessSnapshot(ClientLevel level) {
        var client = Minecraft.getInstance();
        if (level == null || client.level != level) {
            return ReadinessSnapshot.UNAVAILABLE;
        }
        var frame = client.gameRenderer.gameRenderState();
        var camera = frame.levelRenderState.cameraRenderState;
        if (!frame.shouldRenderLevel || !camera.initialized) {
            return ReadinessSnapshot.UNAVAILABLE;
        }
        logVersion();

        // Match Sodium's draw-distance cylinder and optional opaque-fog culling.
        // Historical meshes outside this range must not erase the distant fallback.
        float radius = Math.max(0, frame.optionsRenderState.renderDistance) * 16.0f;
        if (SodiumClientMod.options().performance.useFogOcclusion && client.gameRenderer instanceof FogStorage storage) {
            var fog = storage.sodium$getFogParameters();
            if (fog != null && Mth.equal(fog.alpha(), 1.0f)) {
                radius = Math.min(radius, fog.cullDistance() + 0.5f);
            }
        }
        var transform = new CameraTransform(camera.pos.x, camera.pos.y, camera.pos.z);
        var renderer = SodiumWorldRenderer.instanceNullable();
        return renderer == null ? ReadinessSnapshot.UNAVAILABLE
                : new ReadinessSnapshot(level, renderer, transform, radius,
                        level.getMinSectionY(), level.getMaxSectionY(), READINESS_REVISION.get());
    }

    public static final class ReadinessSnapshot {
        private static final ReadinessSnapshot UNAVAILABLE = new ReadinessSnapshot(null, null, null, 0, 0, 0, -1);
        private final ClientLevel level;
        private final SodiumWorldRenderer renderer;
        private final CameraTransform transform;
        private final float radius;
        private final int worldMinY, worldMaxY;
        private final long revision;

        private ReadinessSnapshot(ClientLevel level, SodiumWorldRenderer renderer, CameraTransform transform,
                float radius, int worldMinY, int worldMaxY, long revision) {
            this.level = level;
            this.renderer = renderer;
            this.transform = transform;
            this.radius = radius;
            this.worldMinY = worldMinY;
            this.worldMaxY = worldMaxY;
            this.revision = revision;
        }

        public boolean sameReadinessAs(ReadinessSnapshot other) {
            if (other == null || level != other.level || renderer != other.renderer || revision != other.revision
                    || worldMinY != other.worldMinY || worldMaxY != other.worldMaxY
                    || Float.floatToRawIntBits(radius) != Float.floatToRawIntBits(other.radius)) return false;
            if (transform == null || other.transform == null) return transform == other.transform;
            return transform.intX == other.transform.intX && transform.intY == other.transform.intY
                    && transform.intZ == other.transform.intZ
                    && Float.floatToRawIntBits(transform.fracX) == Float.floatToRawIntBits(other.transform.fracX)
                    && Float.floatToRawIntBits(transform.fracY) == Float.floatToRawIntBits(other.transform.fracY)
                    && Float.floatToRawIntBits(transform.fracZ) == Float.floatToRawIntBits(other.transform.fracZ);
        }

        public int[] readySectionMasks(int chunkX, int chunkZ, int minSectionY) {
            int[] masks = new int[4];
            if (renderer == null) return masks;
            float dx = sectionDistance(chunkX, transform.intX, transform.fracX);
            float dz = sectionDistance(chunkZ, transform.intZ, transform.fracZ);
            if (dx * dx + dz * dz >= radius * radius) return masks;
            try {
                int first = Math.max(minSectionY, worldMinY);
                int last = Math.min(minSectionY + 127, worldMaxY);
                for (int sectionY = first; sectionY <= last; sectionY++) {
                    float dy = sectionDistance(sectionY, transform.intY, transform.fracY);
                    if (Math.abs(dy) < radius && renderer.isSectionReady(chunkX, sectionY, chunkZ)) {
                        int bit = sectionY - minSectionY;
                        masks[bit >>> 5] |= 1 << (bit & 31);
                    }
                }
                return masks;
            } catch (IllegalStateException | NullPointerException exception) {
                // Sodium may have detached its private section manager during a world change
                // or renderer reload. Retain the LOD until the replacement is ready.
                if (!unavailableLogged) {
                    unavailableLogged = true;
                    FarField.LOGGER.debug("Sodium readiness temporarily unavailable; retaining distant terrain", exception);
                }
                return new int[4];
            }
        }
    }

    private static float sectionDistance(int section, int cameraInteger, float cameraFraction) {
        int lower = (section << 4) - cameraInteger - 1;
        int upper = lower + 18;
        int nearest = lower > 0 ? lower : Math.min(upper, 0);
        return nearest - cameraFraction;
    }
}
