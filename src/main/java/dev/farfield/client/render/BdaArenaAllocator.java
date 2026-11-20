package dev.farfield.client.render;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pure-Java segregated size-class allocator for fixed-slab GPU BDA geometry arenas.
 * <p>All allocations are 64-byte aligned, bucketed into power-of-four size classes up to 128 KiB, and
 * recycled through LIFO free lists strictly after their retirement GPU fence epoch completes.
 */
final class BdaArenaAllocator {
    static final int ALIGNMENT = 64;
    static final int[] SIZE_CLASSES = {512, 2048, 8192, 32768, 131072};
    static final int MIN_BLOCK = SIZE_CLASSES[0];
    static final int MAX_BLOCK = SIZE_CLASSES[SIZE_CLASSES.length - 1];

    static final class Allocation {
        final int slabIndex;
        final int offset;
        final int sizeClassIndex;
        final int sizeClassBytes;
        final int requestedBytes;
        private boolean retired;

        Allocation(int slabIndex, int offset, int sizeClassIndex, int sizeClassBytes, int requestedBytes) {
            this.slabIndex = slabIndex;
            this.offset = offset;
            this.sizeClassIndex = sizeClassIndex;
            this.sizeClassBytes = sizeClassBytes;
            this.requestedBytes = requestedBytes;
        }
    }

    private record Retired(long epoch, Allocation allocation) {}

    private static final class Slab {
        int cursor;
    }

    private final long budgetBytes;
    private final int slabBytes;
    private final List<Slab> slabs = new ArrayList<>();
    @SuppressWarnings("unchecked")
    private final ArrayDeque<Allocation>[] freeLists = new ArrayDeque[SIZE_CLASSES.length];
    private final ArrayDeque<Retired> retiredQueue = new ArrayDeque<>();
    private long liveBytes;
    private long pendingBytes;

    BdaArenaAllocator(long budgetBytes, int slabBytes) {
        if (budgetBytes < MAX_BLOCK) throw new IllegalArgumentException("Budget below max block size: " + budgetBytes);
        if (slabBytes < MAX_BLOCK || (slabBytes % MAX_BLOCK) != 0) {
            throw new IllegalArgumentException("Slab size must be a positive multiple of " + MAX_BLOCK + ": " + slabBytes);
        }
        this.budgetBytes = budgetBytes;
        this.slabBytes = slabBytes;
        for (int i = 0; i < SIZE_CLASSES.length; i++) freeLists[i] = new ArrayDeque<>();
    }

    static int classIndex(int requestedBytes) {
        if (requestedBytes <= 0 || requestedBytes > MAX_BLOCK) return -1;
        for (int i = 0; i < SIZE_CLASSES.length; i++) {
            if (requestedBytes <= SIZE_CLASSES[i]) return i;
        }
        return -1;
    }

    Allocation allocate(int requestedBytes) {
        int cls = classIndex(requestedBytes);
        if (cls < 0) return null;
        int blockBytes = SIZE_CLASSES[cls];
        if (!freeLists[cls].isEmpty()) {
            var recycled = freeLists[cls].pop();
            var fresh = new Allocation(recycled.slabIndex, recycled.offset, cls, blockBytes, requestedBytes);
            liveBytes += blockBytes;
            return fresh;
        }
        if ((long) slabs.size() * slabBytes > budgetBytes && liveBytes + pendingBytes + blockBytes > budgetBytes) {
            return null;
        }
        for (int s = 0; s < slabs.size(); s++) {
            var slab = slabs.get(s);
            int aligned = (slab.cursor + (ALIGNMENT - 1)) & ~(ALIGNMENT - 1);
            if (aligned + blockBytes <= slabBytes) {
                if (liveBytes + pendingBytes + blockBytes > budgetBytes) return null;
                slab.cursor = aligned + blockBytes;
                liveBytes += blockBytes;
                return new Allocation(s, aligned, cls, blockBytes, requestedBytes);
            }
        }
        if (((long) slabs.size() + 1L) * slabBytes > budgetBytes) return null;
        var slab = new Slab();
        slab.cursor = blockBytes;
        int slabIdx = slabs.size();
        slabs.add(slab);
        liveBytes += blockBytes;
        return new Allocation(slabIdx, 0, cls, blockBytes, requestedBytes);
    }

    void retire(Allocation allocation, long fenceEpoch) {
        if (allocation == null) return;
        if (allocation.retired) throw new IllegalStateException("Allocation already retired");
        allocation.retired = true;
        liveBytes -= allocation.sizeClassBytes;
        pendingBytes += allocation.sizeClassBytes;
        retiredQueue.add(new Retired(fenceEpoch, allocation));
    }

    int reclaimCompleted(long completedEpoch) {
        int reclaimed = 0;
        while (!retiredQueue.isEmpty() && retiredQueue.peek().epoch() <= completedEpoch) {
            var item = retiredQueue.remove();
            var alloc = item.allocation();
            pendingBytes -= alloc.sizeClassBytes;
            freeLists[alloc.sizeClassIndex].push(alloc);
            reclaimed++;
        }
        return reclaimed;
    }

    long liveBytes() { return liveBytes; }
    long pendingBytes() { return pendingBytes; }
    int allocatedSlabs() { return slabs.size(); }
    int slabBytes() { return slabBytes; }
    long budgetBytes() { return budgetBytes; }
    int freeBlocks(int sizeClassIndex) { return freeLists[sizeClassIndex].size(); }
    int totalFreeBlocks() { return Arrays.stream(freeLists).mapToInt(ArrayDeque::size).sum(); }
}
