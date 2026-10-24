package dev.farfield.client.render;

import dev.farfield.lod.QuadMesh;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Meshes are immutable; deferred uploads can reuse sizing without cloning or walking their quads. */
final class GeometryPlanCache {
    record Plan(long bytes, List<GeometryEncoder.PackedPart> parts, int[] order) {}
    private final GeometryMode mode;
    private final Map<QuadMesh, Plan> plans = new IdentityHashMap<>();
    private int pageBytes;

    GeometryPlanCache(GeometryMode mode) { this.mode = mode; pageBytes = mode.pageBytes; }

    Plan get(QuadMesh mesh) {
        return plans.computeIfAbsent(mesh, value -> mode==GeometryMode.COMPACT&&PagedGeometryCodec.ENABLED
                ?PagedGeometryCodec.plan(new QuadView(value,null,null),pageBytes):plan(value.words(), mode, pageBytes));
    }

    static Plan plan(int[] words, GeometryMode mode) {
        return plan(words, mode, mode.pageBytes);
    }

    static Plan plan(int[] words, GeometryMode mode, int pageBytes) {
        var grouped = GeometryEncoder.groupedPlan(words, mode, pageBytes);
        var parts = grouped.parts();
        return new Plan(parts.stream().mapToLong(GeometryEncoder.PackedPart::bytes).sum(), parts, grouped.order());
    }

    void setPageBytes(int bytes) {
        if (pageBytes == bytes) return;
        pageBytes = bytes;
        plans.clear();
    }

    void retain(Set<QuadMesh> meshes) { plans.keySet().retainAll(meshes); }
    void remove(QuadMesh mesh) { plans.remove(mesh); }
    void clear() { plans.clear(); }
    int size() { return plans.size(); }
}
