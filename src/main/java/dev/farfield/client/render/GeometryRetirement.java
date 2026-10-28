package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/** Incremental render-thread reclamation. A frame's limit is shared by all allocation retries. */
final class GeometryRetirement {
    private final LongSupplier clock;
    private Iterator<LodNodeKey> scan;
    private boolean dirty, protectedCoverage, passProtected;
    private int remaining, visited;
    private long deadline;
    private Object scanOrder;
    private final dev.farfield.lod.selection.SubtreeCoverage coverage=new dev.farfield.lod.selection.SubtreeCoverage(GpuHierarchy.ROOT_LEVEL,dev.farfield.lod.selection.StreamingWindow.MAX_KNOWN_NODES);
    private SceneSet<LodNodeKey> observed=SceneSet.empty();

    GeometryRetirement() { this(System::nanoTime); }
    GeometryRetirement(LongSupplier clock) { this.clock = clock; }
    void changed() { dirty = true; }
    void beginFrame(int limit, long deadline) { remaining = limit; visited = 0; this.deadline = deadline; }
    int visited() { return visited; }
    boolean pending() { return dirty || scan != null || protectedCoverage; }
    boolean awaitingReplacement() { return protectedCoverage || passProtected; }

    long drain(SceneSet<LodNodeKey> snapshot, Set<LodNodeKey> targets,
               Predicate<LodNodeKey> resident, ToLongFunction<LodNodeKey> retire) {
        return drain(snapshot,targets,resident,retire,null,Long.MAX_VALUE);
    }
    /** An actual upload/allocation shortage may reclaim a bounded cold prefix. */
    long drain(SceneSet<LodNodeKey> snapshot, Set<LodNodeKey> targets,
               Predicate<LodNodeKey> resident, ToLongFunction<LodNodeKey> retire,List<LodNodeKey> cold,long needed) {
        snapshot.changesFrom(observed,coverage::set);observed=snapshot;
        if(scanOrder!=cold){scan=null;dirty=true;scanOrder=cold;protectedCoverage=passProtected=false;}
        long freed = 0;
        while (freed<needed && remaining > 0 && clock.getAsLong() < deadline) {
            if (scan == null) {
                if (!dirty) break;
                scan = cold==null?snapshot.iterator():cold.iterator(); dirty = false; passProtected = false;
            }
            if (!scan.hasNext()) {
                scan = null; protectedCoverage = passProtected;
                // A later frame revisits nodes invalidated during this pass.
                break;
            }
            var key = scan.next(); remaining--; visited++;
            if (targets.contains(key) || !resident.test(key)) continue;
            boolean covered = false;
            for (var ancestor = key; ancestor.level() < GpuHierarchy.ROOT_LEVEL;) {
                ancestor = ancestor.parent();
                if (targets.contains(ancestor) && resident.test(ancestor)) { covered = true; break; }
            }
            // A full resident subtree can replace an intermediate parent too.
            // Update the proof immediately: later removals in this pass cannot
            // rely on a node that has just retired.
            if (covered||coverage.descendantsCover(key)) {freed+=retire.applyAsLong(key);coverage.set(key,false);}
            else passProtected = true;
        }
        return freed;
    }

    void clear() { scan = null;scanOrder=null; dirty = protectedCoverage = passProtected = false; remaining = visited = 0;coverage.clear();observed=SceneSet.empty(); }
}
