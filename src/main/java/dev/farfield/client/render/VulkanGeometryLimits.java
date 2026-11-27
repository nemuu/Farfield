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
    static final int DEFAULT_MAX_MASK_TEXELS = 4_194_304;
    static final int MIN_MASK_TEXELS = 1_048_576;
    static final int HARD_MAX_MASK_TEXELS = 8_388_608;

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

    static int maxMaskTexels() {
        int requested = Integer.getInteger("farfield.maxMaskTexels", DEFAULT_MAX_MASK_TEXELS);
        if (!(RenderSystem.getDevice() instanceof FrontendDeviceAccessor access)
                || !(access.farfield$backend() instanceof VulkanDevice device)) {
            return MIN_MASK_TEXELS;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var properties = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(device.vkDevice().getPhysicalDevice(), properties);
            return selectMaxMaskTexels(Integer.toUnsignedLong(properties.limits().maxTexelBufferElements()), requested);
        }
    }

    static int selectPageBytes(long maxTexelBufferElements) {
        long available = Math.min(MAX_PAGE_BYTES, maxTexelBufferElements * 16L);
        if (available < GeometryMode.COMPACT.pageBytes) return GeometryMode.COMPACT.pageBytes;
        return (int) Long.highestOneBit(available);
    }

    static int selectMaxMaskTexels(long maxTexelBufferElements, int requested) {
        int clamped = Math.clamp(requested, MIN_MASK_TEXELS, HARD_MAX_MASK_TEXELS);
        if (maxTexelBufferElements <= 0L) return MIN_MASK_TEXELS;
        return (int) Math.min(clamped, Math.max(65_536L, maxTexelBufferElements));
    }
}
