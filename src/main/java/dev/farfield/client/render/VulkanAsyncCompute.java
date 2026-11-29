package dev.farfield.client.render;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import dev.farfield.FarField;
import dev.farfield.PipelineOptions;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandBufferSubmitInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreSignalInfo;
import org.lwjgl.vulkan.VkSemaphoreSubmitInfo;
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;
import org.lwjgl.vulkan.VkSubmitInfo2;

import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR;
import static org.lwjgl.vulkan.KHRSynchronization2.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT_KHR;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Dedicated async compute queue overlap coordinator for {@link VulkanVisibilityBuffer}'s
 * {@code packSoftRaster} running concurrently with {@code PACK_VIS_RASTER}.
 */
final class VulkanAsyncCompute implements AutoCloseable {
    private static final int SLOTS = 4;
    private static volatile VulkanDevice cachedDevice;
    private static volatile int[] cachedConcurrentFamilies;

    private final VulkanDevice device;
    private final VulkanQueue computeQueue;
    private final int graphicsFamily;
    private final int computeFamily;
    private final boolean computeTimestampsSupported;
    private final long gfxToComputeSem;
    private final long computeToGfxSem;
    private final long[] commandPools = new long[SLOTS];
    private final VkCommandBuffer[] commandBuffers = new VkCommandBuffer[SLOTS];
    private final long[] slotLastSignal = new long[SLOTS];
    private long nextSeq = 0L;
    private long packOverlaps;
    private long nativeOverlaps;
    private long fallbacks;
    private boolean disabled;
    private boolean closed;

