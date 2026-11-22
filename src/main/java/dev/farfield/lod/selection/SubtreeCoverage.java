package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2ByteOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.*;

/** Exact full-volume proof backed by packed primitives. A missing octant never counts as covered. */
public final class SubtreeCoverage {
    private static final int MAX_INITIAL_CAPACITY = 16384;
    private final int maxLevel;
    private final boolean ownerOnlyL0;
    private final LongOpenHashSet directPacked;
    private final Long2ByteOpenHashMap masksPacked;
    private Set<LodNodeKey> overflowDirect;
    private Object2ByteOpenHashMap<LodNodeKey> overflowMasks;

    public SubtreeCoverage(int maxLevel) {
        this(maxLevel, 0, false);
    }

    /** {@code expected} hints initial capacity while avoiding multi-megabyte over-allocation on small trees. */
    public SubtreeCoverage(int maxLevel, int expected) {
        this(maxLevel, expected, false);
    }

    /** When {@code ownerOnlyL0} is true, each 32³ L0 group owner (octant 0) covers all 8 octants of its L1 parent. */
    public SubtreeCoverage(int maxLevel, int expected, boolean ownerOnlyL0) {
        if (maxLevel < 0 || maxLevel > 30) throw new IllegalArgumentException();
        this.maxLevel = maxLevel;
        this.ownerOnlyL0 = ownerOnlyL0;
        int initial = Math.clamp(expected, 16, MAX_INITIAL_CAPACITY);
        this.directPacked = new LongOpenHashSet(initial);
        this.masksPacked = new Long2ByteOpenHashMap(initial);
        this.masksPacked.defaultReturnValue((byte) 0);
    }

    public boolean ownerOnlyL0() {
        return ownerOnlyL0;
    }

    public boolean covers(LodNodeKey key) {
        long packed = key.packed();
        if (packed != LodNodeKey.UNPACKED) return coversPacked(packed);
        return (overflowDirect != null && overflowDirect.contains(key)) || descendantsCoverOverflow(key);
    }

    public boolean coversPacked(long packed) {
        return directPacked.contains(packed) || descendantsCoverPacked(packed);
    }

    public boolean descendantsCover(LodNodeKey key) {
        long packed = key.packed();
        if (packed != LodNodeKey.UNPACKED) return descendantsCoverPacked(packed);
        return descendantsCoverOverflow(key);
    }

    public boolean descendantsCoverPacked(long packed) {
        return LodNodeKey.unpackLevel(packed) > 0 && (masksPacked.get(packed) & 255) == 255;
    }

    public int childMaskPacked(long packed) {
        return LodNodeKey.unpackLevel(packed) > 0 ? (masksPacked.get(packed) & 255) : 0;
    }

    private boolean descendantsCoverOverflow(LodNodeKey key) {
        return key.level() > 0 && overflowMasks != null && (overflowMasks.getByte(key) & 255) == 255;
    }

    public int childMaskOverflow(LodNodeKey key) {
        return key.level() > 0 && overflowMasks != null ? (overflowMasks.getByte(key) & 255) : 0;
    }

    public void setPacked(long cur, boolean present) {
        setPacked(cur, present, null);
    }

    public void setPacked(long cur, boolean present, java.util.function.LongConsumer onParentMaskChanged) {
        int level = LodNodeKey.unpackLevel(cur);
        if (level > maxLevel) throw new IllegalArgumentException("Coverage level exceeds tree");
        boolean changed = present ? directPacked.add(cur) : directPacked.remove(cur);
        if (!changed || level >= maxLevel) return;
        if (level > 0 && (masksPacked.get(cur) & 255) == 255) return;
        int oct = LodNodeKey.childOctantPacked(cur);
        if (ownerOnlyL0 && level == 0 && oct != 0) return;
        long parent = LodNodeKey.parentPacked(cur);
        if (parent != LodNodeKey.UNPACKED) {
            propagatePackedAncestors(parent, (ownerOnlyL0 && level == 0) ? 0xFF : (1 << oct), present, onParentMaskChanged);
        }
    }

    public void set(LodNodeKey key, boolean present) {
        set(key, present, null);
    }

