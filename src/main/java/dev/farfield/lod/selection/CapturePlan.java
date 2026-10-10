package dev.farfield.lod.selection;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongPredicate;

/** Gives exploration its original budget while reserving bounded update/refresh opportunities. */
public final class CapturePlan {
    private CapturePlan() {}

    /**
     * A chunk without a capture time in this loaded session is always a first
     * capture, even if loading/lighting also marked it dirty. Such chunks do not
     * wait for the update debounce. Previously captured dirty chunks do wait.
     *
     * <p>Normally choose first captures, then ready dirty updates, then ordinary
     * refreshes, nearest first within each class. Every eighth tick reserves one
     * slot for maintenance; alternate dirty/refresh preference and fall back to
     * the other class when empty. Remaining slots still prefer first captures.
     * With continuous exploration this preserves at least seven of eight slots
     * for initial terrain while neither maintenance class can monopolize the
     * other. When no maintenance exists, all slots remain available to exploration.
     *
     * @param eligible loaded and not already queued/running; applied to every class
     * @param dirtyReady debounce condition, applied only to previously captured dirty chunks
     */
    public static List<Long> select(Collection<Long> pending, Collection<Long> dirtyKeys,
                                    LongPredicate eligible, LongPredicate dirtyReady,
                                    Map<Long, Long> captureTimes, int cameraX, int cameraZ,
                                    int limit, long tick) {
        Objects.requireNonNull(pending, "pending");
        Objects.requireNonNull(dirtyKeys, "dirtyKeys");
        Objects.requireNonNull(eligible, "eligible");
        Objects.requireNonNull(dirtyReady, "dirtyReady");
        Objects.requireNonNull(captureTimes, "captureTimes");
        if (limit < 1 || limit > 4) throw new IllegalArgumentException("Capture limit must be between 1 and 4");
        Set<Long> dirty = new HashSet<>(dirtyKeys);
        Set<Long> all = new HashSet<>(pending);
        all.addAll(dirty);
        List<Long> fresh = new ArrayList<>(), changed = new ArrayList<>(), refresh = new ArrayList<>();
        for (long key : all) {
            if (!eligible.test(key)) continue;
            if (!captureTimes.containsKey(key)) fresh.add(key);
            else if (dirty.contains(key)) {
                if (dirtyReady.test(key)) changed.add(key);
            } else refresh.add(key);
        }
        List<Long> result = new ArrayList<>(limit);
        if (Math.floorMod(tick, 8) == 0) {
            boolean preferDirty = (tick / 8 & 1L) != 0;
            append(result, preferDirty ? changed : refresh, 1, captureTimes, cameraX, cameraZ);
            append(result, preferDirty ? refresh : changed, 1, captureTimes, cameraX, cameraZ);
        }
        append(result, fresh, limit, captureTimes, cameraX, cameraZ);
        append(result, changed, limit, captureTimes, cameraX, cameraZ);
        append(result, refresh, limit, captureTimes, cameraX, cameraZ);
        return List.copyOf(result);
    }

    private static void append(List<Long> result, List<Long> candidates, int target,
                               Map<Long, Long> captureTimes, int cameraX, int cameraZ) {
        int available = target - result.size();
        if (available <= 0 || candidates.isEmpty()) return;
        result.addAll(CaptureScheduler.select(candidates, key -> !result.contains(key),
                captureTimes, cameraX, cameraZ, available, false));
    }
}
