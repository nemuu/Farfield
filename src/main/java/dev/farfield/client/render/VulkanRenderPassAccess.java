package dev.farfield.client.render;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import it.unimi.dsi.fastutil.objects.ReferenceList;
import org.lwjgl.vulkan.VkCommandBuffer;

/** Narrow internal accessor on VulkanRenderPass for optional mesh-shader indirect draws. */
public interface VulkanRenderPassAccess {
    VulkanDevice farfield$device();
    VulkanCommandEncoder farfield$encoder();
    VkCommandBuffer farfield$commandBuffer();
    void farfield$setCommandBuffer(VkCommandBuffer commandBuffer);
    VulkanRenderPipeline farfield$pipeline();
    ReferenceList<Object> farfield$uniforms();
    boolean farfield$hasDepth();
    boolean farfield$bindMeshPipeline(long vkPipeline);
    void farfield$restorePipeline();
}
