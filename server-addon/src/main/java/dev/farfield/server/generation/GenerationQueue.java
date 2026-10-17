package dev.farfield.server.generation;

import java.util.*;
import java.util.function.Predicate;

/** Owner-thread queue. Pending and active work share one bound and coordinate deduplication. */
public final class GenerationQueue<K> {
    private final int capacity, concurrency;
    private final LinkedHashSet<K> pending = new LinkedHashSet<>();
    private final Set<K> active = new HashSet<>();
    private boolean paused;

    public GenerationQueue(int capacity, int concurrency) {
        if (concurrency < 1 || capacity < concurrency) throw new IllegalArgumentException("Invalid queue bounds");
        this.capacity = capacity; this.concurrency = concurrency;
    }

    /** Admission is all-or-nothing, so a rejected area never leaves a partially queued job. */
    public boolean offer(Collection<K> keys) {
        var additions = new LinkedHashSet<K>();
        for (K key : keys) if (!active.contains(Objects.requireNonNull(key)) && !pending.contains(key)) additions.add(key);
        if ((long) pending.size() + active.size() + additions.size() > capacity) return false;
        pending.addAll(additions);
        return true;
    }

    public Optional<K> poll() {
        return poll(key -> false);
    }
    /** Prefer matching work without changing the shared capacity or concurrency bound. */
    public Optional<K> poll(Predicate<K> preferred) {
        return poll(preferred,key->true);
    }
    /** Paused manual work remains queued; online subscriptions may still share its source. */
    public Optional<K> poll(Predicate<K> preferred,Predicate<K> eligible) {
        if (paused || active.size() >= concurrency || pending.isEmpty()) return Optional.empty();
        for (var iterator = pending.iterator(); iterator.hasNext();) {
            K key = iterator.next();
            if (eligible.test(key)&&preferred.test(key)) { iterator.remove(); active.add(key); return Optional.of(key); }
        }
        for(var iterator=pending.iterator();iterator.hasNext();){K key=iterator.next();if(eligible.test(key)){iterator.remove();active.add(key);return Optional.of(key);}}
        return Optional.empty();
    }
    public void finish(K key) { active.remove(key); }
    public void remove(K key) { pending.remove(key); active.remove(key); }
    public Set<K> cancel() {
        var result = new HashSet<>(active); result.addAll(pending);
        pending.clear(); active.clear(); return Set.copyOf(result);
    }
    public void pause(boolean value) { paused = value; }
    public boolean paused() { return paused; }
    public int pending() { return pending.size(); }
    public int active() { return active.size(); }
}
