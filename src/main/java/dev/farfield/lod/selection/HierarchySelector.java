package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;

/** Sparse XYZ cut: unknown octants never satisfy complete coverage. */
public final class HierarchySelector {
    private HierarchySelector() {}
    public record View(double x, double y, double z, int nearChunks, int distanceChunks, int maxLevel) {
        public View {
            if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z) || nearChunks < 0
                    || distanceChunks < 1 || distanceChunks > 2048 || maxLevel < 0 || maxLevel > 8)
                throw new IllegalArgumentException("Invalid hierarchy selection view");
        }
    }
    /** Sparse index with counted ancestors; resident changes touch one root path. */
    public static final class Index {
        private final Set<LodNodeKey> available, ancestors, roots;
        private final Map<LodNodeKey,Integer> references;
        private final int maxLevel;
        private long revision;
        public Index(Set<LodNodeKey> nodes, int maxLevel) {
            this.maxLevel = maxLevel;
            available = new HashSet<>(); ancestors = new HashSet<>(); roots = new HashSet<>();
            references = new HashMap<>();
            for (var key : nodes) add(key);
            revision = 0;
        }
        public long revision() { return revision; }
        public void add(LodNodeKey key) {
            if (key.level() > maxLevel) throw new IllegalArgumentException("Node above index root level");
            if (!available.add(key)) return;
            revision++;
            while (true) {
                references.merge(key, 1, Integer::sum); ancestors.add(key);
                if (key.level() == maxLevel) { roots.add(key); break; }
                key = key.parent();
            }
        }
        public void remove(LodNodeKey key) {
            if (!available.remove(key)) return;
            revision++;
            while (true) {
                int count = references.get(key) - 1;
                if (count == 0) {
                    references.remove(key); ancestors.remove(key);
                    if (key.level() == maxLevel) roots.remove(key);
                } else references.put(key, count);
                if (key.level() == maxLevel) break;
                key = key.parent();
            }
        }
    }
    public static List<LodNodeKey> select(Set<LodNodeKey> available, View view) { return select(new Index(available, view.maxLevel()), view, false); }
    public static List<LodNodeKey> coarsestCover(Set<LodNodeKey> available, View view) { return select(new Index(available, view.maxLevel()), view, true); }
    public static List<LodNodeKey> select(Index index, View view) { return select(index, view, false); }
    /** Selection consumers that only need membership avoid sorting every node. */
    public static Set<LodNodeKey> selectSet(Index index, View view) { return Set.copyOf(select(index, view, false, false)); }
    public static List<LodNodeKey> coarsestCover(Index index, View view) { return select(index, view, true); }
    private static List<LodNodeKey> select(Index index, View view, boolean coarsest) {
        return select(index, view, coarsest, true);
    }
    private static List<LodNodeKey> select(Index index, View view, boolean coarsest, boolean ordered) {
        Objects.requireNonNull(view);
        if (index.maxLevel != view.maxLevel()) throw new IllegalArgumentException("Index/view root levels differ");
        var result = new ArrayList<LodNodeKey>();
        double radius = view.distanceChunks() * 16.0;
        for (var root : index.roots) if (distance(root, view) <= radius * radius)
            visit(root, index, view, result, coarsest);
        if (ordered) result.sort(Comparator.comparingDouble((LodNodeKey key) -> distance(key, view))
                .thenComparing(Comparator.comparingInt(LodNodeKey::level).reversed())
                .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z));
        return List.copyOf(result);
    }
    public static boolean prefersCoarse(LodNodeKey key, View view) {
        if (key.level() == 0) return true;
        double threshold = Math.max(view.nearChunks() + 2, key.spanChunks() * 6) * 16.0;
        return distance(key, view) >= threshold * threshold;
    }
    private static double distance(LodNodeKey key, View view) { return key.distanceSquaredTo(view.x(), view.y(), view.z()); }
    private static boolean visit(LodNodeKey key, Index index, View view, ArrayList<LodNodeKey> result, boolean coarsest) {
        if (!index.ancestors.contains(key)) return false;
        boolean present = index.available.contains(key);
        if (present && (coarsest || prefersCoarse(key, view))) { result.add(key); return true; }
        if (key.level() == 0) return false;
        int first = result.size(); boolean complete = true;
        for (var child : key.children()) complete &= visit(child, index, view, result, coarsest);
        if (!complete && present) { result.subList(first, result.size()).clear(); result.add(key); return true; }
        return complete;
    }
}
