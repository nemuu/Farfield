package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Set;

/** World-independent hierarchy prepared on the hot-cache I/O worker. */
public final class HotGpuTopology {
    private final SceneSet<LodNodeKey> ready;
    private final PersistentEmptyMap empty;
    private final PersistentKeySet known;
    private final GpuHierarchy.Persistent topology;

    private HotGpuTopology(SceneSet<LodNodeKey> ready, PersistentEmptyMap empty, PersistentKeySet known, GpuHierarchy.Persistent topology) {
        this.ready = ready;
        this.empty = empty;
        this.known = known;
        this.topology = topology;
    }

    public static HotGpuTopology build(Set<LodNodeKey> ready, Set<LodNodeKey> known) {
        return build(ready, PersistentEmptyMap.EMPTY, known);
    }

    public static HotGpuTopology build(Set<LodNodeKey> ready, PersistentEmptyMap empty, Set<LodNodeKey> known) {
        var readyScene = SceneSet.copyOf(ready);
        var emptyScene = empty == null ? PersistentEmptyMap.EMPTY : empty;
        var knownScene = PersistentKeySet.copyOf(known);
        var topology = new GpuHierarchy.Persistent();
        topology.update(readyScene, emptyScene, knownScene, SceneMap.empty());
        return new HotGpuTopology(readyScene, emptyScene, knownScene, topology);
    }

    boolean matches(Set<LodNodeKey> ready, Set<LodNodeKey> known) {
        return matches(ready, PersistentEmptyMap.EMPTY, known);
    }

    boolean matches(Set<LodNodeKey> ready, PersistentEmptyMap empty, Set<LodNodeKey> known) {
        return this.ready.equals(ready) && this.empty.equals(empty) && this.known.equals(known);
    }

    SceneSet<LodNodeKey> ready() { return ready; }
    PersistentEmptyMap empty() { return empty; }
    PersistentKeySet known() { return known; }
    GpuHierarchy.Persistent topology() { return topology; }
}
