package dev.farfield.lod.ids;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import java.lang.ref.Cleaner;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.LongPredicate;
import org.lwjgl.system.MemoryUtil;

/**
 * Native off-heap paged storage for compressed cold ancestor blobs ({@link IdWorld}),
 * keeping {@code Channel.cold} payloads off the JVM heap while retaining fast flag inspection
 * and inline storage of uniform cold nodes.
 * <p>
 * Callers synchronize via {@link IdWorld}'s read/write lock. All native slabs are released
 * automatically via {@link Cleaner} when the owning store is garbage collected.
 */
final class OffHeapColdStore {
    private static final Cleaner CLEANER = Cleaner.create();
    private static final int SLAB_SHIFT = 22;
    private static final int SLAB_BYTES = 1 << SLAB_SHIFT; // 4 MiB per slab
    private static final int ALIGN_SHIFT = 5;
    private static final int ALIGN = 1 << ALIGN_SHIFT; // 32 B alignment (17-bit offset inside 4 MiB)
    private static final long OFFSET_MASK = (1L << 17) - 1L;
    private static final int SLAB_SHIFT_IN_HANDLE = 17;
    private static final long SLAB_MASK = (1L << 22) - 1L;
    private static final int LEN_SHIFT_IN_HANDLE = 39;
    private static final long LEN_MASK = 0xFFFFL;
    private static final int FLAGS_SHIFT = 55;
    private static final long FLAGS_MASK = 0xFFL;
    private static final long TAG_INLINE = 1L << 63;

    private static final int MAX_SLAB_BLOB = 32_768;
    // Size classes determined purely from blob.length:
    //  0..15 : 64..1024 step 64
    // 16..27 : 1280..4096 step 256
    // 28..55 : 5120..32768 step 1024
    private static final int NUM_BUCKETS = 56;

    private static final class Slab {
        final long address;
        final ByteBuffer buffer;
        int cursor;
        int liveCount;
        int liveBytes;
        Slab(long address) {
            this.address = address;
            this.buffer = MemoryUtil.memByteBuffer(address, SLAB_BYTES);
        }
    }

    private static final class NativeSlabs implements Runnable {
        final List<Slab> slabs = new ArrayList<>();
        @Override public void run() {
            for (int i = 0; i < slabs.size(); i++) {
                Slab s = slabs.get(i);
                if (s != null && s.address != 0L) MemoryUtil.nmemFree(s.address);
            }
            slabs.clear();
        }
    }

    private Long2LongOpenHashMap handles = new Long2LongOpenHashMap(4096);
    private final NativeSlabs state = new NativeSlabs();
    private final Cleaner.Cleanable cleanable = CLEANER.register(this, state);
    @SuppressWarnings("unchecked")
    private final LongArrayList[] freeLists = new LongArrayList[NUM_BUCKETS];
    private Long2ObjectOpenHashMap<byte[]> oversize;
    private long livePayloadBytes;
    private int slabAllocBytes;
    private int activeSlabCount;
    private int tailSlabIdx = -1;

    OffHeapColdStore() {
        handles.defaultReturnValue(0L);
    }

    void prepareForBulkLoad(int expectedCount) {
        if (expectedCount > 4096 && handles.isEmpty()) {
            handles = new Long2LongOpenHashMap(expectedCount);
            handles.defaultReturnValue(0L);
        }
    }

    private static int bucketForLength(int len) {
        if (len <= 1024) return (len - 1) >>> 6;
        if (len <= 4096) return 16 + ((len - 1025) >>> 8);
        return 28 + ((len - 4097) >>> 10);
    }

    private static int allocBytesForBucket(int bucket) {
        if (bucket < 16) return (bucket + 1) << 6;
        if (bucket < 28) return 1024 + ((bucket - 15) << 8);
        return 4096 + ((bucket - 27) << 10);
    }

    int size() {
        return handles.size() + (oversize == null ? 0 : oversize.size());
    }

