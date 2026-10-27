package dev.farfield.diagnostics;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** Opt-in CPU wall-time telemetry. Percentiles describe the most recent 4096 calls per stage. */
public final class PerformanceMetrics {
    public enum Stage { CAPTURE, FACTS_CAPTURE, CORE_ENCODE, CORE_WRITE, FACTS_ASSEMBLE, BAKE_PREPARE, FACTS_READ, FACTS_WRITE, REBAKE, HIERARCHY_UPDATE, MESH, GEOMETRY_ENCODE, CPU_QUEUE_WAIT, IO_QUEUE_WAIT, COMPLETION_WAIT, MESH_READY_WAIT, BUILD_TO_UPLOAD, GPU_UPLOAD, FACTS_TO_GPU_SELECTION, SELECTION, PRELOAD, DISK_LOAD, DISK_SAVE,
        REMOTE_QUEUE_WAIT, REMOTE_APPLY, REMOTE_CHECK, REMOTE_INVALIDATE, REMOTE_CALLBACK_WAIT, FACTS_INDEX, FACTS_INDEX_WAIT, FACTS_ENCODE, DERIVED_ENCODE, DATABASE_WRITE, DATABASE_WAL_SAMPLE, DATABASE_MEMTABLE_SAMPLE, DATABASE_STALL_SAMPLE, DATABASE_WRITER_WAIT_SAMPLE, LOAD_SLICE, PUBLICATION, CAPTURE_FINGERPRINT, GEOMETRY_CACHE_WRITE, FACTS_EXPAND, GEOMETRY_CACHE_DECODE, REBUILD_PRIORITY, DERIVED_PREPARE, DERIVED_COMMIT, CELL_LIGHT_SAMPLE, CELL_MATERIAL_SAMPLE }
    private static final boolean ENABLED = Boolean.getBoolean("farfield.metrics");
    private static final Timing[] TIMINGS = Arrays.stream(Stage.values()).map(ignored -> new Timing(4096)).toArray(Timing[]::new);

    private PerformanceMetrics() {}
    public static boolean enabled() { return ENABLED; }
    public static long start() { return ENABLED ? System.nanoTime() : 0; }
    public static void end(Stage stage, long startedAt) {
        if (ENABLED) TIMINGS[stage.ordinal()].record(Math.max(0, System.nanoTime() - startedAt));
    }
    public static void elapsed(Stage stage,long nanos){if(ENABLED)TIMINGS[stage.ordinal()].record(Math.max(0,nanos));}
    public static Map<String, TimingSnapshot> snapshot() {
        var result = new LinkedHashMap<String, TimingSnapshot>();
        for (var stage : Stage.values()) result.put(stage.name(), TIMINGS[stage.ordinal()].snapshot());
        return Map.copyOf(result);
    }
    public static void reset() {
        for (var timing : TIMINGS) timing.reset();
    }

    public record TimingSnapshot(long calls, long totalNanos, long maxNanos, int percentileSamples,
                                 double meanMs, double p50Ms, double p95Ms, double p99Ms) {}

    static final class Timing {
        private final long[] samples;
        private long calls, total, max;
        Timing(int capacity) {
            if (capacity < 1) throw new IllegalArgumentException("Positive sample capacity required");
            samples = new long[capacity];
        }
        synchronized void record(long elapsed) {
            if (elapsed < 0) throw new IllegalArgumentException("Negative elapsed time");
            samples[(int) (calls % samples.length)] = elapsed;
            calls++;
            total += elapsed;
            max = Math.max(max, elapsed);
        }
        synchronized TimingSnapshot snapshot() {
            int size = (int) Math.min(calls, samples.length);
            long[] sorted = Arrays.copyOf(samples, size);
            Arrays.sort(sorted);
            return new TimingSnapshot(calls, total, max, size, calls == 0 ? 0 : total / (double) calls / 1e6,
                    percentile(sorted, 0.50), percentile(sorted, 0.95), percentile(sorted, 0.99));
        }
        synchronized void reset() {
            calls = total = max = 0;
            Arrays.fill(samples, 0);
        }
        private static double percentile(long[] sorted, double fraction) {
            return sorted.length == 0 ? 0 : sorted[(int) Math.ceil(sorted.length * fraction) - 1] / 1e6;
        }
    }
}