    public void set(LodNodeKey key, boolean present, java.util.function.Consumer<LodNodeKey> onParentChanged) {
        long packed = key.packed();
        if (packed != LodNodeKey.UNPACKED) {
            setPacked(packed, present, onParentChanged == null ? null : pk -> onParentChanged.accept(LodNodeKey.unpack(pk)));
            return;
        }
        if (key.level() > maxLevel) throw new IllegalArgumentException("Coverage level exceeds tree");
        if (overflowDirect == null) {
            if (!present) return;
            overflowDirect = new ObjectOpenHashSet<>(4);
        }
        boolean before = covers(key);
        boolean changed = present ? overflowDirect.add(key) : overflowDirect.remove(key);
        if (!changed) return;
        boolean after = covers(key);
        LodNodeKey cur = key;
        while (before != after && cur.level() < maxLevel) {
            int oct = (cur.x() & 1) | ((cur.z() & 1) << 1) | ((cur.y() & 1) << 2);
            if (ownerOnlyL0 && cur.level() == 0 && oct != 0) return;
            LodNodeKey parent = cur.parent();
            int bit = (ownerOnlyL0 && cur.level() == 0) ? 0xFF : (1 << oct);
            long parentPacked = parent.packed();
            if (parentPacked != LodNodeKey.UNPACKED) {
                propagatePackedAncestors(parentPacked, bit, after,
                        onParentChanged == null ? null : pk -> onParentChanged.accept(LodNodeKey.unpack(pk)));
                return;
            }
            before = covers(parent);
            if (overflowMasks == null) overflowMasks = new Object2ByteOpenHashMap<>(4);
            int mask = overflowMasks.getByte(parent) & 255;
            int nextMask = after ? (mask | bit) : (mask & ~bit);
            if (nextMask == mask) return;
            if (nextMask == 0) overflowMasks.removeByte(parent);
            else overflowMasks.put(parent, (byte) nextMask);
            if (onParentChanged != null) onParentChanged.accept(parent);
            cur = parent;
            after = covers(cur);
        }
    }

    private void propagatePackedAncestors(long curParent, int childBit, boolean childCovered,
                                          java.util.function.LongConsumer onParentMaskChanged) {
        int level = LodNodeKey.unpackLevel(curParent);
        while (true) {
            int mask = masksPacked.get(curParent) & 255;
            int nextMask = childCovered ? (mask | childBit) : (mask & ~childBit);
            if (nextMask == mask) return;
            if (nextMask == 0) masksPacked.remove(curParent);
            else masksPacked.put(curParent, (byte) nextMask);
            if (onParentMaskChanged != null) onParentMaskChanged.accept(curParent);
            if (level >= maxLevel) return;
            boolean beforeFull = mask == 255;
            boolean afterFull = nextMask == 255;
            if (beforeFull == afterFull || directPacked.contains(curParent)) return;
            childBit = 1 << LodNodeKey.childOctantPacked(curParent);
            childCovered = afterFull;
            curParent = LodNodeKey.parentPacked(curParent);
            if (curParent == LodNodeKey.UNPACKED) return;
            level++;
        }
    }

    public void replace(Set<LodNodeKey> next) {
        if (!directPacked.isEmpty()) {
            long[] snapshot = directPacked.toLongArray();
            for (long pk : snapshot) {
                boolean keep = next instanceof dev.farfield.client.render.PersistentKeySet pks
                        ? pks.containsPacked(pk)
                        : next.contains(LodNodeKey.unpack(pk));
                if (!keep) setPacked(pk, false);
            }
        }
        if (overflowDirect != null && !overflowDirect.isEmpty()) {
            for (var key : List.copyOf(overflowDirect)) {
                if (!next.contains(key)) set(key, false);
            }
        }
        for (var key : next) set(key, true);
    }

    public int metadataNodes() {
        return masksPacked.size() + (overflowMasks == null ? 0 : overflowMasks.size());
    }

    public void clear() {
        directPacked.clear();
        masksPacked.clear();
        if (overflowDirect != null) overflowDirect.clear();
        if (overflowMasks != null) overflowMasks.clear();
    }
}
