package dev.farfield.client.render;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import dev.farfield.FarField;
import dev.farfield.PipelineOptions;
import dev.farfield.mixin.FrontendRenderPassAccessor;
import dev.farfield.mixin.VulkanRenderPipelineAccessor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferViewCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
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
 * Native Direct-Lit 64-bit Compute Software Rasterizer for distant subpixel solid quads.
 * Rasterizes eligible format 82/114 quads directly into 64-bit {@code softVisBuffer} (depth32 | rgb30),
 * compacts oversized/general quads via {@code subgroupBallot} into a single per-bank HW indirect draw
 * ({@code native_soft_spill.vert}), and merges both in one scissor-bounded pass ({@code native_soft_merge}).
 */
final class VulkanNativeSoftRaster implements AutoCloseable {
    private static final int COMPUTE_PUSH_BYTES = 120;
    private static final int SPILL_PUSH_BYTES = 64;
    private static final int MERGE_PUSH_BYTES = 16;
    private static final int DEFAULT_SPILL_CAP_PER_BATCH = 262_144;
    private static final int CUTOUT_SPILL_DIV = 4;
    private static final int INITIAL_SPILL_BATCHES = 4;

    private final VulkanDevice device;
    private final VulkanCommandEncoder encoder;
    private final VulkanAsyncCompute asyncCompute;
    private final boolean indirectCount;
    private final boolean bdaEnabled;
    private final boolean atomicInt64;
    private final boolean subgroupBallot;
    private final boolean subgroup32;
    private final int maxPushDescriptors;

    private final VulkanVisibility.ComputePipeline softPipeline;
    private final long nearestSampler;
    private final long bakeSampler;
    private final long linearSampler;

    private final IdentityHashMap<VulkanRenderPipeline, SpillPipeline> spillPipelines = new IdentityHashMap<>();
    private final Map<Long, MergePipeline> mergePipelines = new HashMap<>();

    private VulkanVisibility.NativeBuffer softVisBuffer;
    private int softWidth;
    private int softHeight;
    private boolean needsInitialClear;

    private long softRefDepthImage;
    private long softRefDepthAllocation;
    private long softRefDepthView;
    private int softRefDepthWidth;
    private int softRefDepthHeight;
    private int softRefDepthFormat;
    private long pendingAsyncSeq;
    private long lastUsedNanos;
    private long lastSoftRefDepthUsedNanos;
    private long idleReclaims;

    private VulkanVisibility.NativeBuffer softBoundsBuffer;
    private VulkanVisibility.NativeBuffer spillQuadsBuffer;
    private VulkanVisibility.NativeBuffer spillIndirectBuffer;
    private int spillCapacityPerBatch;
    private int cutoutSpillCapacityPerBatch;
    private int spillBatchCapacity;
    private boolean auxAllocated;

    private boolean closed;
    private boolean disabled;
    private boolean loggedActive;
    private boolean dispatchedThisFrame;
    private boolean cutoutSpillPending;
    private boolean dirtyUnmerged;
    private long dispatches;
    private long spillDraws;
    private long cutoutSpillDraws;
    private long merges;
    private String failure = "";

    VulkanNativeSoftRaster(VulkanDevice device, VulkanCommandEncoder encoder,
                           boolean indirectCount, boolean bdaEnabled, boolean subgroupBallot) {
        this(device, encoder, null, indirectCount, bdaEnabled, subgroupBallot);
    }

    VulkanNativeSoftRaster(VulkanDevice device, VulkanCommandEncoder encoder,
                           VulkanAsyncCompute asyncCompute,
                           boolean indirectCount, boolean bdaEnabled, boolean subgroupBallot) {
        this.device = device;
        this.encoder = encoder;
        this.asyncCompute = asyncCompute;
        this.indirectCount = indirectCount;
        this.bdaEnabled = bdaEnabled;
        this.atomicInt64 = VulkanBda.isAtomicInt64Enabled(device);
        this.subgroupBallot = subgroupBallot;

        int pushDesc = 16;
        boolean sg32 = false;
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
        }
        this.maxPushDescriptors = pushDesc;
        this.subgroup32 = sg32;

