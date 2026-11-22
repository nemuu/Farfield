package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.*;

/**
 * Primitive-backed max-heap for {@link LodNodeKey} using {@link LodNodeKey#packed()} tokens
 * (with exact fallback only for {@link LodNodeKey#UNPACKED} coordinates).
 * Avoids 262k object hash entries and object-array dereferencing during window scans and reprioritization.
 */
public final class PackedNodePriorityHeap {
    public static final long EMPTY_SLOT = -1L;
    private static final long TAG_MASK = 31L << 59;
    private static final long OVERFLOW_TAG = 30L << 59;

    private final Long2IntOpenHashMap members;
    private final Object2IntOpenHashMap<LodNodeKey> overflowMembers = new Object2IntOpenHashMap<>();
    private final List<LodNodeKey> overflowSlots = new ArrayList<>();
    private final int expected;
    private long[] tokens = new long[0];
    private int[] heap = new int[0], positions = new int[0], tiers = new int[0];
    private double[] costs = new double[0];
    private int size, allocatedIds, freeHead = -1;
    private StreamingWindow scoreWindow;
    private double bx, by, bz;
    private boolean dirty;

    public PackedNodePriorityHeap(StreamingWindow window, int expected) {
        this.scoreWindow = Objects.requireNonNull(window);
        this.bx = window.x();
        this.by = window.y();
        this.bz = window.z();
        this.expected = Math.max(0, expected);
        this.members = new Long2IntOpenHashMap(Math.max(16, expected));
        this.members.defaultReturnValue(-1);
        this.overflowMembers.defaultReturnValue(-1);
    }

    static boolean isOverflowToken(long token) {
        return (token & TAG_MASK) == OVERFLOW_TAG;
    }

    public int size() {
        return size;
    }

    public boolean contains(LodNodeKey key) {
        long packed = key.packed();
        return packed == LodNodeKey.UNPACKED ? overflowMembers.containsKey(key) : members.containsKey(packed);
    }

    public void markDirty() {
        dirty = true;
    }

    public boolean isDirty() {
        return dirty;
    }

    public void clear() {
        members.clear();
        overflowMembers.clear();
        overflowSlots.clear();
        if (expected > 0) members.trim(expected);
        else members.trim();
        tokens = new long[0];
        heap = new int[0];
        positions = new int[0];
        tiers = new int[0];
        costs = new double[0];
        size = allocatedIds = 0;
        freeHead = -1;
        dirty = false;
    }

    public LodNodeKey last() {
        if (size == 0) throw new NoSuchElementException();
        if (dirty) reorderRanked(scoreWindow);
        return keyOfSlot(heap[0]);
    }

