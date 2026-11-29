package dev.farfield.client.cache;

import dev.farfield.client.render.PersistentEmptyMap;
import dev.farfield.client.render.RenderTile;
import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

/**
 * Render-thread compact primitive residency table for certified known-empty LOD nodes.
 * Eliminates retaining {@link LodNodeKey}, {@link RenderTile}, and {@link RenderTile.CacheStamp}
 * objects for the empty-air majority of the resident working set.
 */
public final class EmptyResidentTable {
    public static final long UNSTAMPED = -1L;

    private final Long2IntOpenHashMap slotByPacked = new Long2IntOpenHashMap(16384);
    private long[] packedKeys = new long[16384];
    private long[] sourceStamps = new long[16384];
    private long[] derivedStamps = new long[16384];
    private int size;

    private Object2IntOpenHashMap<LodNodeKey> overflowSlots;
    private LodNodeKey[] overflowKeys;
    private long[] overflowSources;
    private long[] overflowDeriveds;
    private int overflowSize;

    public EmptyResidentTable() {
        slotByPacked.defaultReturnValue(-1);
    }

    public int size() {
        return size + overflowSize;
    }

    public boolean isEmpty() {
        return size == 0 && overflowSize == 0;
    }

    public boolean contains(LodNodeKey key) {
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) {
            return overflowSlots != null && overflowSlots.getInt(key) >= 0;
        }
        return slotByPacked.get(packed) >= 0;
    }

    public boolean containsPacked(long packed) {
        return slotByPacked.get(packed) >= 0;
    }

    public static byte renderFlags(int level, long sourceStamp, long derivedStamp) {
        return PersistentEmptyMap.flagsFromDerived(level, sourceStamp, derivedStamp);
    }

    public byte renderFlags(LodNodeKey key) {
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) {
            if (overflowSlots == null) return 0;
            int idx = overflowSlots.getInt(key);
            return idx < 0 ? 0 : renderFlags(key.level(), overflowSources[idx], overflowDeriveds[idx]);
        }
        return renderFlagsPacked(packed);
    }

    public byte renderFlagsPacked(long packed) {
        int idx = slotByPacked.get(packed);
        return idx < 0 ? 0 : renderFlags(LodNodeKey.unpackLevel(packed), sourceStamps[idx], derivedStamps[idx]);
    }

    public boolean matchesStamp(LodNodeKey key, long source, long derived) {
        if (source < 0L || derived < 0L) return false;
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) {
            if (overflowSlots == null) return false;
            int idx = overflowSlots.getInt(key);
            return idx >= 0 && overflowSources[idx] == source && overflowDeriveds[idx] == derived;
        }
        int idx = slotByPacked.get(packed);
        return idx >= 0 && sourceStamps[idx] == source && derivedStamps[idx] == derived;
    }

    public RenderTile.CacheStamp cacheStamp(LodNodeKey key) {
        long packed = key.packed();
        long s, d;
        if (packed == LodNodeKey.UNPACKED) {
            if (overflowSlots == null) return null;
            int idx = overflowSlots.getInt(key);
            if (idx < 0) return null;
            s = overflowSources[idx];
            d = overflowDeriveds[idx];
        } else {
            int idx = slotByPacked.get(packed);
            if (idx < 0) return null;
            s = sourceStamps[idx];
            d = derivedStamps[idx];
        }
        return s >= 0L && d >= 0L ? new RenderTile.CacheStamp(s, d) : null;
    }

    /** Inserts or updates the stamp; returns the previous render flags (0 if newly inserted). */
    public byte put(LodNodeKey key, long source, long derived) {
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) {
            long normSource = source < 0L || derived < 0L ? UNSTAMPED : source;
            long normDerived = source < 0L || derived < 0L ? UNSTAMPED : derived;
            return putOverflow(key, normSource, normDerived);
        }
        return putPacked(packed, source, derived);
    }

    /** Inserts or updates a packed key using a single hash probe; returns previous render flags (0 if inserted). */
    public byte putPacked(long packed, long source, long derived) {
        long normSource = source < 0L || derived < 0L ? UNSTAMPED : source;
        long normDerived = source < 0L || derived < 0L ? UNSTAMPED : derived;
        int idx = slotByPacked.putIfAbsent(packed, size);
        if (idx >= 0) {
            byte prev = renderFlags(LodNodeKey.unpackLevel(packed), sourceStamps[idx], derivedStamps[idx]);
            sourceStamps[idx] = normSource;
            derivedStamps[idx] = normDerived;
            return prev;
        }
        int newIdx = size++;
        ensurePackedCapacity(size);
        packedKeys[newIdx] = packed;
        sourceStamps[newIdx] = normSource;
        derivedStamps[newIdx] = normDerived;
        return 0;
    }

    private void ensurePackedCapacity(int needed) {
        if (needed <= packedKeys.length) return;
        int next = Math.max(needed, packedKeys.length + (packedKeys.length >>> 1));
        packedKeys = Arrays.copyOf(packedKeys, next);
        sourceStamps = Arrays.copyOf(sourceStamps, next);
        derivedStamps = Arrays.copyOf(derivedStamps, next);
    }

    private byte putOverflow(LodNodeKey key, long source, long derived) {
        if (overflowSlots == null) {
            overflowSlots = new Object2IntOpenHashMap<>(8);
            overflowSlots.defaultReturnValue(-1);
            overflowKeys = new LodNodeKey[8];
            overflowSources = new long[8];
            overflowDeriveds = new long[8];
        }
        int idx = overflowSlots.getInt(key);
        if (idx >= 0) {
            byte prev = renderFlags(key.level(), overflowSources[idx], overflowDeriveds[idx]);
            overflowSources[idx] = source;
            overflowDeriveds[idx] = derived;
            return prev;
        }
        if (overflowSize == overflowKeys.length) {
            int next = overflowKeys.length * 2;
            overflowKeys = Arrays.copyOf(overflowKeys, next);
            overflowSources = Arrays.copyOf(overflowSources, next);
            overflowDeriveds = Arrays.copyOf(overflowDeriveds, next);
        }
        idx = overflowSize++;
        overflowKeys[idx] = key;
        overflowSources[idx] = source;
        overflowDeriveds[idx] = derived;
        overflowSlots.put(key, idx);
        return 0;
    }

    /** Removes {@code key}; returns previous render flags (0 if absent). */
    public byte remove(LodNodeKey key) {
        Objects.requireNonNull(key, "key");
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) {
            if (overflowSlots == null) return 0;
            int idx = overflowSlots.removeInt(key);
            if (idx < 0) return 0;
            byte prev = renderFlags(key.level(), overflowSources[idx], overflowDeriveds[idx]);
            int last = --overflowSize;
            if (idx != last) {
                LodNodeKey moved = overflowKeys[last];
                overflowKeys[idx] = moved;
                overflowSources[idx] = overflowSources[last];
                overflowDeriveds[idx] = overflowDeriveds[last];
                overflowSlots.put(moved, idx);
            }
            overflowKeys[last] = null;
            return prev;
        }
        return removePacked(packed);
    }

    public byte removePacked(long packed) {
        int idx = slotByPacked.remove(packed);
        if (idx < 0) return 0;
        byte prev = renderFlags(LodNodeKey.unpackLevel(packed), sourceStamps[idx], derivedStamps[idx]);
        int last = --size;
        if (idx != last) {
            long moved = packedKeys[last];
            packedKeys[idx] = moved;
            sourceStamps[idx] = sourceStamps[last];
            derivedStamps[idx] = derivedStamps[last];
            slotByPacked.put(moved, idx);
        }
        return prev;
    }

    public void clear() {
        slotByPacked.clear();
        size = 0;
        if (overflowSlots != null) {
            overflowSlots.clear();
            Arrays.fill(overflowKeys, 0, overflowSize, null);
            overflowSize = 0;
        }
    }

    public void forEachPacked(LongConsumer action) {
        for (int i = 0; i < size; i++) {
            action.accept(packedKeys[i]);
        }
    }

    public void forEachKey(Consumer<LodNodeKey> action) {
        for (int i = 0; i < size; i++) {
            action.accept(LodNodeKey.unpack(packedKeys[i]));
        }
        for (int i = 0; i < overflowSize; i++) {
            action.accept(overflowKeys[i]);
        }
    }

    public void forEachStamped(BiConsumer<LodNodeKey, RenderTile.CacheStamp> action) {
        for (int i = 0; i < size; i++) {
            long s = sourceStamps[i], d = derivedStamps[i];
            if (s >= 0L && d >= 0L) {
                action.accept(LodNodeKey.unpack(packedKeys[i]), new RenderTile.CacheStamp(s, d));
            }
        }
        for (int i = 0; i < overflowSize; i++) {
            long s = overflowSources[i], d = overflowDeriveds[i];
            if (s >= 0L && d >= 0L) {
                action.accept(overflowKeys[i], new RenderTile.CacheStamp(s, d));
            }
        }
    }
}
