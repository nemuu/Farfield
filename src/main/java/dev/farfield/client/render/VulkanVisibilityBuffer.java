package dev.farfield.client.render;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import dev.farfield.FarField;
import dev.farfield.PipelineOptions;
import dev.farfield.mixin.FrontendRenderPassAccessor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntSupplier;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkClearValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDevicePushDescriptorPropertiesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupProperties;
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState;
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDynamicStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineInputAssemblyStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineMultisampleStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRenderingCreateInfoKHR;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineVertexInputStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineViewportStateCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderingAttachmentInfo;
import org.lwjgl.vulkan.VkRenderingInfo;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkViewport;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import static org.lwjgl.vulkan.VK12.*;

/**
 * Hybrid Visibility Buffer + Fullscreen Resolve + 64-bit Atomic Compute Software Rasterizer.
 * <p>Near/medium OPAQUE_SOLID quads rasterize into the 128-bit RGBA32_UINT visibility buffer via either
 * {@code VK_EXT_mesh_shader} (when {@code packMeshShader=true}) or zero-attribute BDA Indexed Vertex-Pulling
 * ({@code packMeshShader=false}). Distant sub-2x2 micro-quads divert into the 64-bit SSBO {@code atomicMax}
 * compute rasterizer, commit exact depth, and merge into the single fullscreen Resolve pass.
 */
final class VulkanVisibilityBuffer implements AutoCloseable {
    private static final int PACK_PUSH_CONSTANT_BYTES = 80;
    private static final int SOFT_PUSH_CONSTANT_BYTES = 96;
    private static final int RESOLVE_PUSH_CONSTANT_BYTES = 8;
    private static final int MAX_SOFT_PAYLOADS = 2_097_152;
    private static final Set<String> EXCLUDED_BANK_UNIFORMS = Set.of(
            "GeometryPages", "QuadRecords0", "QuadRecords1", "QuadRecords2", "QuadRecords3");

    private final VulkanDevice device;
    private final VulkanMeshShader meshShader;
    private final boolean indirectCount;
    private final boolean bdaEnabled;
    private final boolean atomicInt64;
    private final boolean subgroup32;
    private final int maxPushDescriptors;
    private final long nearestSampler;
    private final VulkanAsyncCompute asyncCompute;

    private final IdentityHashMap<VulkanRenderPipeline, ResolvePipeline> resolvePipelines = new IdentityHashMap<>();
    private final IdentityHashMap<VulkanRenderPipeline, IndexedVisPipeline> indexedVisPipelines = new IdentityHashMap<>();
    private final IdentityHashMap<VulkanRenderPipeline, IndexedVisPipeline> indexedCutoutVisPipelines = new IdentityHashMap<>();
    private final IdentityHashMap<VulkanRenderPipeline, SoftRasterPipeline> softRasterPipelines = new IdentityHashMap<>();
    private final Map<Integer, DepthCommitPipeline> depthCommitPipelines = new HashMap<>();

    private long visImage;
    private long visAllocation;
    private long visImageView;
    private int visWidth;
    private int visHeight;

    private long softVisBuffer;
    private long softVisAllocation;
    private long softVisBytes;
    private long softPayloadBuffer;
    private long softPayloadAllocation;
    private long softCounterBuffer;
    private long softCounterAllocation;
    private boolean softAuxAllocated;
    private long softRefDepthImage;
    private long softRefDepthAllocation;
    private long softRefDepthView;
    private int softRefDepthWidth;
    private int softRefDepthHeight;
    private int softRefDepthFormat;
    private long lastUsedNanos;
    private long lastSoftRefDepthUsedNanos;
    private long idleReclaims;

    private boolean closed;
    private boolean disabled;
    private boolean softDisabled;
    private boolean loggedActive;
    private boolean loggedIndexedActive;
    private boolean loggedSoftActive;
    private long resolves;
    private long indexedVisDraws;
    private long cutoutVisDraws;
    private long softDispatches;
    private String failure = "";

