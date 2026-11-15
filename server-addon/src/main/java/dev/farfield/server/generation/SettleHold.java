package dev.farfield.server.generation;

import java.util.function.BooleanSupplier;

/**
 * When a lit column may be snapshotted. Light from a neighbour reaches at most 15 blocks, so once a column and its
 * eight neighbours are lit its saved light no longer changes; snapshotting earlier lets each neighbour's lighting
 * invalidate the column and forces another save and encode. A waiting column keeps its ticket but gives its generation
 * slot back; it waits at most {@code ticks} ({@code requestedTicks} while a subscriber waits for it), and at most
 * {@code limit} columns wait at once.
 */
record SettleHold(int ticks, int requestedTicks, int limit) {
    SettleHold {
        if (ticks < 0 || requestedTicks < 0 || limit < 0) throw new IllegalArgumentException("Invalid settle bounds");
    }

    boolean enabled() { return ticks > 0 && limit > 0; }

    /** True: snapshot now. False: keep waiting for the neighbours' light. Manual work never waits. */
    boolean ready(boolean manual, boolean requested, boolean alreadyWaiting, int waiting, long waited, BooleanSupplier neighboursLit) {
        if (!enabled() || manual) return true;
        if (!alreadyWaiting && waiting >= limit) return true;
        if (waited >= (requested ? requestedTicks : ticks)) return true;
        return neighboursLit.getAsBoolean();
    }

    @FunctionalInterface interface Lit { boolean lit(int x, int z); }

    /** All eight neighbours of (x, z) are lit. */
    static boolean neighboursLit(int x, int z, Lit lit) {
        for (int dz = -1; dz <= 1; dz++)
            for (int dx = -1; dx <= 1; dx++)
                if ((dx != 0 || dz != 0) && !lit.lit(x + dx, z + dz)) return false;
        return true;
    }
}
