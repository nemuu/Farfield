package dev.farfield.mixin;

import com.mojang.renderpearl.backend.util.TransientBlockAllocator;
import com.mojang.renderpearl.backend.vulkan.VulkanTransientMemory;
import dev.farfield.client.render.FarFieldTransientSegment;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(value = VulkanTransientMemory.class, remap = false)
public abstract class VulkanTransientMemoryMixin implements FarFieldTransientSegment {
    @Shadow @Final private TransientBlockAllocator<?> cpuBlockAllocator;
    @Shadow @Final private TransientBlockAllocator<?> stagingBlockAllocator;
    @Shadow @Final private TransientBlockAllocator<?> gpuBlockAllocator;
    @Shadow @Final private TransientBlockAllocator<?> gpuMappedBlockAllocator;
    @Shadow private boolean anyCommandRecorded;
    @Shadow private VkCommandBuffer commandBuffer;

    @Override
    public void farfield$sealSegment() {
        if (commandBuffer != null) {
            int result = VK12.vkEndCommandBuffer(commandBuffer);
            if (result != VK12.VK_SUCCESS) {
                throw new IllegalStateException("Cannot seal FarField transient transfer segment: " + result);
            }
            commandBuffer = null;
            anyCommandRecorded = false;
        }
        ((FarFieldTransientSegment) cpuBlockAllocator).farfield$sealSegment();
        ((FarFieldTransientSegment) stagingBlockAllocator).farfield$sealSegment();
        ((FarFieldTransientSegment) gpuBlockAllocator).farfield$sealSegment();
        ((FarFieldTransientSegment) gpuMappedBlockAllocator).farfield$sealSegment();
    }
}
