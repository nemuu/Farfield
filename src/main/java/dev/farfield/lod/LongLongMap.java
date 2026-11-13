package dev.farfield.lod;

import java.util.Arrays;

/**
 * Open-addressing long-to-long map without boxing or third-party classes (storage code also runs in plain JVMs used by
 * crash tests). {@link #get} returns -1 for an absent key. Not thread-safe.
 */
public final class LongLongMap {
    private static final long EMPTY = Long.MIN_VALUE;
    private long[] keys, values;
    private int size, mask;

    public LongLongMap() { allocate(1024); }

    private void allocate(int capacity) {
        keys = new long[capacity]; values = new long[capacity]; Arrays.fill(keys, EMPTY); mask = capacity - 1; size = 0;
    }
    private static int mix(long key) { long h = key * 0x9E3779B97F4A7C15L; return (int) (h ^ (h >>> 32)); }
    private int slot(long key) {
        for (int i = mix(key) & mask; ; i = (i + 1) & mask) if (keys[i] == key || keys[i] == EMPTY) return i;
    }
    public int size() { return size; }
    public long get(long key) {
        if (key == EMPTY) throw new IllegalArgumentException("Reserved key");
        int i = slot(key); return keys[i] == key ? values[i] : -1;
    }
    public void put(long key, long value) {
        if (key == EMPTY) throw new IllegalArgumentException("Reserved key");
        int i = slot(key);
        if (keys[i] != key) {
            if ((size + 1) * 4L > keys.length * 3L) { grow(); i = slot(key); }
            keys[i] = key; size++;
        }
        values[i] = value;
    }
    public void remove(long key) {
        if (key == EMPTY) return;
        int i = slot(key); if (keys[i] != key) return;
        keys[i] = EMPTY; size--;
        // Backward shift: move each following key of the run into the hole unless its home slot lies in (hole, here].
        for (int j = (i + 1) & mask; keys[j] != EMPTY; j = (j + 1) & mask) {
            int home = mix(keys[j]) & mask;
            boolean stays = i <= j ? i < home && home <= j : i < home || home <= j;
            if (stays) continue;
            keys[i] = keys[j]; values[i] = values[j]; keys[j] = EMPTY; i = j;
        }
    }
    public void clear() { if (size > 0) { Arrays.fill(keys, EMPTY); size = 0; } }
    private void grow() {
        long[] oldKeys = keys, oldValues = values; allocate(keys.length * 2);
        for (int i = 0; i < oldKeys.length; i++) if (oldKeys[i] != EMPTY) put(oldKeys[i], oldValues[i]);
    }
}
