package dev.farfield.server.worldgen;

import java.util.concurrent.atomic.LongAdder;

/** Diagnostic (farfield.server.featureTiming): mean thread CPU time of ChunkGenerator.applyBiomeDecoration per chunk. */
public final class FeatureTiming {
    public static final boolean ENABLED = Boolean.getBoolean("farfield.server.featureTiming");
    private static final java.lang.management.ThreadMXBean THREADS = java.lang.management.ManagementFactory.getThreadMXBean();
    private static final LongAdder NANOS = new LongAdder(), CHUNKS = new LongAdder();
    private static final ThreadLocal<long[]> START = ThreadLocal.withInitial(() -> new long[1]);
    private FeatureTiming() {}
    public static void enter() { START.get()[0] = THREADS.getCurrentThreadCpuTime(); }
    public static void exit() { NANOS.add(THREADS.getCurrentThreadCpuTime() - START.get()[0]); CHUNKS.increment(); }
    public static long microsPerChunk() { long chunks = CHUNKS.sum(); return chunks == 0 ? 0 : NANOS.sum() / chunks / 1000; }
}