    boolean containsKey(long key) {
        return handles.containsKey(key) || (oversize != null && oversize.containsKey(key));
    }

    /** Returns {@code blob[0] & 0xFF} if present, else {@code -1}, without allocating or reading off-heap memory. */
    int peekFlags(long key) {
        long h = handles.get(key);
        if (h != 0L) return (int) ((h >>> FLAGS_SHIFT) & FLAGS_MASK);
        if (oversize != null) {
            byte[] b = oversize.get(key);
            if (b != null) return b[0] & 255;
        }
        return -1;
    }

    byte[] get(long key) {
        long h = handles.get(key);
        if (h != 0L) return readHandle(h);
        return oversize == null ? null : oversize.get(key);
    }

    /** Returns exact bytes accounted for this cold store (entry map overhead + payload). */
    long accountedBytes() {
        return livePayloadBytes + (long) size() * 32L;
    }

    long nativeAllocatedBytes() {
        return (long) activeSlabCount * SLAB_BYTES;
    }

    long put(long key, byte[] blob) {
        return putSlice(key, blob, 0, blob.length);
    }

    long putSliceIfAbsent(long key, byte[] src, int offset, int length) {
        if (containsKey(key)) return 0L;
        return putSlice(key, src, offset, length);
    }

    long putSlice(long key, byte[] src, int offset, int length) {
        long oldBytes = removeBytes(key);
        byte flagsByte = src[offset];
        if (length == 7 && (flagsByte & IdNode.COLD_UNIFORM) != 0) {
            long h = encodeInline(src, offset);
            handles.put(key, h);
            long added = 32L + 7L;
            livePayloadBytes += 7L;
            return added - oldBytes;
        }
        if (length > MAX_SLAB_BLOB) {
            if (oversize == null) oversize = new Long2ObjectOpenHashMap<>();
            byte[] copy = (offset == 0 && length == src.length)
                    ? src : java.util.Arrays.copyOfRange(src, offset, offset + length);
            oversize.put(key, copy);
            livePayloadBytes += length;
            return (32L + length) - oldBytes;
        }
        long slot = allocSlot(length);
        int slabIdx = (int) (slot >>> 32);
        int slabOffset = (int) slot;
        Slab slab = state.slabs.get(slabIdx);
        slab.buffer.put(slabOffset, src, offset, length);
        slab.liveCount++;
        slab.liveBytes += allocBytesForBucket(bucketForLength(length));
        long h = (((long) (flagsByte & 255)) << FLAGS_SHIFT)
                | (((long) length) << LEN_SHIFT_IN_HANDLE)
                | (((long) slabIdx) << SLAB_SHIFT_IN_HANDLE)
                | (long) (slabOffset >>> ALIGN_SHIFT);
        handles.put(key, h);
        livePayloadBytes += length;
        return (32L + length) - oldBytes;
    }

    /** Removes {@code key} and returns the accounted byte delta (>= 0), or 0 if absent. */
    long removeBytes(long key) {
        long h = handles.remove(key);
        if (h != 0L) {
            int len = releaseHandle(h);
            livePayloadBytes -= len;
            return 32L + len;
        }
        if (oversize != null) {
            byte[] b = oversize.remove(key);
            if (b != null) {
                livePayloadBytes -= b.length;
                return 32L + b.length;
            }
        }
        return 0L;
    }

    void forEach(BiConsumer<Long, byte[]> consumer) {
        for (var it = handles.long2LongEntrySet().fastIterator(); it.hasNext(); ) {
            var e = it.next();
            consumer.accept(e.getLongKey(), readHandle(e.getLongValue()));
        }
        if (oversize != null) {
            for (var it = oversize.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
                var e = it.next();
                consumer.accept(e.getLongKey(), e.getValue());
            }
        }
    }

