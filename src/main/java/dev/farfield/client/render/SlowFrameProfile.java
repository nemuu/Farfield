package dev.farfield.client.render;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Phase marks of one prepare; only frames over a threshold add their phase times to the totals and maxima, so a
 * flight shows where its long frames went without per-frame logging. Render thread only.
 */
final class SlowFrameProfile {
    static final String[] PHASES = {"adoptScene", "planRefinements", "retire", "queueUploads", "uploads", "layout", "template", "payload", "visibility"};
    private final long thresholdNanos;
    private final long[] marks = new long[PHASES.length + 1], totals = new long[PHASES.length], maxima = new long[PHASES.length],
            allTotals = new long[PHASES.length];
    private int phase;
    private long frames, slowFrames;

    SlowFrameProfile(long thresholdNanos) { this.thresholdNanos = thresholdNanos; }
    /** Diagnostic probes reset at the start of a measured window. */
    void reset() { java.util.Arrays.fill(totals, 0); java.util.Arrays.fill(maxima, 0); java.util.Arrays.fill(allTotals, 0); frames = slowFrames = 0; }
    void begin() { phase = 0; marks[0] = System.nanoTime(); }
    /** Ends phase {@code index}; skipped phases count as zero. */
    void mark(int index) {
        long now = System.nanoTime();
        while (phase < index) marks[++phase] = marks[phase - 1];
        if (phase == index) marks[++phase] = now;
    }
    void end() {
        mark(PHASES.length - 1); frames++;
        // Every frame's phases, for render-thread CPU per frame while moving (most of those frames are not slow).
        for (int i = 0; i < PHASES.length; i++) allTotals[i] += marks[i + 1] - marks[i];
        if (marks[PHASES.length] - marks[0] < thresholdNanos) return;
        slowFrames++;
        for (int i = 0; i < PHASES.length; i++) { long d = marks[i + 1] - marks[i]; totals[i] += d; maxima[i] = Math.max(maxima[i], d); }
    }
    Map<String, Object> snapshot() {
        var result = new LinkedHashMap<String, Object>();
        result.put("frames", frames); result.put("slowFrames", slowFrames); result.put("thresholdMs", thresholdNanos / 1e6);
        for (int i = 0; i < PHASES.length; i++) {
            result.put(PHASES[i] + "TotalMs", totals[i] / 1e6); result.put(PHASES[i] + "MaxMs", maxima[i] / 1e6);
            result.put(PHASES[i] + "AllMs", allTotals[i] / 1e6);
        }
        return result;
    }
}
