package dev.farfield.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.farfield.FarField;
import dev.farfield.client.render.VulkanBda;
import org.lwjgl.PointerBuffer;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocatorCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = VulkanBackend.class, remap = false)
abstract class VulkanBackendBdaMixin {
    @Inject(
            method = "createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;",
            at = @At("HEAD"),
            remap = false
    )
    private static void farfield$trackBdaFeature(FeatureSet enabledFeatures,
                                                 VulkanPhysicalDevice physicalDevice,
                                                 CallbackInfoReturnable<VkDevice> cir) {
        VulkanBda.markVmaBdaEnabled(
                enabledFeatures != null
                        && enabledFeatures.contains(VulkanBda.FEATURE)
                        && !Boolean.getBoolean("farfield.disableBda"));
    }

    @Redirect(
            method = "createVma(Lorg/lwjgl/vulkan/VkDevice;)J",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/lwjgl/util/vma/Vma;vmaCreateAllocator(Lorg/lwjgl/util/vma/VmaAllocatorCreateInfo;Lorg/lwjgl/PointerBuffer;)I"
            ),
            remap = false
    )
    private static int farfield$enableVmaBda(VmaAllocatorCreateInfo createInfo, PointerBuffer out) {
        if (VulkanBda.isVmaBdaEnabled()) {
            createInfo.flags(createInfo.flags() | Vma.VMA_ALLOCATOR_CREATE_BUFFER_DEVICE_ADDRESS_BIT);
            FarField.LOGGER.info("FarField enabled VMA_ALLOCATOR_CREATE_BUFFER_DEVICE_ADDRESS_BIT on RenderPearl VmaAllocator");
        }
        return Vma.vmaCreateAllocator(createInfo, out);
    }
}
