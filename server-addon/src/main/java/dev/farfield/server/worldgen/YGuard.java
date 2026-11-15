package dev.farfield.server.worldgen;

import java.util.function.IntSupplier;

/**
 * Where a material rule may return a block: an inclusive y range, optionally only at or above the column's preliminary
 * surface. Conservative by construction: outside it the rule provably returns null, so skipping it there changes nothing.
 */
record YGuard(int min, int max, boolean aboveSurface) {
    static final YGuard ANY = new YGuard(Integer.MIN_VALUE, Integer.MAX_VALUE, false);
    static final YGuard NEVER = new YGuard(Integer.MAX_VALUE, Integer.MIN_VALUE, false);

    static YGuard atLeast(int y) { return new YGuard(y, Integer.MAX_VALUE, false); }
    static YGuard atMost(int y) { return new YGuard(Integer.MIN_VALUE, y, false); }
    static YGuard between(int min, int max) { return new YGuard(min, max, false); }
    static YGuard surface() { return new YGuard(Integer.MIN_VALUE, Integer.MAX_VALUE, true); }

    boolean empty() { return min > max; }
    boolean unbounded() { return min == Integer.MIN_VALUE && max == Integer.MAX_VALUE && !aboveSurface; }

    /** Both must hold: a condition guards its rule. */
    YGuard and(YGuard other) {
        var result = new YGuard(Math.max(min, other.min), Math.min(max, other.max), aboveSurface || other.aboveSurface);
        return result.empty() ? NEVER : result;
    }

    /** Either may apply: a sequence applies wherever one of its rules may. */
    YGuard or(YGuard other) {
        if (empty()) return other;
        if (other.empty()) return this;
        return new YGuard(Math.min(min, other.min), Math.max(max, other.max), aboveSurface && other.aboveSurface);
    }

    boolean admits(int y, IntSupplier minSurfaceLevel) {
        return y >= min && y <= max && (!aboveSurface || y >= minSurfaceLevel.getAsInt());
    }
}
