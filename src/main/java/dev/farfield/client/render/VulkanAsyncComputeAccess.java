package dev.farfield.client.render;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;

/** Public bridge exposing distinct compute queue family detection to FarField mixins. */
public final class VulkanAsyncComputeAccess {
    private VulkanAsyncComputeAccess() {}

    public static int[] concurrentFamilies() {
        return VulkanAsyncCompute.concurrentFamilies();
    }

    public static int[] concurrentFamilies(VulkanDevice device) {
        return VulkanAsyncCompute.concurrentFamilies(device);
    }
}
