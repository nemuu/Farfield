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
    private final LongOpenHashSet directPacked;
    private final Long2ByteOpenHashMap masksPacked;
    private Set<LodNodeKey> overflowDirect;
    private Object2ByteOpenHashMap<LodNodeKey> overflowMasks;

    public SubtreeCoverage(int maxLevel) {
        this(maxLevel, 0);
    }

    /** {@code expected} hints initial capacity while avoiding multi-megabyte over-allocation on small trees. */
    public SubtreeCoverage(int maxLevel, int expected) {
        if (maxLevel < 0 || maxLevel > 30) throw new IllegalArgumentException();
        this.maxLevel = maxLevel;
        int initial = Math.clamp(expected, 16, MAX_INITIAL_CAPACITY);
        this.directPacked = new LongOpenHashSet(initial);
        this.masksPacked = new Long2ByteOpenHashMap(initial);
        this.masksPacked.defaultReturnValue((byte) 0);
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

    private boolean descendantsCoverOverflow(LodNodeKey key) {
        return key.level() > 0 && overflowMasks != null && (overflowMasks.getByte(key) & 255) == 255;
    }

    public void setPacked(long cur, boolean present) {
        int level = LodNodeKey.unpackLevel(cur);
        if (level > maxLevel) throw new IllegalArgumentException("Coverage level exceeds tree");
        boolean before = coversPacked(cur);
        boolean changed = present ? directPacked.add(cur) : directPacked.remove(cur);
        if (!changed) return;
        boolean after = coversPacked(cur);
        if (before != after && level < maxLevel) {
            long parent = LodNodeKey.parentPacked(cur);
            if (parent != LodNodeKey.UNPACKED) {
                propagatePackedAncestors(parent, 1 << LodNodeKey.childOctantPacked(cur), after);
            }
        }
    }

    public void set(LodNodeKey key, boolean present) {
        long packed = key.packed();
        if (packed != LodNodeKey.UNPACKED) {
            setPacked(packed, present);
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
            LodNodeKey parent = cur.parent();
            int bit = 1 << ((cur.x() & 1) | ((cur.z() & 1) << 1) | ((cur.y() & 1) << 2));
            long parentPacked = parent.packed();
            if (parentPacked != LodNodeKey.UNPACKED) {
                propagatePackedAncestors(parentPacked, bit, after);
                return;
            }
            before = covers(parent);
            if (overflowMasks == null) overflowMasks = new Object2ByteOpenHashMap<>(4);
            int mask = overflowMasks.getByte(parent) & 255;
            mask = after ? (mask | bit) : (mask & ~bit);
            if (mask == 0) overflowMasks.removeByte(parent);
            else overflowMasks.put(parent, (byte) mask);
            cur = parent;
            after = covers(cur);
        }
    }

    private void propagatePackedAncestors(long curParent, int childBit, boolean childCovered) {
        int level = LodNodeKey.unpackLevel(curParent);
        while (true) {
            boolean before = coversPacked(curParent);
            int mask = masksPacked.get(curParent) & 255;
            int nextMask = childCovered ? (mask | childBit) : (mask & ~childBit);
            if (nextMask == mask) return;
            if (nextMask == 0) masksPacked.remove(curParent);
            else masksPacked.put(curParent, (byte) nextMask);
            boolean after = coversPacked(curParent);
            if (before == after || level >= maxLevel) return;
            childBit = 1 << LodNodeKey.childOctantPacked(curParent);
            childCovered = after;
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
