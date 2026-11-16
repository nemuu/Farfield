package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.List;
import java.util.Set;

/** World-independent hierarchy prepared on the hot-cache I/O worker. */
public final class HotGpuTopology {
    private final SceneSet<LodNodeKey> ready,known;
    private final GpuHierarchy.Persistent topology;

    private HotGpuTopology(SceneSet<LodNodeKey> ready,SceneSet<LodNodeKey> known,GpuHierarchy.Persistent topology) {
        this.ready=ready;this.known=known;this.topology=topology;
    }

    public static HotGpuTopology build(Set<LodNodeKey> ready,Set<LodNodeKey> known) {
        var readyScene=SceneSet.copyOf(ready);
        var knownScene=SceneSet.copyOf(known);
        var topology=new GpuHierarchy.Persistent();
        topology.update(readyScene,knownScene,SceneMap.empty());
        return new HotGpuTopology(readyScene,knownScene,topology);
    }

    boolean matches(Set<LodNodeKey> ready,Set<LodNodeKey> known) {
        return this.ready.equals(ready)&&this.known.equals(known);
    }
    SceneSet<LodNodeKey> ready() { return ready; }
    SceneSet<LodNodeKey> known() { return known; }
    GpuHierarchy.Persistent topology() { return topology; }
}
