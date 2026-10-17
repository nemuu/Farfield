package dev.farfield.mixin;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import dev.farfield.client.render.VulkanIndirectCount;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
@Mixin(value = VulkanRenderPass.class, remap = false)
public abstract class VulkanRenderPassMixin {
    @Redirect(method = "drawIndexedIndirect", at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VK12;vkCmdDrawIndexedIndirect(Lorg/lwjgl/vulkan/VkCommandBuffer;JJII)V"))
    private void farfield$drawIndexedCount(VkCommandBuffer command,long buffer,long offset,int maximum,int stride) {
        var count=VulkanIndirectCount.current();
        if(count==null)VK12.vkCmdDrawIndexedIndirect(command,buffer,offset,maximum,stride);
        else VK12.vkCmdDrawIndexedIndirectCount(command,buffer,offset,count.buffer(),count.offset(),maximum,stride);
    }
    @Redirect(method = "drawIndirect", at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VK12;vkCmdDrawIndirect(Lorg/lwjgl/vulkan/VkCommandBuffer;JJII)V"))
    private void farfield$drawCount(VkCommandBuffer command, long buffer, long offset, int maximum, int stride) {
        var count = VulkanIndirectCount.current();
        if (count == null) VK12.vkCmdDrawIndirect(command, buffer, offset, maximum, stride);
        else VK12.vkCmdDrawIndirectCount(command, buffer, offset, count.buffer(), count.offset(), maximum, stride);
    }
}
