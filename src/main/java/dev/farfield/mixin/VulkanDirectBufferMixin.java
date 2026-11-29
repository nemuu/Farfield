package dev.farfield.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import dev.farfield.client.render.TexelBufferViews;
import dev.farfield.client.render.VulkanAsyncComputeAccess;
import dev.farfield.client.render.VulkanTexelViewAccess;
import java.nio.IntBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value=VulkanGpuBuffer.Direct.class,remap=false)
public abstract class VulkanDirectBufferMixin implements VulkanTexelViewAccess {
    @Shadow @Final protected VulkanDevice device;
    @Unique private TexelBufferViews farfield$views;
    @Unique private long farfield$deviceAddress;
    @Override public TexelBufferViews farfield$texelViews(){
        if(farfield$views==null)farfield$views=new TexelBufferViews();
        return farfield$views;
    }
    @Override public long farfield$deviceAddress(){return farfield$deviceAddress;}
    @Override public void farfield$deviceAddress(long address){farfield$deviceAddress=address;}
    @Inject(method="destroy",at=@At("HEAD"))
    private void farfield$destroyViews(CallbackInfo ci){
        if(farfield$views!=null)farfield$views.destroy(handle->{
            VK12.vkDestroyBufferView(device.vkDevice(),handle,null);TexelBufferViews.destroyed();
        });
    }

    @Redirect(
        method = "<init>",
        at = @At(value = "INVOKE", target = "Lorg/lwjgl/vulkan/VkBufferCreateInfo;pQueueFamilyIndices(Ljava/nio/IntBuffer;)Lorg/lwjgl/vulkan/VkBufferCreateInfo;", remap = false),
        remap = false
    )
    private static VkBufferCreateInfo farfield$concurrentBufferSharing(VkBufferCreateInfo info, IntBuffer indices) {
        int[] fams = VulkanAsyncComputeAccess.concurrentFamilies();
        if (fams != null) {
            return info.sharingMode(VK12.VK_SHARING_MODE_CONCURRENT)
                    .pQueueFamilyIndices(MemoryStack.stackGet().ints(fams[0], fams[1]));
        }
        return info.pQueueFamilyIndices(indices);
    }
}
