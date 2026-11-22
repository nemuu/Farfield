package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.*;

/**
 * Bounded nearest-source hints backed by contiguous primitive {@code long[]} packed keys
 * (with an exact overflow fallback only for {@link LodNodeKey#UNPACKED} extreme coordinates).
 */
public final class SourceKeyIndex {
    private static final long TAG_MASK = 31L << 59;
    private static final long OVERFLOW_TAG = 31L << 59;
    private static final int SLICE = 1024;
    private static final int DEFERRED_SLICE = 512;
    private static final int MAX_DEFERRED_WHILE_REBUILDING = 4096;
    // Squared distances inside a window stay far below this, and the sum stays an exact integer double.
    private static final double LEVEL_SCORE = 0x1p40;

    private final LongOpenHashSet packedKeys;
    private final ObjectOpenHashSet<LodNodeKey> overflowSet = new ObjectOpenHashSet<>();
    private final List<LodNodeKey> overflowSlots = new ArrayList<>();
    private final long[] worstFirst;
    private final double[] distances;
    private int size;
    private StreamingWindow window;
    private final NodeWindowBounds bounds = new NodeWindowBounds();
    private int filterRead = -1, filterWrite, distanceCursor = -1, heapCursor = -1;
    private boolean heapValid;
    private boolean boundsValid = true;
    /** Hints added while a change is pending: in membership sets at once, in the heap when complete. */
    private final List<LodNodeKey> deferred = new ArrayList<>();

    public SourceKeyIndex(int capacity) {
        if (capacity < 1 || capacity > StreamingWindow.MAX_KNOWN_NODES) {
            throw new IllegalArgumentException("Invalid source hint capacity");
        }
        this.packedKeys = new LongOpenHashSet(capacity >= 65536 ? capacity : Math.min(capacity, 1024));
        worstFirst = new long[capacity];
        distances = new double[capacity];
    }

    private static boolean isOverflow(long token) {
        return (token & TAG_MASK) == OVERFLOW_TAG;
    }

    public int size() {
        return size + deferred.size();
    }

    public boolean isEmpty() {
        return size() == 0;
    }

    public boolean contains(LodNodeKey key) {
        long packed = key.packed();
        return packed == LodNodeKey.UNPACKED ? overflowSet.contains(key) : packedKeys.contains(packed);
    }

    public boolean containsColumn(int x, int z, int minSy, int maxSyExclusive) {
        if (isEmpty()) return false;
        for (int sy = minSy; sy < maxSyExclusive; sy++) {
            long packed = LodNodeKey.pack(0, x, sy, z);
            if (packed != LodNodeKey.UNPACKED) {
                if (packedKeys.contains(packed)) return true;
            } else if (overflowSet.contains(new LodNodeKey(0, x, sy, z))) {
                return true;
            }
        }
        return false;
    }

    public void clear() {
        packedKeys.clear();
        overflowSet.clear();
        overflowSlots.clear();
        bounds.clear();
        size = 0;
        window = null;
        filterRead = distanceCursor = heapCursor = -1;
        heapValid = false;
        boundsValid = true;
        deferred.clear();
    }

    /** Window changes retain the old hints and heapify in linear time, without a full sort or extra tree. */
    public void window(StreamingWindow next) {
        if (beginWindow(next)) continueWindow(Long.MAX_VALUE);
    }

    public boolean reordering() {
        return filterRead >= 0 || distanceCursor >= 0 || heapCursor >= 0 || !deferred.isEmpty();
    }

    /** Starts a window change that {@link #continueWindow} completes; false when the window is unchanged. */
    public boolean beginWindow(StreamingWindow next) {
        Objects.requireNonNull(next);
        if (next.equals(window)) return false;
        boolean wasFiltering = filterRead >= 0;
        if (wasFiltering) {
            // Compact any skipped filter gap in O(N) instead of finishing distance scoring and heapifying an abandoned window.
            int tail = size - filterRead;
            if (tail > 0 && filterWrite != filterRead) {
                System.arraycopy(worstFirst, filterRead, worstFirst, filterWrite, tail);
            }
            size = filterWrite + tail;
            filterRead = -1;
        }
        distanceCursor = -1;
        heapCursor = -1;
        heapValid = false;
        if (!deferred.isEmpty()) {
            deferred.removeIf(key -> {
                if (next.includes(key)) return false;
                removeKeyMembership(key);
                return true;
            });
        }
        window = next;
        if (!wasFiltering && boundsValid && bounds.allIncluded(next)) {
            filterRead = -1;
            if (size == worstFirst.length) {
                distanceCursor = 0;
                heapCursor = (size >>> 1) - 1;
            }
            return true;
        }
        bounds.clear();
        boundsValid = false;
        filterRead = filterWrite = 0;
        return true;
    }

