package dev.farfield.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.farfield.mixin.FrontendDeviceAccessor;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;

import static org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceProperties;

/** Use the actual Vulkan texel-buffer range while retaining portable pages on other backends. */
final class VulkanGeometryLimits {
    private static final int MAX_PAGE_BYTES = 64 * 1024 * 1024;

    private VulkanGeometryLimits() {}

    static int pageBytes(GeometryMode mode) {
        if (mode != GeometryMode.COMPACT || !(RenderSystem.getDevice() instanceof FrontendDeviceAccessor access)
                || !(access.farfield$backend() instanceof VulkanDevice device)) return mode.pageBytes;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var properties = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(device.vkDevice().getPhysicalDevice(), properties);
            return selectPageBytes(Integer.toUnsignedLong(properties.limits().maxTexelBufferElements()));
        }
    }

    static int selectPageBytes(long maxTexelBufferElements) {
        long available = Math.min(MAX_PAGE_BYTES, maxTexelBufferElements * 16L);
        if (available < GeometryMode.COMPACT.pageBytes) return GeometryMode.COMPACT.pageBytes;
        return (int) Long.highestOneBit(available);
    }
}