    static boolean nativeAsyncSoftEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty("farfield.nativeAsyncSoftCompute", "true"));
    }

    static boolean anyAsyncSoftRequested() {
        return nativeAsyncSoftEnabled() || Boolean.getBoolean("farfield.packAsyncSoftCompute");
    }

    static int[] concurrentFamilies() {
        return cachedConcurrentFamilies;
    }

    static int[] concurrentFamilies(VulkanDevice dev) {
        if (dev == null || !anyAsyncSoftRequested()) {
            return null;
        }
        if (dev == cachedDevice) {
            return cachedConcurrentFamilies;
        }
        boolean sync2 = dev.vkDevice() != null
                && dev.vkDevice().getCapabilities() != null
                && dev.vkDevice().getCapabilities().VK_KHR_synchronization2;
        VulkanQueue gfx = dev.graphicsQueue();
        VulkanQueue cmp = dev.computeQueue();
        int[] fams = (sync2 && cmp != null && gfx != null && cmp.queueFamilyIndex() != gfx.queueFamilyIndex())
                ? new int[]{gfx.queueFamilyIndex(), cmp.queueFamilyIndex()}
                : null;
        cachedConcurrentFamilies = fams;
        cachedDevice = dev;
        return fams;
    }

    static VulkanAsyncCompute createIfSupported(VulkanDevice device) {
        int[] fams = concurrentFamilies(device);
        if (fams == null) return null;
        try {
            return new VulkanAsyncCompute(device, fams[0], fams[1]);
        } catch (RuntimeException | LinkageError err) {
            FarField.LOGGER.warn("FarField async soft compute disabled; falling back to graphics queue", err);
            return null;
        }
    }

    private VulkanAsyncCompute(VulkanDevice device, int graphicsFamily, int computeFamily) {
        this.device = device;
        this.computeQueue = device.computeQueue();
        this.graphicsFamily = graphicsFamily;
        this.computeFamily = computeFamily;

        boolean tsSupported = false;
        long g2c = 0L, c2g = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var qCount = stack.ints(0);
            vkGetPhysicalDeviceQueueFamilyProperties(device.vkDevice().getPhysicalDevice(), qCount, null);
            var qProps = VkQueueFamilyProperties.calloc(qCount.get(0), stack);
            vkGetPhysicalDeviceQueueFamilyProperties(device.vkDevice().getPhysicalDevice(), qCount, qProps);
            if (computeFamily < qCount.get(0)) {
                tsSupported = qProps.get(computeFamily).timestampValidBits() != 0;
            }

            var typeInfo = VkSemaphoreTypeCreateInfo.calloc(stack).sType$Default()
                    .semaphoreType(VK_SEMAPHORE_TYPE_TIMELINE)
                    .initialValue(0L);
            var semInfo = VkSemaphoreCreateInfo.calloc(stack).sType$Default().pNext(typeInfo.address());
            var pLong = stack.mallocLong(1);
            VulkanVisibility.check(vkCreateSemaphore(device.vkDevice(), semInfo, null, pLong), "create async g2c timeline");
            g2c = pLong.get(0);
            VulkanVisibility.check(vkCreateSemaphore(device.vkDevice(), semInfo, null, pLong), "create async c2g timeline");
            c2g = pLong.get(0);

            for (int i = 0; i < SLOTS; i++) {
                var poolInfo = VkCommandPoolCreateInfo.calloc(stack).sType$Default()
                        .queueFamilyIndex(computeFamily)
                        .flags(VK_COMMAND_POOL_CREATE_TRANSIENT_BIT);
                VulkanVisibility.check(vkCreateCommandPool(device.vkDevice(), poolInfo, null, pLong), "create async compute pool");
                commandPools[i] = pLong.get(0);

                var allocInfo = VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                        .commandPool(commandPools[i])
                        .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                        .commandBufferCount(1);
                var pCmd = stack.mallocPointer(1);
                VulkanVisibility.check(vkAllocateCommandBuffers(device.vkDevice(), allocInfo, pCmd), "allocate async compute cmd");
                commandBuffers[i] = new VkCommandBuffer(pCmd.get(0), device.vkDevice());
            }
        } catch (RuntimeException | Error err) {
            if (c2g != 0L) vkDestroySemaphore(device.vkDevice(), c2g, null);
            if (g2c != 0L) vkDestroySemaphore(device.vkDevice(), g2c, null);
            for (long pool : commandPools) {
                if (pool != 0L) vkDestroyCommandPool(device.vkDevice(), pool, null);
            }
            throw err;
        }

        this.computeTimestampsSupported = tsSupported;
        this.gfxToComputeSem = g2c;
        this.computeToGfxSem = c2g;
        FarField.LOGGER.info("FarField async soft compute enabled (graphicsFamily={}, computeFamily={}, computeTimestamps={})",
                graphicsFamily, computeFamily, tsSupported);
    }

    boolean isLiveActive() {
        return isPackLiveActive();
    }

    boolean isPackLiveActive() {
        return !closed && !disabled && PipelineOptions.liveEnabled("farfield.packAsyncSoftCompute", false);
    }

    boolean isNativeLiveActive() {
        return !closed && !disabled && PipelineOptions.liveEnabled("farfield.nativeAsyncSoftCompute", true);
    }

    int graphicsFamily() { return graphicsFamily; }
    int computeFamily() { return computeFamily; }
    long gfxToComputeSem() { return gfxToComputeSem; }
    long computeToGfxSem() { return computeToGfxSem; }
    boolean computeSupportsTimestamps() { return computeTimestampsSupported; }
    long overlaps() { return packOverlaps + nativeOverlaps; }
    long packOverlaps() { return packOverlaps; }
    long nativeOverlaps() { return nativeOverlaps; }
    long fallbacks() { return fallbacks; }
    void recordFallback() { fallbacks++; }

    long nextSequence() { return ++nextSeq; }

    void waitOnHost(long seq) {
        if (seq <= 0L || closed || disabled) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var counter = stack.mallocLong(1);
            if (vkGetSemaphoreCounterValue(device.vkDevice(), computeToGfxSem, counter) == VK_SUCCESS
                    && counter.get(0) >= seq) {
                return;
            }
            var waitInfo = VkSemaphoreWaitInfo.calloc(stack).sType$Default()
                    .semaphoreCount(1)
                    .pSemaphores(stack.longs(computeToGfxSem))
                    .pValues(stack.longs(seq));
            vkWaitSemaphores(device.vkDevice(), waitInfo, 5_000_000_000L);
        }
    }

    VkCommandBuffer beginCompute(long seq) {
        int slot = (int) ((seq - 1L) % SLOTS);
        long prevSignal = slotLastSignal[slot];
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (prevSignal > 0L) {
                var counter = stack.mallocLong(1);
                if (vkGetSemaphoreCounterValue(device.vkDevice(), computeToGfxSem, counter) != VK_SUCCESS
                        || counter.get(0) < prevSignal) {
                    var waitInfo = VkSemaphoreWaitInfo.calloc(stack).sType$Default()
                            .semaphoreCount(1)
                            .pSemaphores(stack.longs(computeToGfxSem))
                            .pValues(stack.longs(prevSignal));
                    vkWaitSemaphores(device.vkDevice(), waitInfo, 5_000_000_000L);
                }
            }
            VulkanVisibility.check(vkResetCommandPool(device.vkDevice(), commandPools[slot], 0), "reset async compute pool");
            VkCommandBuffer cmd = commandBuffers[slot];
            var beginInfo = VkCommandBufferBeginInfo.calloc(stack).sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            VulkanVisibility.check(vkBeginCommandBuffer(cmd, beginInfo), "begin async compute cmd");
            slotLastSignal[slot] = seq;
            return cmd;
        }
    }

    void submitCompute(VkCommandBuffer cmd, long seq) {
        submitCompute(cmd, seq, false);
    }

    void submitCompute(VkCommandBuffer cmd, long seq, boolean nativePath) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VulkanVisibility.check(vkEndCommandBuffer(cmd), "end async compute cmd");
            var waitSem = VkSemaphoreSubmitInfo.calloc(1, stack).sType$Default()
                    .semaphore(gfxToComputeSem)
                    .value(seq)
                    .stageMask(VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR | VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT_KHR);
            var cmdInfo = VkCommandBufferSubmitInfo.calloc(1, stack).sType$Default()
                    .commandBuffer(cmd);
            var sigSem = VkSemaphoreSubmitInfo.calloc(1, stack).sType$Default()
                    .semaphore(computeToGfxSem)
                    .value(seq)
                    .stageMask(VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR);
            var submitInfo = VkSubmitInfo2.calloc(1, stack).sType$Default()
                    .pWaitSemaphoreInfos(waitSem)
                    .pCommandBufferInfos(cmdInfo)
                    .pSignalSemaphoreInfos(sigSem);
            int res = KHRSynchronization2.vkQueueSubmit2KHR(computeQueue.vkQueue(), submitInfo, VK_NULL_HANDLE);
            if (res != VK_SUCCESS) {
                disabled = true;
                fallbacks++;
                // Unblock graphics-queue wait so it does not hang on failure.
                var sigNow = VkSemaphoreSignalInfo.calloc(stack).sType$Default()
                        .semaphore(computeToGfxSem).value(seq);
                vkSignalSemaphore(device.vkDevice(), sigNow);
                throw new IllegalStateException("Async compute submit failed: " + res);
            }
            if (nativePath) nativeOverlaps++;
            else packOverlaps++;
        }
    }

    @Override
    public void close() {
        if (closed) return;
        if (nextSeq > 0L && !disabled) {
            waitOnHost(nextSeq);
        }
        closed = true;
        long g2c = gfxToComputeSem;
        long c2g = computeToGfxSem;
        long[] pools = commandPools.clone();
        device.createCommandEncoder().queueForDestroy(() -> {
            for (long p : pools) {
                if (p != 0L) vkDestroyCommandPool(device.vkDevice(), p, null);
            }
            if (g2c != 0L) vkDestroySemaphore(device.vkDevice(), g2c, null);
            if (c2g != 0L) vkDestroySemaphore(device.vkDevice(), c2g, null);
        });
    }
}
