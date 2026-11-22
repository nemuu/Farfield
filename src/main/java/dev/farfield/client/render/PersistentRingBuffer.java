package dev.farfield.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.farfield.mixin.FrontendDeviceAccessor;
import java.util.function.Supplier;
import net.minecraft.client.renderer.MappableRingBuffer;

/**
 * Triple-buffered write ring for per-frame GPU uploads. Uses persistently-mapped VMA host
 * allocations on the Vulkan backend so frame payload updates write directly to mapped pointers
 * without per-frame vmaMapMemory/vmaUnmapMemory driver calls, falling back to vanilla's
 * MappableRingBuffer otherwise or when disabled.
 */
final class PersistentRingBuffer implements AutoCloseable {
    private static final int BUFFER_COUNT = 3;
    private static final boolean DISABLED = Boolean.getBoolean("farfield.disablePersistentRingBuffers");
    private static long fenceWaitNanos, fenceWaitMaxNanos, fenceWaits;

    private final MappableRingBuffer fallback;
    private final VulkanVisibility.NativeBuffer[] buffers;
    private final GpuFence[] fences;
    private final int size;
    private int current;

    PersistentRingBuffer(Supplier<String> label, @GpuBuffer.Usage int usage, int size) {
        this.size = size;
        if (!DISABLED && (usage & GpuBuffer.USAGE_MAP_WRITE) != 0 && (usage & GpuBuffer.USAGE_MAP_READ) == 0
                && RenderSystem.getDevice() instanceof FrontendDeviceAccessor access
                && access.farfield$backend() instanceof VulkanDevice vulkanDevice) {
            VulkanVisibility.NativeBuffer[] created = new VulkanVisibility.NativeBuffer[BUFFER_COUNT];
            try {
                for (int i = 0; i < BUFFER_COUNT; i++) {
                    created[i] = VulkanVisibility.NativeBuffer.createMappedRing(vulkanDevice, size, usage);
                }
            } catch (RuntimeException | Error failure) {
                for (var buf : created) {
                    if (buf != null) buf.close();
                }
                throw failure;
            }
            this.fallback = null;
            this.buffers = created;
            this.fences = new GpuFence[BUFFER_COUNT];
        } else {
            this.fallback = new MappableRingBuffer(label, usage, size);
            this.buffers = null;
            this.fences = null;
        }
    }

    int size() {
        return size;
    }

    GpuBuffer currentBuffer() {
        if (fallback != null) {
            return fallback.currentBuffer();
        }
        GpuFence fence = fences[current];
        if (fence != null) {
            long waitStart = System.nanoTime();
            fence.awaitCompletion(-1L);
            long waited = System.nanoTime() - waitStart;
            fenceWaitNanos += waited;
            if (waited > fenceWaitMaxNanos) fenceWaitMaxNanos = waited;
            fenceWaits++;
            fence.close();
            fences[current] = null;
        }
        return buffers[current];
    }

    static java.util.Map<String, Object> diagnostics() {
        return java.util.Map.of(
                "waits", fenceWaits,
                "waitTotalMs", fenceWaitNanos / 1e6,
                "waitMaxMs", fenceWaitMaxNanos / 1e6);
    }

    void rotate() {
        if (fallback != null) {
            fallback.rotate();
            return;
        }
        if (fences[current] != null) {
            fences[current].close();
        }
        fences[current] = RenderSystem.getDevice().createCommandEncoder().createFence();
        current = (current + 1) % BUFFER_COUNT;
    }

    @Override
    public void close() {
        if (fallback != null) {
            fallback.close();
            return;
        }
        for (int i = 0; i < BUFFER_COUNT; i++) {
            if (buffers[i] != null) {
                buffers[i].close();
                buffers[i] = null;
            }
            if (fences[i] != null) {
                fences[i].close();
                fences[i] = null;
            }
        }
    }
}
