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
    private static int mix(long key) {
        long h = key * 0x9E3779B97F4A7C15L;
        h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
        h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
        return (int) (h ^ (h >>> 31));
    }
    private int slot(long key) {
        for (int i = mix(key) & mask; ; i = (i + 1) & mask) if (keys[i] == key || keys[i] == EMPTY) return i;
    }
    public int size() { return size; }
    public void ensureCapacity(int expectedSize) {
        long needed = ((long) Math.max(0, expectedSize) * 4L) / 3L + 2L;
        if (needed <= keys.length) return;
        int next = Integer.highestOneBit((int) Math.min(1 << 30, Math.max(1024L, needed)));
        if (next < needed && next < (1 << 30)) next <<= 1;
        if (next > keys.length) rehash(next);
    }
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
    /** Copies all entries as interleaved [key0, val0, key1, val1, ...]. */
    public long[] exportPairs() {
        long[] out = new long[size * 2];
        int p = 0;
        for (int i = 0; i < keys.length; i++) if (keys[i] != EMPTY) { out[p++] = keys[i]; out[p++] = values[i]; }
        return p == out.length ? out : Arrays.copyOf(out, p);
    }
    /** Inserts interleaved [key0, val0, ...]; when {@code overwrite} is false, existing keys win. */
    public void importPairs(long[] pairs, boolean overwrite) {
        if (pairs == null || pairs.length < 2) return;
        ensureCapacity(size + (pairs.length >>> 1));
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            long k = pairs[i], v = pairs[i + 1];
            if (k == EMPTY) continue;
            int idx = slot(k);
            if (keys[idx] == k) {
                if (!overwrite && values[idx] >= 0) continue;
                values[idx] = v;
            } else {
                if ((size + 1) * 4L > keys.length * 3L) { grow(); idx = slot(k); }
                keys[idx] = k;
                values[idx] = v;
                size++;
            }
        }
    }
    private void grow() {
        if (keys.length >= (1 << 30)) throw new IllegalStateException("LongLongMap capacity exhausted");
        rehash(keys.length * 2);
    }
    private void rehash(int newCapacity) {
        long[] oldKeys = keys, oldValues = values;
        int oldCount = size;
        allocate(newCapacity);
        for (int i = 0; i < oldKeys.length; i++) {
            long k = oldKeys[i];
            if (k != EMPTY) {
                int s = mix(k) & mask;
                while (keys[s] != EMPTY) s = (s + 1) & mask;
                keys[s] = k;
                values[s] = oldValues[i];
            }
        }
        size = oldCount;
    }
}
