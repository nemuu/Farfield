package dev.farfield.client.render;

import dev.farfield.diagnostics.SourceTimeline;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Arrays;
import java.util.Objects;

/** Frame-slot identities backed by packed primitive longs. The owning slot may update only after consuming its GPU fence. */
final class SubmittedNodes {
    private long[] packedKeys = new long[0];
    private LodNodeKey[] overflowKeys;
    private SourceTimeline.Receipt[] receipts;
    private int size;

    void resize(int next) {
        if (next < 0 || next > (1 << 21)) throw new IllegalArgumentException("GPU node identity capacity");
        if (next > packedKeys.length) {
            int oldCap = packedKeys.length;
            int capacity = VulkanVisibility.nextTableCapacity(next, 64);
            packedKeys = Arrays.copyOf(packedKeys, capacity);
            Arrays.fill(packedKeys, oldCap, capacity, LodNodeKey.UNPACKED);
            if (overflowKeys != null) overflowKeys = Arrays.copyOf(overflowKeys, capacity);
            if (receipts != null) receipts = Arrays.copyOf(receipts, capacity);
        }
        if (next < size) {
            Arrays.fill(packedKeys, next, size, LodNodeKey.UNPACKED);
            if (overflowKeys != null) Arrays.fill(overflowKeys, next, size, null);
            if (receipts != null) Arrays.fill(receipts, next, size, null);
        }
        size = next;
    }

    void key(int index, LodNodeKey key) {
        if (key == null) {
            keyPacked(index, LodNodeKey.UNPACKED, null);
            return;
        }
        long packed = key.packed();
        keyPacked(index, packed, packed == LodNodeKey.UNPACKED ? key : null);
    }

    void keyPacked(int index, long packed, LodNodeKey unpackedFallback) {
        check(index);
        if (packed != LodNodeKey.UNPACKED) {
            if (packedKeys[index] != packed && receipts != null) receipts[index] = null;
            packedKeys[index] = packed;
            if (overflowKeys != null) overflowKeys[index] = null;
            return;
        }
        if (unpackedFallback == null) {
            if (receipts != null && (packedKeys[index] != LodNodeKey.UNPACKED || (overflowKeys != null && overflowKeys[index] != null))) {
                receipts[index] = null;
            }
            packedKeys[index] = LodNodeKey.UNPACKED;
            if (overflowKeys != null) overflowKeys[index] = null;
            return;
        }
        if (receipts != null && (packedKeys[index] != LodNodeKey.UNPACKED || overflowKeys == null || !unpackedFallback.equals(overflowKeys[index]))) {
            receipts[index] = null;
        }
        packedKeys[index] = LodNodeKey.UNPACKED;
        if (overflowKeys == null) overflowKeys = new LodNodeKey[packedKeys.length];
        overflowKeys[index] = unpackedFallback;
    }

    void receipt(int index, SourceTimeline.Receipt receipt) {
        check(index);
        if (receipt == null && receipts == null) return;
        if (receipts == null) receipts = new SourceTimeline.Receipt[packedKeys.length];
        receipts[index] = receipt;
    }

    /** Copies keys and receipts for [start,end) from another map of at least that size. */
    void copyFrom(SubmittedNodes source, int start, int end) {
        if (start < 0 || end > size || end > source.size || start > end) {
            throw new IndexOutOfBoundsException(start + ".." + end);
        }
        int len = end - start;
        System.arraycopy(source.packedKeys, start, packedKeys, start, len);
        if (source.receipts != null) {
            if (receipts == null) receipts = new SourceTimeline.Receipt[packedKeys.length];
            System.arraycopy(source.receipts, start, receipts, start, len);
        } else if (receipts != null) {
            Arrays.fill(receipts, start, end, null);
        }
        if (source.overflowKeys != null) {
            if (overflowKeys == null) overflowKeys = new LodNodeKey[packedKeys.length];
            System.arraycopy(source.overflowKeys, start, overflowKeys, start, len);
        } else if (overflowKeys != null) {
            Arrays.fill(overflowKeys, start, end, null);
        }
    }

    LodNodeKey key(int index) {
        if (index < 0 || index >= size) return null;
        long pk = packedKeys[index];
        if (pk != LodNodeKey.UNPACKED) return LodNodeKey.unpack(pk);
        return overflowKeys == null ? null : overflowKeys[index];
    }

    long keyPacked(int index) {
        return index < 0 || index >= size ? LodNodeKey.UNPACKED : packedKeys[index];
    }

    LodNodeKey overflowKey(int index) {
        return index < 0 || index >= size || overflowKeys == null ? null : overflowKeys[index];
    }

    SourceTimeline.Receipt receipt(int index) {
        return receipts != null && index >= 0 && index < size ? receipts[index] : null;
    }

    private void check(int index) {
        if (index < 0 || index >= size) throw new IndexOutOfBoundsException(index);
    }

    int capacity() {
        return packedKeys.length;
    }
}
