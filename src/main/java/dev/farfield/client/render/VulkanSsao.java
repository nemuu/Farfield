package dev.farfield.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.*;
import dev.farfield.FarField;
import dev.farfield.mixin.FrontendDeviceAccessor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Current-frame LOD SSAO on the game's Vulkan graphics/compute queue. Dispatch
 * after the exact selected LOD cut has written opaque/cutout depth, outside a
 * render pass. Only the subsequent LOD opaque fragment shader consumes data().
 * Native geometry and transparent passes therefore never receive this shading.
 */
final class VulkanSsao implements AutoCloseable {
    private final VulkanDevice device;
    private final VulkanCommandEncoder encoder;
    private final ComputePipeline samplePipeline, filterPipeline;
    private final long sampler, maxRecords;
    private final GpuBuffer disabled;
    private NativeBuffer raw, filtered;
    private GpuTexture nativeDepthTexture;
    private GpuTextureView nativeDepthView;
    private GpuFormat nativeDepthFormat;
    private SsaoRules.Plan plan;
    private int depthWidth,depthHeight,nativeDepthWidth,nativeDepthHeight;
    private long frames,resizes,colorBindings,nativeDepthCopies,composites;
    private boolean active,closed;
    private String failure="",skipReason="not-dispatched";

    static VulkanSsao create() {
        if(!(RenderSystem.getDevice() instanceof FrontendDeviceAccessor access)
                || !(access.farfield$backend() instanceof VulkanDevice device)) return null;
        try(MemoryStack stack=MemoryStack.stackPush()) {
            var count=stack.ints(0);
            vkGetPhysicalDeviceQueueFamilyProperties(device.vkDevice().getPhysicalDevice(),count,null);
            var queues=VkQueueFamilyProperties.calloc(count.get(0),stack);
            vkGetPhysicalDeviceQueueFamilyProperties(device.vkDevice().getPhysicalDevice(),count,queues);
            if((queues.get(device.graphicsQueue().queueFamilyIndex()).queueFlags()&VK_QUEUE_COMPUTE_BIT)==0)return null;
        }
        return new VulkanSsao(device);
    }

    /** Also usable by a non-Vulkan renderer as the always-bound disabled uniform. */
    static GpuBuffer createDisabledData() {
        try(MemoryStack stack=MemoryStack.stackPush()) {
            ByteBuffer data=stack.calloc(SsaoRules.FILTERED_HEADER_RECORDS*8);
            return RenderSystem.getDevice().createBuffer(()->"FarField disabled SSAO",GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER,data);
        }
    }

