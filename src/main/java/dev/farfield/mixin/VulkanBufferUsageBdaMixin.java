package dev.farfield.mixin;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.farfield.client.render.VulkanBda;
import org.lwjgl.vulkan.VK12;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = VulkanConst.class, remap = false)
abstract class VulkanBufferUsageBdaMixin {
    @Inject(method = "bufferUsageToVk(I)I", at = @At("RETURN"), cancellable = true, remap = false)
    private static void farfield$addBdaUsage(int usage, CallbackInfoReturnable<Integer> cir) {
        if (VulkanBda.isVmaBdaEnabled()
                && (usage & (GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_VERTEX
                        | GpuBuffer.USAGE_INDIRECT_PARAMETERS)) != 0) {
            cir.setReturnValue(cir.getReturnValueI() | VK12.VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT);
        }
    }
}
