package dev.farfield.server.generation;

import java.util.*;

/**
 * Owner-thread residency list for chunks that keep a loading ticket after their snapshot. Entries expire after a fixed
 * number of ticks; beyond the size bound the oldest leave early. Re-adding a key refreshes it.
 */
final class LingerSet<K> {
    private final int ticks, limit;
    private final LinkedHashMap<K, Long> expiry = new LinkedHashMap<>();

    LingerSet(int ticks, int limit) {
        if (ticks < 0 || limit < 1) throw new IllegalArgumentException("Invalid linger bounds");
        this.ticks = ticks; this.limit = limit;
    }

    boolean enabled() { return ticks > 0; }

    /** Keys whose ticket must be dropped now: the oldest ones beyond the size bound. */
    List<K> add(K key, long now) {
        expiry.remove(key);
        expiry.put(Objects.requireNonNull(key), now + ticks);
        List<K> evicted = List.of();
        for (var it = expiry.entrySet().iterator(); expiry.size() > limit && it.hasNext();) {
            if (evicted.isEmpty()) evicted = new ArrayList<>();
            evicted.add(it.next().getKey()); it.remove();
        }
        return evicted;
    }

    /** Keys whose linger time has passed, oldest first. A constant duration keeps insertion order equal to expiry order. */
    List<K> expire(long now) {
        List<K> expired = List.of();
        for (var it = expiry.entrySet().iterator(); it.hasNext();) {
            var entry = it.next();
            if (entry.getValue() > now) break;
            if (expired.isEmpty()) expired = new ArrayList<>();
            expired.add(entry.getKey()); it.remove();
        }
        return expired;
    }

    List<K> clear() { var all = List.copyOf(expiry.keySet()); expiry.clear(); return all; }
    int size() { return expiry.size(); }
}
