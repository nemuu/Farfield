package dev.farfield.lod.selection;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.function.LongPredicate;

/** Prioritizes the current travel corridor without increasing the per-tick capture budget. */
public final class CaptureScheduler {
    private static final Comparator<Candidate> BEST_FIRST = Comparator.comparingInt(Candidate::group)
            .thenComparingDouble(Candidate::distanceSquared)
            .thenComparingLong(Candidate::capturedAt)
            .thenComparingLong(Candidate::key);

    private CaptureScheduler() {}

    /**
     * Keys contain x in the low 32 bits and z in the high 32 bits. With
     * preferRefresh=false, previously uncaptured keys take priority; periodically
     * setting it true reserves a scheduling turn for refreshes. Within each group,
     * proximity wins, then the oldest capture time, then signed key order.
     * Inputs are not modified, and at most limit candidates are retained.
     */
    public static List<Long> select(Collection<Long> pending, LongPredicate eligible,
                                    Map<Long, Long> captureTimes, int cameraChunkX, int cameraChunkZ,
                                    int limit, boolean preferRefresh) {
        Objects.requireNonNull(pending, "pending");
        Objects.requireNonNull(eligible, "eligible");
        Objects.requireNonNull(captureTimes, "captureTimes");
        if (limit < 1 || limit > 4) {
            throw new IllegalArgumentException("Capture limit must be between 1 and 4");
        }
        var best = new PriorityQueue<Candidate>(limit, BEST_FIRST.reversed());
        var retainedKeys = new HashSet<Long>(limit);
        for (long key : pending) {
            if (retainedKeys.contains(key) || !eligible.test(key)) continue;
            Long capturedAt = captureTimes.get(key);
            boolean refresh = capturedAt != null;
            int group = refresh == preferRefresh ? 0 : 1;
            long dx = (long) (int) key - cameraChunkX;
            long dz = (long) (int) (key >>> 32) - cameraChunkZ;
            // Double multiplication avoids overflow for the full signed-int coordinate range.
            double distanceSquared = (double) dx * dx + (double) dz * dz;
            var candidate = new Candidate(key, group, distanceSquared, refresh ? capturedAt : Long.MIN_VALUE);
            if (best.size() < limit) {
                best.add(candidate);
                retainedKeys.add(key);
            } else if (BEST_FIRST.compare(candidate, best.peek()) < 0) {
                retainedKeys.remove(best.remove().key());
                best.add(candidate);
                retainedKeys.add(key);
            }
        }
        return best.stream().sorted(BEST_FIRST).map(Candidate::key).toList();
    }

    private record Candidate(long key, int group, double distanceSquared, long capturedAt) {}
}
