package dev.farfield.server.worldgen;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Diagnostic (farfield.server.worldgenBusy): how much of the wall time vanilla's per-level worldgen executor spends
 * running generation tasks. It runs ChunkGenerationTask.runUntilWait one task at a time, and with it every synchronous
 * step (structure starts and references, features, light initialisation, spawning), so near 100% it caps generation.
 */
public final class WorldgenBusy {
    public static final boolean ENABLED = Boolean.getBoolean("farfield.server.worldgenBusy");
    private static final LongAdder BUSY = new LongAdder(), TASKS = new LongAdder();
    private static final ThreadLocal<long[]> START = ThreadLocal.withInitial(() -> new long[1]);
    private static final AtomicLong LAST_WALL = new AtomicLong(), LAST_BUSY = new AtomicLong();
    private WorldgenBusy() {}

    public static void enter() { START.get()[0] = System.nanoTime(); }
    public static void exit() { BUSY.add(System.nanoTime() - START.get()[0]); TASKS.increment(); }

    /** Busy share since the previous call (all levels together), and in total. */
    public static synchronized Map<String, Object> status() {
        long now = System.nanoTime(), busy = BUSY.sum(), lastWall = LAST_WALL.getAndSet(now), lastBusy = LAST_BUSY.getAndSet(busy);
        var result = new LinkedHashMap<String, Object>();
        result.put("tasks", TASKS.sum());
        result.put("busyPercentSinceLast", lastWall == 0 ? -1 : Math.round(100.0 * (busy - lastBusy) / (now - lastWall)));
        return result;
    }
}
