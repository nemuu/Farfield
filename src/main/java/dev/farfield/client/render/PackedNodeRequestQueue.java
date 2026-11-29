package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Primitive FIFO deduplicated request queue for packed GPU visibility feedback.
 * Defers LodNodeKey allocation until items are actually drained.
 */
final class PackedNodeRequestQueue {
    private final int capacity;
    private final LongLinkedOpenHashSet high;
    private final LongLinkedOpenHashSet pending;
    private ObjectLinkedOpenHashSet<LodNodeKey> overflowHigh;
    private ObjectLinkedOpenHashSet<LodNodeKey> overflowPending;

    PackedNodeRequestQueue(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("Empty request capacity");
        this.capacity = capacity;
        this.high = new LongLinkedOpenHashSet(Math.max(16, Math.min(capacity, 1024)), 0.75f);
        this.pending = new LongLinkedOpenHashSet(Math.max(16, Math.min(capacity, 2048)), 0.75f);
    }

    boolean isHighFull() {
        return high.size() + (overflowHigh == null ? 0 : overflowHigh.size()) >= capacity;
    }

    boolean isPendingFull() {
        return pending.size() + (overflowPending == null ? 0 : overflowPending.size()) >= capacity;
    }

    boolean isFull() {
        return isHighFull() && isPendingFull();
    }

    boolean addPacked(long pk) {
        if (pk == LodNodeKey.UNPACKED) return false;
        if (LodNodeKey.unpackLevel(pk) > 0) {
            int highSize = high.size() + (overflowHigh == null ? 0 : overflowHigh.size());
            return highSize < capacity && high.add(pk);
        }
        int pendingSize = pending.size() + (overflowPending == null ? 0 : overflowPending.size());
        return pendingSize < capacity && pending.add(pk);
    }

    boolean add(LodNodeKey key) {
        Objects.requireNonNull(key);
        long pk = key.packed();
        if (pk != LodNodeKey.UNPACKED) return addPacked(pk);
        if (key.level() > 0) {
            int highSize = high.size() + (overflowHigh == null ? 0 : overflowHigh.size());
            if (highSize >= capacity) return false;
            if (overflowHigh == null) overflowHigh = new ObjectLinkedOpenHashSet<>(4, 0.75f);
            return overflowHigh.add(key);
        }
        int pendingSize = pending.size() + (overflowPending == null ? 0 : overflowPending.size());
        if (pendingSize >= capacity) return false;
        if (overflowPending == null) overflowPending = new ObjectLinkedOpenHashSet<>(4, 0.75f);
        return overflowPending.add(key);
    }

    int size() {
        return high.size() + pending.size()
                + (overflowHigh == null ? 0 : overflowHigh.size())
                + (overflowPending == null ? 0 : overflowPending.size());
    }

    void clear() {
        high.clear();
        pending.clear();
        if (overflowHigh != null) overflowHigh.clear();
        if (overflowPending != null) overflowPending.clear();
    }

    /** Drains up to {@code highMaximum} coarse entries followed by up to {@code normalMaximum} leaf entries. */
    List<LodNodeKey> drainWithPriority(int normalMaximum, int highMaximum) {
        if (normalMaximum < 0 || highMaximum < 0) throw new IllegalArgumentException("Negative request budget");
        int highAvail = highMaximum > 0 ? high.size() + (overflowHigh == null ? 0 : overflowHigh.size()) : 0;
        int normalAvail = normalMaximum > 0 ? pending.size() + (overflowPending == null ? 0 : overflowPending.size()) : 0;
        int highTake = Math.min(highAvail, highMaximum);
        int normalTake = Math.min(normalAvail, normalMaximum);
        int totalTake = highTake + normalTake;
        if (totalTake == 0) return List.of();
        var out = new ArrayList<LodNodeKey>(totalTake);
        int takenHigh = 0;
        while (takenHigh < highTake && !high.isEmpty()) {
            out.add(LodNodeKey.unpack(high.removeFirstLong()));
            takenHigh++;
        }
        while (takenHigh < highTake && overflowHigh != null && !overflowHigh.isEmpty()) {
            out.add(overflowHigh.removeFirst());
            takenHigh++;
        }
        int takenNormal = 0;
        while (takenNormal < normalTake && !pending.isEmpty()) {
            out.add(LodNodeKey.unpack(pending.removeFirstLong()));
            takenNormal++;
        }
        while (takenNormal < normalTake && overflowPending != null && !overflowPending.isEmpty()) {
            out.add(overflowPending.removeFirst());
            takenNormal++;
        }
        return out.isEmpty() ? List.of() : Collections.unmodifiableList(out);
    }

    /** Drains packed keys directly to a primitive consumer without allocating LodNodeKeys for non-resident entries. */
    int drainWithPriorityPacked(int normalMaximum, int highMaximum,
                                java.util.function.LongConsumer packedConsumer,
                                java.util.function.Consumer<LodNodeKey> overflowConsumer) {
        if (normalMaximum < 0 || highMaximum < 0) throw new IllegalArgumentException("Negative request budget");
        int highAvail = highMaximum > 0 ? high.size() + (overflowHigh == null ? 0 : overflowHigh.size()) : 0;
        int normalAvail = normalMaximum > 0 ? pending.size() + (overflowPending == null ? 0 : overflowPending.size()) : 0;
        int highTake = Math.min(highAvail, highMaximum);
        int normalTake = Math.min(normalAvail, normalMaximum);
        int totalTake = highTake + normalTake;
        if (totalTake == 0) return 0;
        int takenHigh = 0;
        while (takenHigh < highTake && !high.isEmpty()) {
            packedConsumer.accept(high.removeFirstLong());
            takenHigh++;
        }
        while (takenHigh < highTake && overflowHigh != null && !overflowHigh.isEmpty()) {
            overflowConsumer.accept(overflowHigh.removeFirst());
            takenHigh++;
        }
        int takenNormal = 0;
        while (takenNormal < normalTake && !pending.isEmpty()) {
            packedConsumer.accept(pending.removeFirstLong());
            takenNormal++;
        }
        while (takenNormal < normalTake && overflowPending != null && !overflowPending.isEmpty()) {
            overflowConsumer.accept(overflowPending.removeFirst());
            takenNormal++;
        }
        return totalTake;
    }
}
