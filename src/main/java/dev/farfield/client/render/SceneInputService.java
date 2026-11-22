package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.hierarchy.PackedNodeStateTable;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Background owner of source candidates. Producers merge into one pending transaction. No game/GPU calls. */
public final class SceneInputService implements AutoCloseable {
    record State(long revision, long membershipRevision, long inputVersion, SceneMap<LodNodeKey,RenderTile> tileMap,
                 PersistentEmptyMap emptyMap, SceneSet<LodNodeKey> desiredKeys, PersistentKeySet knownDiskKeys,
                 SceneSet<LodNodeKey> candidateKeys, SceneSet<LodNodeKey> roots,
                 SceneMap<LodNodeKey,Integer> rootReferences, SceneSet<LodNodeKey> ready, SceneSet<LodNodeKey> cut) {
        State(long revision, long membershipRevision, long inputVersion, SceneMap<LodNodeKey,RenderTile> tileMap,
              SceneSet<LodNodeKey> desiredKeys, PersistentKeySet knownDiskKeys,
              SceneSet<LodNodeKey> candidateKeys, SceneSet<LodNodeKey> roots,
              SceneMap<LodNodeKey,Integer> rootReferences, SceneSet<LodNodeKey> ready, SceneSet<LodNodeKey> cut) {
            this(revision, membershipRevision, inputVersion, tileMap, PersistentEmptyMap.EMPTY,
                    desiredKeys, knownDiskKeys, candidateKeys, roots, rootReferences, ready, cut);
        }
        Collection<RenderTile> tiles() { return tileMap.values(); }
        boolean hasNodes() { return !tileMap.isEmpty() || !emptyMap.isEmpty(); }
        boolean containsNode(LodNodeKey key) { return tileMap.containsKey(key) || emptyMap.contains(key); }
        static State empty(long revision) {
            return empty(revision,0);
        }
        static State empty(long revision,long inputVersion) {
            return new State(revision,revision,inputVersion,SceneMap.empty(),PersistentEmptyMap.EMPTY,
                    SceneSet.empty(),PersistentKeySet.EMPTY,SceneSet.empty(),SceneSet.empty(),SceneMap.empty(),
                    SceneSet.empty(),SceneSet.empty());
        }
    }
    private static final class Pending {
        List<RenderTile> replacement;
        boolean clearEmptyOnReplace;
        final Map<LodNodeKey,RenderTile> upserts = new LinkedHashMap<>();
        final Set<LodNodeKey> removals = new HashSet<>(), invalidatedReady = new HashSet<>();
        PersistentKeySet knownReplacement;
        LongOpenHashSet knownAddedPacked, knownRemovedPacked;
        Set<LodNodeKey> knownAddedOverflow, knownRemovedOverflow;
        Long2ByteOpenHashMap emptyUpserts;
        LongOpenHashSet emptyRemovals;
        Map<LodNodeKey, Byte> emptyOverflowUpserts;
        Set<LodNodeKey> emptyOverflowRemovals;
        Set<LodNodeKey> desired;
        SceneSet<LodNodeKey> ready;
        long inputVersion, readyVersion;

        void setKnownReplacement(Set<LodNodeKey> known) {
            knownReplacement = PersistentKeySet.copyOf(known);
            if (knownAddedPacked != null) knownAddedPacked.clear();
            if (knownRemovedPacked != null) knownRemovedPacked.clear();
            if (knownAddedOverflow != null) knownAddedOverflow.clear();
            if (knownRemovedOverflow != null) knownRemovedOverflow.clear();
        }
        void addKnown(LodNodeKey key) {
            long packed = key.packed();
            if (packed == LodNodeKey.UNPACKED) {
                if (knownRemovedOverflow != null) knownRemovedOverflow.remove(key);
                if (knownAddedOverflow == null) knownAddedOverflow = new HashSet<>(4);
                knownAddedOverflow.add(key);
                return;
            }
            addKnownPacked(packed);
        }
        void addKnownPacked(long packed) {
            if (knownRemovedPacked != null) knownRemovedPacked.remove(packed);
            if (knownAddedPacked == null) knownAddedPacked = new LongOpenHashSet(64);
            knownAddedPacked.add(packed);
        }
        void removeKnown(LodNodeKey key) {
            long packed = key.packed();
            if (packed == LodNodeKey.UNPACKED) {
                if (knownAddedOverflow != null) knownAddedOverflow.remove(key);
                if (knownRemovedOverflow == null) knownRemovedOverflow = new HashSet<>(4);
                knownRemovedOverflow.add(key);
                return;
            }
            removeKnownPacked(packed);
        }
        void removeKnownPacked(long packed) {
            if (knownAddedPacked != null) knownAddedPacked.remove(packed);
            if (knownRemovedPacked == null) knownRemovedPacked = new LongOpenHashSet(64);
            knownRemovedPacked.add(packed);
        }

