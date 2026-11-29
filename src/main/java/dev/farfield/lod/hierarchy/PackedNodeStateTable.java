package dev.farfield.lod.hierarchy;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.function.LongPredicate;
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
    public static final int BIT_EMPTY_RESIDENT = 1 << 10;

    public static final int RESIDENT_MASK = BIT_RESIDENT | BIT_EMPTY_RESIDENT;
    public static final int PRESENT_MASK = BIT_RESIDENT | BIT_EMPTY_RESIDENT | BIT_GPU_ONLY;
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
            return setOverflowBit(key, bit);
        }
        return setPackedBit(packed, bit);
    }

    private boolean setOverflowBit(LodNodeKey key, int bit) {
        int prev = overflowFlags.getInt(key);
        if ((prev & bit) != 0) return false;
        overflowFlags.put(key, prev | bit);
        return true;
    }

    public boolean setBitPacked(long packed, int bit) {
        return setPackedBit(packed, bit);
    }

    public boolean clearBitPacked(long packed, int bit) {
        return clearPackedBit(packed, bit);
    }

    private boolean setPackedBit(long packed, int bit) {
        int prev = packedFlags.get(packed);
        if ((prev & bit) != 0) return false;
        packedFlags.put(packed, prev | bit);
        return true;
    }

    public boolean clearBit(LodNodeKey key, int bit) {
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) {
            return clearOverflowBit(key, bit);
        }
        return clearPackedBit(packed, bit);
    }

    private boolean clearOverflowBit(LodNodeKey key, int bit) {
        int prev = overflowFlags.getInt(key);
        if ((prev & bit) == 0) return false;
        int next = prev & ~bit;
        if (next == 0) overflowFlags.removeInt(key);
        else overflowFlags.put(key, next);
        return true;
    }

    private boolean clearPackedBit(long packed, int bit) {
        int prev = packedFlags.get(packed);
        if ((prev & bit) == 0) return false;
        int next = prev & ~bit;
        if (next == 0) packedFlags.remove(packed);
        else packedFlags.put(packed, next);
        return true;
    }

    public boolean hasPacked(long packed, int mask) {
        return (packedFlags.get(packed) & mask) != 0;
    }

    public int flagsPacked(long packed) {
        return packedFlags.get(packed);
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

    /** Allocation-free packed removal on a set created via {@link #flaggedSet(int, int)}. */
    public static boolean removePackedIf(Set<LodNodeKey> set, LongPredicate packedFilter, Predicate<LodNodeKey> overflowFilter) {
        if (set instanceof FlaggedKeySet flagged) {
            return flagged.removeIfPacked(packedFilter, overflowFilter);
        }
        return set.removeIf(overflowFilter);
    }

    /** Adds a packed key already verified absent from {@code set} via {@link #flagsPacked(long)}. */
    public static boolean addPackedKnownAbsent(Set<LodNodeKey> set, long packed, int prevFlags) {
        if (set instanceof FlaggedKeySet flagged) {
            flagged.table().packedFlags.put(packed, prevFlags | flagged.bit);
            flagged.packedBacking.add(packed);
            return true;
        }
        return set.add(LodNodeKey.unpack(packed));
    }

    /** Snapshot of packed keys held in a {@link #flaggedSet(int, int)}, or empty if none. */
    public static long[] snapshotPacked(Set<LodNodeKey> set) {
        if (set instanceof FlaggedKeySet flagged) {
            return flagged.packedBacking.isEmpty() ? new long[0] : flagged.packedBacking.toLongArray();
        }
        return new long[0];
    }

    /** Removes one packed key from a {@link #flaggedSet(int, int)} if present. */
    public static boolean removePacked(Set<LodNodeKey> set, long packed) {
        if (set instanceof FlaggedKeySet flagged) {
            return flagged.removePackedKey(packed);
        }
        return set.remove(LodNodeKey.unpack(packed));
    }

    /** Removes only unpacked/overflow entries matching {@code filter}. */
    public static boolean removeOverflowIf(Set<LodNodeKey> set, Predicate<LodNodeKey> filter) {
        if (set instanceof FlaggedKeySet flagged) {
            return flagged.removeOverflowIf(filter);
        }
        return set.removeIf(filter);
    }

    public final class FlaggedKeySet extends AbstractSet<LodNodeKey> {
        private final int bit;
        private final LongOpenHashSet packedBacking;
        private ObjectOpenHashSet<LodNodeKey> overflowBacking;

        FlaggedKeySet(int bit, int expectedSize) {
            this.bit = bit;
            this.packedBacking = new LongOpenHashSet(Math.max(16, expectedSize));
        }

        @Override
        public int size() {
            return packedBacking.size() + (overflowBacking == null ? 0 : overflowBacking.size());
        }

        @Override
        public boolean isEmpty() {
            return packedBacking.isEmpty() && (overflowBacking == null || overflowBacking.isEmpty());
        }

        @Override
        public boolean contains(Object o) {
            return o instanceof LodNodeKey key && has(key, bit);
        }

        @Override
        public boolean add(LodNodeKey key) {
            Objects.requireNonNull(key);
            long packed = key.packed();
            if (packed == LodNodeKey.UNPACKED) {
                if (!setOverflowBit(key, bit)) return false;
                if (overflowBacking == null) overflowBacking = new ObjectOpenHashSet<>(4);
                overflowBacking.add(key);
                return true;
            }
            if (!setPackedBit(packed, bit)) return false;
            packedBacking.add(packed);
            return true;
        }

        @Override
        public boolean remove(Object o) {
            if (!(o instanceof LodNodeKey key)) return false;
            long packed = key.packed();
            if (packed == LodNodeKey.UNPACKED) {
                if (!clearOverflowBit(key, bit)) return false;
                if (overflowBacking != null) overflowBacking.remove(key);
                return true;
            }
            if (!clearPackedBit(packed, bit)) return false;
            packedBacking.remove(packed);
            return true;
        }

        @Override
        public void clear() {
            if (!packedBacking.isEmpty()) {
                for (LongIterator it = packedBacking.iterator(); it.hasNext(); ) clearPackedBit(it.nextLong(), bit);
                packedBacking.clear();
            }
            if (overflowBacking != null && !overflowBacking.isEmpty()) {
                for (var key : overflowBacking) clearOverflowBit(key, bit);
                overflowBacking.clear();
            }
        }

        private PackedNodeStateTable table() {
            return PackedNodeStateTable.this;
        }

        @Override
        public boolean retainAll(Collection<?> c) {
            Objects.requireNonNull(c);
            if (isEmpty()) return false;
            boolean changed = false;
            if (c instanceof FlaggedKeySet other && other.table() == PackedNodeStateTable.this) {
                int keepBit = other.bit;
                if (!packedBacking.isEmpty()) {
                    for (LongIterator it = packedBacking.iterator(); it.hasNext(); ) {
                        long pk = it.nextLong();
                        if (!hasPacked(pk, keepBit)) {
                            clearPackedBit(pk, bit);
                            it.remove();
                            changed = true;
                        }
                    }
                }
                if (overflowBacking != null && !overflowBacking.isEmpty()) {
                    for (var it = overflowBacking.iterator(); it.hasNext(); ) {
                        var key = it.next();
                        if (!has(key, keepBit)) {
                            clearOverflowBit(key, bit);
                            it.remove();
                            changed = true;
                        }
                    }
                }
                return changed;
            }
            if (!packedBacking.isEmpty()) {
                for (LongIterator it = packedBacking.iterator(); it.hasNext(); ) {
                    long pk = it.nextLong();
                    if (!c.contains(LodNodeKey.unpack(pk))) {
                        clearPackedBit(pk, bit);
                        it.remove();
                        changed = true;
                    }
                }
            }
            if (overflowBacking != null && !overflowBacking.isEmpty()) {
                for (var it = overflowBacking.iterator(); it.hasNext(); ) {
                    var key = it.next();
                    if (!c.contains(key)) {
                        clearOverflowBit(key, bit);
                        it.remove();
                        changed = true;
                    }
                }
            }
            return changed;
        }

        boolean removeIfPacked(LongPredicate packedFilter, Predicate<? super LodNodeKey> overflowFilter) {
            Objects.requireNonNull(packedFilter);
            Objects.requireNonNull(overflowFilter);
            if (isEmpty()) return false;
            boolean changed = false;
            if (!packedBacking.isEmpty()) {
                for (LongIterator it = packedBacking.iterator(); it.hasNext(); ) {
                    long pk = it.nextLong();
                    if (packedFilter.test(pk)) {
                        clearPackedBit(pk, bit);
                        it.remove();
                        changed = true;
                    }
                }
            }
            if (overflowBacking != null && !overflowBacking.isEmpty()) {
                for (var it = overflowBacking.iterator(); it.hasNext(); ) {
                    var key = it.next();
                    if (overflowFilter.test(key)) {
                        clearOverflowBit(key, bit);
                        it.remove();
                        changed = true;
                    }
                }
            }
            return changed;
        }

        boolean removePackedKey(long pk) {
            if (!clearPackedBit(pk, bit)) return false;
            packedBacking.remove(pk);
            return true;
        }

        boolean removeOverflowIf(Predicate<? super LodNodeKey> filter) {
            if (overflowBacking == null || overflowBacking.isEmpty()) return false;
            boolean changed = false;
            for (var it = overflowBacking.iterator(); it.hasNext(); ) {
                var key = it.next();
                if (filter.test(key)) {
                    clearOverflowBit(key, bit);
                    it.remove();
                    changed = true;
                }
            }
            return changed;
        }

        @Override
        public boolean removeIf(Predicate<? super LodNodeKey> filter) {
            Objects.requireNonNull(filter);
            return removeIfPacked(pk -> filter.test(LodNodeKey.unpack(pk)), filter);
        }

        public void forEachPacked(LongConsumer packedAction, Consumer<LodNodeKey> overflowAction) {
            Objects.requireNonNull(packedAction);
            if (!packedBacking.isEmpty()) {
                for (LongIterator it = packedBacking.iterator(); it.hasNext(); ) {
                    packedAction.accept(it.nextLong());
                }
            }
            if (overflowBacking != null && !overflowBacking.isEmpty() && overflowAction != null) {
                overflowBacking.forEach(overflowAction);
            }
        }

        @Override
        public Iterator<LodNodeKey> iterator() {
            LongIterator packedIt = packedBacking.iterator();
            Iterator<LodNodeKey> overflowIt =
                    overflowBacking == null || overflowBacking.isEmpty() ? null : overflowBacking.iterator();
            return new Iterator<>() {
                private boolean hasLast;
                private boolean lastWasPacked;
                private long lastPacked;
                private LodNodeKey lastOverflow;

                @Override
                public boolean hasNext() {
                    return packedIt.hasNext() || (overflowIt != null && overflowIt.hasNext());
                }

                @Override
                public LodNodeKey next() {
                    if (packedIt.hasNext()) {
                        lastPacked = packedIt.nextLong();
                        lastOverflow = null;
                        lastWasPacked = true;
                        hasLast = true;
                        return LodNodeKey.unpack(lastPacked);
                    }
                    if (overflowIt != null && overflowIt.hasNext()) {
                        lastOverflow = overflowIt.next();
                        lastWasPacked = false;
                        hasLast = true;
                        return lastOverflow;
                    }
                    throw new NoSuchElementException();
                }

                @Override
                public void remove() {
                    if (!hasLast) throw new IllegalStateException();
                    hasLast = false;
                    if (lastWasPacked) {
                        packedIt.remove();
                        clearPackedBit(lastPacked, bit);
                    } else {
                        overflowIt.remove();
                        clearOverflowBit(lastOverflow, bit);
                    }
                }
            };
        }
    }
}
