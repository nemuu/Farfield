package dev.farfield.client.render;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import dev.farfield.mixin.VulkanDeviceAccessor;
import java.util.Set;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo;

/** Optional Vulkan 1.2 buffer device address support for unified direct GPU geometry pools. */
public final class VulkanBda {
    public static final FeatureSet FEATURE = new FeatureSet("FarField buffer device address", Set.of(),
            Set.of(new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress")));

    private VulkanBda() {}

    public static boolean isEnabled(VulkanDevice device) {
        if (device == null || Boolean.getBoolean("farfield.disableBda")) return false;
        return device instanceof VulkanDeviceAccessor accessor
                && accessor.farfield$enabledFeatures().contains(FEATURE);
    }

    public static long deviceAddress(VulkanDevice device, long vkBuffer) {
        if (vkBuffer == 0L || !isEnabled(device)) return 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var info = VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(vkBuffer);
            return VK12.vkGetBufferDeviceAddress(device.vkDevice(), info);
        }
    }
}
