package dev.farfield.lod.selection;

/** Shared client-thread allowance. An indivisible slow job consumes future ticks' allowance too. */
public final class TickWorkBudget {
    private final long nanosPerTick;
    private long remaining;

    public TickWorkBudget(long nanosPerTick) {
        if (nanosPerTick <= 0) throw new IllegalArgumentException("Positive work budget required");
        this.nanosPerTick = nanosPerTick;
    }

    /** Unused idle time never accumulates into a burst when new chunks arrive. */
    public void nextTick() { remaining = Math.min(nanosPerTick, remaining + nanosPerTick); }
    public boolean canStart() { return remaining > 0; }
    public long remainingNanos() { return Math.max(0, remaining); }
    public long debtNanos() { return Math.max(0, -remaining); }
    public void charge(long elapsedNanos) {
        if (elapsedNanos < 0) throw new IllegalArgumentException("Negative elapsed work");
        remaining -= elapsedNanos;
    }
    public void reset() { remaining = 0; }
}