    public boolean add(LodNodeKey key) {
        Objects.requireNonNull(key);
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) {
            if (overflowMembers.containsKey(key)) return false;
        } else if (members.containsKey(packed)) {
            return false;
        }
        int id;
        if (freeHead >= 0) {
            id = freeHead;
            freeHead = positions[id];
        } else {
            id = allocatedIds++;
            ensureCapacity(allocatedIds);
        }
        if (packed == LodNodeKey.UNPACKED) {
            int oIdx = overflowSlots.size();
            overflowSlots.add(key);
            tokens[id] = OVERFLOW_TAG | Integer.toUnsignedLong(oIdx);
            overflowMembers.put(key, id);
        } else {
            tokens[id] = packed;
            members.put(packed, id);
        }
        if (dirty) {
            heap[size] = id;
            positions[id] = size++;
            return true;
        }
        rank(id);
        heap[size] = id;
        positions[id] = size;
        up(size++);
        return true;
    }

    public boolean remove(LodNodeKey key) {
        long packed = key.packed();
        int id = packed == LodNodeKey.UNPACKED ? overflowMembers.removeInt(key) : members.remove(packed);
        return removeSlot(id);
    }

    public boolean removeToken(long token) {
        if (token == EMPTY_SLOT) return false;
        int id = isOverflowToken(token)
                ? overflowMembers.removeInt(overflowSlots.get((int) token))
                : members.remove(token);
        return removeSlot(id);
    }

    public LodNodeKey keyOfToken(long token) {
        return isOverflowToken(token) ? overflowSlots.get((int) token) : LodNodeKey.unpack(token);
    }

    private boolean removeSlot(int id) {
        if (id < 0) return false;
        int index = positions[id];
        int replacement = heap[--size];
        if (index < size) {
            heap[index] = replacement;
            positions[replacement] = index;
            if (!dirty) {
                if (index > 0 && compare(replacement, heap[(index - 1) >>> 1]) > 0) up(index);
                else down(index);
            }
        }
        tokens[id] = EMPTY_SLOT;
        positions[id] = freeHead;
        freeHead = id;
        return true;
    }

    /** Re-ranks all slots directly from {@code long[] tokens} in parallel and heapifies in O(N). */
    public void reorderRanked(StreamingWindow next) {
        this.scoreWindow = Objects.requireNonNull(next);
        this.bx = next.x();
        this.by = next.y();
        this.bz = next.z();
        WindowScan.forEach(allocatedIds, id -> {
            if (tokens[id] != EMPTY_SLOT) rank(id);
        });
        for (int i = (size >>> 1) - 1; i >= 0; i--) down(i);
        dirty = false;
    }

    /** Scans slot array sequentially without allocating/dereferencing an {@code Object[]}. */
    public long[] splitOutside(StreamingWindow target, NodeWindowBounds bounds) {
        return WindowScan.splitPacked(tokens, overflowSlots, allocatedIds, target, bounds);
    }

    public int slotLimit() {
        return allocatedIds;
    }

    /**
     * Scans slots in {@code [fromInclusive, min(toExclusive, allocatedIds))} sequentially on the caller thread,
     * expanding {@code bounds} for included keys and collecting excluded tokens into {@code outsideOut}.
     * Returns the number of outside tokens written to {@code outsideOut}.
     */
    public int collectOutsideRange(StreamingWindow target, NodeWindowBounds bounds,
                                 int fromInclusive, int toExclusive, long[] outsideOut) {
        int end = Math.min(allocatedIds, toExclusive);
        int found = 0;
        for (int id = Math.max(0, fromInclusive); id < end; id++) {
            long token = tokens[id];
            if (token == EMPTY_SLOT) continue;
            if (isOverflowToken(token)) {
                LodNodeKey key = overflowSlots.get((int) token);
                if (target.includes(key)) bounds.add(key);
                else outsideOut[found++] = token;
            } else {
                int level = LodNodeKey.unpackLevel(token);
                int x = LodNodeKey.unpackX(token);
                int y = LodNodeKey.unpackY(token);
                int z = LodNodeKey.unpackZ(token);
                if (target.includes(level, x, y, z)) bounds.add(level, x, y, z);
                else outsideOut[found++] = token;
            }
        }
        return found;
    }

    private LodNodeKey keyOfSlot(int id) {
        long token = tokens[id];
        return isOverflowToken(token) ? overflowSlots.get((int) token) : LodNodeKey.unpack(token);
    }

    private void rank(int id) {
        long token = tokens[id];
        if (isOverflowToken(token)) {
            var key = overflowSlots.get((int) token);
            tiers[id] = -key.level();
            costs[id] = key.distanceSquaredTo(bx, by, bz);
            return;
        }
        int level = LodNodeKey.unpackLevel(token);
        tiers[id] = -level;
        costs[id] = LodNodeKey.distanceSquaredTo(
                level, LodNodeKey.unpackX(token), LodNodeKey.unpackY(token), LodNodeKey.unpackZ(token), bx, by, bz);
    }

    private int compare(int a, int b) {
        int order = Integer.compare(tiers[a], tiers[b]);
        if (order != 0) return order;
        order = Double.compare(costs[a], costs[b]);
        if (order != 0) return order;
        long ta = tokens[a], tb = tokens[b];
        int ax, ay, az, bxCoord, byCoord, bzCoord;
        if (isOverflowToken(ta)) {
            var ka = overflowSlots.get((int) ta);
            ax = ka.x(); ay = ka.y(); az = ka.z();
        } else {
            ax = LodNodeKey.unpackX(ta); ay = LodNodeKey.unpackY(ta); az = LodNodeKey.unpackZ(ta);
        }
        if (isOverflowToken(tb)) {
            var kb = overflowSlots.get((int) tb);
            bxCoord = kb.x(); byCoord = kb.y(); bzCoord = kb.z();
        } else {
            bxCoord = LodNodeKey.unpackX(tb); byCoord = LodNodeKey.unpackY(tb); bzCoord = LodNodeKey.unpackZ(tb);
        }
        order = Integer.compare(ax, bxCoord);
        if (order == 0) order = Integer.compare(ay, byCoord);
        return order == 0 ? Integer.compare(az, bzCoord) : order;
    }

    private void up(int index) {
        int id = heap[index];
        while (index > 0) {
            int parent = (index - 1) >>> 1;
            int candidate = heap[parent];
            if (compare(candidate, id) >= 0) break;
            heap[index] = candidate;
            positions[candidate] = index;
            index = parent;
        }
        heap[index] = id;
        positions[id] = index;
    }

    private void down(int index) {
        int id = heap[index];
        int half = size >>> 1;
        while (index < half) {
            int child = index * 2 + 1;
            if (child + 1 < size && compare(heap[child + 1], heap[child]) > 0) child++;
            int candidate = heap[child];
            if (compare(id, candidate) >= 0) break;
            heap[index] = candidate;
            positions[candidate] = index;
            index = child;
        }
        heap[index] = id;
        positions[id] = index;
    }

    private void ensureCapacity(int required) {
        if (required <= tokens.length) return;
        int capacity = Math.max(required, Math.max(256, tokens.length * 2));
        if (expected > 0 && capacity < expected && required <= expected) capacity = Math.min(expected, Math.max(required, capacity));
        int oldLen = tokens.length;
        tokens = Arrays.copyOf(tokens, capacity);
        Arrays.fill(tokens, oldLen, capacity, EMPTY_SLOT);
        heap = Arrays.copyOf(heap, capacity);
        positions = Arrays.copyOf(positions, capacity);
        tiers = Arrays.copyOf(tiers, capacity);
        costs = Arrays.copyOf(costs, capacity);
    }
}
