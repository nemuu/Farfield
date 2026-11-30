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
    private static final int DEPTH_MIP_LEVELS = 4;
    private static final int TILE_INDIRECT_BYTES = 16;
    private final VulkanDevice device;
    private final VulkanCommandEncoder encoder;
    private final ComputePipeline depthMipPipeline, samplePipeline, filterPipeline;
    private final long sampler, depthMipSampler, maxRecords;
    private final GpuBuffer disabled, disabledActiveTiles;
    private NativeBuffer raw, filtered, tileIndirect, activeTiles;
    private DepthMipTarget depthMip;
    private GpuTexture nativeDepthTexture;
    private GpuTextureView nativeDepthView;
    private GpuFormat nativeDepthFormat;
    private SsaoRules.Plan plan;
    private int depthWidth,depthHeight,nativeDepthWidth,nativeDepthHeight;
    private long frames,resizes,colorBindings,nativeDepthCopies,composites,idleReclaims;
    private long lastUsedNanos,lastIdleCheckNanos;
    private boolean active,closed;
    private String failure="",skipReason="not-dispatched";

    static boolean depthMipEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty("farfield.ssaoDepthMip", "true"));
    }

    static boolean tileCompositeEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty("farfield.ssaoTileComposite", "true"));
    }

    static int[] depthMipDimensions(int width, int height) {
        int[] dims = new int[DEPTH_MIP_LEVELS * 2];
        int w = Math.max(1, (width + 1) >> 1);
        int h = Math.max(1, (height + 1) >> 1);
        for (int i = 0; i < DEPTH_MIP_LEVELS; i++) {
            dims[i * 2] = w;
            dims[i * 2 + 1] = h;
            w = Math.max(1, w >> 1);
            h = Math.max(1, h >> 1);
        }
        return dims;
    }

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

    static GpuBuffer createDisabledActiveTiles() {
        try(MemoryStack stack=MemoryStack.stackPush()) {
            ByteBuffer data=stack.calloc(12);
            return RenderSystem.getDevice().createBuffer(()->"FarField disabled SSAO tiles",GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER,data);
        }
    }

    private VulkanSsao(VulkanDevice device) {
        this.device=device;encoder=device.createCommandEncoder();
        long createdSampler=0, createdMipSampler=0;
        ComputePipeline depthMipPipe=null, sample=null, filter=null;
        GpuBuffer empty=null, emptyTiles=null;
        try(MemoryStack stack=MemoryStack.stackPush()) {
            var properties=VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(device.vkDevice().getPhysicalDevice(),properties);
            maxRecords=Math.min(Integer.toUnsignedLong(properties.limits().maxTexelBufferElements()),
                    Integer.toUnsignedLong(properties.limits().maxStorageBufferRange())/16);
            if(maxRecords<SsaoRules.HEADER_RECORDS+1)throw new IllegalStateException("No usable SSAO texel-buffer range");
            int[] mipBindings = {
                    VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
                    VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            };
            int[] ssaoBindings = {
                    VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                    VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                    VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                    VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                    VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                    VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
            };
            depthMipPipe=new ComputePipeline(device,"ssao_depth_mip.comp",mipBindings,48);
            sample=new ComputePipeline(device,"ssao.comp",ssaoBindings,64);
            filter=new ComputePipeline(device,"ssao_filter.comp",ssaoBindings,64);
            var info=VkSamplerCreateInfo.calloc(stack).sType$Default().magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST).addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0);
            var handle=stack.mallocLong(1);check(vkCreateSampler(device.vkDevice(),info,null,handle),"create SSAO sampler");
            createdSampler=handle.get(0);
            info.minLod(0.0f).maxLod((float)(DEPTH_MIP_LEVELS-1));
            check(vkCreateSampler(device.vkDevice(),info,null,handle),"create SSAO depth mip sampler");
            createdMipSampler=handle.get(0);
            empty=createDisabledData();
            emptyTiles=createDisabledActiveTiles();
        } catch(RuntimeException|Error error) {
            if(depthMipPipe!=null)depthMipPipe.destroy();
            if(sample!=null)sample.destroy();if(filter!=null)filter.destroy();
            if(empty!=null)empty.close();if(emptyTiles!=null)emptyTiles.close();
            if(createdSampler!=0)vkDestroySampler(device.vkDevice(),createdSampler,null);
            if(createdMipSampler!=0)vkDestroySampler(device.vkDevice(),createdMipSampler,null);
            throw error;
        }
        sampler=createdSampler;depthMipSampler=createdMipSampler;
        depthMipPipeline=depthMipPipe;samplePipeline=sample;filterPipeline=filter;
        disabled=empty;disabledActiveTiles=emptyTiles;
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
        active=true;skipReason="";lastUsedNanos=System.nanoTime();
        return true;
    }
    GpuBuffer data() { return active&&filtered!=null?filtered:disabled; }
    boolean useTileComposite() { return tileCompositeEnabled()&&active&&tileIndirect!=null&&activeTiles!=null; }
    GpuBuffer tileIndirectBuffer() { return tileIndirect; }
    GpuBuffer activeTilesData() { return useTileComposite()?activeTiles:disabledActiveTiles; }
    GpuBuffer disabledActiveTilesData() { return disabledActiveTiles; }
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
        lastUsedNanos=System.nanoTime();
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
        lastUsedNanos=System.nanoTime();
        try {
            ensureSize(view.getWidth(0),view.getHeight(0));
            boolean useNativeDepth=hasNativeDepth&&nativeDepthView instanceof VulkanGpuTextureView;
            long nativeViewHandle=useNativeDepth?((VulkanGpuTextureView)nativeDepthView).vkImageView():view.vkImageView();
            boolean useDepthMip=depthMipEnabled()&&depthMip!=null;
            VkCommandBuffer shared=VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
            VkCommandBuffer command=shared!=null?shared:encoder.allocateAndBeginTransientCommandBuffer();
            try(MemoryStack stack=MemoryStack.stackPush()) {
                // Wait for depth writes and the preceding use of the SSAO work
                // buffers without imposing an all-commands queue drain.
                barrier(command,VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT|VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
                                |VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT|VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                                |VK_PIPELINE_STAGE_TRANSFER_BIT|VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                        VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT|VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT
                                |VK_ACCESS_TRANSFER_WRITE_BIT|VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,stack);
                vkCmdUpdateBuffer(command,tileIndirect.vkBuffer(),0L,stack.ints(0,1,0,0));
                var image=VkDescriptorImageInfo.calloc(1,stack).sampler(sampler).imageView(view.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                if(timing!=null)timing.beginCompute(command,VulkanGpuTimings.Stage.SSAO_SAMPLE);
                if(useDepthMip) {
                    imageBarrier(command,depthMip.image,
                            depthMip.initialized?VK_IMAGE_LAYOUT_GENERAL:VK_IMAGE_LAYOUT_UNDEFINED,
                            VK_IMAGE_LAYOUT_GENERAL,
                            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                            depthMip.initialized?VK_ACCESS_SHADER_READ_BIT:0,
                            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                            VK_ACCESS_SHADER_WRITE_BIT,
                            DEPTH_MIP_LEVELS,stack);
                    depthMip.initialized=true;
                    var mipWrites=VkWriteDescriptorSet.calloc(1+DEPTH_MIP_LEVELS,stack);
                    mipWrites.get(0).sType$Default().dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .descriptorCount(1).pImageInfo(image);
                    var mipImgInfos=VkDescriptorImageInfo.calloc(DEPTH_MIP_LEVELS,stack);
                    for(int m=0;m<DEPTH_MIP_LEVELS;m++) {
                        mipImgInfos.get(m).imageView(depthMip.storageViews[m]).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                        mipWrites.get(1+m).sType$Default().dstBinding(1+m).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                                .descriptorCount(1).pImageInfo(mipImgInfos.slice(m,1));
                    }
                    int[] dims=depthMipDimensions(depthWidth,depthHeight);
                    ByteBuffer mipPush=stack.calloc(48).order(ByteOrder.nativeOrder());
                    mipPush.putInt(depthWidth).putInt(depthHeight).putInt(dims[0]).putInt(dims[1])
                            .putInt(dims[2]).putInt(dims[3]).putInt(dims[4]).putInt(dims[5])
                            .putInt(dims[6]).putInt(dims[7]).putInt(0).putInt(0).position(0);
                    vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_COMPUTE,depthMipPipeline.pipeline);
                    KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command,VK_PIPELINE_BIND_POINT_COMPUTE,depthMipPipeline.layout,0,mipWrites);
                    vkCmdPushConstants(command,depthMipPipeline.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,mipPush);
                    vkCmdDispatch(command,(depthMip.mip0W+7)/8,(depthMip.mip0H+7)/8,1);
                    imageBarrier(command,depthMip.image,VK_IMAGE_LAYOUT_GENERAL,VK_IMAGE_LAYOUT_GENERAL,
                            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT,
                            DEPTH_MIP_LEVELS,stack);
                }
                var nativeImage=VkDescriptorImageInfo.calloc(1,stack).sampler(sampler).imageView(nativeViewHandle).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                var mipSampleImage=VkDescriptorImageInfo.calloc(1,stack)
                        .sampler(useDepthMip?depthMipSampler:sampler)
                        .imageView(useDepthMip?depthMip.sampleView:view.vkImageView())
                        .imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                var writes=VkWriteDescriptorSet.calloc(8,stack);
                writes.get(0).sType$Default().dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(image);
                bufferDescriptor(writes.get(1),1,raw,0,raw.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
                bufferDescriptor(writes.get(2),2,filtered,0,filtered.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
                bufferDescriptor(writes.get(3),3,projectionBuffer,projection.offset(),64,VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,stack);
                writes.get(4).sType$Default().dstBinding(4).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(nativeImage);
                writes.get(5).sType$Default().dstBinding(5).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(mipSampleImage);
                bufferDescriptor(writes.get(6),6,tileIndirect,0,tileIndirect.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
                bufferDescriptor(writes.get(7),7,activeTiles,0,activeTiles.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
                ByteBuffer push=stack.calloc(64).order(ByteOrder.nativeOrder());
                push.putInt(plan.width()).putInt(plan.height()).putInt(depthWidth).putInt(depthHeight)
                        .putFloat(SsaoRules.MIN_RADIUS).putFloat(SsaoRules.MAX_RADIUS).putFloat(SsaoRules.DISTANCE_SCALE).putFloat(SsaoRules.BIAS_SCALE)
                        .putFloat(strength).putFloat(plan.downsample()).putFloat(useNativeDepth?1.0f:0.0f).putFloat(useDepthMip?1.0f:0.0f).position(0);
                bindAndDispatch(command,samplePipeline,writes,push);
                barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
                if(timing!=null){
                    timing.endCompute(command,VulkanGpuTimings.Stage.SSAO_SAMPLE);
                    timing.beginCompute(command,VulkanGpuTimings.Stage.SSAO_FILTER);
                }
                bindAndDispatch(command,filterPipeline,writes,push);
                barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                        VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT|VK_PIPELINE_STAGE_VERTEX_SHADER_BIT|VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
                                |VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT|VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
                                |VK_PIPELINE_STAGE_TRANSFER_BIT,
                        VK_ACCESS_INDIRECT_COMMAND_READ_BIT|VK_ACCESS_SHADER_READ_BIT
                                |VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,stack);
                if(timing!=null)timing.endCompute(command,VulkanGpuTimings.Stage.SSAO_FILTER);
                if(shared==null)check(vkEndCommandBuffer(command),"finish SSAO command buffer");
            }
            if(shared==null)encoder.execute(command);
            frames++;active=true;skipReason="";
            if(frames==1)FarField.LOGGER.info("FARFIELD_SSAO active size={}x{} downsample={} samples={} depthMip={} tileComposite={} radius={}..{} scale={} strength={}",
                    plan.width(),plan.height(),plan.downsample(),SsaoRules.SAMPLES,useDepthMip,tileCompositeEnabled(),SsaoRules.MIN_RADIUS,SsaoRules.MAX_RADIUS,SsaoRules.DISTANCE_SCALE,strength);
            return true;
        } catch(RuntimeException|LinkageError error) {
            failure=error.toString();skipReason="backend-failure";active=false;releaseBuffers();
            FarField.LOGGER.warn("FarField SSAO disabled after a backend failure; terrain rendering remains available",error);
            return false;
        }
    }

    private void ensureSize(int width,int height) {
        SsaoRules.Plan next=SsaoRules.plan(width,height,maxRecords);
        boolean wantDepthMip=depthMipEnabled()&&Math.max((width+1)>>1,(height+1)>>1)>=8;
        if(raw!=null&&tileIndirect!=null&&activeTiles!=null&&width==depthWidth&&height==depthHeight
                &&(!wantDepthMip||depthMip!=null))return;
        NativeBuffer nextRaw=null,nextFiltered=null,nextTileIndirect=null,nextActiveTiles=null;
        DepthMipTarget nextDepthMip=null;
        try {
            nextRaw=NativeBuffer.create(device,next.bytesPerBuffer(),0);
            nextFiltered=NativeBuffer.create(device,next.filteredBytes(),GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER);
            nextTileIndirect=NativeBuffer.create(device,TILE_INDIRECT_BYTES,GpuBuffer.USAGE_INDIRECT_PARAMETERS|GpuBuffer.USAGE_COPY_DST);
            long tilesX=(next.width()+7L)>>3;
            long tilesY=(next.height()+7L)>>3;
            nextActiveTiles=NativeBuffer.create(device,Math.max(12L,(2L+tilesX*tilesY)*4L),GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER);
            if(wantDepthMip) nextDepthMip=DepthMipTarget.create(device,width,height);
        } catch(RuntimeException|Error error) {
            if(nextRaw!=null)nextRaw.close();if(nextFiltered!=null)nextFiltered.close();
            if(nextTileIndirect!=null)nextTileIndirect.close();if(nextActiveTiles!=null)nextActiveTiles.close();
            if(nextDepthMip!=null)nextDepthMip.close(encoder);
            throw error;
        }
        releaseBuffers();raw=nextRaw;filtered=nextFiltered;tileIndirect=nextTileIndirect;activeTiles=nextActiveTiles;
        depthMip=nextDepthMip;plan=next;depthWidth=width;depthHeight=height;resizes++;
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
        long totalBytes=(raw==null?0L:raw.size()+filtered.size())
                +(tileIndirect==null?0L:tileIndirect.size())
                +(activeTiles==null?0L:activeTiles.size())
                +(depthMip==null?0L:depthMip.bytes);
        result.put("active",active);result.put("frames",frames);result.put("colorBindings",colorBindings);
        result.put("nativeDepthCopies",nativeDepthCopies);result.put("composites",composites);
        result.put("resizes",resizes);result.put("failure",failure);result.put("skipReason",skipReason);
        result.put("width",plan==null?0:plan.width());result.put("height",plan==null?0:plan.height());
        result.put("downsample",plan==null?0:plan.downsample());result.put("bytes",totalBytes);
        result.put("depthMipEnabled",depthMipEnabled());result.put("depthMipActive",depthMipEnabled()&&depthMip!=null);
        result.put("depthMipBytes",depthMip==null?0L:depthMip.bytes);
        result.put("tileCompositeEnabled",tileCompositeEnabled());
        result.put("maxTexelRecords",maxRecords);result.put("samples",SsaoRules.SAMPLES);
        result.put("contactRadius",SsaoRules.MIN_RADIUS);
        result.put("maxRadius",SsaoRules.MAX_RADIUS);
        result.put("distanceScale",SsaoRules.DISTANCE_SCALE);
        result.put("idleReclaims",idleReclaims);
        return Map.copyOf(result);
    }

    static boolean shouldReclaimIdle(boolean hasResources,boolean active,long lastUsedNanos,long nowNanos,long thresholdNanos) {
        return thresholdNanos>0L&&hasResources&&!active&&(nowNanos-lastUsedNanos)>=thresholdNanos;
    }

    boolean hasAllocatedResources() {
        return raw!=null||filtered!=null||tileIndirect!=null||activeTiles!=null||depthMip!=null||nativeDepthTexture!=null;
    }

    boolean reclaimIdleResources(long nowNanos,long idleThresholdNanos) {
        if(closed||idleThresholdNanos<=0L||(nowNanos-lastIdleCheckNanos)<1_000_000_000L)return false;
        lastIdleCheckNanos=nowNanos;
        if(shouldReclaimIdle(hasAllocatedResources(),active,lastUsedNanos,nowNanos,idleThresholdNanos)) {
            releaseBuffers();releaseNativeDepth();
            depthWidth=0;depthHeight=0;plan=null;
            idleReclaims++;
            return true;
        }
        return false;
    }
    private static void bufferDescriptor(VkWriteDescriptorSet write,int binding,VulkanGpuBuffer buffer,long offset,long size,int type,MemoryStack stack) {
        var info=VkDescriptorBufferInfo.calloc(1,stack).buffer(buffer.vkBuffer()).offset(offset).range(size);
        write.sType$Default().dstBinding(binding).descriptorType(type).descriptorCount(1).pBufferInfo(info);
    }
    private static void barrier(VkCommandBuffer command,int sourceStage,int sourceAccess,int targetStage,int targetAccess,MemoryStack stack) {
        var memory=VkMemoryBarrier.calloc(1,stack).sType$Default().srcAccessMask(sourceAccess).dstAccessMask(targetAccess);
        vkCmdPipelineBarrier(command,sourceStage,targetStage,0,memory,null,null);
    }
    private static void imageBarrier(VkCommandBuffer command,long image,int oldLayout,int newLayout,
                                     int srcStage,int srcAccess,int dstStage,int dstAccess,int mipCount,MemoryStack stack) {
        var img=VkImageMemoryBarrier.calloc(1,stack).sType$Default()
                .oldLayout(oldLayout).newLayout(newLayout)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .image(image).srcAccessMask(srcAccess).dstAccessMask(dstAccess);
        img.subresourceRange().set(VK_IMAGE_ASPECT_COLOR_BIT,0,mipCount,0,1);
        vkCmdPipelineBarrier(command,srcStage,dstStage,0,null,null,img);
    }
    private void releaseBuffers() {
        if(raw!=null)raw.close();
        if(filtered!=null)filtered.close();
        if(tileIndirect!=null)tileIndirect.close();
        if(activeTiles!=null)activeTiles.close();
        if(depthMip!=null)depthMip.close(encoder);
        raw=filtered=tileIndirect=activeTiles=null;
        depthMip=null;
    }
    private void releaseNativeDepth() {
        if(nativeDepthView!=null)nativeDepthView.close();
        if(nativeDepthTexture!=null)nativeDepthTexture.close();
        nativeDepthView=null;nativeDepthTexture=null;nativeDepthWidth=0;nativeDepthHeight=0;nativeDepthFormat=null;
    }
    private static void check(int result,String operation) {
        if(result!=VK_SUCCESS)throw new IllegalStateException("FarField Vulkan failed to "+operation+": "+result);
    }
    @Override public void close() {
        if(closed)return;closed=true;active=false;releaseBuffers();releaseNativeDepth();
        disabled.close();disabledActiveTiles.close();
        // Deferred destruction uses the game's submission/fence retirement queue,
        // so no resize, world switch or option change destroys in-flight objects.
        encoder.queueForDestroy(()->{
            depthMipPipeline.destroy();samplePipeline.destroy();filterPipeline.destroy();
            vkDestroySampler(device.vkDevice(),sampler,null);
            vkDestroySampler(device.vkDevice(),depthMipSampler,null);
        });
    }

    private static final class DepthMipTarget {
        private final VulkanDevice device;
        private final long image, allocation, sampleView;
        private final long[] storageViews;
        private final int mip0W, mip0H;
        private final long bytes;
        private boolean initialized;

        private DepthMipTarget(VulkanDevice device,long image,long allocation,long sampleView,long[] storageViews,int mip0W,int mip0H,long bytes) {
            this.device=device;this.image=image;this.allocation=allocation;this.sampleView=sampleView;
            this.storageViews=storageViews;this.mip0W=mip0W;this.mip0H=mip0H;this.bytes=bytes;
        }

        static DepthMipTarget create(VulkanDevice device,int fullWidth,int fullHeight) {
            int[] dims=depthMipDimensions(fullWidth,fullHeight);
            long totalBytes=0L;
            for(int m=0;m<DEPTH_MIP_LEVELS;m++) totalBytes+=(long)dims[m*2]*dims[m*2+1]*4L;
            long nextImage=0L,nextAlloc=0L,nextSampleView=0L;
            long[] nextStorage=new long[DEPTH_MIP_LEVELS];
            try(MemoryStack stack=MemoryStack.stackPush()) {
                var imgInfo=VkImageCreateInfo.calloc(stack).sType$Default()
                        .imageType(VK_IMAGE_TYPE_2D).format(VK_FORMAT_R32_SFLOAT)
                        .mipLevels(DEPTH_MIP_LEVELS).arrayLayers(1).samples(VK_SAMPLE_COUNT_1_BIT)
                        .tiling(VK_IMAGE_TILING_OPTIMAL)
                        .usage(VK_IMAGE_USAGE_STORAGE_BIT|VK_IMAGE_USAGE_SAMPLED_BIT)
                        .sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
                imgInfo.extent().set(dims[0],dims[1],1);
                var allocInfo=VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
                var pImg=stack.mallocLong(1);var pAlloc=stack.mallocPointer(1);
                check(Vma.vmaCreateImage(device.vma(),imgInfo,allocInfo,pImg,pAlloc,null),"allocate SSAO depth mip image");
                nextImage=pImg.get(0);nextAlloc=pAlloc.get(0);

                var viewInfo=VkImageViewCreateInfo.calloc(stack).sType$Default()
                        .image(nextImage).viewType(VK_IMAGE_VIEW_TYPE_2D).format(VK_FORMAT_R32_SFLOAT);
                viewInfo.subresourceRange().set(VK_IMAGE_ASPECT_COLOR_BIT,0,DEPTH_MIP_LEVELS,0,1);
                var pView=stack.mallocLong(1);
                check(vkCreateImageView(device.vkDevice(),viewInfo,null,pView),"create SSAO depth mip sample view");
                nextSampleView=pView.get(0);

                for(int m=0;m<DEPTH_MIP_LEVELS;m++) {
                    viewInfo.subresourceRange().set(VK_IMAGE_ASPECT_COLOR_BIT,m,1,0,1);
                    check(vkCreateImageView(device.vkDevice(),viewInfo,null,pView),"create SSAO depth mip storage view");
                    nextStorage[m]=pView.get(0);
                }
                return new DepthMipTarget(device,nextImage,nextAlloc,nextSampleView,nextStorage,dims[0],dims[1],totalBytes);
            } catch(RuntimeException|Error err) {
                for(long sv:nextStorage) if(sv!=0L) vkDestroyImageView(device.vkDevice(),sv,null);
                if(nextSampleView!=0L) vkDestroyImageView(device.vkDevice(),nextSampleView,null);
                if(nextImage!=0L) Vma.vmaDestroyImage(device.vma(),nextImage,nextAlloc);
                throw err;
            }
        }

        void close(VulkanCommandEncoder encoder) {
            encoder.queueForDestroy(()->{
                for(long sv:storageViews) if(sv!=0L) vkDestroyImageView(device.vkDevice(),sv,null);
                if(sampleView!=0L) vkDestroyImageView(device.vkDevice(),sampleView,null);
                if(image!=0L) Vma.vmaDestroyImage(device.vma(),image,allocation);
            });
        }
    }

    /** Adds storage usage alongside the engine-visible buffer usage flags. */
    private static final class NativeBuffer extends VulkanGpuBuffer implements VulkanTexelViewAccess {
        private final VulkanDevice device; private final long allocation; private boolean closed;
        private TexelBufferViews views;
        @Override public TexelBufferViews farfield$texelViews(){if(views==null)views=new TexelBufferViews();return views;}
        private NativeBuffer(VulkanDevice device,long handle,long allocation,long bytes,int apiUsage) {
            super(handle,apiUsage,bytes);this.device=device;this.allocation=allocation;
        }
        static NativeBuffer create(VulkanDevice device,long bytes,int apiUsage) {
            try(MemoryStack stack=MemoryStack.stackPush()) {
                int usage=VulkanConst.bufferUsageToVk(apiUsage)|VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
                var info=VkBufferCreateInfo.calloc(stack).sType$Default().size(bytes).usage(usage).sharingMode(VK_SHARING_MODE_EXCLUSIVE);
                var alloc=VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO);
                var handle=stack.mallocLong(1);var allocation=stack.mallocPointer(1);
                check(Vma.vmaCreateBuffer(device.vma(),info,alloc,handle,allocation,null),"allocate SSAO storage");
                return new NativeBuffer(device,handle.get(0),allocation.get(0),bytes,apiUsage);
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
        ComputePipeline(VulkanDevice device,String resource,int[] types,int pushBytes) {
            this.device=device;long module=0;
            try(MemoryStack stack=MemoryStack.stackPush()) {
                var bindings=VkDescriptorSetLayoutBinding.calloc(types.length,stack);
                for(int i=0;i<types.length;i++)bindings.get(i).binding(i).descriptorType(types[i]).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                var descriptorInfo=VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(bindings);
                var handle=stack.mallocLong(1);check(vkCreateDescriptorSetLayout(device.vkDevice(),descriptorInfo,null,handle),"create SSAO descriptor layout");descriptors=handle.get(0);
                var range=VkPushConstantRange.calloc(1,stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(pushBytes);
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
