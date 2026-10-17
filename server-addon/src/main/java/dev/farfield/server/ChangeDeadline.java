package dev.farfield.server;

/** Wait briefly for a burst to settle without postponing a continuously edited column forever. */
record ChangeDeadline(long first, long due) {
    static ChangeDeadline start(long tick) { return new ChangeDeadline(tick, tick + 2); }
    ChangeDeadline changed(long tick) { return new ChangeDeadline(first, Math.min(first + 20, tick + 2)); }
}
