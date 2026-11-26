package dev.farfield.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import dev.farfield.client.render.TexelBufferViews;
import dev.farfield.client.render.VulkanTexelViewAccess;
import org.lwjgl.vulkan.VK12;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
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
}