    /** Advances a pending window change until {@code deadline} ({@link System#nanoTime}); true once complete. */
    public boolean continueWindow(long deadline) {
        while (filterRead >= 0) {
            int end = Math.min(size, filterRead + SLICE);
            for (int i = filterRead; i < end; i++) {
                long token = worstFirst[i];
                if (includesWindow(window, token)) {
                    worstFirst[filterWrite++] = token;
                    addBounds(token);
                } else {
                    removeTokenMembership(token);
                }
            }
            filterRead = end;
            if (end == size) {
                size = filterWrite;
                filterRead = -1;
                boundsValid = true;
                if (size == worstFirst.length && !heapValid) {
                    distanceCursor = 0;
                    heapCursor = (size >>> 1) - 1;
                }
            }
            if (reordering() && System.nanoTime() >= deadline) return false;
        }
        boolean didHeapBuild = distanceCursor >= 0 || heapCursor >= 0;
        while (distanceCursor >= 0) {
            int end = Math.min(size, distanceCursor + SLICE);
            for (int i = distanceCursor; i < end; i++) distances[i] = distance(worstFirst[i]);
            distanceCursor = end == size ? -1 : end;
            if (reordering() && System.nanoTime() >= deadline) return false;
        }
        while (heapCursor >= 0) {
            for (int stop = Math.max(-1, heapCursor - SLICE); heapCursor > stop; heapCursor--) down(heapCursor);
            if (heapCursor >= 0 && System.nanoTime() >= deadline) return false;
        }
        if (didHeapBuild) {
            heapValid = true;
            if (reordering() && System.nanoTime() >= deadline) return false;
        }
        while (!deferred.isEmpty()) {
            int take = Math.min(DEFERRED_SLICE, deferred.size());
            for (int i = 0; i < take; i++) {
                LodNodeKey key = deferred.remove(deferred.size() - 1);
                removeKeyMembership(key);
                insertNow(key);
            }
            if (!deferred.isEmpty() && System.nanoTime() >= deadline) return false;
        }
        return true;
    }

    public void addAll(Collection<LodNodeKey> incoming) {
        for (var key : incoming) add(key);
    }

    public boolean add(LodNodeKey key) {
        if (window == null || !window.includes(key) || contains(key)) return false;
        if (reordering()) {
            if (filterRead >= 0 || deferred.size() < MAX_DEFERRED_WHILE_REBUILDING) {
                addKeyMembership(key);
                deferred.add(key);
                return true;
            }
            distanceCursor = -1;
            heapCursor = -1;
            return insertNow(key);
        }
        return insertNow(key);
    }

    private void rebuildHeap() {
        for (int i = 0; i < size; i++) distances[i] = distance(worstFirst[i]);
        for (int i = (size >>> 1) - 1; i >= 0; i--) down(i);
        heapValid = true;
    }

    private boolean insertNow(LodNodeKey key) {
        long token = tokenForAdd(key);
        if (size < worstFirst.length && !heapValid) {
            addTokenMembership(token, key);
            addBounds(token);
            worstFirst[size++] = token;
            return true;
        }
        if (size == worstFirst.length) {
            if (!heapValid) rebuildHeap();
            double dist = distance(token);
            if (compare(token, dist, worstFirst[0], distances[0]) >= 0) return false;
            removeTokenMembership(worstFirst[0]);
            addTokenMembership(token, key);
            addBounds(token);
            worstFirst[0] = token;
            distances[0] = dist;
            down(0);
            return true;
        }
        double dist = distance(token);
        addTokenMembership(token, key);
        addBounds(token);
        int child = size++;
        while (child > 0) {
            int parent = (child - 1) >>> 1;
            if (compare(worstFirst[parent], distances[parent], token, dist) >= 0) break;
            worstFirst[child] = worstFirst[parent];
            distances[child] = distances[parent];
            child = parent;
        }
        worstFirst[child] = token;
        distances[child] = dist;
        return true;
    }

