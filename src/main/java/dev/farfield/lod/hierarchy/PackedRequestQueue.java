package dev.farfield.lod.hierarchy;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.*;
import java.util.function.Predicate;

/**
 * Intrusive primitive-indexed dual-FIFO {@link Set} of requested {@link LodNodeKey} nodes.
 * Keeps coarse ({@code level > 0}) and L0 detail queues cleanly partitioned with O(1) containment,
 * O(1) arbitrary removal, and allocation-free in-place rotation during preload scanning.
 */
public final class PackedRequestQueue extends AbstractSet<LodNodeKey> {
    public static final int DECISION_DROP = 0;
    public static final int DECISION_ROTATE = 1;

    @FunctionalInterface
    public interface DrainInspector {
        /** Returns {@link #DECISION_DROP} to dequeue/drop or {@link #DECISION_ROTATE} to rotate to tail. */
        int inspect(LodNodeKey key, int flags);
    }

    private final PackedNodeStateTable states;
    private final Long2IntOpenHashMap slots = new Long2IntOpenHashMap(256);
    private final Object2IntOpenHashMap<LodNodeKey> overflowSlots = new Object2IntOpenHashMap<>();
    private LodNodeKey[] keys = new LodNodeKey[256];
    private int[] prev = new int[256];
    private int[] next = new int[256];
    private int coarseHead = -1, coarseTail = -1, coarseCount;
    private int detailHead = -1, detailTail = -1, detailCount;
    private int allocated, freeHead = -1, modCount;

    public PackedRequestQueue(PackedNodeStateTable states) {
        this.states = Objects.requireNonNull(states);
        this.slots.defaultReturnValue(-1);
        this.overflowSlots.defaultReturnValue(-1);
    }

    @Override
    public int size() {
        return coarseCount + detailCount;
    }

    @Override
    public boolean isEmpty() {
        return coarseCount + detailCount == 0;
    }

    @Override
    public boolean contains(Object o) {
        return o instanceof LodNodeKey key && states.has(key, PackedNodeStateTable.BIT_GPU_REQUESTED);
    }