    private VulkanSsao(VulkanDevice device) {
        this.device=device;encoder=device.createCommandEncoder();
        long createdSampler=0; ComputePipeline sample=null,filter=null; GpuBuffer empty=null;
        try(MemoryStack stack=MemoryStack.stackPush()) {
            var properties=VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(device.vkDevice().getPhysicalDevice(),properties);
            maxRecords=Math.min(Integer.toUnsignedLong(properties.limits().maxTexelBufferElements()),
                    Integer.toUnsignedLong(properties.limits().maxStorageBufferRange())/16);
            if(maxRecords<SsaoRules.HEADER_RECORDS+1)throw new IllegalStateException("No usable SSAO texel-buffer range");
            sample=new ComputePipeline(device,"ssao.comp");filter=new ComputePipeline(device,"ssao_filter.comp");
            var info=VkSamplerCreateInfo.calloc(stack).sType$Default().magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST).addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0);
            var handle=stack.mallocLong(1);check(vkCreateSampler(device.vkDevice(),info,null,handle),"create SSAO sampler");
            createdSampler=handle.get(0);empty=createDisabledData();
        } catch(RuntimeException|Error error) {
            if(sample!=null)sample.destroy();if(filter!=null)filter.destroy();if(empty!=null)empty.close();
            if(createdSampler!=0)vkDestroySampler(device.vkDevice(),createdSampler,null);
            throw error;
        }
        sampler=createdSampler;samplePipeline=sample;filterPipeline=filter;disabled=empty;
    }

    /** Call before preparing every frame, including frames where the option is off. */
    void beginFrame() { active=false;skipReason="not-dispatched"; }
    void disable() { active=false;skipReason="disabled"; }
    /** Depth and camera are unchanged; keep the completed full-quality AO buffer. */
    boolean reuse(GpuTextureView depth) { return reuse(depth,false); }
    boolean reuse(GpuTextureView depth,boolean requireNativeDepth) {
        if(closed||!failure.isEmpty()||filtered==null||!(depth instanceof VulkanGpuTextureView view)
                ||view.getWidth(0)!=depthWidth||view.getHeight(0)!=depthHeight)return false;
        if(requireNativeDepth&&(nativeDepthView==null||nativeDepthTexture==null||nativeDepthTexture.isClosed()))return false;
        active=true;skipReason="";
        return true;
    }
    GpuBuffer data() { return active&&filtered!=null?filtered:disabled; }
    GpuTextureView nativeDepthView() { return nativeDepthView; }
    void recordComposite() { composites++; }
    boolean isActive() { return active&&filtered!=null; }
    /** PRE_DEPTH and every transparent pass must pass false even after dispatch. */
    GpuBuffer data(boolean applyToThisPass) {
        if(applyToThisPass&&active&&filtered!=null) {colorBindings++;return filtered;}
        return disabled;
    }

    /** Copy pre-LOD main depth so post-OPAQUE SSAO and composite exclude native terrain/entities. */
    boolean captureNativeDepth(GpuTextureView depth,VulkanGpuTimings.Ticket timing) {
        if(closed||!failure.isEmpty()||!(depth instanceof VulkanGpuTextureView view))return false;
        var src=view.texture();
        if((src.usage()&GpuTexture.USAGE_COPY_SRC)==0)return false;
        try {
            int width=view.getWidth(0),height=view.getHeight(0);
            GpuFormat format=src.getFormat();
            ensureNativeDepth(width,height,format);
            var dst=((VulkanGpuTextureView)nativeDepthView).texture();
            int aspect=format.hasStencilAspect()?VK_IMAGE_ASPECT_DEPTH_BIT:VulkanConst.formatAspectMask(format);
            VkCommandBuffer shared=VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
            VkCommandBuffer command=shared!=null?shared:encoder.allocateAndBeginTransientCommandBuffer();
            var srcVk = ((VulkanGpuTexture) src).vkImage();
            var dstVk = ((VulkanGpuTexture) dst).vkImage();
            try(MemoryStack stack=MemoryStack.stackPush()) {
                var preBarriers = VkImageMemoryBarrier.calloc(2, stack);
                preBarriers.get(0).sType$Default()
                        .oldLayout(VK_IMAGE_LAYOUT_GENERAL).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .image(srcVk).srcAccessMask(VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT).dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT)
                        .subresourceRange().set(aspect, 0, 1, 0, 1);
                preBarriers.get(1).sType$Default()
                        .oldLayout(VK_IMAGE_LAYOUT_GENERAL).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .image(dstVk).srcAccessMask(0).dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                        .subresourceRange().set(aspect, 0, 1, 0, 1);
                vkCmdPipelineBarrier(command,
                        VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT|VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
                                |VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT|VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_PIPELINE_STAGE_TRANSFER_BIT,
                        0, null, null, preBarriers);
                if(timing!=null)timing.beginTransfer(command,VulkanGpuTimings.Stage.SSAO_NATIVE_COPY);
                var region=VkImageCopy.calloc(1,stack);
                region.srcSubresource().set(aspect,0,0,1);
                region.dstSubresource().set(aspect,0,0,1);
                region.srcOffset().set(0,0,0);
                region.dstOffset().set(0,0,0);
                region.extent().set(width,height,1);
                vkCmdCopyImage(command,srcVk,VK_IMAGE_LAYOUT_GENERAL,dstVk,VK_IMAGE_LAYOUT_GENERAL,region);
                if(timing!=null)timing.endTransfer(command,VulkanGpuTimings.Stage.SSAO_NATIVE_COPY);
                var dstReadBarrier = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                        .oldLayout(VK_IMAGE_LAYOUT_GENERAL).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .image(dstVk).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
                dstReadBarrier.subresourceRange().set(aspect, 0, 1, 0, 1);
                vkCmdPipelineBarrier(command,
                        VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
                                |VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT|VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                        0, null, null, dstReadBarrier);
                if(shared==null)check(vkEndCommandBuffer(command),"finish SSAO native depth copy command buffer");
            }
            if(shared==null)encoder.execute(command);
            nativeDepthCopies++;
            return true;
        } catch(RuntimeException|LinkageError error) {
            failure=error.toString();skipReason="backend-failure";active=false;releaseBuffers();releaseNativeDepth();
            FarField.LOGGER.warn("FarField SSAO native-depth copy failed; retaining terrain rendering",error);
            return false;
        }
    }

    boolean dispatch(GpuTextureView depth,GpuBufferSlice projection,float requestedStrength,VulkanGpuTimings.Ticket timing) {
        return dispatch(depth,projection,requestedStrength,timing,false);
    }

    boolean dispatch(GpuTextureView depth,GpuBufferSlice projection,float requestedStrength,VulkanGpuTimings.Ticket timing,boolean hasNativeDepth) {
        active=false;
        float strength=SsaoRules.strength(requestedStrength);
        if(closed||!failure.isEmpty()||strength==0||projection==null||!(depth instanceof VulkanGpuTextureView)
                ||!(projection.buffer() instanceof VulkanGpuBuffer)) {
            skipReason=closed?"closed":!failure.isEmpty()?"backend-failure":strength==0?"zero-strength":
                    projection==null?"missing-projection":!(depth instanceof VulkanGpuTextureView)?"unsupported-depth":"unsupported-projection";
            return false;
        }
        var view=(VulkanGpuTextureView)depth;
        var projectionBuffer=(VulkanGpuBuffer)projection.buffer();
        try {
            ensureSize(view.getWidth(0),view.getHeight(0));
            boolean useNativeDepth=hasNativeDepth&&nativeDepthView instanceof VulkanGpuTextureView;
            long nativeViewHandle=useNativeDepth?((VulkanGpuTextureView)nativeDepthView).vkImageView():view.vkImageView();
            VkCommandBuffer shared=VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
            VkCommandBuffer command=shared!=null?shared:encoder.allocateAndBeginTransientCommandBuffer();
            try(MemoryStack stack=MemoryStack.stackPush()) {
                // Wait for depth writes and the preceding use of the SSAO work
                // buffers without imposing an all-commands queue drain.
                barrier(command,VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT|VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
                                |VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT|VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT|VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
                var image=VkDescriptorImageInfo.calloc(1,stack).sampler(sampler).imageView(view.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                var nativeImage=VkDescriptorImageInfo.calloc(1,stack).sampler(sampler).imageView(nativeViewHandle).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                var writes=VkWriteDescriptorSet.calloc(5,stack);
                writes.get(0).sType$Default().dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(image);
                bufferDescriptor(writes.get(1),1,raw,0,raw.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
                bufferDescriptor(writes.get(2),2,filtered,0,filtered.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
                bufferDescriptor(writes.get(3),3,projectionBuffer,projection.offset(),64,VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,stack);
                writes.get(4).sType$Default().dstBinding(4).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(nativeImage);
                ByteBuffer push=stack.calloc(64).order(ByteOrder.nativeOrder());
                push.putInt(plan.width()).putInt(plan.height()).putInt(depthWidth).putInt(depthHeight)
                        .putFloat(SsaoRules.MIN_RADIUS).putFloat(SsaoRules.MAX_RADIUS).putFloat(SsaoRules.DISTANCE_SCALE).putFloat(SsaoRules.BIAS_SCALE)
                        .putFloat(strength).putFloat(plan.downsample()).putFloat(useNativeDepth?1.0f:0.0f).putFloat(0).position(0);
                if(timing!=null)timing.beginCompute(command,VulkanGpuTimings.Stage.SSAO_SAMPLE);
                bindAndDispatch(command,samplePipeline,writes,push);
                barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
                if(timing!=null){
                    timing.endCompute(command,VulkanGpuTimings.Stage.SSAO_SAMPLE);
                    timing.beginCompute(command,VulkanGpuTimings.Stage.SSAO_FILTER);
                }
                bindAndDispatch(command,filterPipeline,writes,push);
                barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                        VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
                                |VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT|VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
                                |VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_ACCESS_SHADER_READ_BIT
                                |VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,stack);
                if(timing!=null)timing.endCompute(command,VulkanGpuTimings.Stage.SSAO_FILTER);
                if(shared==null)check(vkEndCommandBuffer(command),"finish SSAO command buffer");
            }
            if(shared==null)encoder.execute(command);
            frames++;active=true;skipReason="";
            if(frames==1)FarField.LOGGER.info("FARFIELD_SSAO active size={}x{} downsample={} samples={} radius={}..{} scale={} strength={}",
                    plan.width(),plan.height(),plan.downsample(),SsaoRules.SAMPLES,SsaoRules.MIN_RADIUS,SsaoRules.MAX_RADIUS,SsaoRules.DISTANCE_SCALE,strength);
            return true;
        } catch(RuntimeException|LinkageError error) {
            failure=error.toString();skipReason="backend-failure";active=false;releaseBuffers();
            FarField.LOGGER.warn("FarField SSAO disabled after a backend failure; terrain rendering remains available",error);
            return false;
        }
    }

    private void ensureSize(int width,int height) {
        SsaoRules.Plan next=SsaoRules.plan(width,height,maxRecords);
        if(raw!=null&&width==depthWidth&&height==depthHeight)return;
        NativeBuffer nextRaw=null,nextFiltered=null;
        try {
            nextRaw=NativeBuffer.create(device,next.bytesPerBuffer(),false);
            nextFiltered=NativeBuffer.create(device,next.filteredBytes(),true);
        } catch(RuntimeException|Error error) {
            if(nextRaw!=null)nextRaw.close();if(nextFiltered!=null)nextFiltered.close();throw error;
        }
        releaseBuffers();raw=nextRaw;filtered=nextFiltered;plan=next;depthWidth=width;depthHeight=height;resizes++;
    }
    private void ensureNativeDepth(int width,int height,GpuFormat format) {
        if(nativeDepthView!=null&&nativeDepthTexture!=null&&!nativeDepthTexture.isClosed()
                &&width==nativeDepthWidth&&height==nativeDepthHeight&&format==nativeDepthFormat)return;
        releaseNativeDepth();
        nativeDepthTexture=device.createTexture("FarField SSAO native depth",
                GpuTexture.USAGE_TEXTURE_BINDING|GpuTexture.USAGE_COPY_DST,format,width,height,1,1);
        nativeDepthView=device.createTextureView(nativeDepthTexture,0,1);
        nativeDepthWidth=width;nativeDepthHeight=height;nativeDepthFormat=format;
    }
    private void bindAndDispatch(VkCommandBuffer command,ComputePipeline pipeline,VkWriteDescriptorSet.Buffer writes,ByteBuffer push) {
        vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline.pipeline);
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command,VK_PIPELINE_BIND_POINT_COMPUTE,pipeline.layout,0,writes);
        vkCmdPushConstants(command,pipeline.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,push);
        vkCmdDispatch(command,(plan.width()+7)/8,(plan.height()+7)/8,1);
    }
    Map<String,Object> diagnostics() {
        var result=new java.util.LinkedHashMap<String,Object>();
        result.put("active",active);result.put("frames",frames);result.put("colorBindings",colorBindings);
        result.put("nativeDepthCopies",nativeDepthCopies);result.put("composites",composites);
        result.put("resizes",resizes);result.put("failure",failure);result.put("skipReason",skipReason);
        result.put("width",plan==null?0:plan.width());result.put("height",plan==null?0:plan.height());
        result.put("downsample",plan==null?0:plan.downsample());result.put("bytes",raw==null?0:raw.size()+filtered.size());
        result.put("maxTexelRecords",maxRecords);result.put("samples",SsaoRules.SAMPLES);
        result.put("contactRadius",SsaoRules.MIN_RADIUS);
        result.put("maxRadius",SsaoRules.MAX_RADIUS);
        result.put("distanceScale",SsaoRules.DISTANCE_SCALE);
        return Map.copyOf(result);
    }
    private static void bufferDescriptor(VkWriteDescriptorSet write,int binding,VulkanGpuBuffer buffer,long offset,long size,int type,MemoryStack stack) {
        var info=VkDescriptorBufferInfo.calloc(1,stack).buffer(buffer.vkBuffer()).offset(offset).range(size);
        write.sType$Default().dstBinding(binding).descriptorType(type).descriptorCount(1).pBufferInfo(info);
    }
    private static void barrier(VkCommandBuffer command,int sourceStage,int sourceAccess,int targetStage,int targetAccess,MemoryStack stack) {
        var memory=VkMemoryBarrier.calloc(1,stack).sType$Default().srcAccessMask(sourceAccess).dstAccessMask(targetAccess);
        vkCmdPipelineBarrier(command,sourceStage,targetStage,0,memory,null,null);
    }
    private void releaseBuffers() { if(raw!=null)raw.close();if(filtered!=null)filtered.close();raw=filtered=null; }
    private void releaseNativeDepth() {
        if(nativeDepthView!=null)nativeDepthView.close();
        if(nativeDepthTexture!=null)nativeDepthTexture.close();
        nativeDepthView=null;nativeDepthTexture=null;nativeDepthWidth=0;nativeDepthHeight=0;nativeDepthFormat=null;
    }
    private static void check(int result,String operation) {
        if(result!=VK_SUCCESS)throw new IllegalStateException("FarField Vulkan failed to "+operation+": "+result);
    }
    @Override public void close() {
        if(closed)return;closed=true;active=false;releaseBuffers();releaseNativeDepth();disabled.close();
        // Deferred destruction uses the game's submission/fence retirement queue,
        // so no resize, world switch or option change destroys in-flight objects.
        encoder.queueForDestroy(()->{samplePipeline.destroy();filterPipeline.destroy();vkDestroySampler(device.vkDevice(),sampler,null);});
    }

    /** Adds storage usage alongside the engine-visible uniform texel usage. */
    private static final class NativeBuffer extends VulkanGpuBuffer implements VulkanTexelViewAccess {
        private final VulkanDevice device; private final long allocation; private boolean closed;
        private TexelBufferViews views;
        @Override public TexelBufferViews farfield$texelViews(){if(views==null)views=new TexelBufferViews();return views;}
        private NativeBuffer(VulkanDevice device,long handle,long allocation,long bytes,boolean texel) {
            super(handle,texel?GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER:0,bytes);this.device=device;this.allocation=allocation;
        }
        static NativeBuffer create(VulkanDevice device,long bytes,boolean texel) {
            try(MemoryStack stack=MemoryStack.stackPush()) {
                int usage=VK_BUFFER_USAGE_STORAGE_BUFFER_BIT|(texel?VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT:0);
                var info=VkBufferCreateInfo.calloc(stack).sType$Default().size(bytes).usage(usage).sharingMode(VK_SHARING_MODE_EXCLUSIVE);
                var alloc=VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO);
                var handle=stack.mallocLong(1);var allocation=stack.mallocPointer(1);
                check(Vma.vmaCreateBuffer(device.vma(),info,alloc,handle,allocation,null),"allocate SSAO storage");
                return new NativeBuffer(device,handle.get(0),allocation.get(0),bytes,texel);
            }
        }
        @Override public boolean isClosed(){return closed;}
        @Override public GpuBufferSlice.MappedView map(long offset,long length,boolean read,boolean write) {
            throw new IllegalStateException("SSAO work buffers are GPU-only");
        }
        @Override public void close(){if(!closed){closed=true;device.createCommandEncoder().queueForDestroy(this);}}
        @Override public void destroy(){
            if(views!=null)views.destroy(handle->{vkDestroyBufferView(device.vkDevice(),handle,null);TexelBufferViews.destroyed();});
            Vma.vmaDestroyBuffer(device.vma(),vkBuffer(),allocation);
        }
    }

    private static final class ComputePipeline {
        private final VulkanDevice device; private long descriptors,layout,pipeline;
        ComputePipeline(VulkanDevice device,String resource) {
            this.device=device;long module=0;
            try(MemoryStack stack=MemoryStack.stackPush()) {
                int[] types={VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER};
                var bindings=VkDescriptorSetLayoutBinding.calloc(types.length,stack);
                for(int i=0;i<types.length;i++)bindings.get(i).binding(i).descriptorType(types[i]).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                var descriptorInfo=VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(bindings);
                var handle=stack.mallocLong(1);check(vkCreateDescriptorSetLayout(device.vkDevice(),descriptorInfo,null,handle),"create SSAO descriptor layout");descriptors=handle.get(0);
                var range=VkPushConstantRange.calloc(1,stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(64);
                var layoutInfo=VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(descriptors)).pPushConstantRanges(range);
                check(vkCreatePipelineLayout(device.vkDevice(),layoutInfo,null,handle),"create SSAO pipeline layout");layout=handle.get(0);
                module=shader(device,resource);
                var pipelineInfo=VkComputePipelineCreateInfo.calloc(1,stack).sType$Default().layout(layout);
                pipelineInfo.stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
                check(vkCreateComputePipelines(device.vkDevice(),VK_NULL_HANDLE,pipelineInfo,null,handle),"create "+resource);pipeline=handle.get(0);
            } catch(RuntimeException|Error error) {destroy();throw error;}
            finally {if(module!=0)vkDestroyShaderModule(device.vkDevice(),module,null);}
        }
        void destroy() {
            if(pipeline!=0)vkDestroyPipeline(device.vkDevice(),pipeline,null);
            if(layout!=0)vkDestroyPipelineLayout(device.vkDevice(),layout,null);
            if(descriptors!=0)vkDestroyDescriptorSetLayout(device.vkDevice(),descriptors,null);
            pipeline=layout=descriptors=0;
        }
        private static long shader(VulkanDevice device,String name) {
            String source;
            try(var input=VulkanSsao.class.getResourceAsStream("/assets/farfield/shaders/compute/"+name)) {
                if(input==null)throw new IOException("Missing SSAO shader "+name);
                source=new String(input.readAllBytes(),StandardCharsets.UTF_8);
            }catch(IOException error){throw new IllegalStateException(error);}
            long compiler=Shaderc.shaderc_compiler_initialize(),options=Shaderc.shaderc_compile_options_initialize(),result=0;
            ByteBuffer sourceBuf=null;
            try {
                Shaderc.shaderc_compile_options_set_target_env(options,Shaderc.shaderc_target_env_vulkan,Shaderc.shaderc_env_version_vulkan_1_2);
                Shaderc.shaderc_compile_options_set_optimization_level(options,Shaderc.shaderc_optimization_level_performance);
                sourceBuf=MemoryUtil.memUTF8(source,false);
                try(MemoryStack stack=MemoryStack.stackPush()) {
                    result=Shaderc.shaderc_compile_into_spv(compiler,sourceBuf,Shaderc.shaderc_compute_shader,stack.UTF8(name),stack.UTF8("main"),options);
                }
                if(Shaderc.shaderc_result_get_compilation_status(result)!=Shaderc.shaderc_compilation_status_success)
                    throw new IllegalStateException("FarField "+name+": "+Shaderc.shaderc_result_get_error_message(result));
                try(MemoryStack stack=MemoryStack.stackPush()) {
                    var info=VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(Shaderc.shaderc_result_get_bytes(result));
                    var handle=stack.mallocLong(1);check(vkCreateShaderModule(device.vkDevice(),info,null,handle),"create SSAO shader module");return handle.get(0);
                }
            } finally {
                if(sourceBuf!=null)MemoryUtil.memFree(sourceBuf);
                if(result!=0)Shaderc.shaderc_result_release(result);
                Shaderc.shaderc_compile_options_release(options);Shaderc.shaderc_compiler_release(compiler);
            }
        }
    }
}