    private long tokenForAdd(LodNodeKey key) {
        long packed = key.packed();
        if (packed != LodNodeKey.UNPACKED) return packed;
        int idx = overflowSlots.size();
        overflowSlots.add(key);
        return OVERFLOW_TAG | Integer.toUnsignedLong(idx);
    }

    private void addKeyMembership(LodNodeKey key) {
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) overflowSet.add(key);
        else packedKeys.add(packed);
    }

    private void removeKeyMembership(LodNodeKey key) {
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) {
            overflowSet.remove(key);
            if (overflowSet.isEmpty()) overflowSlots.clear();
        } else {
            packedKeys.remove(packed);
        }
    }

    private void addTokenMembership(long token, LodNodeKey key) {
        if (isOverflow(token)) overflowSet.add(key);
        else packedKeys.add(token);
    }

    private void removeTokenMembership(long token) {
        if (isOverflow(token)) {
            overflowSet.remove(overflowSlots.get((int) token));
            if (overflowSet.isEmpty()) overflowSlots.clear();
        } else {
            packedKeys.remove(token);
        }
    }

    private boolean includesWindow(StreamingWindow w, long token) {
        if (isOverflow(token)) return w.includes(overflowSlots.get((int) token));
        return w.includes(LodNodeKey.unpackLevel(token), LodNodeKey.unpackX(token),
                LodNodeKey.unpackY(token), LodNodeKey.unpackZ(token));
    }

    private void addBounds(long token) {
        if (isOverflow(token)) bounds.add(overflowSlots.get((int) token));
        else bounds.add(LodNodeKey.unpackLevel(token), LodNodeKey.unpackX(token),
                LodNodeKey.unpackY(token), LodNodeKey.unpackZ(token));
    }

    private void down(int parent) {
        long token = worstFirst[parent];
        double distance = distances[parent];
        int half = size >>> 1;
        while (parent < half) {
            int child = parent * 2 + 1;
            if (child + 1 < size && compare(worstFirst[child + 1], distances[child + 1], worstFirst[child], distances[child]) > 0) {
                child++;
            }
            if (compare(token, distance, worstFirst[child], distances[child]) >= 0) break;
            worstFirst[parent] = worstFirst[child];
            distances[parent] = distances[child];
            parent = child;
        }
        worstFirst[parent] = token;
        distances[parent] = distance;
    }

    private double distance(long token) {
        if (isOverflow(token)) {
            var key = overflowSlots.get((int) token);
            return (LodNodeKey.MAX_LEVEL - key.level()) * LEVEL_SCORE
                    + key.distanceSquaredTo(window.x(), window.y(), window.z());
        }
        int level = LodNodeKey.unpackLevel(token);
        return (LodNodeKey.MAX_LEVEL - level) * LEVEL_SCORE + LodNodeKey.distanceSquaredTo(
                level, LodNodeKey.unpackX(token), LodNodeKey.unpackY(token), LodNodeKey.unpackZ(token),
                window.x(), window.y(), window.z());
    }

    private int compare(long a, double ad, long b, double bd) {
        int order = Double.compare(ad, bd);
        if (order != 0) return order;
        int ax, ay, az, bx, by, bz;
        if (isOverflow(a)) {
            var ka = overflowSlots.get((int) a);
            ax = ka.x(); ay = ka.y(); az = ka.z();
        } else {
            ax = LodNodeKey.unpackX(a); ay = LodNodeKey.unpackY(a); az = LodNodeKey.unpackZ(a);
        }
        if (isOverflow(b)) {
            var kb = overflowSlots.get((int) b);
            bx = kb.x(); by = kb.y(); bz = kb.z();
        } else {
            bx = LodNodeKey.unpackX(b); by = LodNodeKey.unpackY(b); bz = LodNodeKey.unpackZ(b);
        }
        order = Integer.compare(ax, bx);
        if (order == 0) order = Integer.compare(ay, by);
        return order == 0 ? Integer.compare(az, bz) : order;
    }
}
