package dev.farfield.lod.hierarchy;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.*;
import java.util.function.Predicate;

/**
 * Unified Render-thread state bitmask table keyed by {@link LodNodeKey#packed()}.
 * Combines membership across residency and preload-eligibility sets into one primitive
 * probe so high-frequency candidate filtering avoids chasing multiple object hash tables.
 */
public final class PackedNodeStateTable {
    public static final int BIT_RESIDENT = 1 << 0;
    public static final int BIT_GPU_ONLY = 1 << 1;
    public static final int BIT_DISK_KNOWN = 1 << 2;
    public static final int BIT_REFRESHING = 1 << 3;
    public static final int BIT_PENDING_JOB = 1 << 4;
    public static final int BIT_FAILED = 1 << 5;
    public static final int BIT_BUDGET_DEFERRED = 1 << 6;
    public static final int BIT_AWAITING_FEEDBACK = 1 << 7;
    public static final int BIT_MISSING_DERIVED = 1 << 8;
    public static final int BIT_GPU_REQUESTED = 1 << 9;

    public static final int PRESENT_MASK = BIT_RESIDENT | BIT_GPU_ONLY;
    public static final int SAVED_DROP_MASK = BIT_PENDING_JOB | BIT_FAILED;
    public static final int INELIGIBLE_STATE_MASK = BIT_PENDING_JOB | BIT_FAILED | BIT_BUDGET_DEFERRED | BIT_AWAITING_FEEDBACK;

    private final Long2IntOpenHashMap packedFlags;
    private final Object2IntOpenHashMap<LodNodeKey> overflowFlags = new Object2IntOpenHashMap<>();

    public PackedNodeStateTable(int expectedKeys) {
        this.packedFlags = new Long2IntOpenHashMap(Math.max(16, expectedKeys));
        this.packedFlags.defaultReturnValue(0);
        this.overflowFlags.defaultReturnValue(0);
    }

    public int flags(LodNodeKey key) {
        long packed = key.packed();
        return packed == LodNodeKey.UNPACKED ? overflowFlags.getInt(key) : packedFlags.get(packed);
    }

    public boolean has(LodNodeKey key, int mask) {
        return (flags(key) & mask) != 0;
    }

    public boolean setBit(LodNodeKey key, int bit) {
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) {
            int prev = overflowFlags.getInt(key);
            if ((prev & bit) != 0) return false;
            overflowFlags.put(key, prev | bit);
            return true;
        }
        int prev = packedFlags.get(packed);
        if ((prev & bit) != 0) return false;
        packedFlags.put(packed, prev | bit);
        return true;
    }

    public boolean clearBit(LodNodeKey key, int bit) {
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) {
            int prev = overflowFlags.getInt(key);
            if ((prev & bit) == 0) return false;
            int next = prev & ~bit;
            if (next == 0) overflowFlags.removeInt(key);
            else overflowFlags.put(key, next);
            return true;
        }
        int prev = packedFlags.get(packed);
        if ((prev & bit) == 0) return false;
        int next = prev & ~bit;
        if (next == 0) packedFlags.remove(packed);
        else packedFlags.put(packed, next);
        return true;
    }

    public void set(LodNodeKey key, int bit, boolean present) {
        if (present) setBit(key, bit);
        else clearBit(key, bit);
    }

    public void clearAll() {
        packedFlags.clear();
        overflowFlags.clear();
    }

    public Set<LodNodeKey> flaggedSet(int bit, int expectedSize) {
        return new FlaggedKeySet(bit, expectedSize);
    }

    private final class FlaggedKeySet extends AbstractSet<LodNodeKey> {
        private final int bit;
        private final ObjectOpenHashSet<LodNodeKey> backing;

        FlaggedKeySet(int bit, int expectedSize) {
            this.bit = bit;
            this.backing = new ObjectOpenHashSet<>(Math.max(16, expectedSize));
        }

        @Override
        public int size() {
            return backing.size();
        }

        @Override
        public boolean isEmpty() {
            return backing.isEmpty();
        }

        @Override
        public boolean contains(Object o) {
            return o instanceof LodNodeKey key && has(key, bit);
        }

        @Override
        public boolean add(LodNodeKey key) {
            Objects.requireNonNull(key);
            if (!setBit(key, bit)) return false;
            backing.add(key);
            return true;
        }

        @Override
        public boolean remove(Object o) {
            if (!(o instanceof LodNodeKey key) || !clearBit(key, bit)) return false;
            backing.remove(key);
            return true;
        }

        @Override
        public void clear() {
            if (backing.isEmpty()) return;
            for (var key : backing) clearBit(key, bit);
            backing.clear();
        }

        private PackedNodeStateTable table() {
            return PackedNodeStateTable.this;
        }

        @Override
        public boolean retainAll(Collection<?> c) {
            Objects.requireNonNull(c);
            if (backing.isEmpty()) return false;
            boolean changed = false;
            var it = backing.iterator();
            if (c instanceof FlaggedKeySet other && other.table() == PackedNodeStateTable.this) {
                int keepBit = other.bit;
                while (it.hasNext()) {
                    var key = it.next();
                    if (!has(key, keepBit)) {
                        clearBit(key, bit);
                        it.remove();
                        changed = true;
                    }
                }
                return changed;
            }
            while (it.hasNext()) {
                var key = it.next();
                if (!c.contains(key)) {
                    clearBit(key, bit);
                    it.remove();
                    changed = true;
                }
            }
            return changed;
        }

        @Override
        public boolean removeIf(Predicate<? super LodNodeKey> filter) {
            Objects.requireNonNull(filter);
            if (backing.isEmpty()) return false;
            boolean changed = false;
            var it = backing.iterator();
            while (it.hasNext()) {
                var key = it.next();
                if (filter.test(key)) {
                    clearBit(key, bit);
                    it.remove();
                    changed = true;
                }
            }
            return changed;
        }

        @Override
        public Iterator<LodNodeKey> iterator() {
            var it = backing.iterator();
            return new Iterator<>() {
                private LodNodeKey last;

                @Override
                public boolean hasNext() {
                    return it.hasNext();
                }

                @Override
                public LodNodeKey next() {
                    last = it.next();
                    return last;
                }

                @Override
                public void remove() {
                    it.remove();
                    if (last != null) {
                        clearBit(last, bit);
                        last = null;
                    }
                }
            };
        }
    }
}
