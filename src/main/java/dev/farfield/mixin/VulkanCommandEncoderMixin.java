package dev.farfield.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import dev.farfield.client.render.VulkanCommandEncoderAccess;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = VulkanCommandEncoder.class, remap = false)
public abstract class VulkanCommandEncoderMixin implements VulkanCommandEncoderAccess {
    @Invoker("commandBuffer")
    @Override
    public abstract VkCommandBuffer farfield$commandBuffer();

    @Accessor("currentSubmitIndex")
    @Override
    public abstract long farfield$currentSubmitIndex();

    @Accessor("completedSubmitIndex")
    @Override
    public abstract long farfield$completedSubmitIndex();
}
