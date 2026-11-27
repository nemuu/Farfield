package dev.farfield.client.render;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.util.TreeMap;

/**
 * Pool allocator for per-node SectionReadiness mask ranges.
 * Reserves a dedicated slice for near-ring vanilla coverage so large far-horizon underlays
 * can never starve native chunk clipping inside the player's render distance.
 */
final class ReadinessMaskAllocator {
    static final int HEADER_TEXELS = 2;
    static final int NEAR_RESERVE_TEXELS = 524_288;
    static final int DEFAULT_MAX_TEXELS = VulkanGeometryLimits.MIN_MASK_TEXELS;
    private static final int BUCKET_COUNT = 23;

    private int maxTexels = DEFAULT_MAX_TEXELS;
    private int nearReserveTexels = Math.min(NEAR_RESERVE_TEXELS, DEFAULT_MAX_TEXELS >>> 2);
    private int maskSpan = HEADER_TEXELS;
    private int allocatedTexels;

    private final TreeMap<Integer, Integer> freeMaskRanges = new TreeMap<>();
    @SuppressWarnings("unchecked")
    private final IntOpenHashSet[] freeMaskByBucket = new IntOpenHashSet[BUCKET_COUNT];
    private int freeMaskBucketMask;
    private final Int2IntOpenHashMap nodeMaskCapacity = new Int2IntOpenHashMap();
    {
        nodeMaskCapacity.defaultReturnValue(0);
    }
    private final IntOpenHashSet farMaskedNodes = new IntOpenHashSet(1024);

    private long farAllocFailures;
    private long nearAllocFailures;
    private long nearReclaims;

    void setMaxTexels(int maxTexels) {
        this.maxTexels = Math.max(65_536, maxTexels);
        this.nearReserveTexels = Math.min(NEAR_RESERVE_TEXELS, this.maxTexels >>> 2);
    }

    int maxTexels() {
        return maxTexels;
    }

    int nearReserveTexels() {
        return nearReserveTexels;
    }

    int maskSpan() {
        return maskSpan;
    }

    int allocatedTexels() {
        return allocatedTexels;
    }

    long farAllocFailures() {
        return farAllocFailures;
    }

    long nearAllocFailures() {
        return nearAllocFailures;
    }

    long nearReclaims() {
        return nearReclaims;
    }

    int capacityOf(int index) {
        return nodeMaskCapacity.get(index);
    }

    IntOpenHashSet farMaskedNodes() {
        return farMaskedNodes;
    }

    void recordNearAllocFailure() {
        nearAllocFailures++;
    }

    void recordNearReclaim() {
        nearReclaims++;
    }

    void markNearState(int index, boolean near) {
        if (near) farMaskedNodes.remove(index);
        else farMaskedNodes.add(index);
    }

    int allocate(int index, int size, boolean near) {
        if (size <= 0) return 0;
        int farLimit = maxTexels - nearReserveTexels;
        if (!near && allocatedTexels + size > farLimit) {
            farAllocFailures++;
            return 0;
        }
        int b = maskBucket(size);
        if ((freeMaskBucketMask & (1 << b)) != 0) {
            IntOpenHashSet set = freeMaskByBucket[b];
            if ((size & (size - 1)) == 0) {
                int start = set.iterator().nextInt();
                int available = freeMaskRanges.get(start);
                removeFreeMaskRange(start, available);
                if (available > size) addFreeMaskRange(start + size, available - size);
                markAllocated(index, size, near);
                return start;
            }
            for (var it = set.iterator(); it.hasNext(); ) {
                int start = it.nextInt();
                int available = freeMaskRanges.get(start);
                if (available >= size) {
                    removeFreeMaskRange(start, available);
                    if (available > size) addFreeMaskRange(start + size, available - size);
                    markAllocated(index, size, near);
                    return start;
                }
            }
        }
        int higherMask = b < BUCKET_COUNT - 1 ? (freeMaskBucketMask & (~0 << (b + 1))) : 0;
        if (higherMask != 0) {
            int hb = Integer.numberOfTrailingZeros(higherMask);
            int start = freeMaskByBucket[hb].iterator().nextInt();
            int available = freeMaskRanges.get(start);
            removeFreeMaskRange(start, available);
            if (available > size) addFreeMaskRange(start + size, available - size);
            markAllocated(index, size, near);
            return start;
        }
        int spanLimit = near ? maxTexels : farLimit;
        if (maskSpan + size > spanLimit) {
            if (!near) farAllocFailures++;
            return 0;
        }
        int start = maskSpan;
        maskSpan += size;
        markAllocated(index, size, near);
        return start;
    }