    LongIterator keyIterator() {
        if (oversize == null || oversize.isEmpty()) return handles.keySet().iterator();
        LongArrayList all = new LongArrayList(size());
        for (LongIterator it = handles.keySet().iterator(); it.hasNext(); ) all.add(it.nextLong());
        for (LongIterator it = oversize.keySet().iterator(); it.hasNext(); ) all.add(it.nextLong());
        return all.iterator();
    }

    int retain(LongPredicate keep, long[] removedBytesOut) {
        int removed = 0;
        long bytes = 0L;
        for (var it = handles.long2LongEntrySet().fastIterator(); it.hasNext(); ) {
            var e = it.next();
            if (!keep.test(e.getLongKey())) {
                int len = releaseHandle(e.getLongValue());
                livePayloadBytes -= len;
                bytes += 32L + len;
                it.remove();
                removed++;
            }
        }
        if (oversize != null) {
            for (var it = oversize.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
                var e = it.next();
                if (!keep.test(e.getLongKey())) {
                    int len = e.getValue().length;
                    livePayloadBytes -= len;
                    bytes += 32L + len;
                    it.remove();
                    removed++;
                }
            }
        }
        if (removedBytesOut != null && removedBytesOut.length > 0) removedBytesOut[0] += bytes;
        if (removed > 0) {
            reclaimEmptySlabs(true);
            if (compactSparseSlabs(4) > 0) {
                reclaimEmptySlabs(true);
            }
        }
        return removed;
    }

    void close() {
        handles.clear();
        oversize = null;
        for (int i = 0; i < freeLists.length; i++) freeLists[i] = null;
        livePayloadBytes = 0L;
        slabAllocBytes = 0;
        activeSlabCount = 0;
        tailSlabIdx = -1;
        cleanable.clean();
    }

    private long allocSlot(int length) {
        int bucket = bucketForLength(length);
        LongArrayList free = freeLists[bucket];
        if (free != null && !free.isEmpty()) {
            return free.removeLong(free.size() - 1);
        }
        int allocBytes = allocBytesForBucket(bucket);
        Slab tail = (tailSlabIdx >= 0 && tailSlabIdx < state.slabs.size()) ? state.slabs.get(tailSlabIdx) : null;
        if (tail == null || tail.cursor + allocBytes > SLAB_BYTES) {
            long addr = MemoryUtil.nmemAlloc(SLAB_BYTES);
            if (addr == 0L) throw new OutOfMemoryError("Failed to allocate 4 MiB IdWorld off-heap slab");
            tail = new Slab(addr);
            activeSlabCount++;
            int slotIdx = -1;
            for (int i = 0; i < state.slabs.size(); i++) {
                if (state.slabs.get(i) == null) {
                    state.slabs.set(i, tail);
                    slotIdx = i;
                    break;
                }
            }
            if (slotIdx < 0) {
                slotIdx = state.slabs.size();
                state.slabs.add(tail);
            }
            tailSlabIdx = slotIdx;
        }
        int offset = tail.cursor;
        tail.cursor += allocBytes;
        slabAllocBytes += allocBytes;
        return ((long) tailSlabIdx << 32) | Integer.toUnsignedLong(offset);
    }

    private int releaseHandle(long h) {
        if ((h & TAG_INLINE) != 0L) return 7;
        int len = (int) ((h >>> LEN_SHIFT_IN_HANDLE) & LEN_MASK);
        int slabIdx = (int) ((h >>> SLAB_SHIFT_IN_HANDLE) & SLAB_MASK);
        int offset = (int) ((h & OFFSET_MASK) << ALIGN_SHIFT);
        int bucket = bucketForLength(len);
        Slab slab = slabIdx < state.slabs.size() ? state.slabs.get(slabIdx) : null;
        if (slab != null) {
            slab.liveCount--;
            slab.liveBytes -= allocBytesForBucket(bucket);
        }
        LongArrayList free = freeLists[bucket];
        if (free == null) freeLists[bucket] = free = new LongArrayList(64);
        free.add(((long) slabIdx << 32) | Integer.toUnsignedLong(offset));
        return len;
    }

