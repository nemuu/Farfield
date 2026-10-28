package dev.farfield.lod.hierarchy;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;

/**
 * Owner-thread membership of node keys by their packed 64-bit identity: a lookup hashes one long and
 * probes a primitive table instead of hashing a key object and following references into it.
 * Keys outside the packed coordinate range use a small object set, so membership stays exact.
 */
public final class PackedKeySet {
    private final LongOpenHashSet packed = new LongOpenHashSet();
    private final ObjectOpenHashSet<LodNodeKey> overflow = new ObjectOpenHashSet<>();

    public boolean add(LodNodeKey key) {
        long value = key.packed();
        return value == LodNodeKey.UNPACKED ? overflow.add(key) : packed.add(value);
    }
    public boolean remove(LodNodeKey key) {
        long value = key.packed();
        return value == LodNodeKey.UNPACKED ? overflow.remove(key) : packed.remove(value);
    }
    public boolean contains(LodNodeKey key) {
        long value = key.packed();
        return value == LodNodeKey.UNPACKED ? overflow.contains(key) : packed.contains(value);
    }
    /** Adds or removes the key so that membership equals {@code present}. */
    public void set(LodNodeKey key, boolean present) { if (present) add(key); else remove(key); }
    public int size() { return packed.size() + overflow.size(); }
    public void clear() { packed.clear(); overflow.clear(); }
}
