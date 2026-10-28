package dev.farfield.mixin;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import dev.farfield.client.render.VulkanIndirectCount;
import dev.farfield.client.render.TexelBufferViews;
import dev.farfield.client.render.VulkanTexelViewAccess;
import java.nio.LongBuffer;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkBufferViewCreateInfo;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
@Mixin(value = VulkanRenderPass.class, remap = false)
public abstract class VulkanRenderPassMixin {
    @Unique private static final boolean farfield$cacheViews=!Boolean.getBoolean("farfield.disableTexelViewCache");
    @Unique private VulkanGpuBuffer farfield$descriptorBuffer;
    @Unique private boolean farfield$ownedView;
    @Inject(method="pushDescriptors",at=@At("HEAD"))
    private void farfield$beginDescriptors(CallbackInfo ci){farfield$descriptorBuffer=null;farfield$ownedView=false;}
    // Capture the actual Java buffer identity at the backend's original lookup, without local-slot assumptions.
    @Redirect(method="pushDescriptors",at=@At(value="INVOKE",target="Lcom/mojang/renderpearl/backend/vulkan/VulkanGpuBuffer;vkBuffer()J"),require=2)
    private long farfield$descriptorBuffer(VulkanGpuBuffer buffer){farfield$descriptorBuffer=buffer;return buffer.vkBuffer();}
    @Redirect(method="pushDescriptors",at=@At(value="INVOKE",target="Lorg/lwjgl/vulkan/VK12;vkCreateBufferView(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkBufferViewCreateInfo;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"))
    private int farfield$bufferView(VkDevice device,VkBufferViewCreateInfo info,VkAllocationCallbacks allocator,LongBuffer result){
        farfield$ownedView=false;
        boolean scoped=VulkanIndirectCount.current()!=null;
        TexelBufferViews views=null;
        if(scoped&&farfield$cacheViews&&allocator==null&&info.pNext()==0&&info.flags()==0
                &&farfield$descriptorBuffer instanceof VulkanTexelViewAccess owner
                &&farfield$descriptorBuffer.vkBuffer()==info.buffer()){
            views=owner.farfield$texelViews();
            long handle=views.find(info.format(),info.offset(),info.range());
            if(handle!=0){result.put(result.position(),handle);farfield$ownedView=true;TexelBufferViews.hit();return VK12.VK_SUCCESS;}
        }
        int status=VK12.vkCreateBufferView(device,info,allocator,result);
        if(status==VK12.VK_SUCCESS){
            if(scoped)TexelBufferViews.created();
            if(views!=null&&views.remember(info.format(),info.offset(),info.range(),result.get(result.position()))){
                farfield$ownedView=true;TexelBufferViews.retained();
            }
        }
        return status;
    }
    @Redirect(method="pushDescriptors",at=@At(value="INVOKE",target="Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandEncoder;queueForDestroy(Lcom/mojang/renderpearl/backend/vulkan/Destroyable;)V"))
    private void farfield$retireTemporaryView(VulkanCommandEncoder encoder,Destroyable view){
        if(!farfield$ownedView)encoder.queueForDestroy(view);
        farfield$ownedView=false;farfield$descriptorBuffer=null;
    }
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