        void upsertEmpty(LodNodeKey key, byte flags) {
            long packed = key.packed();
            if (packed == LodNodeKey.UNPACKED) {
                if (emptyOverflowRemovals != null) emptyOverflowRemovals.remove(key);
                if (emptyOverflowUpserts == null) emptyOverflowUpserts = new HashMap<>(4);
                emptyOverflowUpserts.put(key, flags);
                return;
            }
            upsertEmptyPacked(packed, flags);
        }
        void upsertEmptyPacked(long packed, byte flags) {
            if (emptyRemovals != null) emptyRemovals.remove(packed);
            if (emptyUpserts == null) emptyUpserts = new Long2ByteOpenHashMap(64);
            emptyUpserts.put(packed, flags);
        }
        void removeEmpty(LodNodeKey key) {
            long packed = key.packed();
            if (packed == LodNodeKey.UNPACKED) {
                if (emptyOverflowUpserts != null) emptyOverflowUpserts.remove(key);
                if (emptyOverflowRemovals == null) emptyOverflowRemovals = new HashSet<>(4);
                emptyOverflowRemovals.add(key);
                return;
            }
            removeEmptyPacked(packed);
        }
        void removeEmptyPacked(long packed) {
            if (emptyUpserts != null) emptyUpserts.remove(packed);
            if (emptyRemovals == null) emptyRemovals = new LongOpenHashSet(64);
            emptyRemovals.add(packed);
        }
        int pendingCount() {
            return upserts.size() + removals.size()
                    + (emptyUpserts == null ? 0 : emptyUpserts.size())
                    + (emptyRemovals == null ? 0 : emptyRemovals.size())
                    + (emptyOverflowUpserts == null ? 0 : emptyOverflowUpserts.size())
                    + (emptyOverflowRemovals == null ? 0 : emptyOverflowRemovals.size());
        }
        boolean hasEmptyRemovals() {
            return (emptyRemovals != null && !emptyRemovals.isEmpty())
                    || (emptyOverflowRemovals != null && !emptyOverflowRemovals.isEmpty());
        }
    }
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task,"FarField scene publication"); thread.setDaemon(true); thread.setPriority(Thread.NORM_PRIORITY - 1); return thread;
    });
    private volatile State published = State.empty(0);
    private final IncrementalCoverage coverage = new IncrementalCoverage();
    private final Map<LodNodeKey,Long> readyBarriers=new HashMap<>();
    private volatile long lastReadyVersion;
    private Pending pending;
    private boolean scheduled, closed;
    private long epoch, revision, submissions, publications, coalesced;
    private long inputVersion;
    private long coverageEpoch = -1;
    private volatile Throwable failure;

    SceneInputService() {}

    private static byte emptyFlags(RenderTile tile) {
        var stamp = tile.cacheStamp();
        boolean saved = stamp != null;
        boolean underlay = RefinementService.underlay(tile.key().level(), saved && stamp.derived() >= 1L << 62);
        return PersistentEmptyMap.flags(underlay, saved);
    }

    synchronized void replace(List<RenderTile> tiles, Set<LodNodeKey> desired, Set<LodNodeKey> known) {
        replace(tiles, PersistentEmptyMap.EmptyDelta.EMPTY, desired, known);
    }

    synchronized void replace(List<RenderTile> tiles, PersistentEmptyMap.EmptyDelta emptyDelta,
                              Set<LodNodeKey> desired, Set<LodNodeKey> known) {
        if (closed) return;
        Pending next = new Pending(); next.replacement = List.copyOf(tiles); next.clearEmptyOnReplace = true;
        if (emptyDelta != null && !emptyDelta.isEmpty()) applyEmptyDelta(next, emptyDelta);
        next.desired = Set.copyOf(desired); next.setKnownReplacement(known);
        if (pending != null) {next.ready = pending.ready;next.readyVersion=pending.readyVersion;}
        if (pending != null) coalesced++;
        next.inputVersion=++inputVersion;pending = next; submissions++; schedule();
    }

    synchronized void update(Collection<RenderTile> changed, Set<LodNodeKey> removed,
                             Set<LodNodeKey> desired, Set<LodNodeKey> known) {
        if (closed) return;
        Pending next = pending();
        for (var key : removed) { next.upserts.remove(key); next.removals.add(key); }
        for (var tile : changed) {
            var key = tile.key();
            if (tile.knownEmpty()) {
                next.upserts.remove(key);
                next.removals.add(key);
                next.invalidatedReady.remove(key);
                next.upsertEmpty(key, emptyFlags(tile));
                continue;
            }
            if (next.upserts.put(key,tile) != null) coalesced++;
            next.removals.remove(key); next.invalidatedReady.remove(key);
        }
        if (desired != null) next.desired = Set.copyOf(desired);
        if (known != null) {
            next.setKnownReplacement(known);
        }
        next.inputVersion=++inputVersion;submissions++; schedule();
    }

    synchronized void updateDelta(Collection<RenderTile> changed,Set<LodNodeKey> removed,Set<LodNodeKey> desired,
                                  Set<LodNodeKey> knownAdded,Set<LodNodeKey> knownRemoved) {
        updateDelta(changed, removed, PersistentEmptyMap.EmptyDelta.EMPTY, desired, knownAdded, knownRemoved);
    }

    synchronized void updateDelta(Collection<RenderTile> changed,Set<LodNodeKey> removed,
                                  PersistentEmptyMap.EmptyDelta emptyDelta,
                                  Set<LodNodeKey> desired,Set<LodNodeKey> knownAdded,Set<LodNodeKey> knownRemoved) {
        if(closed)return;
        update(changed,removed,desired,null);
        Pending next=pending();
        if (emptyDelta != null && !emptyDelta.isEmpty()) applyEmptyDelta(next, emptyDelta);
        if (knownRemoved instanceof PackedNodeStateTable.FlaggedKeySet removedFlags) {
            removedFlags.forEachPacked(next::removeKnownPacked, next::removeKnown);
        } else {
            for(var key:knownRemoved) next.removeKnown(key);
        }
        if (knownAdded instanceof PackedNodeStateTable.FlaggedKeySet addedFlags) {
            addedFlags.forEachPacked(next::addKnownPacked, next::addKnown);
        } else {
            for(var key:knownAdded) next.addKnown(key);
        }
    }

    private static void applyEmptyDelta(Pending next, PersistentEmptyMap.EmptyDelta delta) {
        for (int i = 0, n = delta.removedCount(); i < n; i++) {
            next.removeEmptyPacked(delta.removedPackedAt(i));
        }
        for (int i = 0, n = delta.upsertCount(); i < n; i++) {
            long pk = delta.upsertPackedAt(i);
            byte flags = delta.upsertFlagsAt(i);
            next.upsertEmptyPacked(pk, flags);
            next.invalidatedReady.remove(LodNodeKey.unpack(pk));
        }
        for (var key : delta.overflowRemovals()) next.removeEmpty(key);
        for (var entry : delta.overflowUpserts().entrySet()) {
            next.upsertEmpty(entry.getKey(), entry.getValue());
            next.invalidatedReady.remove(entry.getKey());
        }
    }

    synchronized long invalidate(Set<LodNodeKey> keys) {
        if (closed) return inputVersion;
        Pending next = pending();
        for (var key : keys) {
            next.upserts.remove(key); next.removals.add(key); next.invalidatedReady.add(key);
            next.removeEmpty(key);
        }
        next.inputVersion=++inputVersion;submissions++; schedule();return inputVersion;
    }

    synchronized void ready(SceneSet<LodNodeKey> ready) {
        ready(ready,inputVersion);
    }
    synchronized void ready(SceneSet<LodNodeKey> ready,long acceptedInputVersion) {
        if (closed || ready == published.ready() && pending == null && acceptedInputVersion<=lastReadyVersion) return;
        Pending next=pending();
        if(next.ready==null||acceptedInputVersion>=next.readyVersion) {
            next.ready=ready;next.readyVersion=acceptedInputVersion;
        }
        schedule();
    }

    private Pending pending() { if (pending == null) pending = new Pending(); return pending; }
    private void schedule() {
        if (!scheduled) { scheduled = true; worker.execute(this::drain); }
    }

    private void drain() {
        State state; long ownerEpoch;
        synchronized (this) { state = published; ownerEpoch = epoch; }
        if (coverageEpoch != ownerEpoch) {
            coverage.clear();readyBarriers.clear();lastReadyVersion=state.inputVersion();coverageEpoch = ownerEpoch;
        }
        // A new scheduled run resumes the already published coverage state.
        try {
            for (;;) {
                Pending batch;
                synchronized (this) {
                    if (closed) { scheduled = false; notifyAll(); return; }
                    if (ownerEpoch != epoch) {
                        ownerEpoch = epoch; state = published; coverage.clear();coverageEpoch = ownerEpoch;
                        readyBarriers.clear();lastReadyVersion=state.inputVersion();
                    }
                    batch = pending; pending = null;
                    if (batch == null) {
                        if (state != published) { published = state; publications++; }
                        scheduled = false; notifyAll(); return;
                    }
                }
                state = apply(state,batch);
                synchronized (this) {
                    // Never resurrect a key invalidated during this build. Ordinary content
                    // updates may follow in another complete version, avoiding starvation
                    // when producers continuously submit work faster than a publication.
                    boolean barrier=pending!=null&&(pending.replacement!=null||!pending.removals.isEmpty()||pending.hasEmptyRemovals());
                    if (ownerEpoch == epoch && !barrier && !closed && state != published) {
                        published = state; publications++;
                    }
                }
            }
        } catch (Throwable error) {
            synchronized (this) { failure = error; scheduled = false; notifyAll(); }
        }
    }

    private State apply(State state, Pending batch) {
        var tiles = state.tileMap(); var empty = state.emptyMap();
        var candidates = state.candidateKeys();
        var roots = state.roots(); var refs = state.rootReferences();
        boolean[] membership = { false };

        if (batch.replacement != null) {
            var incoming = new HashMap<LodNodeKey,RenderTile>();
            for (var tile : batch.replacement) {
                if (tile.knownEmpty()) {
                    batch.upsertEmpty(tile.key(), emptyFlags(tile));
                } else {
                    incoming.put(tile.key(),tile);
                }
            }
            for (var old : tiles.keySet()) if (!incoming.containsKey(old)) batch.removals.add(old);
            incoming.forEach(batch.upserts::putIfAbsent);
            for (var key : batch.removals) batch.upserts.remove(key);
        }

        if (batch.clearEmptyOnReplace && !empty.isEmpty()) {
            SceneSet<LodNodeKey>[] rootsBox = new SceneSet[]{ roots };
            @SuppressWarnings("unchecked")
            SceneMap<LodNodeKey, Integer>[] refsBox = new SceneMap[]{ refs };
            empty.forEachPacked((pk, flags) -> removeRootRef(rootOfPacked(pk), rootsBox, refsBox),
                    (k, flags) -> removeRootRef(rootOf(k), rootsBox, refsBox));
            roots = rootsBox[0]; refs = refsBox[0];
            empty = PersistentEmptyMap.EMPTY;
            membership[0] = true;
        }

        for (var key : batch.removals) if (tiles.containsKey(key)) {
            tiles = tiles.without(key); candidates = candidates.without(key); membership[0] = true;
            var root = rootOf(key); int count = refs.get(root) - 1;
            if (count == 0) { refs = refs.without(root); roots = roots.without(root); }
            else refs = refs.with(root,count);
        }
        for (var tile : batch.upserts.values()) {
            var key = tile.key();
            if (!tiles.containsKey(key)) {
                candidates = candidates.with(key); membership[0] = true;
                var root = rootOf(key); Integer old = refs.get(root);
                refs = refs.with(root,old == null ? 1 : old + 1); roots = roots.with(root);
            }
            tiles = tiles.with(key,tile);
        }

        SceneSet<LodNodeKey>[] rootsBox = new SceneSet[]{ roots };
        @SuppressWarnings("unchecked")
        SceneMap<LodNodeKey, Integer>[] refsBox = new SceneMap[]{ refs };
        var nextEmpty = empty.applyBatch(
                batch.emptyUpserts, batch.emptyRemovals,
                batch.emptyOverflowUpserts, batch.emptyOverflowRemovals,
                (pk, oldF, newF) -> {
                    membership[0] = true;
                    LodNodeKey root = rootOfPacked(pk);
                    if (newF == 0) removeRootRef(root, rootsBox, refsBox);
                    else addRootRef(root, rootsBox, refsBox);
                },
                (key, oldF, newF) -> {
                    membership[0] = true;
                    LodNodeKey root = rootOf(key);
                    if (newF == 0) removeRootRef(root, rootsBox, refsBox);
                    else addRootRef(root, rootsBox, refsBox);
                });
        roots = rootsBox[0]; refs = refsBox[0]; empty = nextEmpty;

        var desired = reconcile(state.desiredKeys(),batch.desired);
        PersistentKeySet known = batch.knownReplacement != null ? batch.knownReplacement : state.knownDiskKeys();
        known = known.applyBatch(batch.knownAddedPacked, batch.knownRemovedPacked,
                batch.knownAddedOverflow, batch.knownRemovedOverflow);
        var ready=state.ready();
        if(batch.ready!=null&&batch.readyVersion>=lastReadyVersion) {
            ready=batch.ready;lastReadyVersion=batch.readyVersion;
            for(var iterator=readyBarriers.entrySet().iterator();iterator.hasNext();) {
                var entry=iterator.next();
                if(entry.getValue()<=lastReadyVersion)iterator.remove();else ready=ready.without(entry.getKey());
            }
        }
        // Invalidation revokes residency, not the target. A content-only rebake may
        // restore this key without changing the selected cut's membership.
        for(var key:batch.invalidatedReady) {
            ready=ready.without(key);readyBarriers.put(key,batch.inputVersion);
        }
        var cut = coverage.resolve(desired,ready,empty);
        long appliedVersion=Math.max(state.inputVersion(),batch.inputVersion);
        if (tiles == state.tileMap() && empty == state.emptyMap() && desired == state.desiredKeys() && known == state.knownDiskKeys()
                && ready == state.ready() && cut == state.cut() && appliedVersion==state.inputVersion()) return state;
        long next;
        synchronized (this) { next = ++revision; }
        return new State(next,membership[0] ? next : state.membershipRevision(),appliedVersion,tiles,empty,desired,known,candidates,roots,refs,ready,cut);
    }

    private static void addRootRef(LodNodeKey root, SceneSet<LodNodeKey>[] rootsBox, SceneMap<LodNodeKey, Integer>[] refsBox) {
        Integer old = refsBox[0].get(root);
        refsBox[0] = refsBox[0].with(root, old == null ? 1 : old + 1);
        if (old == null) rootsBox[0] = rootsBox[0].with(root);
    }

    private static void removeRootRef(LodNodeKey root, SceneSet<LodNodeKey>[] rootsBox, SceneMap<LodNodeKey, Integer>[] refsBox) {
        Integer old = refsBox[0].get(root);
        if (old == null) return;
        int count = old - 1;
        if (count == 0) {
            refsBox[0] = refsBox[0].without(root);
            rootsBox[0] = rootsBox[0].without(root);
        } else {
            refsBox[0] = refsBox[0].with(root, count);
        }
    }

    private static SceneSet<LodNodeKey> reconcile(SceneSet<LodNodeKey> previous, Set<LodNodeKey> next) {
        if (next == null || next == previous) return previous;
        var result = previous;
        for (var key : previous) if (!next.contains(key)) result = result.without(key);
        for (var key : next) result = result.with(key);
        return result;
    }

    private static LodNodeKey rootOf(LodNodeKey key) {
        return LodNodeKey.fromSection(GpuHierarchy.ROOT_LEVEL,key.originChunkX(),key.originSectionY(),key.originChunkZ());
    }

    private static LodNodeKey rootOfPacked(long packed) {
        int level = LodNodeKey.unpackLevel(packed);
        int x = LodNodeKey.unpackX(packed), y = LodNodeKey.unpackY(packed), z = LodNodeKey.unpackZ(packed);
        if (level <= GpuHierarchy.ROOT_LEVEL) {
            int shift = GpuHierarchy.ROOT_LEVEL - level;
            return new LodNodeKey(GpuHierarchy.ROOT_LEVEL, x >> shift, y >> shift, z >> shift);
        }
        int shift = level - GpuHierarchy.ROOT_LEVEL;
        return new LodNodeKey(GpuHierarchy.ROOT_LEVEL, x << shift, y << shift, z << shift);
    }

    State latest() {
        Throwable error = failure;
        if (error != null) throw new IllegalStateException("Scene publication worker failed",error);
        return published;
    }
    synchronized boolean idle() { return !scheduled && pending == null; }
    synchronized Map<String,Object> stats() {
        return Map.of("sceneSubmissions",submissions,"scenePublications",publications,"sceneCoalesced",coalesced,
                "scenePendingNodes",pending == null ? 0 : pending.pendingCount(),
                "sceneWorkerActive",scheduled,"sceneSourceRevision",published.revision());
    }
    synchronized void clear() { epoch++; pending = null; published = State.empty(++revision,++inputVersion); failure = null; }
    @Override public synchronized void close() { closed = true; clear(); worker.shutdownNow(); notifyAll(); }
}
