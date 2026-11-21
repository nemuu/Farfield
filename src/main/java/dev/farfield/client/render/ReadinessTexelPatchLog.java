package dev.farfield.client.render;

import java.nio.IntBuffer;
import org.lwjgl.system.MemoryUtil;

/**
 * Fixed-capacity ring log of incremental single-column (4-int texel pair) readiness mask patches.
 * Allows GPU readiness ring buffers and the native CPU mask mirror to replay only changed texel pairs
 * instead of dirtying whole coarse tiles and diffing 128 KB arrays.
 */
final class ReadinessTexelPatchLog {
    static final int CAPACITY = 65536;
    private static final int MASK = CAPACITY - 1;
    private static final int HEADER_TEXELS = 2;

    private final int[] texel = new int[CAPACITY];
    private final int[] w0 = new int[CAPACITY];
    private final int[] w1 = new int[CAPACITY];
    private final int[] w2 = new int[CAPACITY];
    private final int[] w3 = new int[CAPACITY];
    private long seq;

    void append(int texelIndex, int a, int b, int c, int d) {
        if (texelIndex < HEADER_TEXELS) {
            throw new IllegalArgumentException("Texel patch cannot target readiness header: " + texelIndex);
        }
        int slot = (int) (seq & MASK);
        texel[slot] = texelIndex;
        w0[slot] = a;
        w1[slot] = b;
        w2[slot] = c;
        w3[slot] = d;
        seq++;
    }

    long sequence() {
        return seq;
    }

    boolean canReplay(long fromSeq) {
        return fromSeq >= Math.max(0L, seq - CAPACITY) && fromSeq <= seq;
    }

    int replayToBuffer(long fromSeq, int maxTexels, IntBuffer dstInts) {
        if (!canReplay(fromSeq)) {
            throw new IllegalStateException("Readiness patch log overflowed fromSeq=" + fromSeq + " seq=" + seq);
        }
        int applied = 0;
        for (long s = fromSeq; s < seq; s++) {
            int slot = (int) (s & MASK);
            int t = texel[slot];
            if (t < HEADER_TEXELS || t >= maxTexels) continue;
            int base = t * 4;
            dstInts.put(base, w0[slot]);
            dstInts.put(base + 1, w1[slot]);
            dstInts.put(base + 2, w2[slot]);
            dstInts.put(base + 3, w3[slot]);
            applied++;
        }
        return applied;
    }

    int replayToAddress(long fromSeq, int maxTexels, long dstBaseAddr) {
        if (!canReplay(fromSeq)) {
            throw new IllegalStateException("Readiness patch log overflowed fromSeq=" + fromSeq + " seq=" + seq);
        }
        int applied = 0;
        for (long s = fromSeq; s < seq; s++) {
            int slot = (int) (s & MASK);
            int t = texel[slot];
            if (t < HEADER_TEXELS || t >= maxTexels) continue;
            long addr = dstBaseAddr + (long) t * 16L;
            MemoryUtil.memPutInt(addr, w0[slot]);
            MemoryUtil.memPutInt(addr + 4L, w1[slot]);
            MemoryUtil.memPutInt(addr + 8L, w2[slot]);
            MemoryUtil.memPutInt(addr + 12L, w3[slot]);
            applied++;
        }
        return applied;
    }

    void clear() {
        seq = 0;
    }
}