        VulkanVisibility.ComputePipeline pipe = null;
        long nearS = 0L, bakeS = 0L, linS = 0L;
        if (bdaEnabled && atomicInt64 && indirectCount && Integer.compareUnsigned(pushDesc, 16) >= 0) {
            try {
                int[] computeTypes = {
                        VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                        VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                        VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                        VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER,
                        VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                        VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                        VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                };
                pipe = sg32
                        ? new VulkanVisibility.ComputePipeline(device, "native_soft_raster.comp", computeTypes, COMPUTE_PUSH_BYTES, "FARFIELD_SUBGROUP_32=1", "FARFIELD_SUBGROUP_BALLOT=1")
                        : (subgroupBallot
                                ? new VulkanVisibility.ComputePipeline(device, "native_soft_raster.comp", computeTypes, COMPUTE_PUSH_BYTES, "FARFIELD_SUBGROUP_BALLOT=1")
                                : new VulkanVisibility.ComputePipeline(device, "native_soft_raster.comp", computeTypes, COMPUTE_PUSH_BYTES));
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    var out = stack.mallocLong(1);
                    var info = VkSamplerCreateInfo.calloc(stack).sType$Default()
                            .magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
                            .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                            .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                            .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                            .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                            .maxLod(0.0f);
                    VulkanVisibility.check(vkCreateSampler(device.vkDevice(), info, null, out), "create native soft depth sampler");
                    nearS = out.get(0);

                    info.maxLod(4.0f).mipmapMode(VK_SAMPLER_MIPMAP_MODE_LINEAR);
                    VulkanVisibility.check(vkCreateSampler(device.vkDevice(), info, null, out), "create native soft bake sampler");
                    bakeS = out.get(0);

                    info.magFilter(VK_FILTER_LINEAR).minFilter(VK_FILTER_LINEAR)
                            .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST).maxLod(0.0f);
                    VulkanVisibility.check(vkCreateSampler(device.vkDevice(), info, null, out), "create native soft light sampler");
                    linS = out.get(0);
                }
            } catch (RuntimeException | LinkageError err) {
                if (pipe != null) pipe.destroy();
                pipe = null;
                if (nearS != 0L) vkDestroySampler(device.vkDevice(), nearS, null);
                if (bakeS != 0L) vkDestroySampler(device.vkDevice(), bakeS, null);
                if (linS != 0L) vkDestroySampler(device.vkDevice(), linS, null);
                nearS = bakeS = linS = 0L;
                disabled = true;
                failure = err.toString();
                FarField.LOGGER.warn("FarField native compute software rasterizer initialization failed; keeping HW path", err);
            }
        }
        this.softPipeline = pipe;
        this.nearestSampler = nearS;
        this.bakeSampler = bakeS;
        this.linearSampler = linS;
    }

    boolean isCapable() {
        return !closed && !disabled && softPipeline != null
                && bdaEnabled && atomicInt64 && indirectCount
                && Integer.compareUnsigned(maxPushDescriptors, 16) >= 0;
    }

    boolean isActive() {
        return isCapable()
                && PipelineOptions.liveEnabled("farfield.nativeSoftRaster", true)
                && LodRenderer.uniformCameraEnabled();
    }

    boolean asyncActive() {
        return isActive()
                && asyncCompute != null
                && asyncCompute.isNativeLiveActive()
                && encoder instanceof VulkanCommandEncoderAccess;
    }

    void waitPendingAsync() {
        if (pendingAsyncSeq == 0L) return;
        long seq = pendingAsyncSeq;
        pendingAsyncSeq = 0L;
        if (asyncCompute == null) return;
        VkCommandBuffer shared = VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
        if (shared != null && encoder instanceof VulkanCommandEncoderAccess encoderAccess) {
            encoderAccess.farfield$splitMidFrameSubmit(
                    asyncCompute.computeToGfxSem(), seq,
                    KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR,
                    0L, 0L, 0L);
        } else {
            asyncCompute.waitOnHost(seq);
        }
    }

    static float maxCellPx() {
        String raw = System.getProperty("farfield.nativeSoftMaxCellPx");
        if (raw == null || raw.isBlank()) return 1.0f;
        try { return Math.max(0.0f, Float.parseFloat(raw)); }
        catch (NumberFormatException ignored) { return 1.0f; }
    }

    static int maxDimPx() {
        return Math.clamp(Integer.getInteger("farfield.nativeSoftMaxDim", 16), 4, 32);
    }

    static int maxBboxPx() {
        return Math.clamp(Integer.getInteger("farfield.nativeSoftMaxBbox", 64), 8, 256);
    }

    static int maxTexBboxPx() {
        return Math.clamp(Integer.getInteger("farfield.nativeSoftMaxTexBbox", 16), 0, 256);
    }

    static boolean prescanEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty("farfield.nativeSoftPrescan", "true"));
    }

    int tileSize() {
        return subgroup32 ? 32 : 64;
    }

    static boolean selfClearEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty("farfield.nativeSoftSelfClear", "true"));
    }

    static boolean nativeDepthCullEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty("farfield.nativeSoftNativeDepthCull", "true"));
    }

    static boolean softDecorEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty("farfield.nativeSoftDecor", "true"));
    }

    long bytes() {
        long visBytes = softVisBuffer == null ? 0L : softVisBuffer.size();
        long spillBytes = spillQuadsBuffer == null ? 0L : spillQuadsBuffer.size();
        long indBytes = spillIndirectBuffer == null ? 0L : spillIndirectBuffer.size();
        return visBytes + spillBytes + indBytes;
    }

    Map<String, Object> diagnostics() {
        return Map.ofEntries(
                Map.entry("nativeSoftRasterActive", isActive()),
                Map.entry("nativeSoftRasterDispatches", dispatches),
                Map.entry("nativeSoftSpillDraws", spillDraws),
                Map.entry("nativeSoftCutoutSpillDraws", cutoutSpillDraws),
                Map.entry("nativeSoftMerges", merges),
                Map.entry("nativeSoftRasterBytes", bytes()),
                Map.entry("nativeSoftRasterFailure", failure),
                Map.entry("nativeSoftMaxCellPx", maxCellPx()),
                Map.entry("nativeSoftMaxDim", maxDimPx()),
                Map.entry("nativeSoftMaxBbox", maxBboxPx()),
                Map.entry("nativeSoftMaxTexBbox", maxTexBboxPx()),
                Map.entry("nativeSoftSelfClear", selfClearEnabled()),
                Map.entry("nativeSoftTileSize", tileSize()),
                Map.entry("nativeSoftNativeDepthCull", nativeDepthCullEnabled()),
                Map.entry("nativeSoftDecor", softDecorEnabled()),
                Map.entry("nativeSoftPrescan", prescanEnabled()),
                Map.entry("nativeAsyncSoftCompute", asyncActive()),
                Map.entry("nativeAsyncOverlaps", asyncCompute != null ? asyncCompute.nativeOverlaps() : 0L),
                Map.entry("nativeAsyncFallbacks", asyncCompute != null ? asyncCompute.fallbacks() : 0L));
    }

    boolean dispatchCompute(VulkanVisibility.Frame gpu,
                            List<LodRenderer.Batch> batches,
                            PagedGeometryStore pagedGeometry,
                            GpuBuffer instancesBuf,
                            long instanceByteOffset,
                            GpuBuffer readinessBuf,
                            GpuBuffer materialBuf,
                            GpuTextureView bakeAtlasView,
                            GpuTextureView lightmapView,
                            GpuTextureView nativeDepthView,
                            GpuBufferSlice projection,
                            GpuBufferSlice transform) {
        return dispatchCompute(gpu, batches, pagedGeometry, instancesBuf, instanceByteOffset,
                readinessBuf, materialBuf, bakeAtlasView, lightmapView, nativeDepthView, null, projection, transform);
    }

    boolean dispatchCompute(VulkanVisibility.Frame gpu,
                            List<LodRenderer.Batch> batches,
                            PagedGeometryStore pagedGeometry,
                            GpuBuffer instancesBuf,
                            long instanceByteOffset,
                            GpuBuffer readinessBuf,
                            GpuBuffer materialBuf,
                            GpuTextureView bakeAtlasView,
                            GpuTextureView lightmapView,
                            GpuTextureView nativeDepthView,
                            GpuTextureView nativeDepthSnapshot,
                            GpuBufferSlice projection,
                            GpuBufferSlice transform) {
        waitPendingAsync();
        dispatchedThisFrame = false;
        if (!isActive() || gpu == null || !gpu.dispatched || !gpu.nativeComputeRaster
                || gpu.slot.softIndirect == null || gpu.slot.softTiles == null || pagedGeometry == null
                || !(instancesBuf instanceof VulkanGpuBuffer vkInstances)
                || !(readinessBuf instanceof VulkanGpuBuffer vkReadiness)
                || !(materialBuf instanceof VulkanGpuBuffer vkMaterials)
                || !(bakeAtlasView instanceof VulkanGpuTextureView vkBake)
                || !(lightmapView instanceof VulkanGpuTextureView vkLight)
                || !(nativeDepthView instanceof VulkanGpuTextureView vkDepth)
                || !(projection.buffer() instanceof VulkanGpuBuffer vkProj)
                || !(transform.buffer() instanceof VulkanGpuBuffer vkTrans)) {
            return false;
        }
        int w = vkDepth.getWidth(0);
        int h = vkDepth.getHeight(0);
        if (w <= 0 || h <= 0 || batches == null || batches.isEmpty()) return false;
        boolean hasSolidBatch = false;
        for (int b = 0; b < batches.size(); b++) {
            if ((batches.get(b).layerMask() & 1) != 0) {
                hasSolidBatch = true;
                break;
            }
        }
        if (!hasSolidBatch) return false;

        long tilesAddr = gpu.slot.softTiles.deviceAddress();
        long metaAddr = gpu.slot.softIndirect.deviceAddress();
        long transAddr = gpu.slot.transitions.deviceAddress();
        long instBaseAddr = VulkanBda.bufferAddress(device, vkInstances);
        if (tilesAddr == 0L || metaAddr == 0L || transAddr == 0L || instBaseAddr == 0L) {
            return false;
        }
        long instAddr = instBaseAddr + instanceByteOffset;

        ensureBuffers(w, h, batches.size());
        VkCommandBuffer shared = VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
        boolean useAsync = shared != null && asyncActive() && vkDepth.texture() instanceof VulkanGpuTexture;
        VkCommandBuffer cmd = shared != null ? shared : encoder.allocateAndBeginTransientCommandBuffer();
        boolean selfClear = selfClearEnabled();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long visBytes = (long) w * h * 8L;
            if (needsInitialClear || !selfClear || dirtyUnmerged) {
                vkCmdFillBuffer(cmd, softVisBuffer.vkBuffer(), 0L, visBytes, 0);
                needsInitialClear = false;
            }
            vkCmdUpdateBuffer(cmd, softBoundsBuffer.vkBuffer(), 0L, stack.ints(0, 0x7fffffff, 0, 0));

            int batchCount = Math.min(batches.size(), spillBatchCapacity);
            int totalSlots = spillBatchCapacity * 2;
            int solidSpillTotal = spillBatchCapacity * spillCapacityPerBatch;
            ByteBuffer indInit = stack.malloc(totalSlots * 20).order(ByteOrder.nativeOrder());
            for (int b = 0; b < spillBatchCapacity; b++) {
                indInit.putInt(6);
                indInit.putInt(0);
                indInit.putInt(0);
                indInit.putInt(0);
                indInit.putInt(b * spillCapacityPerBatch);
            }
            for (int b = 0; b < spillBatchCapacity; b++) {
                indInit.putInt(6);
                indInit.putInt(0);
                indInit.putInt(0);
                indInit.putInt(0);
                indInit.putInt(solidSpillTotal + b * cutoutSpillCapacityPerBatch);
            }
            indInit.flip();
            vkCmdUpdateBuffer(cmd, spillIndirectBuffer.vkBuffer(), 0L, indInit);

            long refDepthView = vkDepth.vkImageView();
            int refDepthLayout = VK_IMAGE_LAYOUT_GENERAL;
            if (useAsync) {
                if (nativeDepthSnapshot instanceof VulkanGpuTextureView vkSnap
                        && vkSnap.getWidth(0) == w && vkSnap.getHeight(0) == h) {
                    refDepthView = vkSnap.vkImageView();
                    refDepthLayout = VK_IMAGE_LAYOUT_GENERAL;
                } else {
                    int depthVkFmt = VulkanConst.toVk(vkDepth.texture().getFormat());
                    ensureSoftRefDepth(w, h, depthVkFmt);
                    long depthTexImage = ((VulkanGpuTexture) vkDepth.texture()).vkImage();
                    var imgBarriers = VkImageMemoryBarrier.calloc(2, stack);
                    imgBarriers.get(0).sType$Default()
                            .oldLayout(VK_IMAGE_LAYOUT_GENERAL).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .image(depthTexImage)
                            .srcAccessMask(VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
                            .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT);
                    imgBarriers.get(0).subresourceRange().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1);
                    imgBarriers.get(1).sType$Default()
                            .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .image(softRefDepthImage).srcAccessMask(0).dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
                    imgBarriers.get(1).subresourceRange().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1);
                    vkCmdPipelineBarrier(cmd,
                            VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                            VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, null, null, imgBarriers);
                    var copyRegion = VkImageCopy.calloc(1, stack);
                    copyRegion.srcSubresource().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 0, 1);
                    copyRegion.dstSubresource().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 0, 1);
                    copyRegion.extent().set(w, h, 1);
                    vkCmdCopyImage(cmd, depthTexImage, VK_IMAGE_LAYOUT_GENERAL,
                            softRefDepthImage, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copyRegion);
                    var postCopy = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                            .oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                            .image(softRefDepthImage).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(0);
                    postCopy.subresourceRange().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1);
                    vkCmdPipelineBarrier(cmd,
                            VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                            0, null, null, postCopy);
                    refDepthView = softRefDepthView;
                    refDepthLayout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
                }
            } else {
                var preBarrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                        .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_SHADER_WRITE_BIT
                                | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT
                                | VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
                vkCmdPipelineBarrier(cmd,
                        VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                                | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                        0, preBarrier, null, null);
            }

            long matView = resolveBufferView(vkMaterials, VK_FORMAT_R32G32B32A32_UINT, 0L, vkMaterials.size(), stack);
            long[] bankAddrs = new long[5];
            for (int b = 0; b < batchCount; b++) {
                LodRenderer.Batch batch = batches.get(b);
                if ((batch.layerMask() & 1) == 0) continue;
                if (!pagedGeometry.resolveBankBda(device, batch.vertices(), bankAddrs)) {
                    throw new IllegalStateException("Missing BDA addresses for paged bank " + b);
                }
            }

            VulkanGpuTimings.Ticket timing = gpu.timing();
            long seq = useAsync ? asyncCompute.nextSequence() : 0L;
            VkCommandBuffer computeCmd = useAsync ? asyncCompute.beginCompute(seq) : cmd;
            if (timing != null) {
                if (!useAsync) {
                    timing.beginCompute(computeCmd, VulkanGpuTimings.Stage.NATIVE_SOFT_RASTER);
                } else if (asyncCompute.computeSupportsTimestamps()) {
                    timing.beginCompute(computeCmd, VulkanGpuTimings.Stage.NATIVE_SOFT_RASTER);
                }
            }

            vkCmdBindPipeline(computeCmd, VK_PIPELINE_BIND_POINT_COMPUTE, softPipeline.pipeline);

            var writes = VkWriteDescriptorSet.calloc(11, stack);
            VulkanVisibility.bufferDescriptor(writes.get(0), 0, vkProj, projection.offset(), projection.length(), VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, stack);
            VulkanVisibility.bufferDescriptor(writes.get(1), 1, vkTrans, transform.offset(), transform.length(), VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, stack);
            VulkanVisibility.bufferDescriptor(writes.get(2), 2, vkReadiness, 0L, 32L, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, stack);
            writes.get(3).sType$Default().dstBinding(3).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER)
                    .descriptorCount(1).pTexelBufferView(stack.longs(matView));
            imageDescriptor(writes.get(4), 4, bakeSampler, vkBake.vkImageView(), stack);
            imageDescriptor(writes.get(5), 5, linearSampler, vkLight.vkImageView(), stack);
            var depthImgInfo = VkDescriptorImageInfo.calloc(1, stack)
                    .sampler(nearestSampler).imageView(refDepthView).imageLayout(refDepthLayout);
            writes.get(6).sType$Default().dstBinding(6).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).pImageInfo(depthImgInfo);
            VulkanVisibility.bufferDescriptor(writes.get(7), 7, softVisBuffer, 0L, visBytes, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            VulkanVisibility.bufferDescriptor(writes.get(8), 8, softBoundsBuffer, 0L, 16L, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            VulkanVisibility.bufferDescriptor(writes.get(9), 9, spillQuadsBuffer, 0L, spillQuadsBuffer.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            VulkanVisibility.bufferDescriptor(writes.get(10), 10, spillIndirectBuffer, 0L, spillIndirectBuffer.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(computeCmd, VK_PIPELINE_BIND_POINT_COMPUTE, softPipeline.layout, 0, writes);

            int maxDim = maxDimPx();
            int maxBbox = maxBboxPx();
            int maxTexBbox = maxTexBboxPx();
            int pushFlags = (nativeDepthCullEnabled() ? 1 : 0) | 8 | (prescanEnabled() ? 0 : 16); // bit 0: NativeDepth cull, bit 3: analytical textureGrad, bit 4: disable pre-scan
            ByteBuffer pc = stack.malloc(COMPUTE_PUSH_BYTES).order(ByteOrder.nativeOrder());
            for (int b = 0; b < batchCount; b++) {
                LodRenderer.Batch batch = batches.get(b);
                if ((batch.layerMask() & 1) == 0) continue;
                pagedGeometry.resolveBankBda(device, batch.vertices(), bankAddrs);
                pc.clear();
                pc.putInt((int) tilesAddr).putInt((int) (tilesAddr >>> 32));
                pc.putInt((int) metaAddr).putInt((int) (metaAddr >>> 32));
                pc.putInt((int) instAddr).putInt((int) (instAddr >>> 32));
                pc.putInt((int) transAddr).putInt((int) (transAddr >>> 32));
                for (int a = 0; a < 5; a++) {
                    pc.putInt((int) bankAddrs[a]).putInt((int) (bankAddrs[a] >>> 32));
                }
                pc.putInt(b);
                pc.putInt(b * spillCapacityPerBatch);
                pc.putInt(spillCapacityPerBatch);
                pc.putInt(w);
                pc.putInt(w);
                pc.putInt(h);
                pc.putInt(maxDim);
                pc.putInt(maxBbox);
                pc.putInt(pushFlags);
                pc.putInt(maxTexBbox).putInt(spillBatchCapacity + b).putInt(solidSpillTotal + b * cutoutSpillCapacityPerBatch);
                pc.flip();
                vkCmdPushConstants(computeCmd, softPipeline.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, pc);
                vkCmdDispatchIndirect(computeCmd, gpu.slot.softIndirect.vkBuffer(), (1L + b * 2L) * 16L);
            }

            if (timing != null) {
                if (!useAsync) {
                    timing.endCompute(computeCmd, VulkanGpuTimings.Stage.NATIVE_SOFT_RASTER);
                } else if (asyncCompute.computeSupportsTimestamps()) {
                    timing.endCompute(computeCmd, VulkanGpuTimings.Stage.NATIVE_SOFT_RASTER);
                }
            }

            if (useAsync) {
                ((VulkanCommandEncoderAccess) encoder).farfield$splitMidFrameSubmit(
                        0L, 0L, 0L,
                        asyncCompute.gfxToComputeSem(), seq,
                        KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT_KHR);
                asyncCompute.submitCompute(computeCmd, seq, true);
                pendingAsyncSeq = seq;
            } else {
                var postBarrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                        .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                        .dstAccessMask(VK_ACCESS_INDIRECT_COMMAND_READ_BIT
                                | VK_ACCESS_SHADER_READ_BIT
                                | VK_ACCESS_SHADER_WRITE_BIT
                                | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                                | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
                vkCmdPipelineBarrier(cmd,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT
                                | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
                                | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
                                | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                                | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                        0, postBarrier, null, null);
                if (shared == null) checkEndAndSubmit(cmd);
                pendingAsyncSeq = 0L;
            }
            dispatchedThisFrame = true;
            cutoutSpillPending = softDecorEnabled();
            dirtyUnmerged = true;
            dispatches++;
            return true;
        } catch (RuntimeException | LinkageError err) {
            disabled = true;
            cutoutSpillPending = false;
            pendingAsyncSeq = 0L;
            failure = err.toString();
            FarField.LOGGER.warn("FarField native compute software rasterizer dispatch failed; disabling", err);
            return false;
        }
    }

    private void checkEndAndSubmit(VkCommandBuffer cmd) {
        VulkanVisibility.check(vkEndCommandBuffer(cmd), "finish native soft raster compute");
        encoder.execute(cmd);
    }

    int drawSpillAndMerge(RenderPass pass,
                          VulkanVisibility.Frame gpu,
                          List<LodRenderer.Batch> batches,
                          PagedGeometryStore pagedGeometry,
                          VulkanQuadIndexing quadIndexing,
                          GpuBuffer instancesBuf,
                          long instanceByteOffset) {
        if (!isActive() || !dispatchedThisFrame || gpu == null || !gpu.dispatched || !gpu.nativeComputeRaster
                || quadIndexing == null || pagedGeometry == null
                || !(instancesBuf instanceof VulkanGpuBuffer vkInstances)) {
            return 0;
        }
        if (!(pass instanceof FrontendRenderPassAccessor front)
                || !(front.farfield$backend() instanceof VulkanRenderPassAccess rp)) {
            return 0;
        }
        VulkanRenderPipeline base = rp.farfield$pipeline();
        if (!rp.farfield$hasDepth() || base == null || base.isClosed()) {
            return 0;
        }
        RenderPassDescriptor desc = VulkanPassHooks.descriptor(pass);
        if (desc == null || desc.depthAttachment() == null || desc.colorAttachments().isEmpty()
                || desc.colorAttachments().get(0) == null) {
            return 0;
        }
        if (!(desc.colorAttachments().get(0).textureView() instanceof VulkanGpuTextureView colorView)
                || !(desc.depthAttachment().textureView() instanceof VulkanGpuTextureView depthView)) {
            return 0;
        }

        long spillAddr = spillQuadsBuffer.deviceAddress();
        long instBaseAddr = VulkanBda.bufferAddress(device, vkInstances);
        if (spillAddr == 0L || instBaseAddr == 0L) {
            return 0;
        }
        long instAddr = instBaseAddr + instanceByteOffset;

        int colorVkFormat = ((com.mojang.renderpearl.backend.vulkan.VulkanConst.toVk(colorView.texture().getFormat())));
        int depthVkFormat = ((com.mojang.renderpearl.backend.vulkan.VulkanConst.toVk(depthView.texture().getFormat())));

        int draws = 0;
        boolean didSplit = false;
        VulkanGpuTimings.Ticket timing = gpu.timing();
        try {
            SpillPipeline sp = spillPipelineFor(base, colorVkFormat, depthVkFormat);
            MergePipeline mp = mergePipelineFor(base, colorVkFormat, depthVkFormat);
            VkCommandBuffer cmd = rp.farfield$commandBuffer();
            if (pendingAsyncSeq != 0L && rp.farfield$encoder() instanceof VulkanCommandEncoderAccess encoderAccess) {
                long waitSeq = pendingAsyncSeq;
                pendingAsyncSeq = 0L;
                int rw = colorView.getWidth(0);
                int rh = colorView.getHeight(0);
                RenderPass.RenderArea area = desc.renderArea();
                KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
                cmd = encoderAccess.farfield$splitMidFrameSubmit(
                        asyncCompute.computeToGfxSem(), waitSeq,
                        KHRSynchronization2.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT_KHR
                                | KHRSynchronization2.VK_PIPELINE_STAGE_2_VERTEX_SHADER_BIT_KHR
                                | KHRSynchronization2.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT_KHR
                                | KHRSynchronization2.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT_KHR
                                | KHRSynchronization2.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT_KHR,
                        0L, 0L, 0L);
                didSplit = true;
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    var memBarrier = VkMemoryBarrier.calloc(1, stack).sType$Default()
                            .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT)
                            .dstAccessMask(VK_ACCESS_INDIRECT_COMMAND_READ_BIT
                                    | VK_ACCESS_SHADER_READ_BIT
                                    | VK_ACCESS_SHADER_WRITE_BIT
                                    | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                                    | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
                    vkCmdPipelineBarrier(cmd,
                            VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                            VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT
                                    | VK_PIPELINE_STAGE_VERTEX_SHADER_BIT
                                    | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
                                    | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                                    | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                            0, memBarrier, null, null);
                    var colorAtt = VkRenderingAttachmentInfo.calloc(1, stack);
                    colorAtt.get(0).sType$Default()
                            .imageView(colorView.vkImageView())
                            .imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                            .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                            .storeOp(VK_ATTACHMENT_STORE_OP_STORE);
                    var depthAtt = VkRenderingAttachmentInfo.calloc(stack).sType$Default()
                            .imageView(depthView.vkImageView())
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
                    var viewport = VkViewport.calloc(1, stack)
                            .x(0.0f).y(0.0f).width(rw).height(rh).minDepth(0.0f).maxDepth(1.0f);
                    vkCmdSetViewport(cmd, 0, viewport);
                    var scissor = VkRect2D.calloc(1, stack);
                    scissor.offset().set(area.x(), area.y());
                    scissor.extent().set(area.width(), area.height());
                    vkCmdSetScissor(cmd, 0, scissor);
                }
            }
            var passUniforms = rp.farfield$uniforms();
            List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
            int batchCount = Math.min(batches.size(), spillBatchCapacity);

            if (timing != null) timing.beginGraphics(pass, VulkanGpuTimings.Stage.NATIVE_SOFT_SPILL);
            boolean newlyBound = rp.farfield$bindMeshPipeline(sp.pipeline);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                if (newlyBound) {
                    var writes = VkWriteDescriptorSet.calloc(baseUniforms.size(), stack);
                    if (sp.bankUniformIndices != null) {
                        boolean missingBank = false;
                        for (int idx : sp.bankUniformIndices) {
                            if (idx < 0 || idx >= passUniforms.size() || passUniforms.get(idx) == null) {
                                missingBank = true;
                                break;
                            }
                        }
                        if (missingBank) {
                            for (int b = 0; b < batchCount; b++) {
                                LodRenderer.Batch batch = batches.get(b);
                                if ((batch.layerMask() & 1) != 0) {
                                    pagedGeometry.bind(pass, batch.vertices());
                                    break;
                                }
                            }
                        }
                    }
                    VulkanMeshShader.pushBaseUniforms(baseUniforms, rp, writes, stack);
                    KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, sp.layout, 0, writes);
                    vkCmdBindIndexBuffer(cmd, quadIndexing.indexVkBuffer(gpu.useShortIndices), 0L,
                            gpu.useShortIndices ? VK_INDEX_TYPE_UINT16 : VK_INDEX_TYPE_UINT32);
                }
                long[] bankAddrs = new long[5];
                GpuBuffer lastBankVertices = null;
                ByteBuffer pc = stack.malloc(SPILL_PUSH_BYTES).order(ByteOrder.nativeOrder());
                for (int b = 0; b < batchCount; b++) {
                    LodRenderer.Batch batch = batches.get(b);
                    if ((batch.layerMask() & 1) == 0) continue;
                    boolean bdaOk = pagedGeometry.resolveBankBda(device, batch.vertices(), bankAddrs);
                    if (sp.bankUniformIndices != null && (batch.vertices() != lastBankVertices || !bdaOk)) {
                        pagedGeometry.bind(pass, batch.vertices());
                        lastBankVertices = batch.vertices();
                        var writes = VkWriteDescriptorSet.calloc(sp.bankUniformIndices.length, stack);
                        VulkanMeshShader.pushBankUniforms(baseUniforms, sp.bankUniformIndices, rp, writes, stack);
                        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, sp.layout, 0, writes);
                    }
                    pc.clear();
                    pc.putInt((int) spillAddr).putInt((int) (spillAddr >>> 32));
                    pc.putInt((int) instAddr).putInt((int) (instAddr >>> 32));
                    for (int a = 0; a < 5; a++) {
                        pc.putInt((int) bankAddrs[a]).putInt((int) (bankAddrs[a] >>> 32));
                    }
                    pc.putInt(bdaOk ? 8 : 0);
                    pc.putInt((b + 1) * spillCapacityPerBatch);
                    pc.flip();
                    vkCmdPushConstants(cmd, sp.layout, VK_SHADER_STAGE_VERTEX_BIT, 0, pc);
                    vkCmdDrawIndexedIndirect(cmd, spillIndirectBuffer.vkBuffer(), (long) b * 20L, 1, 20);
                    spillDraws++;
                    draws++;
                }
            } finally {
                if (timing != null) timing.endGraphics(pass, VulkanGpuTimings.Stage.NATIVE_SOFT_SPILL);
            }

            if (timing != null) timing.beginGraphics(pass, VulkanGpuTimings.Stage.NATIVE_SOFT_MERGE);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                rp.farfield$bindMeshPipeline(mp.pipeline);
                var writes = VkWriteDescriptorSet.calloc(5, stack);
                VulkanVisibility.bufferDescriptor(writes.get(0), 0, softVisBuffer, 0L, (long) softWidth * softHeight * 8L, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
                VulkanVisibility.bufferDescriptor(writes.get(1), 1, softBoundsBuffer, 0L, 16L, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
                VulkanMeshShader.writeUniformDescriptor(baseUniforms.get(mp.projIndex), 2, passUniforms.get(mp.projIndex), rp, writes.get(2), stack);
                VulkanMeshShader.writeUniformDescriptor(baseUniforms.get(mp.dynIndex), 3, passUniforms.get(mp.dynIndex), rp, writes.get(3), stack);
                VulkanMeshShader.writeUniformDescriptor(baseUniforms.get(mp.fogIndex), 4, passUniforms.get(mp.fogIndex), rp, writes.get(4), stack);
                KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, mp.layout, 0, writes);
                vkCmdPushConstants(cmd, mp.layout, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0,
                        stack.ints(softWidth, softWidth, softHeight, selfClearEnabled() ? 1 : 0));
                vkCmdDraw(cmd, 6, 1, 0, 0);
                dispatchedThisFrame = false;
                if (selfClearEnabled()) {
                    dirtyUnmerged = false;
                }
                merges++;
                draws++;
            } finally {
                if (timing != null) timing.endGraphics(pass, VulkanGpuTimings.Stage.NATIVE_SOFT_MERGE);
                rp.farfield$restorePipeline();
                if (didSplit) {
                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        vkCmdBindIndexBuffer(cmd, quadIndexing.indexVkBuffer(gpu.useShortIndices), 0L,
                                gpu.useShortIndices ? VK_INDEX_TYPE_UINT16 : VK_INDEX_TYPE_UINT32);
                        if (gpu.slot != null && gpu.slot.transitions != null) {
                            vkCmdBindVertexBuffers(cmd, 1,
                                    stack.longs(vkInstances.vkBuffer(), gpu.slot.transitions.vkBuffer()),
                                    stack.longs(instanceByteOffset, 0L));
                        }
                    }
                }
            }

            if (!loggedActive) {
                loggedActive = true;
                FarField.LOGGER.info("FarField Native Direct-Lit SW Rasterizer active: {}x{}, tileSize={}, maxCellPx={}, maxDim={}, maxBbox={}, maxTexBbox={}, selfClear={}, nativeDepthCull={}",
                        softWidth, softHeight, tileSize(), maxCellPx(), maxDimPx(), maxBboxPx(), maxTexBboxPx(), selfClearEnabled(), nativeDepthCullEnabled());
            }
            return draws;
        } catch (RuntimeException | LinkageError err) {
            disabled = true;
            cutoutSpillPending = false;
            failure = err.toString();
            FarField.LOGGER.warn("FarField native software rasterizer draw/merge failed; restoring HW pipeline", err);
            rp.farfield$restorePipeline();
            return draws;
        }
    }

    int drawCutoutSpill(RenderPass pass,
                        VulkanVisibility.Frame gpu,
                        List<LodRenderer.Batch> batches,
                        PagedGeometryStore pagedGeometry,
                        VulkanQuadIndexing quadIndexing,
                        GpuBuffer instancesBuf,
                        long instanceByteOffset) {
        boolean pending = cutoutSpillPending;
        cutoutSpillPending = false;
        if (!isActive() || !pending || gpu == null || !gpu.dispatched || !gpu.nativeComputeRaster
                || quadIndexing == null || pagedGeometry == null
                || !(instancesBuf instanceof VulkanGpuBuffer vkInstances)) {
            return 0;
        }
        if (!(pass instanceof FrontendRenderPassAccessor front)
                || !(front.farfield$backend() instanceof VulkanRenderPassAccess rp)) {
            return 0;
        }
        VulkanRenderPipeline base = rp.farfield$pipeline();
        if (!rp.farfield$hasDepth() || base == null || base.isClosed()) {
            return 0;
        }
        RenderPassDescriptor desc = VulkanPassHooks.descriptor(pass);
        if (desc == null || desc.depthAttachment() == null || desc.colorAttachments().isEmpty()
                || desc.colorAttachments().get(0) == null) {
            return 0;
        }
        if (!(desc.colorAttachments().get(0).textureView() instanceof VulkanGpuTextureView colorView)
                || !(desc.depthAttachment().textureView() instanceof VulkanGpuTextureView depthView)) {
            return 0;
        }

        long spillAddr = spillQuadsBuffer.deviceAddress();
        long instBaseAddr = VulkanBda.bufferAddress(device, vkInstances);
        if (spillAddr == 0L || instBaseAddr == 0L) {
            return 0;
        }
        long instAddr = instBaseAddr + instanceByteOffset;
        int colorVkFormat = com.mojang.renderpearl.backend.vulkan.VulkanConst.toVk(colorView.texture().getFormat());
        int depthVkFormat = com.mojang.renderpearl.backend.vulkan.VulkanConst.toVk(depthView.texture().getFormat());

        int draws = 0;
        VulkanGpuTimings.Ticket timing = gpu.timing();
        try {
            SpillPipeline sp = spillPipelineFor(base, colorVkFormat, depthVkFormat);
            VkCommandBuffer cmd = rp.farfield$commandBuffer();
            var passUniforms = rp.farfield$uniforms();
            List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
            int batchCount = Math.min(batches.size(), spillBatchCapacity);
            int solidSpillTotal = spillBatchCapacity * spillCapacityPerBatch;

            if (timing != null) timing.beginGraphics(pass, VulkanGpuTimings.Stage.NATIVE_SOFT_SPILL);
            boolean newlyBound = rp.farfield$bindMeshPipeline(sp.pipeline);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                if (newlyBound) {
                    var writes = VkWriteDescriptorSet.calloc(baseUniforms.size(), stack);
                    if (sp.bankUniformIndices != null) {
                        boolean missingBank = false;
                        for (int idx : sp.bankUniformIndices) {
                            if (idx < 0 || idx >= passUniforms.size() || passUniforms.get(idx) == null) {
                                missingBank = true;
                                break;
                            }
                        }
                        if (missingBank) {
                            for (int b = 0; b < batchCount; b++) {
                                LodRenderer.Batch batch = batches.get(b);
                                if ((batch.layerMask() & 1) != 0) {
                                    pagedGeometry.bind(pass, batch.vertices());
                                    break;
                                }
                            }
                        }
                    }
                    VulkanMeshShader.pushBaseUniforms(baseUniforms, rp, writes, stack);
                    KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, sp.layout, 0, writes);
                    vkCmdBindIndexBuffer(cmd, quadIndexing.indexVkBuffer(gpu.useShortIndices), 0L,
                            gpu.useShortIndices ? VK_INDEX_TYPE_UINT16 : VK_INDEX_TYPE_UINT32);
                }
                long[] bankAddrs = new long[5];
                GpuBuffer lastBankVertices = null;
                ByteBuffer pc = stack.malloc(SPILL_PUSH_BYTES).order(ByteOrder.nativeOrder());
                for (int b = 0; b < batchCount; b++) {
                    LodRenderer.Batch batch = batches.get(b);
                    if ((batch.layerMask() & 1) == 0) continue;
                    boolean bdaOk = pagedGeometry.resolveBankBda(device, batch.vertices(), bankAddrs);
                    if (sp.bankUniformIndices != null && (batch.vertices() != lastBankVertices || !bdaOk)) {
                        pagedGeometry.bind(pass, batch.vertices());
                        lastBankVertices = batch.vertices();
                        var writes = VkWriteDescriptorSet.calloc(sp.bankUniformIndices.length, stack);
                        VulkanMeshShader.pushBankUniforms(baseUniforms, sp.bankUniformIndices, rp, writes, stack);
                        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, sp.layout, 0, writes);
                    }
                    pc.clear();
                    pc.putInt((int) spillAddr).putInt((int) (spillAddr >>> 32));
                    pc.putInt((int) instAddr).putInt((int) (instAddr >>> 32));
                    for (int a = 0; a < 5; a++) {
                        pc.putInt((int) bankAddrs[a]).putInt((int) (bankAddrs[a] >>> 32));
                    }
                    pc.putInt(bdaOk ? 8 : 0);
                    pc.putInt(solidSpillTotal + (b + 1) * cutoutSpillCapacityPerBatch);
                    pc.flip();
                    vkCmdPushConstants(cmd, sp.layout, VK_SHADER_STAGE_VERTEX_BIT, 0, pc);
                    vkCmdDrawIndexedIndirect(cmd, spillIndirectBuffer.vkBuffer(), (long) (spillBatchCapacity + b) * 20L, 1, 20);
                    cutoutSpillDraws++;
                    draws++;
                }
            } finally {
                if (timing != null) timing.endGraphics(pass, VulkanGpuTimings.Stage.NATIVE_SOFT_SPILL);
                rp.farfield$restorePipeline();
            }
            return draws;
        } catch (RuntimeException | LinkageError err) {
            disabled = true;
            failure = err.toString();
            FarField.LOGGER.warn("FarField native software rasterizer cutout spill draw failed; restoring HW pipeline", err);
            rp.farfield$restorePipeline();
            return draws;
        }
    }

    static int nextBatchCapacity(int batches) {
        return Math.max(INITIAL_SPILL_BATCHES, Integer.highestOneBit(Math.max(1, batches - 1)) << 1);
    }

    private void ensureBuffers(int width, int height, int batches) {
        lastUsedNanos = System.nanoTime();
        if (!auxAllocated) {
            softBoundsBuffer = VulkanVisibility.NativeBuffer.create(device, 64L, GpuBuffer.USAGE_COPY_DST, false);
            spillCapacityPerBatch = DEFAULT_SPILL_CAP_PER_BATCH;
            cutoutSpillCapacityPerBatch = spillCapacityPerBatch / CUTOUT_SPILL_DIV;
            allocateSpillBuffers(batches);
            auxAllocated = true;
        } else if (batches > spillBatchCapacity) {
            spillQuadsBuffer.close();
            spillIndirectBuffer.close();
            allocateSpillBuffers(batches);
        }
        long needBytes = Math.max(64L, (long) width * height * 8L);
        if (softVisBuffer == null || softVisBuffer.size() < needBytes) {
            if (softVisBuffer != null) softVisBuffer.close();
            softVisBuffer = VulkanVisibility.NativeBuffer.create(device, needBytes, GpuBuffer.USAGE_COPY_DST, false);
            needsInitialClear = true;
        }
        if (softWidth != width || softHeight != height) {
            needsInitialClear = true;
        }
        softWidth = width;
        softHeight = height;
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
                    "allocate native soft ref depth image");
            nextImage = pImg.get(0);
            nextAlloc = pAlloc.get(0);

            var viewInfo = VkImageViewCreateInfo.calloc(stack).sType$Default()
                    .image(nextImage)
                    .viewType(VK_IMAGE_VIEW_TYPE_2D)
                    .format(vkFormat);
            viewInfo.subresourceRange().set(VK_IMAGE_ASPECT_DEPTH_BIT, 0, 1, 0, 1);
            var pView = stack.mallocLong(1);
            VulkanVisibility.check(vkCreateImageView(device.vkDevice(), viewInfo, null, pView),
                    "create native soft ref depth view");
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
            encoder.queueForDestroy(() -> {
                if (oldView != 0L) vkDestroyImageView(device.vkDevice(), oldView, null);
                if (oldImage != 0L) Vma.vmaDestroyImage(device.vma(), oldImage, oldAlloc);
            });
        }
    }

    static boolean shouldReclaimIdle(boolean hasResources, boolean hasPendingAsync, long lastUsedNanos,
                                     long nowNanos, long thresholdNanos) {
        return thresholdNanos > 0L && hasResources && !hasPendingAsync && (nowNanos - lastUsedNanos) >= thresholdNanos;
    }

    boolean hasAllocatedResources() {
        return softVisBuffer != null || auxAllocated || softRefDepthImage != 0L;
    }

    long idleReclaims() { return idleReclaims; }

    boolean reclaimIdleResources(long nowNanos, long idleThresholdNanos) {
        if (closed || idleThresholdNanos <= 0L || dispatchedThisFrame || pendingAsyncSeq != 0L) return false;
        if (shouldReclaimIdle(hasAllocatedResources(), false, lastUsedNanos, nowNanos, idleThresholdNanos)) {
            retireSoftRefDepth();
            if (softVisBuffer != null) { softVisBuffer.close(); softVisBuffer = null; }
            if (softBoundsBuffer != null) { softBoundsBuffer.close(); softBoundsBuffer = null; }
            if (spillQuadsBuffer != null) { spillQuadsBuffer.close(); spillQuadsBuffer = null; }
            if (spillIndirectBuffer != null) { spillIndirectBuffer.close(); spillIndirectBuffer = null; }
            auxAllocated = false;
            spillBatchCapacity = 0;
            cutoutSpillCapacityPerBatch = 0;
            softWidth = 0;
            softHeight = 0;
            needsInitialClear = false;
            idleReclaims++;
            return true;
        }
        if (shouldReclaimIdle(softRefDepthImage != 0L, false, lastSoftRefDepthUsedNanos, nowNanos, idleThresholdNanos)) {
            retireSoftRefDepth();
            idleReclaims++;
            return true;
        }
        return false;
    }

    private void allocateSpillBuffers(int batches) {
        spillBatchCapacity = nextBatchCapacity(batches);
        spillQuadsBuffer = VulkanVisibility.NativeBuffer.create(
                device, (long) spillBatchCapacity * (spillCapacityPerBatch + cutoutSpillCapacityPerBatch) * 8L,
                GpuBuffer.USAGE_COPY_DST, false, true);
        spillIndirectBuffer = VulkanVisibility.NativeBuffer.create(
                device, Math.max(64L, (long) spillBatchCapacity * 2L * 20L),
                GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_COPY_DST, false);
    }

    private long resolveBufferView(VulkanGpuBuffer buf, int vkFormat, long offset, long range, MemoryStack stack) {
        if (buf instanceof VulkanTexelViewAccess owner) {
            TexelBufferViews views = owner.farfield$texelViews();
            long existing = views.find(vkFormat, offset, range);
            if (existing != 0L) {
                TexelBufferViews.hit();
                return existing;
            }
            var info = VkBufferViewCreateInfo.calloc(stack).sType$Default()
                    .buffer(buf.vkBuffer()).offset(offset).range(range).format(vkFormat);
            var out = stack.mallocLong(1);
            VulkanVisibility.check(vkCreateBufferView(device.vkDevice(), info, null, out), "create native soft buffer view");
            long created = out.get(0);
            TexelBufferViews.created();
            if (views.remember(vkFormat, offset, range, created)) {
                TexelBufferViews.retained();
                return created;
            }
            encoder.queueForDestroy(() -> vkDestroyBufferView(device.vkDevice(), created, null));
            return created;
        }
        throw new IllegalStateException("Expected VulkanTexelViewAccess buffer");
    }

    private static void imageDescriptor(VkWriteDescriptorSet write, int binding, long sampler, long view, MemoryStack stack) {
        var imgInfo = VkDescriptorImageInfo.calloc(1, stack)
                .sampler(sampler).imageView(view).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
        write.sType$Default().dstBinding(binding).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .descriptorCount(1).pImageInfo(imgInfo);
    }

    private SpillPipeline spillPipelineFor(VulkanRenderPipeline base, int colorVkFormat, int depthVkFormat) {
        SpillPipeline existing = spillPipelines.get(base);
        if (existing != null && existing.colorVkFormat == colorVkFormat && existing.depthVkFormat == depthVkFormat) {
            return existing;
        }
        var it = spillPipelines.entrySet().iterator();
        while (it.hasNext()) {
            var e = it.next();
            if (e.getKey().isClosed()) {
                it.remove();
                SpillPipeline dead = e.getValue();
                encoder.queueForDestroy(dead::destroy);
            }
        }
        if (existing != null) {
            spillPipelines.remove(base);
            encoder.queueForDestroy(existing::destroy);
        }
        SpillPipeline created = createSpillPipeline(base, colorVkFormat, depthVkFormat);
        spillPipelines.put(base, created);
        return created;
    }

    private SpillPipeline createSpillPipeline(VulkanRenderPipeline base, int colorVkFormat, int depthVkFormat) {
        List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
        int baseCount = baseUniforms.size();
        if (baseCount > maxPushDescriptors) {
            throw new IllegalStateException("Spill descriptor count exceeds maxPushDescriptors: " + baseCount);
        }
        var modules = ((VulkanRenderPipelineAccessor) (Object) base).farfield$shaderModules();
        if (modules == null || modules.size() != 2) {
            throw new IllegalStateException("Expected 2 shader modules in base pipeline");
        }
        long borrowedFrag = modules.getLong(1);

        Map<String, String> defines = new HashMap<>();
        int[] bankIndices = new int[5];
        int bankFound = 0;
        for (int i = 0; i < baseCount; i++) {
            String uName = baseUniforms.get(i).name();
            defines.put("BIND_" + VulkanMeshShader.sanitizeBindName(uName), Integer.toString(i));
            if ("Projection".equals(uName)) defines.put("BIND_PROJECTION", Integer.toString(i));
            else if ("DynamicTransforms".equals(uName)) defines.put("BIND_DYNAMIC_TRANSFORMS", Integer.toString(i));
            else if ("SectionReadiness".equals(uName)) defines.put("BIND_SECTION_READINESS", Integer.toString(i));
            else if ("LodCamera".equals(uName)) defines.put("BIND_LOD_CAMERA", Integer.toString(i));
            else if ("MaterialFaces".equals(uName)) defines.put("BIND_MATERIAL_FACES", Integer.toString(i));
            else if ("GeometryPages".equals(uName)) { defines.put("BIND_GEOMETRY_PAGES", Integer.toString(i)); bankIndices[0] = i; bankFound++; }
            else if ("QuadRecords0".equals(uName)) { defines.put("BIND_QUAD_RECORDS_0", Integer.toString(i)); bankIndices[1] = i; bankFound++; }
            else if ("QuadRecords1".equals(uName)) { defines.put("BIND_QUAD_RECORDS_1", Integer.toString(i)); bankIndices[2] = i; bankFound++; }
            else if ("QuadRecords2".equals(uName)) { defines.put("BIND_QUAD_RECORDS_2", Integer.toString(i)); bankIndices[3] = i; bankFound++; }
            else if ("QuadRecords3".equals(uName)) { defines.put("BIND_QUAD_RECORDS_3", Integer.toString(i)); bankIndices[4] = i; bankFound++; }
        }
        int[] resolvedBanks = bankFound == 5 ? bankIndices : null;

        long vertMod = 0L, descLayout = 0L, pipeLayout = 0L, vkPipeline = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var out = stack.mallocLong(1);
            vertMod = compileShader(device, "/assets/farfield/shaders/core/native_soft_spill.vert",
                    Shaderc.shaderc_vertex_shader, "native_soft_spill.vert", defines);

            var bindings = VkDescriptorSetLayoutBinding.calloc(baseCount, stack);
            int sharedStages = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
            for (int i = 0; i < baseCount; i++) {
                int dtype = switch (baseUniforms.get(i).type()) {
                    case UNIFORM_BUFFER -> VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
                    case COMBINED_IMAGE_SAMPLER -> VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                    case TEXEL_BUFFER -> VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER;
                };
                bindings.get(i).binding(i).descriptorType(dtype).descriptorCount(1).stageFlags(sharedStages);
            }
            var descInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                    .pBindings(bindings);
            VulkanVisibility.check(vkCreateDescriptorSetLayout(device.vkDevice(), descInfo, null, out), "create spill desc layout");
            descLayout = out.get(0);

            var pushRange = VkPushConstantRange.calloc(1, stack)
                    .stageFlags(VK_SHADER_STAGE_VERTEX_BIT).offset(0).size(SPILL_PUSH_BYTES);
            var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(descLayout)).pPushConstantRanges(pushRange);
            VulkanVisibility.check(vkCreatePipelineLayout(device.vkDevice(), layoutInfo, null, out), "create spill pipe layout");
            pipeLayout = out.get(0);

            var mainName = stack.UTF8("main");
            var stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
            stages.get(0).sType$Default().stage(VK_SHADER_STAGE_VERTEX_BIT).module(vertMod).pName(mainName);
            stages.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(borrowedFrag).pName(mainName);

            var vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default();
            var inputAsm = VkPipelineInputAssemblyStateCreateInfo.calloc(stack).sType$Default().topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
            var raster = VkPipelineRasterizationStateCreateInfo.calloc(stack).sType$Default()
                    .polygonMode(VK_POLYGON_MODE_FILL).cullMode(VK_CULL_MODE_BACK_BIT).frontFace(VK_FRONT_FACE_CLOCKWISE).lineWidth(1.0f);
            var depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default()
                    .depthTestEnable(true).depthWriteEnable(true).depthCompareOp(VK_COMPARE_OP_GREATER_OR_EQUAL);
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
                    .depthAttachmentFormat(depthVkFormat);

            var pipeInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack).sType$Default()
                    .pStages(stages).pVertexInputState(vertexInput).pInputAssemblyState(inputAsm)
                    .pRasterizationState(raster).pDepthStencilState(depth).pColorBlendState(blend)
                    .pViewportState(viewport).pMultisampleState(msaa).pDynamicState(dyn)
                    .layout(pipeLayout).pNext(rendering.address());
            VulkanVisibility.check(vkCreateGraphicsPipelines(device.vkDevice(), VK_NULL_HANDLE, pipeInfo, null, out),
                    "create native soft spill graphics pipeline");
            vkPipeline = out.get(0);

            SpillPipeline result = new SpillPipeline(colorVkFormat, depthVkFormat, resolvedBanks, descLayout, pipeLayout, vkPipeline);
            descLayout = pipeLayout = vkPipeline = 0L;
            return result;
        } finally {
            if (vertMod != 0L) vkDestroyShaderModule(device.vkDevice(), vertMod, null);
            if (vkPipeline != 0L) vkDestroyPipeline(device.vkDevice(), vkPipeline, null);
            if (pipeLayout != 0L) vkDestroyPipelineLayout(device.vkDevice(), pipeLayout, null);
            if (descLayout != 0L) vkDestroyDescriptorSetLayout(device.vkDevice(), descLayout, null);
        }
    }

    private MergePipeline mergePipelineFor(VulkanRenderPipeline base, int colorVkFormat, int depthVkFormat) {
        long key = (((long) colorVkFormat) << 32) | (depthVkFormat & 0xffffffffL);
        MergePipeline existing = mergePipelines.get(key);
        if (existing != null) return existing;

        List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
        int projIdx = -1, dynIdx = -1, fogIdx = -1;
        for (int i = 0; i < baseUniforms.size(); i++) {
            String name = baseUniforms.get(i).name();
            if ("Projection".equals(name)) projIdx = i;
            else if ("DynamicTransforms".equals(name)) dynIdx = i;
            else if ("Fog".equals(name)) fogIdx = i;
        }
        if (projIdx < 0 || dynIdx < 0 || fogIdx < 0) {
            throw new IllegalStateException("Base pipeline missing Projection/DynamicTransforms/Fog uniforms");
        }

        long vertMod = 0L, fragMod = 0L, descLayout = 0L, pipeLayout = 0L, vkPipeline = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var out = stack.mallocLong(1);
            vertMod = compileShader(device, "/assets/farfield/shaders/core/native_soft_merge.vert",
                    Shaderc.shaderc_vertex_shader, "native_soft_merge.vert", Map.of());
            fragMod = compileShader(device, "/assets/farfield/shaders/core/native_soft_merge.frag",
                    Shaderc.shaderc_fragment_shader, "native_soft_merge.frag", Map.of());

            var bindings = VkDescriptorSetLayoutBinding.calloc(5, stack);
            bindings.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
            bindings.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_VERTEX_BIT);
            bindings.get(2).binding(2).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_VERTEX_BIT);
            bindings.get(3).binding(3).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
            bindings.get(4).binding(4).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
            var descInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                    .pBindings(bindings);
            VulkanVisibility.check(vkCreateDescriptorSetLayout(device.vkDevice(), descInfo, null, out), "create merge desc layout");
            descLayout = out.get(0);

            var pushRange = VkPushConstantRange.calloc(1, stack)
                    .stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT).offset(0).size(MERGE_PUSH_BYTES);
            var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(descLayout)).pPushConstantRanges(pushRange);
            VulkanVisibility.check(vkCreatePipelineLayout(device.vkDevice(), layoutInfo, null, out), "create merge pipe layout");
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
                    .depthAttachmentFormat(depthVkFormat);

            var pipeInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack).sType$Default()
                    .pStages(stages).pVertexInputState(vertexInput).pInputAssemblyState(inputAsm)
                    .pRasterizationState(raster).pDepthStencilState(depth).pColorBlendState(blend)
                    .pViewportState(viewport).pMultisampleState(msaa).pDynamicState(dyn)
                    .layout(pipeLayout).pNext(rendering.address());
            VulkanVisibility.check(vkCreateGraphicsPipelines(device.vkDevice(), VK_NULL_HANDLE, pipeInfo, null, out),
                    "create native soft merge graphics pipeline");
            vkPipeline = out.get(0);

            MergePipeline created = new MergePipeline(projIdx, dynIdx, fogIdx, descLayout, pipeLayout, vkPipeline);
            descLayout = pipeLayout = vkPipeline = 0L;
            mergePipelines.put(key, created);
            return created;
        } finally {
            if (fragMod != 0L) vkDestroyShaderModule(device.vkDevice(), fragMod, null);
            if (vertMod != 0L) vkDestroyShaderModule(device.vkDevice(), vertMod, null);
            if (vkPipeline != 0L) vkDestroyPipeline(device.vkDevice(), vkPipeline, null);
            if (pipeLayout != 0L) vkDestroyPipelineLayout(device.vkDevice(), pipeLayout, null);
            if (descLayout != 0L) vkDestroyDescriptorSetLayout(device.vkDevice(), descLayout, null);
        }
    }

    private static long compileShader(VulkanDevice device, String resourcePath, int kind,
                                      String label, Map<String, String> defines) {
        String source;
        try (var in = VulkanNativeSoftRaster.class.getResourceAsStream(resourcePath)) {
            if (in == null) throw new IOException("Missing shader " + resourcePath);
            source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        long compiler = Shaderc.shaderc_compiler_initialize();
        long options = Shaderc.shaderc_compile_options_initialize();
        long result = 0L;
        ByteBuffer srcBuf = null;
        try {
            Shaderc.shaderc_compile_options_set_target_env(options, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_2);
            Shaderc.shaderc_compile_options_set_optimization_level(options, Shaderc.shaderc_optimization_level_performance);
            for (var e : defines.entrySet()) {
                Shaderc.shaderc_compile_options_add_macro_definition(options, e.getKey(), e.getValue());
            }
            srcBuf = MemoryUtil.memUTF8(source, false);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                result = Shaderc.shaderc_compile_into_spv(compiler, srcBuf, kind, stack.UTF8(label), stack.UTF8("main"), options);
            }
            if (Shaderc.shaderc_result_get_compilation_status(result) != Shaderc.shaderc_compilation_status_success) {
                throw new IllegalStateException("FarField " + label + " SPIR-V failed: " + Shaderc.shaderc_result_get_error_message(result));
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var info = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(Shaderc.shaderc_result_get_bytes(result));
                var out = stack.mallocLong(1);
                VulkanVisibility.check(vkCreateShaderModule(device.vkDevice(), info, null, out), "create module " + label);
                return out.get(0);
            }
        } finally {
            if (srcBuf != null) MemoryUtil.memFree(srcBuf);
            if (result != 0L) Shaderc.shaderc_result_release(result);
            Shaderc.shaderc_compile_options_release(options);
            Shaderc.shaderc_compiler_release(compiler);
        }
    }

    @Override
    public void close() {
        if (closed) return;
        if (pendingAsyncSeq != 0L && asyncCompute != null) {
            asyncCompute.waitOnHost(pendingAsyncSeq);
            pendingAsyncSeq = 0L;
        }
        closed = true;
        dispatchedThisFrame = false;
        cutoutSpillPending = false;
        retireSoftRefDepth();
        if (softVisBuffer != null) { softVisBuffer.close(); softVisBuffer = null; }
        if (softBoundsBuffer != null) { softBoundsBuffer.close(); softBoundsBuffer = null; }
        if (spillQuadsBuffer != null) { spillQuadsBuffer.close(); spillQuadsBuffer = null; }
        if (spillIndirectBuffer != null) { spillIndirectBuffer.close(); spillIndirectBuffer = null; }

        var spDestroy = List.copyOf(spillPipelines.values());
        spillPipelines.clear();
        var mpDestroy = List.copyOf(mergePipelines.values());
        mergePipelines.clear();
        long s1 = nearestSampler, s2 = bakeSampler, s3 = linearSampler;
        var spComp = softPipeline;
        encoder.queueForDestroy(() -> {
            for (SpillPipeline p : spDestroy) p.destroy();
            for (MergePipeline p : mpDestroy) p.destroy();
            if (spComp != null) spComp.destroy();
            if (s1 != 0L) vkDestroySampler(device.vkDevice(), s1, null);
            if (s2 != 0L) vkDestroySampler(device.vkDevice(), s2, null);
            if (s3 != 0L) vkDestroySampler(device.vkDevice(), s3, null);
        });
    }

    private final class SpillPipeline {
        final int colorVkFormat;
        final int depthVkFormat;
        final int[] bankUniformIndices;
        long descriptorLayout, layout, pipeline;

        SpillPipeline(int colorVkFormat, int depthVkFormat, int[] bankUniformIndices,
                      long descriptorLayout, long layout, long pipeline) {
            this.colorVkFormat = colorVkFormat;
            this.depthVkFormat = depthVkFormat;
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

    private final class MergePipeline {
        final int projIndex, dynIndex, fogIndex;
        long descriptorLayout, layout, pipeline;

        MergePipeline(int projIndex, int dynIndex, int fogIndex,
                      long descriptorLayout, long layout, long pipeline) {
            this.projIndex = projIndex;
            this.dynIndex = dynIndex;
            this.fogIndex = fogIndex;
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
