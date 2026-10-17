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
    /** Persistent sparse tree. Selection follows links without constructing or hashing child keys. */
    public static final class Index {
        private final Map<LodNodeKey, Entry> entries = new HashMap<>();
        private final Set<Entry> roots = new HashSet<>();
        private final int maxLevel;
        private long revision;
        public Index(Set<LodNodeKey> nodes, int maxLevel) {
            if (maxLevel < 0 || maxLevel > LodNodeKey.MAX_LEVEL) throw new IllegalArgumentException("Invalid root level");
            this.maxLevel = maxLevel;
            for (var key : nodes) add(key);
            revision = 0;
        }
        public long revision() { return revision; }
        /** Reuse canonical parent keys already owned by this index. Missing source
         * entries may still have an indexed ancestor (e.g. a retained old GPU cut). */
        public void forEachAncestor(LodNodeKey key,long value,java.util.function.ObjLongConsumer<LodNodeKey> visitor){
            Entry entry=entries.get(key);
            if(entry!=null)entry=entry.parent;
            else while(key.level()<maxLevel){key=key.parent();entry=entries.get(key);if(entry!=null)break;}
            for(;entry!=null;entry=entry.parent)visitor.accept(entry.key,value);
        }
        public void addAvailableAncestors(Set<LodNodeKey> source,Set<LodNodeKey> into){
            for(var key:source){var entry=entries.get(key);if(entry==null)continue;
                for(entry=entry.parent;entry!=null;entry=entry.parent)if(entry.available)into.add(entry.key);
            }
        }
        public boolean coveredByAncestor(LodNodeKey key,Set<LodNodeKey> cut){
            var entry=entries.get(key);
            if(entry==null){for(;;key=key.parent()){if(cut.contains(key))return true;if(key.level()==maxLevel)return false;}}
            for(;entry!=null;entry=entry.parent)if(cut.contains(entry.key))return true;return false;
        }
        public void add(LodNodeKey key) {
            if (key.level() > maxLevel) throw new IllegalArgumentException("Node above index root level");
            Entry entry = entry(key);
            if (entry.available) return;
            entry.available = true;
            revision++;
        }
        public void remove(LodNodeKey key) {
            Entry entry = entries.get(key);
            if (entry == null || !entry.available) return;
            entry.available = false;
            revision++;
            while (entry != null && !entry.available && entry.childCount == 0) {
                entries.remove(entry.key);
                Entry parent = entry.parent;
                if (parent == null) roots.remove(entry);
                else {
                    parent.children[octant(entry.key)] = null;
                    parent.childCount--;
                }
                entry = parent;
            }
        }
        private Entry entry(LodNodeKey key) {
            Entry existing = entries.get(key);
            if (existing != null) return existing;
            Entry parent = key.level() == maxLevel ? null : entry(key.parent());
            Entry created = new Entry(key, parent);
            entries.put(key, created);
            if (parent == null) roots.add(created);
            else {
                parent.children[octant(key)] = created;
                parent.childCount++;
            }
            return created;
        }
        private static int octant(LodNodeKey key) { return (key.x() & 1) | ((key.z() & 1) << 1) | ((key.y() & 1) << 2); }
        private static final class Entry {
            final LodNodeKey key;
            final Entry parent;
            final Entry[] children;
            int childCount;
            boolean available;
            Entry(LodNodeKey key, Entry parent) {
                this.key = key; this.parent = parent;
                children = key.level() == 0 ? null : new Entry[8];
            }
        }
    }
    public static List<LodNodeKey> select(Set<LodNodeKey> available, View view) { return select(new Index(available, view.maxLevel()), view, false); }
    public static List<LodNodeKey> coarsestCover(Set<LodNodeKey> available, View view) { return select(new Index(available, view.maxLevel()), view, true); }
    public static List<LodNodeKey> select(Index index, View view) { return select(index, view, false); }
    /** Selection consumers that only need membership avoid sorting every node. */
    public static Set<LodNodeKey> selectSet(Index index, View view) { return Set.copyOf(select(index, view, false, false)); }
    /** Camera demand changes detail, never the complete sparse-cover rule. */
    public static Set<LodNodeKey> selectSet(Index index, View view,java.util.function.Predicate<LodNodeKey> refine) {
        return Set.copyOf(select(index,view,false,false,Objects.requireNonNull(refine)));
    }
    public static Set<LodNodeKey> coarsestCoverSet(Index index, View view) { return Set.copyOf(select(index, view, true, false)); }
    public static List<LodNodeKey> coarsestCover(Index index, View view) { return select(index, view, true); }
    private static List<LodNodeKey> select(Index index, View view, boolean coarsest) {
        return List.copyOf(select(index, view, coarsest, true));
    }
    private static List<LodNodeKey> select(Index index, View view, boolean coarsest, boolean ordered) {
        return select(index,view,coarsest,ordered,null);
    }
    private static List<LodNodeKey> select(Index index, View view, boolean coarsest, boolean ordered,
                                          java.util.function.Predicate<LodNodeKey> refine) {
        Objects.requireNonNull(view);
        if (index.maxLevel != view.maxLevel()) throw new IllegalArgumentException("Index/view root levels differ");
        var result = new ArrayList<LodNodeKey>();
        double radius = view.distanceChunks() * 16.0;
        for (var root : index.roots) if (distance(root.key, view) <= radius * radius)
            visit(root, view, result, coarsest,refine);
        if (ordered) result.sort(Comparator.comparingDouble((LodNodeKey key) -> distance(key, view))
                .thenComparing(Comparator.comparingInt(LodNodeKey::level).reversed())
                .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z));
        return result;
    }
    public static boolean prefersCoarse(LodNodeKey key, View view) {
        if (key.level() == 0) return true;
        double threshold = Math.max(view.nearChunks() + 2, key.spanChunks() * 6) * 16.0;
        return distance(key, view) >= threshold * threshold;
    }
    private static double distance(LodNodeKey key, View view) { return key.distanceSquaredTo(view.x(), view.y(), view.z()); }
    private static boolean visit(Index.Entry entry, View view, ArrayList<LodNodeKey> result, boolean coarsest,
                                 java.util.function.Predicate<LodNodeKey> refine) {
        if (entry == null) return false;
        LodNodeKey key = entry.key;
        boolean present = entry.available;
        if (present && (key.level()==0 || coarsest || (refine==null?prefersCoarse(key,view):!refine.test(key)))) { result.add(key); return true; }
        if (key.level() == 0) return false;
        int first = result.size(); boolean complete = true;
        for (var child : entry.children) complete &= visit(child, view, result, coarsest,refine);
        if (!complete && present) { result.subList(first, result.size()).clear(); result.add(key); return true; }
        return complete;
    }
}
