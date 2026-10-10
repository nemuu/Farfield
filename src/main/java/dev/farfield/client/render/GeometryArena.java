package dev.farfield.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import java.util.Map;
import java.util.TreeMap;

/** Shared GPU geometry page with coalescing, vertex-aligned free ranges. */
final class GeometryArena implements AutoCloseable {
    final GpuBuffer buffer;
    final int capacity;
    private final TreeMap<Integer, Integer> freeRanges = new TreeMap<>();
    private int usedBytes;

    GeometryArena(int capacity, boolean compact) {
        this.capacity = capacity;
        buffer = RenderSystem.getDevice().createBuffer(() -> "FarField geometry arena",
                (compact ? GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER : GpuBuffer.USAGE_VERTEX)
                        | GpuBuffer.USAGE_COPY_DST, capacity);
        freeRanges.put(0, capacity);
    }

    int allocate(int bytes) {
        for (var iterator = freeRanges.entrySet().iterator(); iterator.hasNext();) {
            var range = iterator.next();
            if (range.getValue() >= bytes) {
                int offset = range.getKey();
                int remaining = range.getValue() - bytes;
                iterator.remove();
                if (remaining > 0) {
                    freeRanges.put(offset + bytes, remaining);
                }
                usedBytes += bytes;
                return offset;
            }
        }
        return -1;
    }

    void free(int offset, int bytes) {
        usedBytes -= bytes;
        Map.Entry<Integer, Integer> previous = freeRanges.lowerEntry(offset);
        if (previous != null && previous.getKey() + previous.getValue() == offset) {
            offset = previous.getKey();
            bytes += previous.getValue();
            freeRanges.remove(previous.getKey());
        }
        Map.Entry<Integer, Integer> next = freeRanges.ceilingEntry(offset);
        if (next != null && offset + bytes == next.getKey()) {
            bytes += next.getValue();
            freeRanges.remove(next.getKey());
        }
        freeRanges.put(offset, bytes);
    }

    boolean isEmpty() {
        return usedBytes == 0;
    }

    @Override
    public void close() {
        // VulkanGpuBuffer queues destruction behind previously recorded work.
        buffer.close();
    }
}
