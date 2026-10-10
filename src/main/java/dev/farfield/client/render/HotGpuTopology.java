package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.List;
import java.util.Set;

/** World-independent hierarchy prepared on the hot-cache I/O worker. */
public final class HotGpuTopology {
    private final Set<LodNodeKey> ready,known;
    private final GpuHierarchy.Persistent topology;

    private HotGpuTopology(Set<LodNodeKey> ready,Set<LodNodeKey> known,GpuHierarchy.Persistent topology) {
        this.ready=Set.copyOf(ready);this.known=Set.copyOf(known);this.topology=topology;
    }

    public static HotGpuTopology build(Set<LodNodeKey> ready,Set<LodNodeKey> known) {
        var topology=new GpuHierarchy.Persistent();
        topology.update(ready,known,List.of());
        return new HotGpuTopology(ready,known,topology);
    }

    boolean matches(Set<LodNodeKey> ready,Set<LodNodeKey> known) {
        return this.ready.equals(ready)&&this.known.equals(known);
    }
    GpuHierarchy.Persistent topology() { return topology; }
}
