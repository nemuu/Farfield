package dev.farfield.server;

import java.util.*;
import java.util.function.LongPredicate;

/** Changed sent columns whose refresh waits while the player can see the real chunks (ServerStreams.HOLD_NEAR_REFRESH). */
final class HeldRefreshes {
    private final Set<Long> keys = new HashSet<>();

    void hold(long key) { keys.add(key); }
    int size() { return keys.size(); }
    void clear() { keys.clear(); }

    /**
     * After the player moved: columns no longer {@code held} leave the set; those still {@code refreshable} (sent and
     * inside the window) are returned for a refresh, the rest are dropped.
     */
    List<Long> release(LongPredicate held, LongPredicate refreshable) {
        List<Long> refresh = new ArrayList<>();
        for (var it = keys.iterator(); it.hasNext();) {
            long key = it.next();
            if (held.test(key)) continue;
            it.remove();
            if (refreshable.test(key)) refresh.add(key);
        }
        return refresh;
    }
}
