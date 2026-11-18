package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Owner-thread coverage state. Only changed targets and their split/merge dependencies are visited. */
final class IncrementalCoverage {
    private enum Kind { DIRECT, SPLIT, MERGE }
    private static final class Region {
        final LodNodeKey anchor;
        final Kind kind;
        final Set<LodNodeKey> targets = new HashSet<>(), fallback = new HashSet<>();
        int missing;
        long volume;
        boolean initialized;
        Region(LodNodeKey anchor, Kind kind) { this.anchor = anchor; this.kind = kind; }
    }
    private final SceneNodeIndex<LodNodeKey> targetIndex = new SceneNodeIndex<>(), activeIndex = new SceneNodeIndex<>();
    private final SceneNodeIndex<Region> regions = new SceneNodeIndex<>();
    private SceneSet<LodNodeKey> desired = SceneSet.empty(), ready = SceneSet.empty(), cut = SceneSet.empty();
    private PersistentEmptyMap emptyReady = PersistentEmptyMap.EMPTY;
    private long visited;

    SceneSet<LodNodeKey> resolve(SceneSet<LodNodeKey> nextDesired, SceneSet<LodNodeKey> nextReady) {
        return resolve(nextDesired, nextReady, PersistentEmptyMap.EMPTY);
    }

    SceneSet<LodNodeKey> resolve(SceneSet<LodNodeKey> nextDesired, SceneSet<LodNodeKey> nextReady, PersistentEmptyMap nextEmpty) {
        if (nextDesired.isEmpty() && desired.isEmpty()) {
            ready = nextReady; emptyReady = nextEmpty;
            return cut;
        }
        var targetChanges = new HashMap<LodNodeKey,Boolean>();
        var readyChanges = new HashMap<LodNodeKey,Boolean>();
        nextDesired.changesFrom(desired, targetChanges::put);
        PersistentEmptyMap prevEmpty = emptyReady;
        nextReady.changesFrom(ready, (key, present) -> {
            boolean before = !present || prevEmpty.contains(key);
            boolean after = present || nextEmpty.contains(key);
            if (before != after) readyChanges.put(key, after);
        });
        nextEmpty.changesFrom(prevEmpty,
                (packed, oldF, newF) -> {
                    LodNodeKey key = LodNodeKey.unpack(packed);
                    boolean before = (oldF != 0) || ready.contains(key);
                    boolean after = (newF != 0) || nextReady.contains(key);
                    if (before != after) readyChanges.put(key, after);
                },
                (key, oldF, newF) -> {
                    boolean before = (oldF != 0) || ready.contains(key);
                    boolean after = (newF != 0) || nextReady.contains(key);
                    if (before != after) readyChanges.put(key, after);
                });
        if (targetChanges.isEmpty() && readyChanges.isEmpty()) {
            desired = nextDesired; ready = nextReady; emptyReady = nextEmpty;
            return cut;
        }

        Set<LodNodeKey> anchors = new HashSet<>();
        for (var key : targetChanges.keySet()) {
            Region region = regions.ancestor(key);
            anchors.add(region == null ? key : region.anchor);
        }
        // A parent target change subsumes all child work in the same transaction.
        anchors.removeIf(key -> ancestorIn(key, anchors, false) != null);
        var removedRegions = new ArrayList<Region>();
        for (var anchor : anchors) regions.under(anchor, (key,region) -> removedRegions.add(region));
        for (var region : removedRegions) regions.remove(region.anchor);
        targetChanges.forEach((key, present) -> { if (present) targetIndex.put(key,key); else targetIndex.remove(key); });
        desired = nextDesired; ready = nextReady; emptyReady = nextEmpty;

        Set<Region> created = new HashSet<>();
        for (var anchor : anchors) rebuild(anchor,created);
        Set<Region> affected = new HashSet<>();
        readyChanges.forEach((key, present) -> {
            Region region = regions.ancestor(key);
            if (region == null || created.contains(region)) return;
            visited++;
            if (region.kind == Kind.SPLIT && region.targets.contains(key)) region.missing += present ? -1 : 1;
            if (region.kind == Kind.MERGE && !present && region.fallback.remove(key)) select(key,false);
            affected.add(region);
        });
        for (Region region : affected) evaluate(region,created);
        return cut;
    }

