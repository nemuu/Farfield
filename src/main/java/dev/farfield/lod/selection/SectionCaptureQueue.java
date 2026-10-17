package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.function.Predicate;

/** Client-thread section work: coalesce mutations, reserve progress for old dirty work. */
public final class SectionCaptureQueue {
    public static final int MAX_PENDING = 16384, MAX_HISTORY = 32768;
    private record Pending(long revision, long first, long last, boolean dirty) {}
    private final Map<LodNodeKey, Pending> pending = new HashMap<>();
    private final Map<LodNodeKey, Long> captured = new LinkedHashMap<>(256,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<LodNodeKey,Long> eldest){return size()>MAX_HISTORY;}
    };
    private double viewX,viewY,viewZ;
    private TreeSet<LodNodeKey> nearest=new TreeSet<>(priority());
    private long omitted;
    private Comparator<LodNodeKey> priority(){return Comparator.comparingDouble((LodNodeKey k)->k.distanceSquaredTo(viewX,viewY,viewZ))
            .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z);}
    public void setView(double x,double y,double z){
        if(viewX==x&&viewY==y&&viewZ==z)return;viewX=x;viewY=y;viewZ=z;
        nearest=new TreeSet<>(priority());nearest.addAll(pending.keySet());
    }
    public long omitted(){return omitted;}
    public int historySize(){return captured.size();}
    private long nextRevision;

    public void enqueue(LodNodeKey key, long tick, boolean dirty) {
        Pending old = pending.get(key);
        if (!dirty && old != null) return;
        if(old==null&&pending.size()>=MAX_PENDING){
            var farthest=nearest.last();if(priority().compare(key,farthest)>=0){omitted++;return;}
            nearest.remove(farthest);pending.remove(farthest);omitted++;
        }
        pending.put(key, new Pending(++nextRevision, old == null ? tick : old.first, tick, dirty || old != null && old.dirty));
        // A new revision changes freshness, not the key's distance or membership.
        if(old==null)nearest.add(key);
    }
    public long revision(LodNodeKey key) { Pending p = pending.get(key); return p == null ? 0 : p.revision; }
    public long capturedAt(LodNodeKey key) { return captured.getOrDefault(key, Long.MIN_VALUE / 2); }
    public int size() { return pending.size(); }
    public int dirtyCount() { return (int) pending.values().stream().filter(Pending::dirty).count(); }
    public void clearPending() { pending.clear(); nearest.clear(); }
    public void clear() { clearPending(); captured.clear(); omitted=0; }
    public void removeColumn(int x, int z) {
        pending.keySet().removeIf(k -> k.x() == x && k.z() == z);
        nearest.removeIf(k -> k.x() == x && k.z() == z);
        captured.keySet().removeIf(k -> k.x() == x && k.z() == z);
    }
    public void complete(LodNodeKey key, long revision, long tick) {
        Pending p = pending.get(key);
        if (p != null && p.revision == revision) {pending.remove(key);nearest.remove(key);}
        captured.put(key, tick);
    }
    public List<LodNodeKey> select(double x, double y, double z, int budget, long tick, Predicate<LodNodeKey> eligible) {
        if (budget <= 0 || pending.isEmpty()) return List.of();
        int limit = Math.min(budget, pending.size());
        // Keep only the requested best candidates. The queue can hold thousands of sections,
        // while the client consumes a handful; do not sort that entire backlog every tick.
        var best = new PriorityQueue<Candidate>(limit, Candidate.ORDER.reversed());
        Candidate oldest = null;
        long oldestTick = Long.MAX_VALUE;
        for (var entry : pending.entrySet()) {
            var key = entry.getKey(); var value = entry.getValue();
            if (!eligible.test(key) || value.dirty && tick - value.last < 2 && tick - value.first < 20) continue;
            double distance = key.distanceSquaredTo(x, y, z);
            int category = !captured.containsKey(key) ? 0 : value.dirty ? 1 : 2;
            if (value.dirty && (oldest == null || value.first < oldestTick
                    || value.first == oldestTick && compareDistance(key, distance, oldest) < 0)) {
                oldest = new Candidate(key, category, distance); oldestTick = value.first;
            }
            if (best.size() < limit) best.add(new Candidate(key, category, distance));
            else {
                var worst = best.peek();
                int rank = Integer.compare(category, worst.category);
                if (rank < 0 || rank == 0 && compareDistance(key, distance, worst) < 0) {
                    best.poll(); best.add(new Candidate(key, category, distance));
                }
            }
        }
        var ordered = new ArrayList<>(best); ordered.sort(Candidate.ORDER);
        var result = new ArrayList<LodNodeKey>(limit);
        // One aging slot prevents near flowing fluids from starving an older edit.
        if (oldest != null) result.add(oldest.key);
        for (var candidate : ordered) {
            if (result.size() == limit) break;
            if (oldest == null || !candidate.key.equals(oldest.key)) result.add(candidate.key);
        }
        return List.copyOf(result);
    }
    private record Candidate(LodNodeKey key, int category, double distance) {
        static final Comparator<Candidate> ORDER = Comparator.comparingInt(Candidate::category)
                .thenComparingDouble(Candidate::distance).thenComparingInt(value -> value.key.x())
                .thenComparingInt(value -> value.key.y()).thenComparingInt(value -> value.key.z());
    }
    private static int compareDistance(LodNodeKey key, double distance, Candidate other) {
        int order = Double.compare(distance, other.distance);
        if (order == 0) order = Integer.compare(key.x(), other.key.x());
        if (order == 0) order = Integer.compare(key.y(), other.key.y());
        if (order == 0) order = Integer.compare(key.z(), other.key.z());
        return order;
    }
}