    private void purgeFreeLists(boolean[] slabsToPurge) {
        for (int b = 0; b < NUM_BUCKETS; b++) {
            LongArrayList free = freeLists[b];
            if (free == null || free.isEmpty()) continue;
            int write = 0;
            int n = free.size();
            for (int i = 0; i < n; i++) {
                long entry = free.getLong(i);
                int sIdx = (int) (entry >>> 32);
                if (sIdx < slabsToPurge.length && slabsToPurge[sIdx]) continue;
                if (write != i) free.set(write, entry);
                write++;
            }
            if (write < n) free.size(write);
        }
    }

    int reclaimEmptySlabs(boolean allowZeroSlabs) {
        if (activeSlabCount == 0) return 0;
        int size = state.slabs.size();
        int emptyCount = 0;
        for (int i = 0; i < size; i++) {
            Slab s = state.slabs.get(i);
            if (s != null && s.liveCount == 0) emptyCount++;
        }
        if (emptyCount == 0) return 0;
        if (!allowZeroSlabs && activeSlabCount <= 1) return 0;
        boolean[] reclaim = new boolean[size];
        int keptEmpty = (!allowZeroSlabs && emptyCount == activeSlabCount) ? 1 : 0;
        int keepIdx = -1;
        if (keptEmpty > 0) {
            if (tailSlabIdx >= 0 && tailSlabIdx < size) {
                Slab tail = state.slabs.get(tailSlabIdx);
                if (tail != null && tail.liveCount == 0) keepIdx = tailSlabIdx;
            }
            if (keepIdx < 0) {
                for (int i = 0; i < size; i++) {
                    Slab s = state.slabs.get(i);
                    if (s != null && s.liveCount == 0) { keepIdx = i; break; }
                }
            }
        }
        int toReclaim = 0;
        for (int i = 0; i < size; i++) {
            Slab s = state.slabs.get(i);
            if (s != null && s.liveCount == 0 && i != keepIdx) {
                reclaim[i] = true;
                toReclaim++;
            }
        }
        if (toReclaim == 0) return 0;
        purgeFreeLists(reclaim);
        for (int i = 0; i < size; i++) {
            if (!reclaim[i]) continue;
            Slab s = state.slabs.get(i);
            if (s != null) {
                if (s.address != 0L) MemoryUtil.nmemFree(s.address);
                slabAllocBytes -= s.cursor;
                state.slabs.set(i, null);
                activeSlabCount--;
            }
            if (tailSlabIdx == i) tailSlabIdx = -1;
        }
        for (int i = state.slabs.size() - 1; i >= 0 && state.slabs.get(i) == null; i--) {
            state.slabs.remove(i);
        }
        return toReclaim;
    }