    private void rebuild(LodNodeKey anchor, Set<Region> created) {
        Set<LodNodeKey> targets = new HashSet<>(), previous = new HashSet<>();
        targetIndex.under(anchor,(key,value) -> targets.add(key));
        activeIndex.under(anchor,(key,value) -> previous.add(key));
        visited += targets.size() + previous.size();
        Map<LodNodeKey,Region> splits = new HashMap<>(), merges = new HashMap<>();
        for (var old : previous) {
            if (targets.contains(old)) continue;
            var parent = ancestorIn(old, targets, true);
            if (parent == null) splits.put(old,new Region(old,Kind.SPLIT));
            else merges.computeIfAbsent(parent, key -> new Region(key,Kind.MERGE)).fallback.add(old);
        }
        var groups = new ArrayList<Region>(merges.values());
        for (var key : targets) {
            if (merges.containsKey(key)) continue;
            var parent = ancestorIn(key,splits.keySet(),true);
            if (parent == null) groups.add(new Region(key,Kind.DIRECT));
            else {
                Region region = splits.get(parent); region.targets.add(key); region.volume += key.volumeSections();
                if (!isReady(key)) region.missing++;
            }
        }
        for (var region : splits.values()) if (!region.targets.isEmpty()) groups.add(region);
        for (var key : previous) select(key,false);
        for (var region : groups) { regions.put(region.anchor,region); created.add(region); evaluate(region,created); }
    }

    private void evaluate(Region region, Set<Region> created) {
        visited++;
        switch (region.kind) {
            case DIRECT -> select(region.anchor, isReady(region.anchor));
            case SPLIT -> {
                if (isReady(region.anchor) && (region.missing != 0 || region.volume != region.anchor.volumeSections())) {
                    select(region.anchor,true);
                } else {
                    select(region.anchor,false); regions.remove(region.anchor);
                    for (var key : region.targets) direct(key,created);
                }
            }
            case MERGE -> {
                if (isReady(region.anchor)) {
                    for (var key : region.fallback) select(key,false);
                    regions.remove(region.anchor); direct(region.anchor,created);
                } else {
                    if (!region.initialized) {
                        region.fallback.removeIf(key -> !isReady(key));
                        for (var key : region.fallback) select(key,true);
                        region.initialized = true;
                    }
                }
            }
        }
    }

    private boolean isReady(LodNodeKey key) { return ready.contains(key) || emptyReady.contains(key); }

    private void direct(LodNodeKey key, Set<Region> created) {
        Region next = new Region(key,Kind.DIRECT); regions.put(key,next); created.add(next);
        select(key,isReady(key));
    }

    private void select(LodNodeKey key, boolean selected) {
        if (selected == cut.contains(key)) return;
        if (selected) { cut = cut.with(key); activeIndex.put(key,key); }
        else { cut = cut.without(key); activeIndex.remove(key); }
    }

    private static LodNodeKey ancestorIn(LodNodeKey key, Set<LodNodeKey> set, boolean includeSelf) {
        for (;;) {
            if (includeSelf && set.contains(key)) return key;
            if (key.level() == GpuHierarchy.ROOT_LEVEL) return null;
            key = key.parent(); includeSelf = true;
        }
    }

    long visited() { return visited; }
    SceneSet<LodNodeKey> cut() { return cut; }
    void clear() {
        targetIndex.clear(); activeIndex.clear(); regions.clear();
        desired = ready = cut = SceneSet.empty(); emptyReady = PersistentEmptyMap.EMPTY; visited = 0;
    }
}
