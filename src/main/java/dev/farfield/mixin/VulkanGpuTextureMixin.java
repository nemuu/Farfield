package dev.farfield.mixin;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import dev.farfield.client.render.VulkanAsyncComputeAccess;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = VulkanGpuTexture.class, remap = false)
public abstract class VulkanGpuTextureMixin {
    @Shadow @Final private VulkanDevice device;

    @Redirect(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VkImageCreateInfo;sharingMode(I)Lorg/lwjgl/vulkan/VkImageCreateInfo;", remap = false),
        remap = false
    )
    private VkImageCreateInfo farfield$concurrentImageSharing(VkImageCreateInfo info, int sharingMode) {
        GpuTexture self = (GpuTexture) (Object) this;
        int[] fams = (self.usage() & GpuTexture.USAGE_TEXTURE_BINDING) != 0
                ? VulkanAsyncComputeAccess.concurrentFamilies(device)
                : null;
        if (fams != null) {
            return info.sharingMode(VK12.VK_SHARING_MODE_CONCURRENT)
                    .pQueueFamilyIndices(MemoryStack.stackGet().ints(fams[0], fams[1]));
        }
        return info.sharingMode(sharingMode);
    }
}