    @Override
    public boolean add(LodNodeKey key) {
        Objects.requireNonNull(key);
        if (!states.setBit(key, PackedNodeStateTable.BIT_GPU_REQUESTED)) return false;
        int id;
        if (freeHead >= 0) {
            id = freeHead;
            freeHead = next[id];
        } else {
            id = allocated++;
            if (id >= keys.length) grow();
        }
        keys[id] = key;
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) overflowSlots.put(key, id);
        else slots.put(packed, id);
        linkTail(id, key.level() > 0);
        modCount++;
        return true;
    }

    @Override
    public boolean remove(Object o) {
        if (!(o instanceof LodNodeKey key) || !states.clearBit(key, PackedNodeStateTable.BIT_GPU_REQUESTED)) return false;
        long packed = key.packed();
        int id = packed == LodNodeKey.UNPACKED ? overflowSlots.removeInt(key) : slots.remove(packed);
        if (id >= 0) {
            unlink(id, key.level() > 0);
            freeSlotOnly(id);
            modCount++;
        }
        return true;
    }

    @Override
    public void clear() {
        if (coarseCount + detailCount == 0) return;
        for (int id = coarseHead; id >= 0; id = next[id]) states.clearBit(keys[id], PackedNodeStateTable.BIT_GPU_REQUESTED);
        for (int id = detailHead; id >= 0; id = next[id]) states.clearBit(keys[id], PackedNodeStateTable.BIT_GPU_REQUESTED);
        slots.clear();
        overflowSlots.clear();
        Arrays.fill(keys, 0, allocated, null);
        coarseHead = coarseTail = detailHead = detailTail = freeHead = -1;
        coarseCount = detailCount = allocated = 0;
        modCount++;
    }

    @Override
    public boolean retainAll(Collection<?> c) {
        Objects.requireNonNull(c);
        return removeIf(key -> !c.contains(key));
    }

    @Override
    public boolean removeIf(Predicate<? super LodNodeKey> filter) {
        Objects.requireNonNull(filter);
        boolean changed = removeIfChain(coarseHead, true, filter);
        changed |= removeIfChain(detailHead, false, filter);
        return changed;
    }

    private boolean removeIfChain(int id, boolean coarse, Predicate<? super LodNodeKey> filter) {
        boolean changed = false;
        while (id >= 0) {
            int nextId = next[id];
            LodNodeKey key = keys[id];
            if (filter.test(key)) {
                states.clearBit(key, PackedNodeStateTable.BIT_GPU_REQUESTED);
                removeSlotLookup(key);
                unlink(id, coarse);
                freeSlotOnly(id);
                modCount++;
                changed = true;
            }
            id = nextId;
        }
        return changed;
    }

    /**
     * Rotates through {@code coarse} (or {@code detail}) items once in FIFO order, unlinking dropped
     * items and moving retained items to the partition tail without intermediate list allocations.
     */
    public int rotatePartition(boolean coarse, int maxScan, int deadlineAfterCount, long scanDeadlineNanos,
                               DrainInspector inspector) {
        int count = coarse ? coarseCount : detailCount;
        int limit = Math.min(count, maxScan);
        if (limit <= 0) return 0;
        int id = coarse ? coarseHead : detailHead;
        int scanned = 0;
        while (id >= 0 && scanned < limit) {
            int nextId = next[id];
            LodNodeKey key = keys[id];
            scanned++;
            if (inspector.inspect(key, states.flags(key)) == DECISION_ROTATE) {
                rotateToTail(id, coarse);
            } else {
                states.clearBit(key, PackedNodeStateTable.BIT_GPU_REQUESTED);
                removeSlotLookup(key);
                unlink(id, coarse);
                freeSlotOnly(id);
                modCount++;
            }
            id = nextId;
            if (scanned >= deadlineAfterCount && System.nanoTime() >= scanDeadlineNanos) break;
        }
        return scanned;
    }

    @Override
    public Iterator<LodNodeKey> iterator() {
        return new Iterator<>() {
            private int expectedMod = modCount;
            private boolean inCoarse = true;
            private int cursor = nextAvailableAfterCoarse(coarseHead);
            private int lastId = -1;
            private boolean lastCoarse;

            private int nextAvailableAfterCoarse(int id) {
                if (id >= 0) return id;
                inCoarse = false;
                return detailHead;
            }

            @Override
            public boolean hasNext() {
                if (modCount != expectedMod) throw new ConcurrentModificationException();
                return cursor >= 0;
            }

            @Override
            public LodNodeKey next() {
                if (modCount != expectedMod) throw new ConcurrentModificationException();
                if (cursor < 0) throw new NoSuchElementException();
                lastId = cursor;
                lastCoarse = inCoarse;
                LodNodeKey key = keys[cursor];
                int n = next[cursor];
                if (inCoarse && n < 0) {
                    inCoarse = false;
                    cursor = detailHead;
                } else {
                    cursor = n;
                }
                return key;
            }

            @Override
            public void remove() {
                if (modCount != expectedMod) throw new ConcurrentModificationException();
                if (lastId < 0) throw new IllegalStateException();
                LodNodeKey key = keys[lastId];
                states.clearBit(key, PackedNodeStateTable.BIT_GPU_REQUESTED);
                removeSlotLookup(key);
                unlink(lastId, lastCoarse);
                freeSlotOnly(lastId);
                lastId = -1;
                modCount++;
                expectedMod = modCount;
            }
        };
    }

    private void grow() {
        int nextCap = keys.length * 2;
        keys = Arrays.copyOf(keys, nextCap);
        prev = Arrays.copyOf(prev, nextCap);
        next = Arrays.copyOf(next, nextCap);
    }

    private void removeSlotLookup(LodNodeKey key) {
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) overflowSlots.removeInt(key);
        else slots.remove(packed);
    }

    private void freeSlotOnly(int id) {
        keys[id] = null;
        prev[id] = -1;
        next[id] = freeHead;
        freeHead = id;
    }

    private void linkTail(int id, boolean coarse) {
        if (coarse) {
            prev[id] = coarseTail;
            next[id] = -1;
            if (coarseTail >= 0) next[coarseTail] = id;
            else coarseHead = id;
            coarseTail = id;
            coarseCount++;
        } else {
            prev[id] = detailTail;
            next[id] = -1;
            if (detailTail >= 0) next[detailTail] = id;
            else detailHead = id;
            detailTail = id;
            detailCount++;
        }
    }

    private void unlink(int id, boolean coarse) {
        int p = prev[id];
        int n = next[id];
        if (coarse) {
            if (p >= 0) next[p] = n;
            else coarseHead = n;
            if (n >= 0) prev[n] = p;
            else coarseTail = p;
            coarseCount--;
        } else {
            if (p >= 0) next[p] = n;
            else detailHead = n;
            if (n >= 0) prev[n] = p;
            else detailTail = p;
            detailCount--;
        }
        prev[id] = -1;
        next[id] = -1;
    }

    private void rotateToTail(int id, boolean coarse) {
        if (id == (coarse ? coarseTail : detailTail)) return;
        unlink(id, coarse);
        linkTail(id, coarse);
    }
}
