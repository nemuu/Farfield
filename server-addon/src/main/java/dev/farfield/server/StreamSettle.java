package dev.farfield.server;

import java.util.*;
import java.util.function.BooleanSupplier;

/**
 * Stream new columns once their neighbours are lit. A neighbour lit after its column was sent changes that column's
 * light, so the stream sent it again: 1.36 transfers per column. A column waits at most {@code ticks} after it was
 * first found unsettled; settled columns are remembered until the order is rebuilt.
 */
final class StreamSettle {
    private final int ticks;
    private final Map<Long, Long> since = new HashMap<>();
    private final Set<Long> settled = new HashSet<>();
    private long waits, timeouts, waitedTicks;

    StreamSettle(int ticks) {
        if (ticks < 0) throw new IllegalArgumentException("Invalid settle wait");
        this.ticks = ticks;
    }

    boolean ready(long key, long tick, BooleanSupplier neighboursDone) {
        if (ticks == 0 || settled.contains(key)) return true;
        if (neighboursDone.getAsBoolean()) { settled.add(key); var first = since.remove(key); if (first != null) { waits++; waitedTicks += tick - first; } return true; }
        long first = since.computeIfAbsent(key, ignored -> tick);
        if (tick - first < ticks) return false;
        since.remove(key); settled.add(key); timeouts++; waitedTicks += tick - first;
        return true;
    }

    void reset() { since.clear(); settled.clear(); }
    int waiting() { return since.size(); }
    long waits() { return waits; }
    long timeouts() { return timeouts; }
    /** Ticks waited by columns that waited at all (settled later or timed out). */
    long waitedTicks() { return waitedTicks; }
}
