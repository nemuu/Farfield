package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Background owner of source candidates. Producers merge into one pending transaction. No game/GPU calls. */
final class SceneInputService implements AutoCloseable {
    record State(long revision, long membershipRevision, long inputVersion, SceneMap<LodNodeKey,RenderTile> tileMap,
                 SceneSet<LodNodeKey> desiredKeys, SceneSet<LodNodeKey> knownDiskKeys,
                 SceneSet<LodNodeKey> candidateKeys, SceneSet<LodNodeKey> roots,
                 SceneMap<LodNodeKey,Integer> rootReferences, SceneSet<LodNodeKey> ready, SceneSet<LodNodeKey> cut) {
        Collection<RenderTile> tiles() { return tileMap.values(); }
        static State empty(long revision) {
            return empty(revision,0);
        }
        static State empty(long revision,long inputVersion) {
            return new State(revision,revision,inputVersion,SceneMap.empty(),SceneSet.empty(),SceneSet.empty(),
                    SceneSet.empty(),SceneSet.empty(),SceneMap.empty(),SceneSet.empty(),SceneSet.empty());
        }
    }
    private static final class Pending {
        List<RenderTile> replacement;
        final Map<LodNodeKey,RenderTile> upserts = new LinkedHashMap<>();
        final Set<LodNodeKey> removals = new HashSet<>(), invalidatedReady = new HashSet<>();
        final Set<LodNodeKey> knownAdded = new HashSet<>(), knownRemoved = new HashSet<>();
        Set<LodNodeKey> desired, known;
        SceneSet<LodNodeKey> ready;
        long inputVersion, readyVersion;
    }
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task,"FarField scene publication"); thread.setDaemon(true); return thread;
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

    synchronized void replace(List<RenderTile> tiles, Set<LodNodeKey> desired, Set<LodNodeKey> known) {
        if (closed) return;
        Pending next = new Pending(); next.replacement = List.copyOf(tiles);
        next.desired = Set.copyOf(desired); next.known = Set.copyOf(known);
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
            if (next.upserts.put(tile.key(),tile) != null) coalesced++;
            next.removals.remove(tile.key()); next.invalidatedReady.remove(tile.key());
        }
        if (desired != null) next.desired = Set.copyOf(desired);
        if (known != null) {
            next.known = Set.copyOf(known);next.knownAdded.clear();next.knownRemoved.clear();
        }
        next.inputVersion=++inputVersion;submissions++; schedule();
    }

    synchronized void updateDelta(Collection<RenderTile> changed,Set<LodNodeKey> removed,Set<LodNodeKey> desired,
                                  Set<LodNodeKey> knownAdded,Set<LodNodeKey> knownRemoved) {
        if(closed)return;
        update(changed,removed,desired,null);
        Pending next=pending();
        for(var key:knownRemoved){next.knownAdded.remove(key);next.knownRemoved.add(key);}
        for(var key:knownAdded){next.knownRemoved.remove(key);next.knownAdded.add(key);}
    }

    synchronized long invalidate(Set<LodNodeKey> keys) {
        if (closed) return inputVersion;
        Pending next = pending();
        for (var key : keys) { next.upserts.remove(key); next.removals.add(key); next.invalidatedReady.add(key); }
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
                    boolean barrier=pending!=null&&(pending.replacement!=null||!pending.removals.isEmpty());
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
        var tiles = state.tileMap(); var candidates = state.candidateKeys();
        var roots = state.roots(); var refs = state.rootReferences();
        if (batch.replacement != null) {
            var incoming = new HashMap<LodNodeKey,RenderTile>();
            for (var tile : batch.replacement) incoming.put(tile.key(),tile);
            for (var old : tiles.keySet()) if (!incoming.containsKey(old)) batch.removals.add(old);
            incoming.forEach(batch.upserts::putIfAbsent);
            for (var key : batch.removals) batch.upserts.remove(key);
        }
        boolean membership = false;
        for (var key : batch.removals) if (tiles.containsKey(key)) {
            tiles = tiles.without(key); candidates = candidates.without(key); membership = true;
            var root = rootOf(key); int count = refs.get(root) - 1;
            if (count == 0) { refs = refs.without(root); roots = roots.without(root); }
            else refs = refs.with(root,count);
        }
        for (var tile : batch.upserts.values()) {
            var key = tile.key();
            if (!tiles.containsKey(key)) {
                candidates = candidates.with(key); membership = true;
                var root = rootOf(key); Integer old = refs.get(root);
                refs = refs.with(root,old == null ? 1 : old + 1); roots = roots.with(root);
            }
            tiles = tiles.with(key,tile);
        }
        var desired = reconcile(state.desiredKeys(),batch.desired);
        var known = reconcile(state.knownDiskKeys(),batch.known);
        for(var key:batch.knownRemoved)known=known.without(key);
        for(var key:batch.knownAdded)known=known.with(key);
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
        var cut = coverage.resolve(desired,ready);
        long appliedVersion=Math.max(state.inputVersion(),batch.inputVersion);
        if (tiles == state.tileMap() && desired == state.desiredKeys() && known == state.knownDiskKeys()
                && ready == state.ready() && cut == state.cut() && appliedVersion==state.inputVersion()) return state;
        long next;
        synchronized (this) { next = ++revision; }
        return new State(next,membership ? next : state.membershipRevision(),appliedVersion,tiles,desired,known,candidates,roots,refs,ready,cut);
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

    State latest() {
        Throwable error = failure;
        if (error != null) throw new IllegalStateException("Scene publication worker failed",error);
        return published;
    }
    synchronized boolean idle() { return !scheduled && pending == null; }
    synchronized Map<String,Object> stats() {
        return Map.of("sceneSubmissions",submissions,"scenePublications",publications,"sceneCoalesced",coalesced,
                "scenePendingNodes",pending == null ? 0 : pending.upserts.size() + pending.removals.size(),
                "sceneWorkerActive",scheduled,"sceneSourceRevision",published.revision());
    }
    synchronized void clear() { epoch++; pending = null; published = State.empty(++revision,++inputVersion); failure = null; }
    @Override public synchronized void close() { closed = true; clear(); worker.shutdownNow(); notifyAll(); }
}
