package dev.farfield.server.generation;

import java.util.*;
import java.util.function.Predicate;

/**
 * Owner-thread queue. Pending, active and draining work share one bound and coordinate deduplication; only active
 * work holds one of the concurrency slots.
 */
public final class GenerationQueue<K> {
    private final int capacity, concurrency, drainLimit;
    private final LinkedHashSet<K> pending = new LinkedHashSet<>();
    private final Set<K> active = new HashSet<>(), draining = new HashSet<>();
    private boolean paused;

    public GenerationQueue(int capacity, int concurrency) { this(capacity, concurrency, 0); }
    public GenerationQueue(int capacity, int concurrency, int drainLimit) {
        if (concurrency < 1 || capacity < concurrency || drainLimit < 0) throw new IllegalArgumentException("Invalid queue bounds");
        this.capacity = capacity; this.concurrency = concurrency; this.drainLimit = drainLimit;
    }

    /** Admission is all-or-nothing, so a rejected area never leaves a partially queued job. */
    public boolean offer(Collection<K> keys) {
        var additions = new LinkedHashSet<K>();
        for (K key : keys) if (!contains(Objects.requireNonNull(key))) additions.add(key);
        if ((long) pending.size() + active.size() + draining.size() + additions.size() > capacity) return false;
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
    /**
     * Active work that no longer needs a generation slot (its chunk is serialized; only the region write and the
     * encode remain) keeps its key and capacity until finish, but frees its concurrency slot. False when the drain
     * bound is full or the key is not active; the work then keeps its slot.
     */
    public boolean drain(K key) {
        if (draining.size() >= drainLimit || !active.remove(key)) return false;
        draining.add(key); return true;
    }
    public void finish(K key) { active.remove(key); draining.remove(key); }
    public void remove(K key) { pending.remove(key); active.remove(key); draining.remove(key); }
    public boolean contains(K key) { return pending.contains(key) || active.contains(key) || draining.contains(key); }
    public Set<K> cancel() {
        var result = new HashSet<>(active); result.addAll(pending); result.addAll(draining);
        pending.clear(); active.clear(); draining.clear(); return Set.copyOf(result);
    }
    public void pause(boolean value) { paused = value; }
    public boolean paused() { return paused; }
    public int pending() { return pending.size(); }
    public int active() { return active.size(); }
    public int draining() { return draining.size(); }
}
