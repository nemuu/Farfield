package dev.farfield.client.update;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Debounced client-thread revisions; a worker completion may never acknowledge a newer change. */
public final class DirtyChunks {
    private record Change(long revision, long firstTick, long lastTick) {}
    private final Map<Long, Change> changes = new HashMap<>();
    private long serial;

    public void mark(long chunk, long tick) {
        var old = changes.get(chunk);
        changes.put(chunk, new Change(++serial, old == null ? tick : old.firstTick(), tick));
    }
    public Set<Long> keys() { return Set.copyOf(changes.keySet()); }
    public long revision(long chunk) { var change = changes.get(chunk); return change == null ? 0 : change.revision(); }
    public boolean ready(long chunk, long tick) {
        var change = changes.get(chunk);
        return change != null && (tick - change.lastTick() >= 2 || tick - change.firstTick() >= 20);
    }
    public boolean complete(long chunk, long capturedRevision) {
        var change = changes.get(chunk);
        if (change == null) return true;
        if (change.revision() != capturedRevision) return false;
        changes.remove(chunk);
        return true;
    }
    public void remove(long chunk) { changes.remove(chunk); }
    public void clear() { changes.clear(); }
    public int size() { return changes.size(); }
}
