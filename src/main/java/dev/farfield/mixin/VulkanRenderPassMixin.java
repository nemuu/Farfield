package dev.farfield.mixin;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import dev.farfield.client.render.VulkanIndirectCount;
import dev.farfield.client.render.VulkanRenderPassAccess;
import dev.farfield.client.render.TexelBufferViews;
import dev.farfield.client.render.VulkanTexelViewAccess;
import it.unimi.dsi.fastutil.objects.ReferenceList;
import java.nio.LongBuffer;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkBufferViewCreateInfo;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
@Mixin(value = VulkanRenderPass.class, remap = false)
public abstract class VulkanRenderPassMixin implements VulkanRenderPassAccess {
    @Shadow @Final private VulkanDevice device;
    @Shadow @Final private VulkanCommandEncoder encoder;
    @Mutable @Shadow @Final private VkCommandBuffer commandBuffer;
    @Shadow @Final private boolean hasDepth;
    @Shadow protected VulkanRenderPipeline pipeline;
    @Shadow @Final protected ReferenceList<Object> uniforms;
    @Shadow private boolean anyDescriptorDirty;
    @Unique private static final boolean farfield$cacheViews=!Boolean.getBoolean("farfield.disableTexelViewCache");
    @Unique private static final boolean farfield$scopedOnly=Boolean.getBoolean("farfield.scopedTexelViewCacheOnly");
    @Unique private VulkanGpuBuffer farfield$descriptorBuffer;
    @Unique private boolean farfield$ownedView;
    @Unique private long farfield$boundMeshPipeline;
    @Override public VulkanDevice farfield$device(){return device;}
    @Override public VulkanCommandEncoder farfield$encoder(){return encoder;}
    @Override public VkCommandBuffer farfield$commandBuffer(){return commandBuffer;}
    @Override public void farfield$setCommandBuffer(VkCommandBuffer cmd){
        this.commandBuffer=cmd;
        this.farfield$boundMeshPipeline=0L;
        this.anyDescriptorDirty=true;
    }
    @Override public VulkanRenderPipeline farfield$pipeline(){return pipeline;}
    @Override public ReferenceList<Object> farfield$uniforms(){return uniforms;}
    @Override public boolean farfield$hasDepth(){return hasDepth;}
    @Override public boolean farfield$bindMeshPipeline(long vkPipeline){
        if(farfield$boundMeshPipeline==vkPipeline)return false;
        VK12.vkCmdBindPipeline(commandBuffer,VK12.VK_PIPELINE_BIND_POINT_GRAPHICS,vkPipeline);
        farfield$boundMeshPipeline=vkPipeline;
        return true;
    }
    @Override public void farfield$restorePipeline(){
        if(farfield$boundMeshPipeline==0L)return;
        farfield$boundMeshPipeline=0L;
        if(pipeline!=null){
            VK12.vkCmdBindPipeline(commandBuffer,VK12.VK_PIPELINE_BIND_POINT_GRAPHICS,
                    hasDepth?pipeline.withDepthPipeline():pipeline.withoutDepthPipeline());
            anyDescriptorDirty=true;
        }
    }
    @Inject(method="setPipeline",at=@At("TAIL"))
    private void farfield$resetMeshPipeline(CallbackInfo ci){farfield$boundMeshPipeline=0L;}
    @Inject(method="pushDescriptors",at=@At("HEAD"))
    private void farfield$beginDescriptors(CallbackInfo ci){farfield$descriptorBuffer=null;farfield$ownedView=false;}
    // Capture the actual Java buffer identity at the backend's original lookup, without local-slot assumptions.
    @Redirect(method="pushDescriptors",at=@At(value="INVOKE",target="Lcom/mojang/renderpearl/backend/vulkan/VulkanGpuBuffer;vkBuffer()J"),require=2)
    private long farfield$descriptorBuffer(VulkanGpuBuffer buffer){farfield$descriptorBuffer=buffer;return buffer.vkBuffer();}
    @Redirect(method="pushDescriptors",at=@At(value="INVOKE",target="Lorg/lwjgl/vulkan/VK12;vkCreateBufferView(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkBufferViewCreateInfo;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"))
    private int farfield$bufferView(VkDevice device,VkBufferViewCreateInfo info,VkAllocationCallbacks allocator,LongBuffer result){
        farfield$ownedView=false;
        boolean scoped=VulkanIndirectCount.current()!=null||TexelBufferViews.inScope();
        boolean allowCache=!farfield$scopedOnly||scoped;
        TexelBufferViews views=null;
        if(allowCache&&farfield$cacheViews&&allocator==null&&info.pNext()==0&&info.flags()==0
                &&farfield$descriptorBuffer instanceof VulkanTexelViewAccess owner
                &&farfield$descriptorBuffer.vkBuffer()==info.buffer()){
            views=owner.farfield$texelViews();
            long handle=views.find(info.format(),info.offset(),info.range());
            if(handle!=0){result.put(result.position(),handle);farfield$ownedView=true;TexelBufferViews.hit();return VK12.VK_SUCCESS;}
        }
        int status=VK12.vkCreateBufferView(device,info,allocator,result);
        if(status==VK12.VK_SUCCESS){
            if(allowCache)TexelBufferViews.created();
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