    int compactSparseSlabs(int maxVictimSlabs) {
        if (maxVictimSlabs <= 0 || activeSlabCount <= 1 || livePayloadBytes >= (nativeAllocatedBytes() >>> 1)) {
            return 0;
        }
        int size = state.slabs.size();
        int sparseThreshold = SLAB_BYTES >>> 2;
        int[] victimIds = new int[maxVictimSlabs];
        int[] victimBytes = new int[maxVictimSlabs];
        int victimCount = 0;
        for (int i = 0; i < size; i++) {
            Slab s = state.slabs.get(i);
            if (s == null || s.liveCount <= 0 || s.liveBytes >= sparseThreshold) continue;
            if (victimCount < maxVictimSlabs) {
                victimIds[victimCount] = i;
                victimBytes[victimCount] = s.liveBytes;
                victimCount++;
            } else {
                int worst = 0;
                for (int k = 1; k < victimCount; k++) {
                    if (victimBytes[k] > victimBytes[worst]) worst = k;
                }
                if (s.liveBytes < victimBytes[worst]) {
                    victimIds[worst] = i;
                    victimBytes[worst] = s.liveBytes;
                }
            }
        }
        if (victimCount == 0) return 0;
        boolean[] victim = new boolean[size];
        for (int k = 0; k < victimCount; k++) victim[victimIds[k]] = true;
        purgeFreeLists(victim);
        if (tailSlabIdx >= 0 && tailSlabIdx < victim.length && victim[tailSlabIdx]) {
            tailSlabIdx = -1;
        }
        byte[] scratch = null;
        int moved = 0;
        for (var it = handles.long2LongEntrySet().fastIterator(); it.hasNext(); ) {
            var e = it.next();
            long h = e.getLongValue();
            if ((h & TAG_INLINE) != 0L) continue;
            int oldSlabIdx = (int) ((h >>> SLAB_SHIFT_IN_HANDLE) & SLAB_MASK);
            if (oldSlabIdx >= victim.length || !victim[oldSlabIdx]) continue;
            int len = (int) ((h >>> LEN_SHIFT_IN_HANDLE) & LEN_MASK);
            int oldOffset = (int) ((h & OFFSET_MASK) << ALIGN_SHIFT);
            if (scratch == null || scratch.length < len) scratch = new byte[Math.max(len, 4096)];
            Slab oldSlab = state.slabs.get(oldSlabIdx);
            oldSlab.buffer.get(oldOffset, scratch, 0, len);
            long newSlot = allocSlot(len);
            int newSlabIdx = (int) (newSlot >>> 32);
            int newOffset = (int) newSlot;
            Slab newSlab = state.slabs.get(newSlabIdx);
            newSlab.buffer.put(newOffset, scratch, 0, len);
            int ab = allocBytesForBucket(bucketForLength(len));
            newSlab.liveCount++;
            newSlab.liveBytes += ab;
            oldSlab.liveCount--;
            oldSlab.liveBytes -= ab;
            long flags = (h >>> FLAGS_SHIFT) & FLAGS_MASK;
            long newH = (flags << FLAGS_SHIFT)
                    | (((long) len) << LEN_SHIFT_IN_HANDLE)
                    | (((long) newSlabIdx) << SLAB_SHIFT_IN_HANDLE)
                    | (long) (newOffset >>> ALIGN_SHIFT);
            e.setValue(newH);
            moved++;
        }
        return moved;
    }

    private byte[] readHandle(long h) {
        if ((h & TAG_INLINE) != 0L) return decodeInline(h);
        int len = (int) ((h >>> LEN_SHIFT_IN_HANDLE) & LEN_MASK);
        int slabIdx = (int) ((h >>> SLAB_SHIFT_IN_HANDLE) & SLAB_MASK);
        int offset = (int) ((h & OFFSET_MASK) << ALIGN_SHIFT);
        byte[] out = new byte[len];
        state.slabs.get(slabIdx).buffer.get(offset, out, 0, len);
        return out;
    }

    private static long encodeInline(byte[] blob, int off) {
        long st = ((blob[off + 1] & 0xFFL) << 24)
                | ((blob[off + 2] & 0xFFL) << 16)
                | ((blob[off + 3] & 0xFFL) << 8)
                | (blob[off + 4] & 0xFFL);
        return TAG_INLINE
                | ((blob[off] & 0xFFL) << FLAGS_SHIFT)
                | (st << 23)
                | ((blob[off + 5] & 0xFFL) << 8)
                | (blob[off + 6] & 0xFFL);
    }

    private static byte[] decodeInline(long h) {
        int st = (int) (h >>> 23);
        return new byte[]{
                (byte) ((h >>> FLAGS_SHIFT) & FLAGS_MASK),
                (byte) (st >>> 24),
                (byte) (st >>> 16),
                (byte) (st >>> 8),
                (byte) st,
                (byte) (h >>> 8),
                (byte) h
        };
    }
}
