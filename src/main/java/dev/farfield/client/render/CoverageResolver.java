package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Selects a non-overlapping GPU-ready cut without dropping previous coverage. */
final class CoverageResolver {
    private CoverageResolver() {}

    /** One render-thread entry; snapshots also detach live resident key-set views. */
    static final class Cache {
        private Set<LodNodeKey> desired = Set.of();
        private Set<LodNodeKey> ready = Set.of();
        private Set<LodNodeKey> previous = Set.of();
        private Set<LodNodeKey> result;

        Set<LodNodeKey> resolve(Set<LodNodeKey> desired, Set<LodNodeKey> ready, Set<LodNodeKey> previous) {
            if (result != null && this.desired.equals(desired)
                    && this.ready.equals(ready) && this.previous.equals(previous)) {
                return result;
            }
            Set<LodNodeKey> resolved = CoverageResolver.resolve(desired, ready, previous);
            this.desired = Set.copyOf(desired);
            this.ready = Set.copyOf(ready);
            this.previous = Set.copyOf(previous);
            result = resolved;
            return result;
        }

        void clear() {
            desired = Set.of();
            ready = Set.of();
            previous = Set.of();
            result = null;
        }
    }

    static Set<LodNodeKey> resolve(Set<LodNodeKey> desired, Set<LodNodeKey> ready, Set<LodNodeKey> previous) {
        // Cold restore has no old parent/child coverage to preserve. The cut
        // remains a subset of desired as its GPU uploads arrive, so a direct
        // intersection avoids rebuilding and walking the whole sparse tree on
        // every upload frame.
        if (desired.containsAll(previous)) {
            if (ready.containsAll(desired)) return Set.copyOf(desired);
            var direct = new HashSet<LodNodeKey>();
            for (var key : desired) if (ready.contains(key)) direct.add(key);
            return Set.copyOf(direct);
        }
        Set<LodNodeKey> ancestors = new HashSet<>();
        Set<LodNodeKey> roots = new LinkedHashSet<>();
        Map<LodNodeKey,List<LodNodeKey>> previousDescendants = new HashMap<>();
        for (LodNodeKey old : previous) {
            for (LodNodeKey key = old;; key = key.parent()) {
                previousDescendants.computeIfAbsent(key, ignored -> new ArrayList<>()).add(old);
                if (key.level() == dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL) break;
            }
        }
        for (LodNodeKey key : desired) {
            LodNodeKey ancestor = key;
            ancestors.add(ancestor);
            while (ancestor.level() < dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL) {
                ancestor = ancestor.parent();
                ancestors.add(ancestor);
            }
            roots.add(ancestor);
        }
        Set<LodNodeKey> result = new LinkedHashSet<>();
        for (LodNodeKey root : roots) {
            resolveNode(root, desired, ancestors, ready, previous, previousDescendants, result);
        }
        return Set.copyOf(result);
    }

    private static void resolveNode(LodNodeKey node, Set<LodNodeKey> desired, Set<LodNodeKey> ancestors,
                                    Set<LodNodeKey> ready, Set<LodNodeKey> previous,
                                    Map<LodNodeKey,List<LodNodeKey>> previousDescendants, Set<LodNodeKey> result) {
        if (!ancestors.contains(node)) return;
        if (desired.contains(node)) {
            if (ready.contains(node)) {
                result.add(node);
            } else {
                // A pending merge keeps all existing children, including empty ones.
                for (LodNodeKey old : previousDescendants.getOrDefault(node,List.of()))
                    if (ready.contains(old)) result.add(old);
            }
            return;
        }
        if (previous.contains(node) && ready.contains(node) && !fullyReady(node, desired, ancestors, ready)) {
            result.add(node);
            return;
        }
        if (node.level() > 0) {
            for (LodNodeKey child : node.children()) {
                resolveNode(child, desired, ancestors, ready, previous, previousDescendants, result);
            }
        }
    }

    private static boolean fullyReady(LodNodeKey node, Set<LodNodeKey> desired,
                                      Set<LodNodeKey> ancestors, Set<LodNodeKey> ready) {
        if (desired.contains(node)) return ready.contains(node);
        if (!ancestors.contains(node) || node.level() == 0) return false;
        for (LodNodeKey child : node.children()) {
            if (!fullyReady(child, desired, ancestors, ready)) return false;
        }
        return true;
    }
}
