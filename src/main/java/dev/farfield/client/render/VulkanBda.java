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

/** Optional Vulkan 1.2 buffer device address and 64-bit buffer atomic support for unified direct GPU geometry pools. */
public final class VulkanBda {
    public static final FeatureSet FEATURE = new FeatureSet("FarField buffer device address", Set.of(),
            Set.of(new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress")));
    public static final FeatureSet ATOMIC_INT64 = new FeatureSet("FarField 64-bit buffer atomics", Set.of(),
            Set.of(
                    new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt64"),
                    new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderBufferInt64Atomics")));
    private static volatile boolean activeOnDevice;
    private static volatile boolean vmaBdaEnabled;

    private VulkanBda() {}

    public static void markVmaBdaEnabled(boolean enabled) {
        vmaBdaEnabled = enabled;
        if (enabled) activeOnDevice = true;
    }

    public static boolean isVmaBdaEnabled() {
        return vmaBdaEnabled && !Boolean.getBoolean("farfield.disableBda");
    }

    public static boolean isEnabled(VulkanDevice device) {
        if (device == null || Boolean.getBoolean("farfield.disableBda")) return false;
        boolean enabled = device instanceof VulkanDeviceAccessor accessor
                && accessor.farfield$enabledFeatures().contains(FEATURE);
        if (enabled) activeOnDevice = true;
        return enabled;
    }

    public static boolean isAtomicInt64Enabled(VulkanDevice device) {
        return device != null
                && !Boolean.getBoolean("farfield.disableAtomicInt64")
                && device instanceof VulkanDeviceAccessor accessor
                && accessor.farfield$enabledFeatures().contains(ATOMIC_INT64);
    }

    public static boolean isActive() {
        return activeOnDevice && !Boolean.getBoolean("farfield.disableBda");
    }

    public static long deviceAddress(VulkanDevice device, long vkBuffer) {
        if (vkBuffer == 0L || !isEnabled(device)) return 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var info = VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(vkBuffer);
            return VK12.vkGetBufferDeviceAddress(device.vkDevice(), info);
        }
    }

    public static long bufferAddress(VulkanDevice device, com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer buffer) {
        if (buffer == null) return 0L;
        if (buffer instanceof VulkanVisibility.NativeBuffer nb) return nb.deviceAddress();
        if (buffer instanceof VulkanTexelViewAccess access) {
            long cached = access.farfield$deviceAddress();
            if (cached > 0L) return cached;
            if (cached == -1L) return 0L;
            long resolved = deviceAddress(device, buffer.vkBuffer());
            access.farfield$deviceAddress(resolved != 0L ? resolved : -1L);
            return resolved;
        }
        return deviceAddress(device, buffer.vkBuffer());
    }
}