    VulkanVisibilityBuffer(VulkanDevice device, VulkanMeshShader meshShader,
                           VulkanAsyncCompute asyncCompute, boolean indirectCount, boolean bdaEnabled) {
        this.device = device;
        this.meshShader = meshShader;
        this.asyncCompute = asyncCompute;
        this.indirectCount = indirectCount;
        this.bdaEnabled = bdaEnabled;
        this.atomicInt64 = VulkanBda.isAtomicInt64Enabled(device);
        int pushDesc = 16;
        boolean sg32 = false;
        long createdSampler = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var pushProps = VkPhysicalDevicePushDescriptorPropertiesKHR.calloc(stack).sType$Default();
            var subgroupProps = VkPhysicalDeviceSubgroupProperties.calloc(stack).sType$Default();
            pushProps.pNext(subgroupProps.address());
            var props2 = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(pushProps.address());
            vkGetPhysicalDeviceProperties2(device.vkDevice().getPhysicalDevice(), props2);
            pushDesc = pushProps.maxPushDescriptors();
            int req32 = VK_SUBGROUP_FEATURE_BASIC_BIT | VK_SUBGROUP_FEATURE_BALLOT_BIT
                    | VK_SUBGROUP_FEATURE_SHUFFLE_BIT | VK_SUBGROUP_FEATURE_ARITHMETIC_BIT;
            sg32 = !Boolean.getBoolean("farfield.disableSubgroup32")
                    && subgroupProps.subgroupSize() >= 32
                    && props2.properties().vendorID() != 0x8086
                    && (subgroupProps.supportedStages() & VK_SHADER_STAGE_COMPUTE_BIT) != 0
                    && (subgroupProps.supportedOperations() & req32) == req32;

            var info = VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(VK_FILTER_NEAREST)
                    .minFilter(VK_FILTER_NEAREST)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .maxLod(0.0f);
            var out = stack.mallocLong(1);
            VulkanVisibility.check(vkCreateSampler(device.vkDevice(), info, null, out),
                    "create visibility buffer sampler");
            createdSampler = out.get(0);
        }
        this.maxPushDescriptors = pushDesc;
        this.subgroup32 = sg32;
        this.nearestSampler = createdSampler;
    }

    int softTileSize() { return subgroup32 ? 32 : 64; }

    boolean isActive() {
        return !closed
                && !disabled
                && indirectCount
                && bdaEnabled
                && Integer.compareUnsigned(maxPushDescriptors, 16) >= 0
                && PipelineOptions.liveEnabled("farfield.packVisibilityBuffer", true)
                && !Boolean.getBoolean("shaderloader.pipelineStatistics");
    }

    boolean computeRasterCapable() {
        return isActive() && atomicInt64 && !softDisabled;
    }

    boolean computeRasterActive() {
        return computeRasterCapable() && PipelineOptions.liveEnabled("farfield.packComputeRaster", true);
    }

    boolean cutoutVisActive() {
        return isActive() && PipelineOptions.liveEnabled("farfield.packVisCutout", true);
    }

    long resolves() { return resolves; }
    long indexedVisDraws() { return indexedVisDraws; }
    long cutoutVisDraws() { return cutoutVisDraws; }
    long softDispatches() { return softDispatches; }
    boolean asyncSoftComputeActive() { return asyncCompute != null && asyncCompute.isPackLiveActive(); }
    long asyncOverlaps() { return asyncCompute != null ? asyncCompute.packOverlaps() : 0L; }
    long asyncFallbacks() { return asyncCompute != null ? asyncCompute.fallbacks() : 0L; }
    long idleReclaims() { return idleReclaims; }
    String failure() { return failure; }
    long visBytes() { return (long) visWidth * visHeight * 16L; }
    long softBytes() {
        return softVisBytes + (softAuxAllocated ? (long) MAX_SOFT_PAYLOADS * 16L + 64L : 0L);
    }

    /**
     * Executes Visibility Raster (Mesh or Indexed) + optional 64-bit Compute Software Rasterizer
     * + Fullscreen Resolve inside the caller's RenderPass, seamlessly resuming the caller's color+depth pass.
     */
    int executeSolidAndResolve(RenderPass pass,
                               String meshSource,
                               int colorVkFormat,
                               int depthVkFormat,
                               boolean runSoftRaster,
                               IntSupplier solidBatchDrawer,
                               Runnable softBatchDispatcher) {
        return executeSolidAndResolve(pass, meshSource, colorVkFormat, depthVkFormat, runSoftRaster,
                null, solidBatchDrawer, softBatchDispatcher);
    }

    int executeSolidAndResolve(RenderPass pass,
                               String meshSource,
                               int colorVkFormat,
                               int depthVkFormat,
                               boolean runSoftRaster,
                               VulkanGpuTimings.Ticket timing,
                               IntSupplier solidBatchDrawer,
                               Runnable softBatchDispatcher) {
        return executeSolidAndResolve(pass, meshSource, colorVkFormat, depthVkFormat, runSoftRaster,
                timing, solidBatchDrawer, null, null, softBatchDispatcher);
    }

    int executeSolidAndResolve(RenderPass pass,
                               String meshSource,
                               int colorVkFormat,
                               int depthVkFormat,
                               boolean runSoftRaster,
                               VulkanGpuTimings.Ticket timing,
                               IntSupplier solidBatchDrawer,
                               IntSupplier cutoutBatchDrawer,
                               boolean[] cutoutHandledOut,
                               Runnable softBatchDispatcher) {
        if (cutoutHandledOut != null && cutoutHandledOut.length > 0) cutoutHandledOut[0] = false;
        if (!isActive() || meshSource == null || !meshSource.contains("FF_PACK_VIS_RESOLVE_FRAG")) {
            return -1;
        }
        if (!(pass instanceof FrontendRenderPassAccessor front)
                || !(front.farfield$backend() instanceof VulkanRenderPassAccess rp)) {
            return -1;
        }
        VulkanRenderPipeline base = rp.farfield$pipeline();
        if (!rp.farfield$hasDepth() || base == null || base.isClosed()) {
            return -1;
        }
        RenderPassDescriptor desc = VulkanPassHooks.descriptor(pass);
        if (desc == null || desc.depthAttachment() == null || desc.colorAttachments().size() != 1) {
            return -1;
        }
        var colorAtt = desc.colorAttachments().get(0);
        if (colorAtt == null
                || !(colorAtt.textureView() instanceof VulkanGpuTextureView colorView)
                || !(desc.depthAttachment().textureView() instanceof VulkanGpuTextureView depthView)
                || colorView.isClosed() || depthView.isClosed()) {
            return -1;
        }
        if (depthView.texture().getFormat().hasStencilAspect()) {
            return -1;
        }
        int w = colorView.getWidth(0);
        int h = colorView.getHeight(0);
        if (w <= 0 || h <= 0 || depthView.getWidth(0) != w || depthView.getHeight(0) != h) {
            return -1;
        }

        boolean effectiveSoft = runSoftRaster && computeRasterActive() && softBatchDispatcher != null;
        boolean asyncSoft = effectiveSoft && asyncCompute != null && asyncCompute.isPackLiveActive()
                && rp.farfield$encoder() instanceof VulkanCommandEncoderAccess
                && depthView.texture() instanceof VulkanGpuTexture;
        boolean effectiveCutout = cutoutBatchDrawer != null && cutoutVisActive() && meshSource.contains("FF_CUTOUT_VIS_PASS");
        int effDepth = depthVkFormat != 0 ? depthVkFormat : VK_FORMAT_D32_SFLOAT;
        ResolvePipeline rpPipe;
        DepthCommitPipeline depthPipe = null;
        SoftRasterPipeline softPipe = null;
        try {
            ensureVisTarget(w, h);
            boolean useMesh = meshShader != null && meshShader.packActive();
            if (useMesh) {
                meshShader.preparePackVisPipeline(base, meshSource, effDepth);
                if (effectiveCutout) {
                    meshShader.preparePackCutoutVisPipeline(base, meshSource, effDepth);
                }
            } else {
                indexedVisPipelineFor(base, meshSource, effDepth);
                if (effectiveCutout) {
                    indexedCutoutVisPipelineFor(base, meshSource, effDepth);
                }
            }
            if (effectiveSoft) {
                ensureSoftBuffers(w, h);
                if (asyncSoft) {
                    ensureSoftRefDepth(w, h, effDepth);
                }
                softPipe = softRasterPipelineFor(base, meshSource);
                depthPipe = depthCommitPipelineFor(effDepth);
            }
            rpPipe = resolvePipelineFor(base, meshSource, colorVkFormat, effectiveSoft);
        } catch (RuntimeException | LinkageError error) {
            disabled = true;
            failure = error.toString();
            FarField.LOGGER.warn("FarField Visibility Buffer setup failed; falling back to direct forward pass", error);
            return -1;
        }

        VkCommandBuffer cmd = rp.farfield$commandBuffer();
        RenderPass.RenderArea area = desc.renderArea();
        long colorViewHandle = colorView.vkImageView();
        long depthViewHandle = depthView.vkImageView();
        long currentVisImage = this.visImage;
        long currentVisView = this.visImageView;
        long currentSoftVis = this.softVisBuffer;
        long currentSoftVisBytes = (long) w * h * 8L;

        KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
        boolean resumed = false;
        int solidDraws = 0;
        int cutoutDraws = 0;
        try {
            if (asyncSoft) {
                VulkanCommandEncoderAccess encoderAccess = (VulkanCommandEncoderAccess) rp.farfield$encoder();
                long depthTexImage = ((VulkanGpuTexture) depthView.texture()).vkImage();
                long seq = asyncCompute.nextSequence();
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    vkCmdFillBuffer(cmd, currentSoftVis, 0L, currentSoftVisBytes, 0);
                    vkCmdUpdateBuffer(cmd, softCounterBuffer, 0L, stack.ints(0, 0x7fffffff, 0, 0));

                    var imgBarriers = VkImageMemoryBarrier.calloc(2, stack);
                    imgBarriers.get(0).sType$Default()
                            .oldLayout(VK_IMAGE_LAYOUT_GENERAL)
                            .newLayout(VK_IMAGE_LAYOUT_GENERAL)
                            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .image(depthTexImage)
                            .srcAccessMask(VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
                            .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT);
                    imgBarriers.get(0).subresourceRange().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1);

                    imgBarriers.get(1).sType$Default()
                            .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                            .newLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .image(softRefDepthImage)
                            .srcAccessMask(0)
                            .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
                    imgBarriers.get(1).subresourceRange().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1);

                    vkCmdPipelineBarrier(cmd,
                            VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                            VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, null, null, imgBarriers);

                    var copyRegion = VkImageCopy.calloc(1, stack);
                    copyRegion.srcSubresource().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 0, 1);
                    copyRegion.dstSubresource().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 0, 1);
                    copyRegion.extent().set(w, h, 1);
                    vkCmdCopyImage(cmd, depthTexImage, VK_IMAGE_LAYOUT_GENERAL, softRefDepthImage, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copyRegion);

                    var postCopyBarrier = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                            .oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                            .newLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .image(softRefDepthImage)
                            .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                            .dstAccessMask(0);
                    postCopyBarrier.subresourceRange().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1);
                    vkCmdPipelineBarrier(cmd,
                            VK_PIPELINE_STAGE_TRANSFER_BIT,
                            VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                            0, null, null, postCopyBarrier);
                }

                // Signal gfxToComputeSem for async compute soft-raster; PACK_VIS_RASTER starts concurrently on graphics queue.
                cmd = encoderAccess.farfield$splitMidFrameSubmit(
                        0L, 0L, 0L,
                        asyncCompute.gfxToComputeSem(), seq, KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);

                VkCommandBuffer computeCmd = asyncCompute.beginCompute(seq);
                if (timing != null && asyncCompute.computeSupportsTimestamps()) {
                    timing.beginCompute(computeCmd, VulkanGpuTimings.Stage.PACK_SOFT_RASTER);
                }
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    bindSoftRasterPass(pass, computeCmd, rp, base, softPipe,
                            softRefDepthView, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, w, h, area, stack);
                }
                try {
                    softBatchDispatcher.run();
                } finally {
                    activeSoftPass.clear();
                }
                if (timing != null && asyncCompute.computeSupportsTimestamps()) {
                    timing.endCompute(computeCmd, VulkanGpuTimings.Stage.PACK_SOFT_RASTER);
                }
                asyncCompute.submitCompute(computeCmd, seq);

                // PACK_VIS_RASTER executes in parallel with soft-raster on computeQueue.
                if (timing != null) timing.beginSpan(cmd, VulkanGpuTimings.Stage.PACK_VIS_RASTER);
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    beginVisRasterPass(cmd, currentVisImage, currentVisView, depthViewHandle, area, w, h, stack);
                }
                solidDraws = solidBatchDrawer.getAsInt();
                if (effectiveCutout) {
                    int cd = cutoutBatchDrawer.getAsInt();
                    if (cd >= 0) {
                        cutoutDraws = cd;
                        cutoutVisDraws += cd;
                        if (cutoutHandledOut != null && cutoutHandledOut.length > 0) cutoutHandledOut[0] = true;
                    }
                }
                KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
                if (timing != null) timing.endSpan(cmd, VulkanGpuTimings.Stage.PACK_VIS_RASTER);

                // Wait for async compute soft-raster completion before reading softVis/softCounter buffers.
                cmd = encoderAccess.farfield$splitMidFrameSubmit(
                        asyncCompute.computeToGfxSem(), seq,
                        KHRSynchronization2.VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT_KHR
                                | KHRSynchronization2.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT_KHR
                                | KHRSynchronization2.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT_KHR
                                | KHRSynchronization2.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT_KHR,
                        0L, 0L, 0L);

                recordSoftDepthCommit(cmd, rp, depthPipe, depthViewHandle, currentSoftVis, currentSoftVisBytes, area, w, h, timing);
            } else {
                if (timing != null) timing.beginSpan(cmd, VulkanGpuTimings.Stage.PACK_VIS_RASTER);
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    if (effectiveSoft) {
                        vkCmdFillBuffer(cmd, currentSoftVis, 0L, currentSoftVisBytes, 0);
                        vkCmdUpdateBuffer(cmd, softCounterBuffer, 0L, stack.ints(0, 0x7fffffff, 0, 0));
                    }
                    beginVisRasterPass(cmd, currentVisImage, currentVisView, depthViewHandle, area, w, h, stack);
                }

                solidDraws = solidBatchDrawer.getAsInt();
                if (effectiveCutout) {
                    int cd = cutoutBatchDrawer.getAsInt();
                    if (cd >= 0) {
                        cutoutDraws = cd;
                        cutoutVisDraws += cd;
                        if (cutoutHandledOut != null && cutoutHandledOut.length > 0) cutoutHandledOut[0] = true;
                    }
                }
                KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
                if (timing != null) timing.endSpan(cmd, VulkanGpuTimings.Stage.PACK_VIS_RASTER);

                if (effectiveSoft) {
                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        var preCompute = VkMemoryBarrier.calloc(1, stack).sType$Default()
                                .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
                                .dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
                        vkCmdPipelineBarrier(cmd,
                                VK_PIPELINE_STAGE_TRANSFER_BIT
                                        | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                                        | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                                0, preCompute, null, null);
                        if (timing != null) timing.beginCompute(cmd, VulkanGpuTimings.Stage.PACK_SOFT_RASTER);
                        bindSoftRasterPass(pass, cmd, rp, base, softPipe,
                                depthView.vkImageView(), VK_IMAGE_LAYOUT_GENERAL, w, h, area, stack);
                    }

                    try {
                        softBatchDispatcher.run();
                    } finally {
                        activeSoftPass.clear();
                    }

                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        if (timing != null) timing.endCompute(cmd, VulkanGpuTimings.Stage.PACK_SOFT_RASTER);
                        var postCompute = VkMemoryBarrier.calloc(1, stack).sType$Default()
                                .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                                .dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
                        vkCmdPipelineBarrier(cmd,
                                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                                VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
                                        | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
                                        | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                                        | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                                0, postCompute, null, null);
                    }
                    recordSoftDepthCommit(cmd, rp, depthPipe, depthViewHandle, currentSoftVis, currentSoftVisBytes, area, w, h, timing);
                }
            }

            try (MemoryStack stack = MemoryStack.stackPush()) {
                var imgBarrier = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                        .oldLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        .newLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .image(currentVisImage)
                        .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
                imgBarrier.subresourceRange().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1);
                var depthMemBarrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                        .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK_ACCESS_SHADER_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_SHADER_READ_BIT
                                | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
                                | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
                vkCmdPipelineBarrier(cmd,
                        VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                                | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                                | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
                                | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                        0, depthMemBarrier, null, imgBarrier);

                if (timing != null) timing.beginSpan(cmd, VulkanGpuTimings.Stage.PACK_VIS_RESOLVE);
                var resColorAtt = VkRenderingAttachmentInfo.calloc(1, stack);
                resColorAtt.get(0).sType$Default()
                        .imageView(colorViewHandle)
                        .imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
                var renderRect = VkRect2D.calloc(stack);
                renderRect.offset().set(area.x(), area.y());
                renderRect.extent().set(area.width(), area.height());
                var resBegin = VkRenderingInfo.calloc(stack).sType$Default()
                        .renderArea(renderRect)
                        .layerCount(1)
                        .pColorAttachments(resColorAtt);
                KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, resBegin);
                setViewportScissor(cmd, w, h, area, stack);

                rp.farfield$bindMeshPipeline(rpPipe.pipeline);
                List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
                var passUniforms = rp.farfield$uniforms();
                int keptCount = rpPipe.baseIndices.length;
                int extraDesc = rpPipe.softSupport ? (rpPipe.softCounterCull ? 5 : 4) : 2;
                var writes = VkWriteDescriptorSet.calloc(keptCount + extraDesc, stack);
                for (int k = 0; k < keptCount; k++) {
                    int idx = rpPipe.baseIndices[k];
                    VulkanMeshShader.writeUniformDescriptor(baseUniforms.get(idx), k, passUniforms.get(idx), rp, writes.get(k), stack);
                }
                var visInfo = VkDescriptorImageInfo.calloc(1, stack)
                        .sampler(nearestSampler).imageView(currentVisView).imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
                writes.get(keptCount).sType$Default().dstBinding(keptCount).dstArrayElement(0).descriptorCount(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(visInfo);
                var depthInfo = VkDescriptorImageInfo.calloc(1, stack)
                        .sampler(nearestSampler).imageView(depthViewHandle).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                writes.get(keptCount + 1).sType$Default().dstBinding(keptCount + 1).dstArrayElement(0).descriptorCount(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(depthInfo);
                if (rpPipe.softSupport) {
                    var svInfo = VkDescriptorBufferInfo.calloc(1, stack).buffer(currentSoftVis).offset(0L).range(currentSoftVisBytes);
                    writes.get(keptCount + 2).sType$Default().dstBinding(keptCount + 2).dstArrayElement(0).descriptorCount(1)
                            .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(svInfo);
                    var spInfo = VkDescriptorBufferInfo.calloc(1, stack).buffer(softPayloadBuffer).offset(0L).range((long) MAX_SOFT_PAYLOADS * 16L);
                    writes.get(keptCount + 3).sType$Default().dstBinding(keptCount + 3).dstArrayElement(0).descriptorCount(1)
                            .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(spInfo);
                    if (rpPipe.softCounterCull) {
                        var scInfo = VkDescriptorBufferInfo.calloc(1, stack).buffer(softCounterBuffer).offset(0L).range(16L);
                        writes.get(keptCount + 4).sType$Default().dstBinding(keptCount + 4).dstArrayElement(0).descriptorCount(1)
                                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(scInfo);
                    }
                    vkCmdPushConstants(cmd, rpPipe.layout, VK_SHADER_STAGE_FRAGMENT_BIT, 0,
                            stack.ints(w, 1));
                }
                KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, rpPipe.layout, 0, writes);
                vkCmdDraw(cmd, 3, 1, 0, 0);
                KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
                if (timing != null) timing.endSpan(cmd, VulkanGpuTimings.Stage.PACK_VIS_RESOLVE);
            }

            resumeCallerPass(cmd, rp, colorViewHandle, depthViewHandle, area, w, h);
            resumed = true;
            resolves++;
            return solidDraws + cutoutDraws;
        } finally {
            if (!resumed) {
                resumeCallerPass(cmd, rp, colorViewHandle, depthViewHandle, area, w, h);
            }
        }
    }

    private long currentVisImageDummyBuffer() {
        ensureSoftBuffers(Math.max(1, visWidth), Math.max(1, visHeight));
        return softCounterBuffer;
    }

    boolean drawIndexedVisSplitBatch(RenderPass pass,
                                     String meshSource,
                                     int depthVkFormat,
                                     VulkanQuadIndexing quadIndexing,
                                     VulkanVisibility.NativeBuffer solidDraws,
                                     VulkanVisibility.NativeBuffer splitCounts,
                                     VulkanVisibility.NativeBuffer transitions,
                                     VulkanGpuBuffer instancesBuf,
                                     long instanceByteOffset,
                                     int first,
                                     int maximum,
                                     long splitCounterOffset) {
        return drawIndexedVisSplitBatch(pass, meshSource, depthVkFormat, false, quadIndexing,
                solidDraws, splitCounts, transitions, instancesBuf, instanceByteOffset, first, maximum, splitCounterOffset);
    }

    boolean drawIndexedVisSplitBatch(RenderPass pass,
                                     String meshSource,
                                     int depthVkFormat,
                                     boolean cutout,
                                     VulkanQuadIndexing quadIndexing,
                                     VulkanVisibility.NativeBuffer solidDraws,
                                     VulkanVisibility.NativeBuffer splitCounts,
                                     VulkanVisibility.NativeBuffer transitions,
                                     VulkanGpuBuffer instancesBuf,
                                     long instanceByteOffset,
                                     int first,
                                     int maximum,
                                     long splitCounterOffset) {
        if (!isActive() || meshSource == null || quadIndexing == null || solidDraws == null
                || splitCounts == null || transitions == null || instancesBuf == null) {
            return false;
        }
        if (!(pass instanceof FrontendRenderPassAccessor front)
                || !(front.farfield$backend() instanceof VulkanRenderPassAccess rp)) {
            return false;
        }
        VulkanRenderPipeline base = rp.farfield$pipeline();
        if (!rp.farfield$hasDepth() || base == null || base.isClosed()) {
            return false;
        }
        long transAddr = transitions.deviceAddress();
        long instBaseAddr = VulkanBda.bufferAddress(device, instancesBuf);
        if (transAddr == 0L || instBaseAddr == 0L) {
            return false;
        }
        long instAddr = instBaseAddr + instanceByteOffset;
        int effDepth = depthVkFormat != 0 ? depthVkFormat : VK_FORMAT_D32_SFLOAT;
        try {
            IndexedVisPipeline vp = cutout
                    ? indexedCutoutVisPipelineFor(base, meshSource, effDepth)
                    : indexedVisPipelineFor(base, meshSource, effDepth);
            boolean newlyBound = rp.farfield$bindMeshPipeline(vp.pipeline);
            var passUniforms = rp.farfield$uniforms();
            long pagesAddr = 0L, slab0Addr = 0L, slab1Addr = 0L, slab2Addr = 0L, slab3Addr = 0L;
            boolean bdaGeometryOk = false;
            if (vp.bankUniformIndices != null) {
                pagesAddr = VulkanMeshShader.resolveSliceBda(device, passUniforms, vp.bankUniformIndices[0]);
                slab0Addr = VulkanMeshShader.resolveSliceBda(device, passUniforms, vp.bankUniformIndices[1]);
                slab1Addr = VulkanMeshShader.resolveSliceBda(device, passUniforms, vp.bankUniformIndices[2]);
                slab2Addr = VulkanMeshShader.resolveSliceBda(device, passUniforms, vp.bankUniformIndices[3]);
                slab3Addr = VulkanMeshShader.resolveSliceBda(device, passUniforms, vp.bankUniformIndices[4]);
                bdaGeometryOk = pagesAddr != 0L && slab0Addr != 0L && slab1Addr != 0L && slab2Addr != 0L && slab3Addr != 0L;
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
                VkCommandBuffer cmd = rp.farfield$commandBuffer();
                if (newlyBound || vp.bankUniformIndices == null) {
                    var writes = VkWriteDescriptorSet.calloc(baseUniforms.size(), stack);
                    VulkanMeshShader.pushBaseUniforms(baseUniforms, rp, writes, stack);
                    KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, vp.layout, 0, writes);
                } else if (!bdaGeometryOk) {
                    var writes = VkWriteDescriptorSet.calloc(vp.bankUniformIndices.length, stack);
                    VulkanMeshShader.pushBankUniforms(baseUniforms, vp.bankUniformIndices, rp, writes, stack);
                    KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, vp.layout, 0, writes);
                }

                int pushFlags = bdaGeometryOk ? 8 : 0;
                ByteBuffer pc = stack.malloc(PACK_PUSH_CONSTANT_BYTES).order(ByteOrder.nativeOrder());
                pc.putInt(0).putInt(0);
                pc.putInt((int) transAddr).putInt((int) (transAddr >>> 32));
                pc.putInt((int) instAddr).putInt((int) (instAddr >>> 32));
                pc.putInt(0).putInt(0);
                pc.putInt(0).putInt(pushFlags);
                pc.putInt((int) pagesAddr).putInt((int) (pagesAddr >>> 32));
                pc.putInt((int) slab0Addr).putInt((int) (slab0Addr >>> 32));
                pc.putInt((int) slab1Addr).putInt((int) (slab1Addr >>> 32));
                pc.putInt((int) slab2Addr).putInt((int) (slab2Addr >>> 32));
                pc.putInt((int) slab3Addr).putInt((int) (slab3Addr >>> 32));
                pc.flip();
                vkCmdPushConstants(cmd, vp.layout, VK_SHADER_STAGE_VERTEX_BIT, 0, pc);
                if (newlyBound) {
                    vkCmdBindIndexBuffer(cmd, quadIndexing.indexVkBuffer(), 0L, VK_INDEX_TYPE_UINT32);
                }
                vkCmdDrawIndexedIndirectCount(
                        cmd,
                        solidDraws.vkBuffer(), (long) first * 20L,
                        splitCounts.vkBuffer(), splitCounterOffset,
                        maximum, 20);
                indexedVisDraws++;
                return true;
            }
        } catch (RuntimeException | LinkageError error) {
            disabled = true;
            failure = error.toString();
            FarField.LOGGER.warn("FarField Indexed Visibility pass failed; falling back to forward draws", error);
            rp.farfield$restorePipeline();
            return false;
        }
    }

    private static final class SoftPassState {
        boolean active;
        RenderPass pass;
        VulkanRenderPassAccess rp;
        SoftRasterPipeline sp;
        VkCommandBuffer cmd;
        int w;
        int packedMinXY, packedMaxXY;

        void set(RenderPass pass, VulkanRenderPassAccess rp, SoftRasterPipeline sp,
                 VkCommandBuffer cmd, int w, int h, RenderPass.RenderArea area) {
            this.active = true;
            this.pass = pass;
            this.rp = rp;
            this.sp = sp;
            this.cmd = cmd;
            this.w = w;
            int minX = Math.max(0, area.x());
            int minY = Math.max(0, area.y());
            int maxX = Math.max(minX, Math.min(w - 1, area.x() + area.width() - 1));
            int maxY = Math.max(minY, Math.min(h - 1, area.y() + area.height() - 1));
            this.packedMinXY = (minX & 0xffff) | ((minY & 0xffff) << 16);
            this.packedMaxXY = (maxX & 0xffff) | ((maxY & 0xffff) << 16);
        }

        void clear() {
            active = false;
            pass = null;
            rp = null;
            sp = null;
            cmd = null;
        }
    }

    private final SoftPassState activeSoftPass = new SoftPassState();

    private void beginVisRasterPass(VkCommandBuffer cmd,
                                    long currentVisImage,
                                    long currentVisView,
                                    long depthViewHandle,
                                    RenderPass.RenderArea area,
                                    int w,
                                    int h,
                                    MemoryStack stack) {
        var imgBarrier = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                .newLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .image(currentVisImage)
                .srcAccessMask(0)
                .dstAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
        imgBarrier.subresourceRange().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1);
        var depthMemBarrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                .srcAccessMask(VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
        vkCmdPipelineBarrier(cmd,
                VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                0, depthMemBarrier, null, imgBarrier);

        var clearZero = VkClearValue.calloc(stack);
        clearZero.color().uint32().put(0, 0).put(1, 0).put(2, 0).put(3, 0);
        var visColorAtt = VkRenderingAttachmentInfo.calloc(1, stack);
        visColorAtt.get(0).sType$Default()
                .imageView(currentVisView)
                .imageLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
                .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                .clearValue(clearZero);
        var visDepthAtt = VkRenderingAttachmentInfo.calloc(stack).sType$Default()
                .imageView(depthViewHandle)
                .imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
        var renderRect = VkRect2D.calloc(stack);
        renderRect.offset().set(area.x(), area.y());
        renderRect.extent().set(area.width(), area.height());
        var visBegin = VkRenderingInfo.calloc(stack).sType$Default()
                .renderArea(renderRect)
                .layerCount(1)
                .pColorAttachments(visColorAtt)
                .pDepthAttachment(visDepthAtt);
        KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, visBegin);
        setViewportScissor(cmd, w, h, area, stack);
    }

    private void recordSoftDepthCommit(VkCommandBuffer cmd,
                                       VulkanRenderPassAccess rp,
                                       DepthCommitPipeline depthPipe,
                                       long depthViewHandle,
                                       long currentSoftVis,
                                       long currentSoftVisBytes,
                                       RenderPass.RenderArea area,
                                       int w,
                                       int h,
                                       VulkanGpuTimings.Ticket timing) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var depthCommitBarrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT | VK_ACCESS_SHADER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
            vkCmdPipelineBarrier(cmd,
                    VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
                            | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                    0, depthCommitBarrier, null, null);
            if (timing != null) timing.beginSpan(cmd, VulkanGpuTimings.Stage.PACK_SOFT_DEPTH_COMMIT);
            var commitDepthAtt = VkRenderingAttachmentInfo.calloc(stack).sType$Default()
                    .imageView(depthViewHandle)
                    .imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                    .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                    .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
            var renderRect = VkRect2D.calloc(stack);
            renderRect.offset().set(area.x(), area.y());
            renderRect.extent().set(area.width(), area.height());
            var commitBegin = VkRenderingInfo.calloc(stack).sType$Default()
                    .renderArea(renderRect)
                    .layerCount(1)
                    .pDepthAttachment(commitDepthAtt);
            KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, commitBegin);
            setViewportScissor(cmd, w, h, area, stack);

            rp.farfield$bindMeshPipeline(depthPipe.pipeline);
            var writes = VkWriteDescriptorSet.calloc(2, stack);
            var bufInfo = VkDescriptorBufferInfo.calloc(1, stack)
                    .buffer(currentSoftVis).offset(0L).range(currentSoftVisBytes);
            writes.get(0).sType$Default().dstBinding(0).dstArrayElement(0).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(bufInfo);
            var cntInfo = VkDescriptorBufferInfo.calloc(1, stack)
                    .buffer(softCounterBuffer).offset(0L).range(16L);
            writes.get(1).sType$Default().dstBinding(1).dstArrayElement(0).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(cntInfo);
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, depthPipe.layout, 0, writes);
            vkCmdPushConstants(cmd, depthPipe.layout,
                    VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, stack.ints(w, h));
            vkCmdDraw(cmd, 6, 1, 0, 0);
            KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
            if (timing != null) timing.endSpan(cmd, VulkanGpuTimings.Stage.PACK_SOFT_DEPTH_COMMIT);
        }
    }

    private void bindSoftRasterPass(RenderPass pass,
                                    VkCommandBuffer cmd,
                                    VulkanRenderPassAccess rp,
                                    VulkanRenderPipeline base,
                                    SoftRasterPipeline sp,
                                    long depthViewHandle,
                                    int depthImageLayout,
                                    int w,
                                    int h,
                                    RenderPass.RenderArea area,
                                    MemoryStack stack) {
        activeSoftPass.set(pass, rp, sp, cmd, w, h, area);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, sp.pipeline);
        List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
        var passUniforms = rp.farfield$uniforms();
        int keptCount = sp.keptIndices.length;
        var writes = VkWriteDescriptorSet.calloc(keptCount + 4, stack);
        for (int k = 0; k < keptCount; k++) {
            int idx = sp.keptIndices[k];
            VulkanMeshShader.writeUniformDescriptor(baseUniforms.get(idx), k, passUniforms.get(idx), rp, writes.get(k), stack);
        }
        var depthInfo = VkDescriptorImageInfo.calloc(1, stack)
                .sampler(nearestSampler).imageView(depthViewHandle).imageLayout(depthImageLayout);
        writes.get(keptCount).sType$Default().dstBinding(keptCount).dstArrayElement(0).descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(depthInfo);
        var svInfo = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer(softVisBuffer).offset(0L).range((long) w * h * 8L);
        writes.get(keptCount + 1).sType$Default().dstBinding(keptCount + 1).dstArrayElement(0).descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(svInfo);
        var spInfo = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer(softPayloadBuffer).offset(0L).range((long) MAX_SOFT_PAYLOADS * 16L);
        writes.get(keptCount + 2).sType$Default().dstBinding(keptCount + 2).dstArrayElement(0).descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(spInfo);
        var scInfo = VkDescriptorBufferInfo.calloc(1, stack)
                .buffer(softCounterBuffer).offset(0L).range(16L);
        writes.get(keptCount + 3).sType$Default().dstBinding(keptCount + 3).dstArrayElement(0).descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(scInfo);
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, sp.layout, 0, writes);
    }

    boolean dispatchSoftRasterBatch(RenderPass pass,
                                    String meshSource,
                                    VulkanVisibility.NativeBuffer softIndirect,
                                    VulkanVisibility.NativeBuffer softTiles,
                                    VulkanVisibility.NativeBuffer transitions,
                                    VulkanGpuBuffer instancesBuf,
                                    long instanceByteOffset,
                                    int batchSlot) {
        if (!computeRasterActive() || meshSource == null || softIndirect == null
                || softTiles == null || transitions == null || instancesBuf == null) {
            return false;
        }
        long tilesAddr = softTiles.deviceAddress();
        long metaAddr = softIndirect.deviceAddress();
        long transAddr = transitions.deviceAddress();
        long instBaseAddr = VulkanBda.bufferAddress(device, instancesBuf);
        if (tilesAddr == 0L || metaAddr == 0L || transAddr == 0L || instBaseAddr == 0L) {
            return false;
        }
        long instAddr = instBaseAddr + instanceByteOffset;
        try {
            VulkanRenderPassAccess rp;
            SoftRasterPipeline sp;
            VkCommandBuffer cmd;
            int w, packedMinXY, packedMaxXY;
            if (activeSoftPass.active && activeSoftPass.pass == pass) {
                rp = activeSoftPass.rp;
                sp = activeSoftPass.sp;
                cmd = activeSoftPass.cmd;
                w = activeSoftPass.w;
                packedMinXY = activeSoftPass.packedMinXY;
                packedMaxXY = activeSoftPass.packedMaxXY;
            } else {
                if (!(pass instanceof FrontendRenderPassAccessor front)
                        || !(front.farfield$backend() instanceof VulkanRenderPassAccess rpBackend)) {
                    return false;
                }
                rp = rpBackend;
                VulkanRenderPipeline base = rp.farfield$pipeline();
                RenderPassDescriptor desc = VulkanPassHooks.descriptor(pass);
                if (base == null || base.isClosed() || desc == null || desc.depthAttachment() == null
                        || !(desc.depthAttachment().textureView() instanceof VulkanGpuTextureView depthView)) {
                    return false;
                }
                w = depthView.getWidth(0);
                int h = depthView.getHeight(0);
                sp = softRasterPipelineFor(base, meshSource);
                cmd = rp.farfield$commandBuffer();
                RenderPass.RenderArea area = desc.renderArea();
                int minX = Math.max(0, area.x());
                int minY = Math.max(0, area.y());
                int maxX = Math.max(minX, Math.min(w - 1, area.x() + area.width() - 1));
                int maxY = Math.max(minY, Math.min(h - 1, area.y() + area.height() - 1));
                packedMinXY = (minX & 0xffff) | ((minY & 0xffff) << 16);
                packedMaxXY = (maxX & 0xffff) | ((maxY & 0xffff) << 16);
            }
            var passUniforms = rp.farfield$uniforms();
            long pagesAddr = VulkanMeshShader.resolveSliceBda(device, passUniforms, sp.bankUniformIndices[0]);
            long slab0Addr = VulkanMeshShader.resolveSliceBda(device, passUniforms, sp.bankUniformIndices[1]);
            long slab1Addr = VulkanMeshShader.resolveSliceBda(device, passUniforms, sp.bankUniformIndices[2]);
            long slab2Addr = VulkanMeshShader.resolveSliceBda(device, passUniforms, sp.bankUniformIndices[3]);
            long slab3Addr = VulkanMeshShader.resolveSliceBda(device, passUniforms, sp.bankUniformIndices[4]);
            boolean bdaGeometryOk = pagesAddr != 0L && slab0Addr != 0L && slab1Addr != 0L && slab2Addr != 0L && slab3Addr != 0L;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                ByteBuffer pc = stack.malloc(SOFT_PUSH_CONSTANT_BYTES).order(ByteOrder.nativeOrder());
                pc.putInt((int) tilesAddr).putInt((int) (tilesAddr >>> 32));
                pc.putInt((int) transAddr).putInt((int) (transAddr >>> 32));
                pc.putInt((int) instAddr).putInt((int) (instAddr >>> 32));
                pc.putInt((int) metaAddr).putInt((int) (metaAddr >>> 32));
                pc.putInt(batchSlot).putInt(bdaGeometryOk ? 8 : 0);
                pc.putInt((int) pagesAddr).putInt((int) (pagesAddr >>> 32));
                pc.putInt((int) slab0Addr).putInt((int) (slab0Addr >>> 32));
                pc.putInt((int) slab1Addr).putInt((int) (slab1Addr >>> 32));
                pc.putInt((int) slab2Addr).putInt((int) (slab2Addr >>> 32));
                pc.putInt((int) slab3Addr).putInt((int) (slab3Addr >>> 32));
                pc.putInt(w);
                pc.putInt(MAX_SOFT_PAYLOADS);
                pc.putInt(packedMinXY);
                pc.putInt(packedMaxXY);
                pc.flip();
                vkCmdPushConstants(cmd, sp.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                vkCmdDispatchIndirect(cmd, softIndirect.vkBuffer(), (1L + batchSlot * 2L) * 16L);
                softDispatches++;
                return true;
            }
        } catch (RuntimeException | LinkageError error) {
            softDisabled = true;
            failure = error.toString();
            FarField.LOGGER.warn("FarField Compute Software Rasterizer dispatch failed; disabling Scheme D", error);
            return false;
        }
    }

    private static void setViewportScissor(VkCommandBuffer cmd, int w, int h, RenderPass.RenderArea area, MemoryStack stack) {
        var viewport = VkViewport.calloc(1, stack)
                .x(0.0f).y(0.0f).width(w).height(h).minDepth(0.0f).maxDepth(1.0f);
        vkCmdSetViewport(cmd, 0, viewport);
        var scissor = VkRect2D.calloc(1, stack);
        scissor.offset().set(area.x(), area.y());
        scissor.extent().set(area.width(), area.height());
        vkCmdSetScissor(cmd, 0, scissor);
    }

    private static void resumeCallerPass(VkCommandBuffer cmd,
                                         VulkanRenderPassAccess rp,
                                         long colorViewHandle,
                                         long depthViewHandle,
                                         RenderPass.RenderArea area,
                                         int w,
                                         int h) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var memBarrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT)
                    .dstAccessMask(VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
                            | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                            | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                            | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
            vkCmdPipelineBarrier(cmd,
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
                    VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                            | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                            | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                    0, memBarrier, null, null);

            var colorAtt = VkRenderingAttachmentInfo.calloc(1, stack);
            colorAtt.get(0).sType$Default()
                    .imageView(colorViewHandle)
                    .imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                    .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                    .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
            var depthAtt = VkRenderingAttachmentInfo.calloc(stack).sType$Default()
                    .imageView(depthViewHandle)
                    .imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                    .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                    .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
            var renderRect = VkRect2D.calloc(stack);
            renderRect.offset().set(area.x(), area.y());
            renderRect.extent().set(area.width(), area.height());
            var beginInfo = VkRenderingInfo.calloc(stack).sType$Default()
                    .renderArea(renderRect)
                    .layerCount(1)
                    .pColorAttachments(colorAtt)
                    .pDepthAttachment(depthAtt);
            KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, beginInfo);
            setViewportScissor(cmd, w, h, area, stack);
        }
        rp.farfield$restorePipeline();
    }

    private void ensureVisTarget(int width, int height) {
        lastUsedNanos = System.nanoTime();
        if (visImage != 0L && visImageView != 0L && visWidth == width && visHeight == height) {
            return;
        }
        long nextImage = 0L, nextAlloc = 0L, nextView = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var imgInfo = VkImageCreateInfo.calloc(stack).sType$Default()
                    .imageType(VK_IMAGE_TYPE_2D)
                    .format(VK_FORMAT_R32G32B32A32_UINT)
                    .mipLevels(1)
                    .arrayLayers(1)
                    .samples(VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK_IMAGE_TILING_OPTIMAL)
                    .usage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                    .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            imgInfo.extent().set(width, height, 1);

            var allocCreate = VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
            var pImg = stack.mallocLong(1);
            var pAlloc = stack.mallocPointer(1);
            VulkanVisibility.check(Vma.vmaCreateImage(device.vma(), imgInfo, allocCreate, pImg, pAlloc, null),
                    "allocate visibility buffer image");
            nextImage = pImg.get(0);
            nextAlloc = pAlloc.get(0);

            var viewInfo = VkImageViewCreateInfo.calloc(stack).sType$Default()
                    .image(nextImage)
                    .viewType(VK_IMAGE_VIEW_TYPE_2D)
                    .format(VK_FORMAT_R32G32B32A32_UINT);
            viewInfo.subresourceRange().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1);
            var pView = stack.mallocLong(1);
            VulkanVisibility.check(vkCreateImageView(device.vkDevice(), viewInfo, null, pView),
                    "create visibility buffer image view");
            nextView = pView.get(0);
        } catch (RuntimeException | Error err) {
            if (nextView != 0L) vkDestroyImageView(device.vkDevice(), nextView, null);
            if (nextImage != 0L) Vma.vmaDestroyImage(device.vma(), nextImage, nextAlloc);
            throw err;
        }
        retireVisTarget();
        visImage = nextImage;
        visAllocation = nextAlloc;
        visImageView = nextView;
        visWidth = width;
        visHeight = height;
    }

    private void ensureSoftBuffers(int width, int height) {
        lastUsedNanos = System.nanoTime();
        if (!softAuxAllocated) {
            long[] p = createDeviceStorageBuffer((long) MAX_SOFT_PAYLOADS * 16L, "soft raster payloads");
            softPayloadBuffer = p[0];
            softPayloadAllocation = p[1];
            long[] c = createDeviceStorageBuffer(64L, "soft raster counter");
            softCounterBuffer = c[0];
            softCounterAllocation = c[1];
            softAuxAllocated = true;
        }
        long needBytes = Math.max(64L, (long) width * height * 8L);
        if (softVisBuffer != 0L && softVisBytes >= needBytes) {
            return;
        }
        long[] v = createDeviceStorageBuffer(needBytes, "soft visibility buffer");
        retireSoftVisBuffer();
        softVisBuffer = v[0];
        softVisAllocation = v[1];
        softVisBytes = needBytes;
    }

    private long[] createDeviceStorageBuffer(long bytes, String label) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var info = VkBufferCreateInfo.calloc(stack).sType$Default()
                    .size(bytes)
                    .usage(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT);
            int[] fams = VulkanAsyncCompute.concurrentFamilies(device);
            if (fams != null) {
                info.sharingMode(VK_SHARING_MODE_CONCURRENT).pQueueFamilyIndices(stack.ints(fams[0], fams[1]));
            } else {
                info.sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            }
            var alloc = VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
            var handle = stack.mallocLong(1);
            var allocation = stack.mallocPointer(1);
            VulkanVisibility.check(Vma.vmaCreateBuffer(device.vma(), info, alloc, handle, allocation, null),
                    "allocate " + label);
            return new long[]{handle.get(0), allocation.get(0)};
        }
    }

    private void ensureSoftRefDepth(int width, int height, int vkFormat) {
        long usedAt = System.nanoTime();
        lastUsedNanos = usedAt;
        lastSoftRefDepthUsedNanos = usedAt;
        if (softRefDepthImage != 0L && softRefDepthView != 0L
                && softRefDepthWidth == width && softRefDepthHeight == height && softRefDepthFormat == vkFormat) {
            return;
        }
        long nextImage = 0L, nextAlloc = 0L, nextView = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var imgInfo = VkImageCreateInfo.calloc(stack).sType$Default()
                    .imageType(VK_IMAGE_TYPE_2D)
                    .format(vkFormat)
                    .mipLevels(1)
                    .arrayLayers(1)
                    .samples(VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK_IMAGE_TILING_OPTIMAL)
                    .usage(VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                    .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            int[] fams = VulkanAsyncCompute.concurrentFamilies(device);
            if (fams != null) {
                imgInfo.sharingMode(VK_SHARING_MODE_CONCURRENT).pQueueFamilyIndices(stack.ints(fams[0], fams[1]));
            } else {
                imgInfo.sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            }
            imgInfo.extent().set(width, height, 1);

            var allocCreate = VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE);
            var pImg = stack.mallocLong(1);
            var pAlloc = stack.mallocPointer(1);
            VulkanVisibility.check(Vma.vmaCreateImage(device.vma(), imgInfo, allocCreate, pImg, pAlloc, null),
                    "allocate soft ref depth image");
            nextImage = pImg.get(0);
            nextAlloc = pAlloc.get(0);

            var viewInfo = VkImageViewCreateInfo.calloc(stack).sType$Default()
                    .image(nextImage)
                    .viewType(VK_IMAGE_VIEW_TYPE_2D)
                    .format(vkFormat);
            viewInfo.subresourceRange().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1);
            var pView = stack.mallocLong(1);
            VulkanVisibility.check(vkCreateImageView(device.vkDevice(), viewInfo, null, pView),
                    "create soft ref depth view");
            nextView = pView.get(0);
        } catch (RuntimeException | Error err) {
            if (nextView != 0L) vkDestroyImageView(device.vkDevice(), nextView, null);
            if (nextImage != 0L) Vma.vmaDestroyImage(device.vma(), nextImage, nextAlloc);
            throw err;
        }
        retireSoftRefDepth();
        softRefDepthImage = nextImage;
        softRefDepthAllocation = nextAlloc;
        softRefDepthView = nextView;
        softRefDepthWidth = width;
        softRefDepthHeight = height;
        softRefDepthFormat = vkFormat;
    }

    private void retireSoftRefDepth() {
        long oldView = softRefDepthView;
        long oldImage = softRefDepthImage;
        long oldAlloc = softRefDepthAllocation;
        softRefDepthView = 0L;
        softRefDepthImage = 0L;
        softRefDepthAllocation = 0L;
        softRefDepthWidth = 0;
        softRefDepthHeight = 0;
        softRefDepthFormat = 0;
        if (oldView != 0L || oldImage != 0L) {
            device.createCommandEncoder().queueForDestroy(() -> {
                if (oldView != 0L) vkDestroyImageView(device.vkDevice(), oldView, null);
                if (oldImage != 0L) Vma.vmaDestroyImage(device.vma(), oldImage, oldAlloc);
            });
        }
    }

    private void retireVisTarget() {
        long oldView = visImageView;
        long oldImage = visImage;
        long oldAlloc = visAllocation;
        visImageView = 0L;
        visImage = 0L;
        visAllocation = 0L;
        visWidth = 0;
        visHeight = 0;
        if (oldView != 0L || oldImage != 0L) {
            device.createCommandEncoder().queueForDestroy(() -> {
                if (oldView != 0L) vkDestroyImageView(device.vkDevice(), oldView, null);
                if (oldImage != 0L) Vma.vmaDestroyImage(device.vma(), oldImage, oldAlloc);
            });
        }
    }

    private void retireSoftVisBuffer() {
        long oldBuf = softVisBuffer;
        long oldAlloc = softVisAllocation;
        softVisBuffer = 0L;
        softVisAllocation = 0L;
        softVisBytes = 0L;
        if (oldBuf != 0L) {
            device.createCommandEncoder().queueForDestroy(() -> Vma.vmaDestroyBuffer(device.vma(), oldBuf, oldAlloc));
        }
    }

    private void retireSoftAuxBuffers() {
        long oldPayloadBuf = softPayloadBuffer, oldPayloadAlloc = softPayloadAllocation;
        long oldCounterBuf = softCounterBuffer, oldCounterAlloc = softCounterAllocation;
        softPayloadBuffer = softPayloadAllocation = softCounterBuffer = softCounterAllocation = 0L;
        softAuxAllocated = false;
        if (oldPayloadBuf != 0L || oldCounterBuf != 0L) {
            device.createCommandEncoder().queueForDestroy(() -> {
                if (oldPayloadBuf != 0L) Vma.vmaDestroyBuffer(device.vma(), oldPayloadBuf, oldPayloadAlloc);
                if (oldCounterBuf != 0L) Vma.vmaDestroyBuffer(device.vma(), oldCounterBuf, oldCounterAlloc);
            });
        }
    }

    static boolean shouldReclaimIdle(boolean hasResources, long lastUsedNanos, long nowNanos, long thresholdNanos) {
        return thresholdNanos > 0L && hasResources && (nowNanos - lastUsedNanos) >= thresholdNanos;
    }

    boolean hasAllocatedTargets() {
        return visImage != 0L || softVisBuffer != 0L || softAuxAllocated || softRefDepthImage != 0L;
    }

    boolean reclaimIdleTargets(long nowNanos, long idleThresholdNanos) {
        if (closed || idleThresholdNanos <= 0L) return false;
        if (shouldReclaimIdle(hasAllocatedTargets(), lastUsedNanos, nowNanos, idleThresholdNanos)) {
            retireVisTarget();
            retireSoftVisBuffer();
            retireSoftAuxBuffers();
            retireSoftRefDepth();
            idleReclaims++;
            return true;
        }
        if (shouldReclaimIdle(softRefDepthImage != 0L, lastSoftRefDepthUsedNanos, nowNanos, idleThresholdNanos)) {
            retireSoftRefDepth();
            idleReclaims++;
            return true;
        }
        return false;
    }

    private IndexedVisPipeline indexedVisPipelineFor(VulkanRenderPipeline base, String meshSource, int depthVkFormat) {
        return indexedVisPipelineFor(indexedVisPipelines, base, meshSource, depthVkFormat, false);
    }

    private IndexedVisPipeline indexedCutoutVisPipelineFor(VulkanRenderPipeline base, String meshSource, int depthVkFormat) {
        return indexedVisPipelineFor(indexedCutoutVisPipelines, base, meshSource, depthVkFormat, true);
    }

    private IndexedVisPipeline indexedVisPipelineFor(IdentityHashMap<VulkanRenderPipeline, IndexedVisPipeline> map,
                                                     VulkanRenderPipeline base, String meshSource, int depthVkFormat, boolean cutout) {
        IndexedVisPipeline existing = map.get(base);
        if (existing != null && existing.depthVkFormat == depthVkFormat
                && (meshSource == existing.source || meshSource.equals(existing.source))) {
            return existing;
        }
        var it = map.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (entry.getKey().isClosed()) {
                it.remove();
                IndexedVisPipeline dead = entry.getValue();
                device.createCommandEncoder().queueForDestroy(dead::destroy);
            }
        }
        if (existing != null) {
            map.remove(base);
            device.createCommandEncoder().queueForDestroy(existing::destroy);
        }
        IndexedVisPipeline created = createIndexedVisPipeline(base, meshSource, depthVkFormat, cutout);
        map.put(base, created);
        return created;
    }

    private IndexedVisPipeline createIndexedVisPipeline(VulkanRenderPipeline base, String meshSource, int depthVkFormat, boolean cutout) {
        List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
        int baseCount = baseUniforms.size();
        if (baseCount > maxPushDescriptors) {
            throw new IllegalStateException("Indexed vis push descriptor count " + baseCount + " exceeds " + maxPushDescriptors);
        }
        Map<String, String> commonDefines = new HashMap<>();
        commonDefines.put("LOD_SHADER_PACK", "1");
        commonDefines.put("LOD_PACK_MATERIAL", "1");
        commonDefines.put("LOD_PAGED_GEOMETRY", "1");
        if (cutout) commonDefines.put("FF_CUTOUT_VIS_PASS", "1");
        else commonDefines.put("LOD_EARLY_Z_SOLID", "1");
        commonDefines.put("FF_VISIBILITY_BUFFER", "1");
        commonDefines.put("FF_INDEXED_VIS_PASS", "1");
        int[] bankIndices = new int[5];
        int bankFound = 0;
        for (int i = 0; i < baseCount; i++) {
            String uName = baseUniforms.get(i).name();
            commonDefines.put("BIND_" + VulkanMeshShader.sanitizeBindName(uName), Integer.toString(i));
            if ("LodCamera".equals(uName)) {
                commonDefines.put("LOD_CAMERA_UNIFORM", "1");
            }
            switch (uName) {
                case "GeometryPages" -> { bankIndices[0] = i; bankFound++; }
                case "QuadRecords0" -> { bankIndices[1] = i; bankFound++; }
                case "QuadRecords1" -> { bankIndices[2] = i; bankFound++; }
                case "QuadRecords2" -> { bankIndices[3] = i; bankFound++; }
                case "QuadRecords3" -> { bankIndices[4] = i; bankFound++; }
                default -> { }
            }
        }
        int[] resolvedBankIndices = bankFound == 5 ? bankIndices : null;
        Map<String, String> vertDefines = new HashMap<>(commonDefines);
        vertDefines.put("FF_PACK_INDEXED_VIS_VERT", "1");
        Map<String, String> fragDefines = new HashMap<>(commonDefines);
        fragDefines.put("FF_PACK_FRAGMENT_STAGE", "1");

        long vertMod = 0L, fragMod = 0L, descLayout = 0L, pipeLayout = 0L, vkPipeline = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var out = stack.mallocLong(1);
            ByteBuffer vertSpv = VulkanMeshShader.compilePackMeshSpirv(
                    meshSource, Shaderc.shaderc_glsl_vertex_shader, "pack_indexed_vis.vert", vertDefines);
            VulkanVisibility.check(vkCreateShaderModule(device.vkDevice(),
                    VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(vertSpv), null, out),
                    "create indexed vis vertex module");
            vertMod = out.get(0);

            ByteBuffer fragSpv = VulkanMeshShader.compilePackMeshSpirv(
                    meshSource, Shaderc.shaderc_glsl_fragment_shader, "pack_indexed_vis.frag", fragDefines);
            VulkanVisibility.check(vkCreateShaderModule(device.vkDevice(),
                    VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(fragSpv), null, out),
                    "create indexed vis fragment module");
            fragMod = out.get(0);

            var bindings = VkDescriptorSetLayoutBinding.calloc(baseCount, stack);
            int sharedStages = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
            for (int i = 0; i < baseCount; i++) {
                int descType = switch (baseUniforms.get(i).type()) {
                    case UNIFORM_BUFFER -> VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
                    case COMBINED_IMAGE_SAMPLER -> VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                    case TEXEL_BUFFER -> VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER;
                };
                bindings.get(i).binding(i).descriptorType(descType).descriptorCount(1).stageFlags(sharedStages);
            }
            var descInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                    .pBindings(bindings);
            VulkanVisibility.check(vkCreateDescriptorSetLayout(device.vkDevice(), descInfo, null, out),
                    "create indexed vis descriptor layout");
            descLayout = out.get(0);

            var pushRange = VkPushConstantRange.calloc(1, stack)
                    .stageFlags(VK_SHADER_STAGE_VERTEX_BIT)
                    .offset(0)
                    .size(PACK_PUSH_CONSTANT_BYTES);
            var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(descLayout))
                    .pPushConstantRanges(pushRange);
            VulkanVisibility.check(vkCreatePipelineLayout(device.vkDevice(), layoutInfo, null, out),
                    "create indexed vis pipeline layout");
            pipeLayout = out.get(0);

            var mainName = stack.UTF8("main");
            var stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
            stages.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(vertMod).pName(mainName);
            stages.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fragMod).pName(mainName);

            var vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default();
            var inputAsm = VkPipelineInputAssemblyStateCreateInfo.calloc(stack).sType$Default()
                    .topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
            var raster = VkPipelineRasterizationStateCreateInfo.calloc(stack).sType$Default()
                    .polygonMode(VK_POLYGON_MODE_FILL)
                    .cullMode(VK_CULL_MODE_BACK_BIT)
                    .frontFace(VK_FRONT_FACE_CLOCKWISE)
                    .lineWidth(1.0f);
            var depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default()
                    .depthTestEnable(true)
                    .depthWriteEnable(true)
                    .depthCompareOp(VK_COMPARE_OP_GREATER_OR_EQUAL);
            var blendAtt = VkPipelineColorBlendAttachmentState.calloc(1, stack);
            blendAtt.get(0).colorWriteMask(0xF).blendEnable(false);
            var blend = VkPipelineColorBlendStateCreateInfo.calloc(stack).sType$Default().pAttachments(blendAtt);
            var viewport = VkPipelineViewportStateCreateInfo.calloc(stack).sType$Default().viewportCount(1).scissorCount(1);
            var msaa = VkPipelineMultisampleStateCreateInfo.calloc(stack).sType$Default()
                    .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT).sampleShadingEnable(false);
            var dyn = VkPipelineDynamicStateCreateInfo.calloc(stack).sType$Default()
                    .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_SCISSOR, VK_DYNAMIC_STATE_VIEWPORT));
            var rendering = VkPipelineRenderingCreateInfoKHR.calloc(stack).sType$Default()
                    .pColorAttachmentFormats(stack.ints(VK_FORMAT_R32G32B32A32_UINT))
                    .depthAttachmentFormat(depthVkFormat);

            var pipeInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack).sType$Default()
                    .pStages(stages)
                    .pVertexInputState(vertexInput)
                    .pInputAssemblyState(inputAsm)
                    .pRasterizationState(raster)
                    .pDepthStencilState(depth)
                    .pColorBlendState(blend)
                    .pViewportState(viewport)
                    .pMultisampleState(msaa)
                    .pDynamicState(dyn)
                    .layout(pipeLayout)
                    .pNext(rendering.address());
            VulkanVisibility.check(vkCreateGraphicsPipelines(device.vkDevice(), VK_NULL_HANDLE, pipeInfo, null, out),
                    "create indexed vis pipeline");
            vkPipeline = out.get(0);

            if (!loggedIndexedActive) {
                loggedIndexedActive = true;
                FarField.LOGGER.info("FarField BDA Indexed Visibility Rasterizer active (packMeshShader=false support)");
            }
            IndexedVisPipeline result = new IndexedVisPipeline(depthVkFormat, meshSource, resolvedBankIndices,
                    descLayout, pipeLayout, vkPipeline);
            descLayout = pipeLayout = vkPipeline = 0L;
            return result;
        } finally {
            if (fragMod != 0L) vkDestroyShaderModule(device.vkDevice(), fragMod, null);
            if (vertMod != 0L) vkDestroyShaderModule(device.vkDevice(), vertMod, null);
            if (vkPipeline != 0L) vkDestroyPipeline(device.vkDevice(), vkPipeline, null);
            if (pipeLayout != 0L) vkDestroyPipelineLayout(device.vkDevice(), pipeLayout, null);
            if (descLayout != 0L) vkDestroyDescriptorSetLayout(device.vkDevice(), descLayout, null);
        }
    }

    private SoftRasterPipeline softRasterPipelineFor(VulkanRenderPipeline base, String meshSource) {
        SoftRasterPipeline existing = softRasterPipelines.get(base);
        if (existing != null && (meshSource == existing.source || meshSource.equals(existing.source))) {
            return existing;
        }
        var it = softRasterPipelines.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (entry.getKey().isClosed()) {
                it.remove();
                SoftRasterPipeline dead = entry.getValue();
                device.createCommandEncoder().queueForDestroy(dead::destroy);
            }
        }
        if (existing != null) {
            softRasterPipelines.remove(base);
            device.createCommandEncoder().queueForDestroy(existing::destroy);
        }
        SoftRasterPipeline created = createSoftRasterPipeline(base, meshSource);
        softRasterPipelines.put(base, created);
        return created;
    }

    private SoftRasterPipeline createSoftRasterPipeline(VulkanRenderPipeline base, String meshSource) {
        List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
        int[] tempIndices = new int[baseUniforms.size()];
        int keptCount = 0;
        int[] bankIndices = new int[5];
        int bankFound = 0;
        for (int i = 0; i < baseUniforms.size(); i++) {
            String uName = baseUniforms.get(i).name();
            switch (uName) {
                case "GeometryPages" -> { bankIndices[0] = i; bankFound++; }
                case "QuadRecords0" -> { bankIndices[1] = i; bankFound++; }
                case "QuadRecords1" -> { bankIndices[2] = i; bankFound++; }
                case "QuadRecords2" -> { bankIndices[3] = i; bankFound++; }
                case "QuadRecords3" -> { bankIndices[4] = i; bankFound++; }
                default -> tempIndices[keptCount++] = i;
            }
        }
        if (bankFound != 5) {
            throw new IllegalStateException("Compute software rasterizer requires paged BDA uniforms");
        }
        int totalBindings = keptCount + 4;
        if (totalBindings > maxPushDescriptors) {
            throw new IllegalStateException("Soft raster push descriptor count " + totalBindings + " exceeds " + maxPushDescriptors);
        }
        int[] keptIndices = new int[keptCount];
        System.arraycopy(tempIndices, 0, keptIndices, 0, keptCount);

        Map<String, String> defines = new HashMap<>();
        defines.put("LOD_SHADER_PACK", "1");
        defines.put("LOD_PACK_MATERIAL", "1");
        defines.put("LOD_PAGED_GEOMETRY", "1");
        defines.put("LOD_EARLY_Z_SOLID", "1");
        defines.put("FF_PACK_SOFT_RASTER_COMP", "1");
        if (subgroup32) {
            defines.put("FARFIELD_SUBGROUP_32", "1");
        }
        for (int k = 0; k < keptCount; k++) {
            String uName = baseUniforms.get(keptIndices[k]).name();
            defines.put("BIND_" + VulkanMeshShader.sanitizeBindName(uName), Integer.toString(k));
            if ("LodCamera".equals(uName)) {
                defines.put("LOD_CAMERA_UNIFORM", "1");
            }
        }
        for (int b = 0; b < bankIndices.length; b++) {
            String uName = baseUniforms.get(bankIndices[b]).name();
            defines.put("BIND_" + VulkanMeshShader.sanitizeBindName(uName), "0");
        }
        defines.put("BIND_VisDepth", Integer.toString(keptCount));
        defines.put("BIND_SoftVisBuffer", Integer.toString(keptCount + 1));
        defines.put("BIND_SoftPayloads", Integer.toString(keptCount + 2));
        defines.put("BIND_SoftCounter", Integer.toString(keptCount + 3));

        long compMod = 0L, descLayout = 0L, pipeLayout = 0L, vkPipeline = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var out = stack.mallocLong(1);
            ByteBuffer compSpv = VulkanMeshShader.compilePackMeshSpirv(
                    meshSource, Shaderc.shaderc_compute_shader, "pack_soft_raster.comp", defines);
            VulkanVisibility.check(vkCreateShaderModule(device.vkDevice(),
                    VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(compSpv), null, out),
                    "create soft raster compute module");
            compMod = out.get(0);

            var bindings = VkDescriptorSetLayoutBinding.calloc(totalBindings, stack);
            for (int k = 0; k < keptCount; k++) {
                var desc = baseUniforms.get(keptIndices[k]);
                int descType = switch (desc.type()) {
                    case UNIFORM_BUFFER -> VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
                    case COMBINED_IMAGE_SAMPLER -> VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                    case TEXEL_BUFFER -> VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER;
                };
                bindings.get(k).binding(k).descriptorType(descType).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            }
            bindings.get(keptCount).binding(keptCount).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            for (int s = 1; s <= 3; s++) {
                bindings.get(keptCount + s).binding(keptCount + s).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            }
            var descInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                    .pBindings(bindings);
            VulkanVisibility.check(vkCreateDescriptorSetLayout(device.vkDevice(), descInfo, null, out),
                    "create soft raster descriptor layout");
            descLayout = out.get(0);

            var pushRange = VkPushConstantRange.calloc(1, stack)
                    .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                    .offset(0)
                    .size(SOFT_PUSH_CONSTANT_BYTES);
            var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(descLayout))
                    .pPushConstantRanges(pushRange);
            VulkanVisibility.check(vkCreatePipelineLayout(device.vkDevice(), layoutInfo, null, out),
                    "create soft raster pipeline layout");
            pipeLayout = out.get(0);

            var pipeInfo = VkComputePipelineCreateInfo.calloc(1, stack).sType$Default().layout(pipeLayout);
            pipeInfo.stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(compMod).pName(stack.UTF8("main"));
            VulkanVisibility.check(vkCreateComputePipelines(device.vkDevice(), VK_NULL_HANDLE, pipeInfo, null, out),
                    "create soft raster compute pipeline");
            vkPipeline = out.get(0);

            if (!loggedSoftActive) {
                loggedSoftActive = true;
                FarField.LOGGER.info("FarField 64-bit Atomic Compute Software Rasterizer (Scheme D) active: subgroup32={}", subgroup32);
            }
            SoftRasterPipeline result = new SoftRasterPipeline(meshSource, keptIndices, bankIndices,
                    descLayout, pipeLayout, vkPipeline);
            descLayout = pipeLayout = vkPipeline = 0L;
            return result;
        } finally {
            if (compMod != 0L) vkDestroyShaderModule(device.vkDevice(), compMod, null);
            if (vkPipeline != 0L) vkDestroyPipeline(device.vkDevice(), vkPipeline, null);
            if (pipeLayout != 0L) vkDestroyPipelineLayout(device.vkDevice(), pipeLayout, null);
            if (descLayout != 0L) vkDestroyDescriptorSetLayout(device.vkDevice(), descLayout, null);
        }
    }

    private DepthCommitPipeline depthCommitPipelineFor(int depthVkFormat) {
        return depthCommitPipelines.computeIfAbsent(depthVkFormat, this::createDepthCommitPipeline);
    }

    private DepthCommitPipeline createDepthCommitPipeline(int depthVkFormat) {
        String vertSrc = """
                #version 460
                layout(std430, set = 0, binding = 1) readonly buffer FF_SoftCounterBuf {
                    uint count;
                    uint minY;
                    uint maxY;
                    uint pad;
                } ff_softCounter;
                layout(push_constant) uniform CommitPc { uint softStride; uint screenH; } ff_commitPc;
                void main() {
                    if (ff_softCounter.count == 0u || ff_softCounter.minY > ff_softCounter.maxY || ff_commitPc.screenH == 0u) {
                        gl_Position = vec4(2.0, 2.0, 0.0, 1.0);
                        return;
                    }
                    float y0 = float(ff_softCounter.minY) / float(ff_commitPc.screenH) * 2.0 - 1.0;
                    float y1 = float(min(ff_softCounter.maxY + 1u, ff_commitPc.screenH)) / float(ff_commitPc.screenH) * 2.0 - 1.0;
                    const vec2 corners[6] = vec2[6](
                        vec2(-1.0, y0), vec2(1.0, y0), vec2(1.0, y1),
                        vec2(-1.0, y0), vec2(1.0, y1), vec2(-1.0, y1)
                    );
                    gl_Position = vec4(corners[gl_VertexIndex], 0.0, 1.0);
                }
                """;
        String fragSrc = """
                #version 460
                #extension GL_EXT_shader_explicit_arithmetic_types_int64 : require
                layout(std430, set = 0, binding = 0) readonly buffer FF_SoftVisBuf { uint64_t pixels[]; } ff_softVis;
                layout(push_constant) uniform CommitPc { uint softStride; uint screenH; } ff_commitPc;
                layout(depth_greater) out float gl_FragDepth;
                void main() {
                    ivec2 pix = ivec2(gl_FragCoord.xy);
                    uint64_t key = ff_softVis.pixels[uint(pix.y) * ff_commitPc.softStride + uint(pix.x)];
                    if (key == 0ul) discard;
                    gl_FragDepth = uintBitsToFloat(uint(key >> 32));
                }
                """;
        long vertMod = 0L, fragMod = 0L, descLayout = 0L, pipeLayout = 0L, vkPipeline = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var out = stack.mallocLong(1);
            ByteBuffer vertSpv = VulkanMeshShader.compilePackMeshSpirv(vertSrc, Shaderc.shaderc_glsl_vertex_shader, "soft_depth_commit.vert", Map.of());
            VulkanVisibility.check(vkCreateShaderModule(device.vkDevice(), VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(vertSpv), null, out), "create soft depth vert");
            vertMod = out.get(0);

            ByteBuffer fragSpv = VulkanMeshShader.compilePackMeshSpirv(fragSrc, Shaderc.shaderc_glsl_fragment_shader, "soft_depth_commit.frag", Map.of());
            VulkanVisibility.check(vkCreateShaderModule(device.vkDevice(), VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(fragSpv), null, out), "create soft depth frag");
            fragMod = out.get(0);

            var bindings = VkDescriptorSetLayoutBinding.calloc(2, stack);
            bindings.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
            bindings.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_VERTEX_BIT);
            var descInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                    .pBindings(bindings);
            VulkanVisibility.check(vkCreateDescriptorSetLayout(device.vkDevice(), descInfo, null, out), "create soft depth desc layout");
            descLayout = out.get(0);

            var pushRange = VkPushConstantRange.calloc(1, stack)
                    .stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT).offset(0).size(8);
            var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(descLayout)).pPushConstantRanges(pushRange);
            VulkanVisibility.check(vkCreatePipelineLayout(device.vkDevice(), layoutInfo, null, out), "create soft depth pipe layout");
            pipeLayout = out.get(0);

            var mainName = stack.UTF8("main");
            var stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
            stages.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(vertMod).pName(mainName);
            stages.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fragMod).pName(mainName);

            var vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default();
            var inputAsm = VkPipelineInputAssemblyStateCreateInfo.calloc(stack).sType$Default().topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
            var raster = VkPipelineRasterizationStateCreateInfo.calloc(stack).sType$Default()
                    .polygonMode(VK_POLYGON_MODE_FILL).cullMode(VK_CULL_MODE_NONE).frontFace(VK_FRONT_FACE_CLOCKWISE).lineWidth(1.0f);
            var depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default()
                    .depthTestEnable(true).depthWriteEnable(true).depthCompareOp(VK_COMPARE_OP_GREATER_OR_EQUAL);
            var blend = VkPipelineColorBlendStateCreateInfo.calloc(stack).sType$Default();
            var viewport = VkPipelineViewportStateCreateInfo.calloc(stack).sType$Default().viewportCount(1).scissorCount(1);
            var msaa = VkPipelineMultisampleStateCreateInfo.calloc(stack).sType$Default()
                    .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT).sampleShadingEnable(false);
            var dyn = VkPipelineDynamicStateCreateInfo.calloc(stack).sType$Default()
                    .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_SCISSOR, VK_DYNAMIC_STATE_VIEWPORT));
            var rendering = VkPipelineRenderingCreateInfoKHR.calloc(stack).sType$Default()
                    .depthAttachmentFormat(depthVkFormat);

            var pipeInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack).sType$Default()
                    .pStages(stages)
                    .pVertexInputState(vertexInput)
                    .pInputAssemblyState(inputAsm)
                    .pRasterizationState(raster)
                    .pDepthStencilState(depth)
                    .pColorBlendState(blend)
                    .pViewportState(viewport)
                    .pMultisampleState(msaa)
                    .pDynamicState(dyn)
                    .layout(pipeLayout)
                    .pNext(rendering.address());
            VulkanVisibility.check(vkCreateGraphicsPipelines(device.vkDevice(), VK_NULL_HANDLE, pipeInfo, null, out), "create soft depth commit pipeline");
            vkPipeline = out.get(0);

            DepthCommitPipeline result = new DepthCommitPipeline(descLayout, pipeLayout, vkPipeline);
            descLayout = pipeLayout = vkPipeline = 0L;
            return result;
        } finally {
            if (fragMod != 0L) vkDestroyShaderModule(device.vkDevice(), fragMod, null);
            if (vertMod != 0L) vkDestroyShaderModule(device.vkDevice(), vertMod, null);
            if (vkPipeline != 0L) vkDestroyPipeline(device.vkDevice(), vkPipeline, null);
            if (pipeLayout != 0L) vkDestroyPipelineLayout(device.vkDevice(), pipeLayout, null);
            if (descLayout != 0L) vkDestroyDescriptorSetLayout(device.vkDevice(), descLayout, null);
        }
    }

    private ResolvePipeline resolvePipelineFor(VulkanRenderPipeline base, String meshSource, int colorVkFormat, boolean softSupport) {
        int effColor = colorVkFormat != 0 ? colorVkFormat : VK_FORMAT_R8G8B8A8_UNORM;
        ResolvePipeline existing = resolvePipelines.get(base);
        if (existing != null && existing.colorVkFormat == effColor && existing.softSupport == softSupport
                && (meshSource == existing.source || meshSource.equals(existing.source))) {
            return existing;
        }
        var it = resolvePipelines.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (entry.getKey().isClosed()) {
                it.remove();
                ResolvePipeline dead = entry.getValue();
                device.createCommandEncoder().queueForDestroy(dead::destroy);
            }
        }
        if (existing != null) {
            resolvePipelines.remove(base);
            device.createCommandEncoder().queueForDestroy(existing::destroy);
        }
        ResolvePipeline created = createResolvePipeline(base, meshSource, effColor, softSupport);
        resolvePipelines.put(base, created);
        return created;
    }

    private ResolvePipeline createResolvePipeline(VulkanRenderPipeline base, String meshSource, int colorVkFormat, boolean softSupport) {
        List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
        int[] tempIndices = new int[baseUniforms.size()];
        int keptCount = 0;
        for (int i = 0; i < baseUniforms.size(); i++) {
            if (!EXCLUDED_BANK_UNIFORMS.contains(baseUniforms.get(i).name())) {
                tempIndices[keptCount++] = i;
            }
        }
        boolean softCounterCull = softSupport && (keptCount + 5 <= maxPushDescriptors);
        int totalBindings = keptCount + (softSupport ? (softCounterCull ? 5 : 4) : 2);
        if (totalBindings > maxPushDescriptors) {
            throw new IllegalStateException("Visibility resolve descriptor count " + totalBindings
                    + " exceeds maxPushDescriptors " + maxPushDescriptors);
        }
        int[] baseIndices = new int[keptCount];
        System.arraycopy(tempIndices, 0, baseIndices, 0, keptCount);

        Map<String, String> commonDefines = new HashMap<>();
        commonDefines.put("LOD_SHADER_PACK", "1");
        commonDefines.put("LOD_PACK_MATERIAL", "1");
        commonDefines.put("LOD_PAGED_GEOMETRY", "1");
        commonDefines.put("LOD_EARLY_Z_SOLID", "1");
        for (int k = 0; k < keptCount; k++) {
            String uName = baseUniforms.get(baseIndices[k]).name();
            commonDefines.put("BIND_" + VulkanMeshShader.sanitizeBindName(uName), Integer.toString(k));
            if ("LodCamera".equals(uName)) {
                commonDefines.put("LOD_CAMERA_UNIFORM", "1");
            }
        }
        commonDefines.put("BIND_VisBuffer", Integer.toString(keptCount));
        commonDefines.put("BIND_VisDepth", Integer.toString(keptCount + 1));
        if (softSupport) {
            commonDefines.put("BIND_SoftVisBuffer", Integer.toString(keptCount + 2));
            commonDefines.put("BIND_SoftPayloads", Integer.toString(keptCount + 3));
            if (softCounterCull) {
                commonDefines.put("BIND_SoftCounter", Integer.toString(keptCount + 4));
            }
        }

        Map<String, String> vertDefines = new HashMap<>(commonDefines);
        vertDefines.put("FF_PACK_VIS_RESOLVE_VERT", "1");
        Map<String, String> fragDefines = new HashMap<>(commonDefines);
        fragDefines.put("FF_PACK_VIS_RESOLVE_FRAG", "1");
        if (softSupport) {
            fragDefines.put("FF_SOFT_VIS_RESOLVE", "1");
            if (softCounterCull) fragDefines.put("FF_SOFT_COUNTER_CULL", "1");
        }

        long vertMod = 0L, fragMod = 0L, descLayout = 0L, pipeLayout = 0L, vkPipeline = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var out = stack.mallocLong(1);
            ByteBuffer vertSpv = VulkanMeshShader.compilePackMeshSpirv(
                    meshSource, Shaderc.shaderc_glsl_vertex_shader, "pack_vis_resolve.vert", vertDefines);
            VulkanVisibility.check(vkCreateShaderModule(device.vkDevice(),
                    VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(vertSpv), null, out),
                    "create visibility resolve vertex module");
            vertMod = out.get(0);

            ByteBuffer fragSpv = VulkanMeshShader.compilePackMeshSpirv(
                    meshSource, Shaderc.shaderc_glsl_fragment_shader, "pack_vis_resolve.frag", fragDefines);
            VulkanVisibility.check(vkCreateShaderModule(device.vkDevice(),
                    VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(fragSpv), null, out),
                    "create visibility resolve fragment module");
            fragMod = out.get(0);

            var bindings = VkDescriptorSetLayoutBinding.calloc(totalBindings, stack);
            int sharedStages = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
            for (int k = 0; k < keptCount; k++) {
                var desc = baseUniforms.get(baseIndices[k]);
                int descType = switch (desc.type()) {
                    case UNIFORM_BUFFER -> VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
                    case COMBINED_IMAGE_SAMPLER -> VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                    case TEXEL_BUFFER -> VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER;
                };
                bindings.get(k).binding(k).descriptorType(descType).descriptorCount(1).stageFlags(sharedStages);
            }
            bindings.get(keptCount).binding(keptCount).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
            bindings.get(keptCount + 1).binding(keptCount + 1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
            if (softSupport) {
                bindings.get(keptCount + 2).binding(keptCount + 2).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
                bindings.get(keptCount + 3).binding(keptCount + 3).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
                if (softCounterCull) {
                    bindings.get(keptCount + 4).binding(keptCount + 4).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                            .descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
                }
            }

            var descInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                    .pBindings(bindings);
            VulkanVisibility.check(vkCreateDescriptorSetLayout(device.vkDevice(), descInfo, null, out),
                    "create visibility resolve descriptor set layout");
            descLayout = out.get(0);

            var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(descLayout));
            if (softSupport) {
                var pushRange = VkPushConstantRange.calloc(1, stack)
                        .stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT).offset(0).size(RESOLVE_PUSH_CONSTANT_BYTES);
                layoutInfo.pPushConstantRanges(pushRange);
            }
            VulkanVisibility.check(vkCreatePipelineLayout(device.vkDevice(), layoutInfo, null, out),
                    "create visibility resolve pipeline layout");
            pipeLayout = out.get(0);

            var mainName = stack.UTF8("main");
            var stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
            stages.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(vertMod).pName(mainName);
            stages.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fragMod).pName(mainName);

            var vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default();
            var inputAsm = VkPipelineInputAssemblyStateCreateInfo.calloc(stack).sType$Default()
                    .topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
            var raster = VkPipelineRasterizationStateCreateInfo.calloc(stack).sType$Default()
                    .polygonMode(VK_POLYGON_MODE_FILL)
                    .cullMode(VK_CULL_MODE_NONE)
                    .frontFace(VK_FRONT_FACE_CLOCKWISE)
                    .lineWidth(1.0f);
            var depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default()
                    .depthTestEnable(false)
                    .depthWriteEnable(false);
            var blendAtt = VkPipelineColorBlendAttachmentState.calloc(1, stack);
            blendAtt.get(0).colorWriteMask(0xF).blendEnable(false);
            var blend = VkPipelineColorBlendStateCreateInfo.calloc(stack).sType$Default().pAttachments(blendAtt);
            var viewport = VkPipelineViewportStateCreateInfo.calloc(stack).sType$Default().viewportCount(1).scissorCount(1);
            var msaa = VkPipelineMultisampleStateCreateInfo.calloc(stack).sType$Default()
                    .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT).sampleShadingEnable(false);
            var dyn = VkPipelineDynamicStateCreateInfo.calloc(stack).sType$Default()
                    .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_SCISSOR, VK_DYNAMIC_STATE_VIEWPORT));
            var rendering = VkPipelineRenderingCreateInfoKHR.calloc(stack).sType$Default()
                    .pColorAttachmentFormats(stack.ints(colorVkFormat))
                    .depthAttachmentFormat(VK_FORMAT_UNDEFINED);

            var pipeInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack).sType$Default()
                    .pStages(stages)
                    .pVertexInputState(vertexInput)
                    .pInputAssemblyState(inputAsm)
                    .pRasterizationState(raster)
                    .pDepthStencilState(depth)
                    .pColorBlendState(blend)
                    .pViewportState(viewport)
                    .pMultisampleState(msaa)
                    .pDynamicState(dyn)
                    .layout(pipeLayout)
                    .pNext(rendering.address());
            VulkanVisibility.check(vkCreateGraphicsPipelines(device.vkDevice(), VK_NULL_HANDLE, pipeInfo, null, out),
                    "create visibility resolve pipeline");
            vkPipeline = out.get(0);

            if (!loggedActive) {
                loggedActive = true;
                FarField.LOGGER.info(
                        "FarField Visibility Buffer + Resolve (Scheme C+D) active: colorFormat={}, softSupport={}, keptUniforms={}",
                        colorVkFormat, softSupport, keptCount);
            }
            ResolvePipeline result = new ResolvePipeline(colorVkFormat, softSupport, softCounterCull, meshSource, baseIndices,
                    descLayout, pipeLayout, vkPipeline);
            descLayout = pipeLayout = vkPipeline = 0L;
            return result;
        } finally {
            if (fragMod != 0L) vkDestroyShaderModule(device.vkDevice(), fragMod, null);
            if (vertMod != 0L) vkDestroyShaderModule(device.vkDevice(), vertMod, null);
            if (vkPipeline != 0L) vkDestroyPipeline(device.vkDevice(), vkPipeline, null);
            if (pipeLayout != 0L) vkDestroyPipelineLayout(device.vkDevice(), pipeLayout, null);
            if (descLayout != 0L) vkDestroyDescriptorSetLayout(device.vkDevice(), descLayout, null);
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        retireVisTarget();
        retireSoftVisBuffer();
        retireSoftRefDepth();
        long oldPayloadBuf = softPayloadBuffer, oldPayloadAlloc = softPayloadAllocation;
        long oldCounterBuf = softCounterBuffer, oldCounterAlloc = softCounterAllocation;
        softPayloadBuffer = softPayloadAllocation = softCounterBuffer = softCounterAllocation = 0L;
        softAuxAllocated = false;

        var resDestroy = List.copyOf(resolvePipelines.values());
        resolvePipelines.clear();
        var idxDestroy = List.copyOf(indexedVisPipelines.values());
        indexedVisPipelines.clear();
        var idxCutoutDestroy = List.copyOf(indexedCutoutVisPipelines.values());
        indexedCutoutVisPipelines.clear();
        var softDestroy = List.copyOf(softRasterPipelines.values());
        softRasterPipelines.clear();
        var depthDestroy = List.copyOf(depthCommitPipelines.values());
        depthCommitPipelines.clear();

        long s = nearestSampler;
        device.createCommandEncoder().queueForDestroy(() -> {
            for (ResolvePipeline p : resDestroy) p.destroy();
            for (IndexedVisPipeline p : idxDestroy) p.destroy();
            for (IndexedVisPipeline p : idxCutoutDestroy) p.destroy();
            for (SoftRasterPipeline p : softDestroy) p.destroy();
            for (DepthCommitPipeline p : depthDestroy) p.destroy();
            if (oldPayloadBuf != 0L) Vma.vmaDestroyBuffer(device.vma(), oldPayloadBuf, oldPayloadAlloc);
            if (oldCounterBuf != 0L) Vma.vmaDestroyBuffer(device.vma(), oldCounterBuf, oldCounterAlloc);
            if (s != 0L) vkDestroySampler(device.vkDevice(), s, null);
        });
    }

    private final class ResolvePipeline {
        final int colorVkFormat;
        final boolean softSupport;
        final boolean softCounterCull;
        final String source;
        final int[] baseIndices;
        long descriptorLayout, layout, pipeline;

        ResolvePipeline(int colorVkFormat, boolean softSupport, boolean softCounterCull, String source, int[] baseIndices,
                        long descriptorLayout, long layout, long pipeline) {
            this.colorVkFormat = colorVkFormat;
            this.softSupport = softSupport;
            this.softCounterCull = softCounterCull;
            this.source = source;
            this.baseIndices = baseIndices;
            this.descriptorLayout = descriptorLayout;
            this.layout = layout;
            this.pipeline = pipeline;
        }

        void destroy() {
            if (pipeline != 0L) vkDestroyPipeline(device.vkDevice(), pipeline, null);
            if (layout != 0L) vkDestroyPipelineLayout(device.vkDevice(), layout, null);
            if (descriptorLayout != 0L) vkDestroyDescriptorSetLayout(device.vkDevice(), descriptorLayout, null);
            pipeline = layout = descriptorLayout = 0L;
        }
    }

    private final class IndexedVisPipeline {
        final int depthVkFormat;
        final String source;
        final int[] bankUniformIndices;
        long descriptorLayout, layout, pipeline;

        IndexedVisPipeline(int depthVkFormat, String source, int[] bankUniformIndices,
                           long descriptorLayout, long layout, long pipeline) {
            this.depthVkFormat = depthVkFormat;
            this.source = source;
            this.bankUniformIndices = bankUniformIndices;
            this.descriptorLayout = descriptorLayout;
            this.layout = layout;
            this.pipeline = pipeline;
        }

        void destroy() {
            if (pipeline != 0L) vkDestroyPipeline(device.vkDevice(), pipeline, null);
            if (layout != 0L) vkDestroyPipelineLayout(device.vkDevice(), layout, null);
            if (descriptorLayout != 0L) vkDestroyDescriptorSetLayout(device.vkDevice(), descriptorLayout, null);
            pipeline = layout = descriptorLayout = 0L;
        }
    }

    private final class SoftRasterPipeline {
        final String source;
        final int[] keptIndices;
        final int[] bankUniformIndices;
        long descriptorLayout, layout, pipeline;

        SoftRasterPipeline(String source, int[] keptIndices, int[] bankUniformIndices,
                           long descriptorLayout, long layout, long pipeline) {
            this.source = source;
            this.keptIndices = keptIndices;
            this.bankUniformIndices = bankUniformIndices;
            this.descriptorLayout = descriptorLayout;
            this.layout = layout;
            this.pipeline = pipeline;
        }

        void destroy() {
            if (pipeline != 0L) vkDestroyPipeline(device.vkDevice(), pipeline, null);
            if (layout != 0L) vkDestroyPipelineLayout(device.vkDevice(), layout, null);
            if (descriptorLayout != 0L) vkDestroyDescriptorSetLayout(device.vkDevice(), descriptorLayout, null);
            pipeline = layout = descriptorLayout = 0L;
        }
    }

    private final class DepthCommitPipeline {
        long descriptorLayout, layout, pipeline;

        DepthCommitPipeline(long descriptorLayout, long layout, long pipeline) {
            this.descriptorLayout = descriptorLayout;
            this.layout = layout;
            this.pipeline = pipeline;
        }

        void destroy() {
            if (pipeline != 0L) vkDestroyPipeline(device.vkDevice(), pipeline, null);
            if (layout != 0L) vkDestroyPipelineLayout(device.vkDevice(), layout, null);
            if (descriptorLayout != 0L) vkDestroyDescriptorSetLayout(device.vkDevice(), descriptorLayout, null);
            pipeline = layout = descriptorLayout = 0L;
        }
    }
}