    boolean canFitNear(int size) {
        if (size <= 0) return true;
        if (maskSpan + size <= maxTexels) return true;
        int b = maskBucket(size);
        if (b < BUCKET_COUNT - 1 && (freeMaskBucketMask & (~0 << (b + 1))) != 0) return true;
        if ((freeMaskBucketMask & (1 << b)) != 0) {
            if ((size & (size - 1)) == 0) return true;
            IntOpenHashSet set = freeMaskByBucket[b];
            for (var it = set.iterator(); it.hasNext(); ) {
                int start = it.nextInt();
                if (freeMaskRanges.get(start) >= size) return true;
            }
        }
        return false;
    }

    void release(int index, int currentBase) {
        int size = nodeMaskCapacity.remove(index);
        farMaskedNodes.remove(index);
        if (size <= 0 || currentBase == 0) return;
        allocatedTexels = Math.max(0, allocatedTexels - size);
        int start = currentBase;
        var lower = freeMaskRanges.lowerEntry(start);
        if (lower != null && lower.getKey() + lower.getValue() == start) {
            int lStart = lower.getKey(), lLen = lower.getValue();
            removeFreeMaskRange(lStart, lLen);
            start = lStart;
            size += lLen;
        }
        var higher = freeMaskRanges.ceilingEntry(start);
        if (higher != null && start + size == higher.getKey()) {
            int hStart = higher.getKey(), hLen = higher.getValue();
            removeFreeMaskRange(hStart, hLen);
            size += hLen;
        }
        if (start + size == maskSpan) maskSpan = start;
        else addFreeMaskRange(start, size);
    }

    void clear() {
        freeMaskRanges.clear();
        for (int i = 0; i < freeMaskByBucket.length; i++) {
            if (freeMaskByBucket[i] != null) freeMaskByBucket[i].clear();
        }
        freeMaskBucketMask = 0;
        nodeMaskCapacity.clear();
        farMaskedNodes.clear();
        maskSpan = HEADER_TEXELS;
        allocatedTexels = 0;
        farAllocFailures = 0;
        nearAllocFailures = 0;
        nearReclaims = 0;
    }

    private void markAllocated(int index, int size, boolean near) {
        int prev = nodeMaskCapacity.put(index, size);
        allocatedTexels += size - Math.max(0, prev);
        markNearState(index, near);
    }

    private static int maskBucket(int len) {
        return Math.min(BUCKET_COUNT - 1, 31 - Integer.numberOfLeadingZeros(Math.max(1, len)));
    }

    private void addFreeMaskRange(int start, int len) {
        freeMaskRanges.put(start, len);
        int b = maskBucket(len);
        IntOpenHashSet set = freeMaskByBucket[b];
        if (set == null) {
            set = new IntOpenHashSet(8);
            freeMaskByBucket[b] = set;
        }
        set.add(start);
        freeMaskBucketMask |= (1 << b);
    }

    private void removeFreeMaskRange(int start, int len) {
        freeMaskRanges.remove(start);
        int b = maskBucket(len);
        IntOpenHashSet set = freeMaskByBucket[b];
        if (set != null && set.remove(start) && set.isEmpty()) {
            freeMaskBucketMask &= ~(1 << b);
        }
    }
}
