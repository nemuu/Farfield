package dev.farfield.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.farfield.client.render.VulkanAsyncComputeAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = VulkanDevice.class, remap = false)
public abstract class VulkanDeviceInitMixin {
    @Inject(
        method = "<init>",
        at = @At(value = "NEW", target = "com/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder", remap = false),
        remap = false
    )
    private void farfield$initAsyncComputeFamilies(CallbackInfo ci) {
        VulkanAsyncComputeAccess.concurrentFamilies((VulkanDevice) (Object) this);
    }
}
