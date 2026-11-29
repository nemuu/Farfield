package dev.farfield.client.render;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import dev.farfield.FarField;
import dev.farfield.PipelineOptions;
import dev.farfield.mixin.FrontendRenderPassAccessor;
import dev.farfield.mixin.VulkanDeviceAccessor;
import dev.farfield.mixin.VulkanRenderPipelineAccessor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VkBufferViewCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderFeaturesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderPropertiesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDevicePushDescriptorPropertiesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceSubgroupProperties;
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState;
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDynamicStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineMultisampleStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRenderingCreateInfoKHR;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineViewportStateCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import static org.lwjgl.vulkan.VK12.*;

/**
 * Optional {@code VK_EXT_mesh_shader} frontend for non-shader-pack OPAQUE and PRE_DEPTH passes,
 * opt-in via {@code -Dfarfield.meshShader=true}.
 * Defaults to a 4-threads-per-quad ({@code 8 quads/meshlet}, {@code 32v/16p}) Mesh-Only indirect-count
 * pipeline using {@code vkCmdDrawMeshTasksIndirectCountEXT} ({@code gl_DrawID}), with Task+Mesh
 * available when {@code indirectCount} is unsupported or {@code -Dfarfield.meshTaskShader=true} is set.
 * Override quads per meshlet via {@code -Dfarfield.meshletQuads=8|16} and per-quad culling via
 * {@code -Dfarfield.meshQuadCull=true}.
 */
public final class VulkanMeshShader implements AutoCloseable {
    public static final VulkanPNextStruct MESH_SHADER_FEATURES_STRUCT =
            new VulkanPNextStruct(VkPhysicalDeviceMeshShaderFeaturesEXT.class);
    public static final FeatureSet FEATURE = new FeatureSet(
            "FarField mesh shader",
            Set.of(EXTMeshShader.VK_EXT_MESH_SHADER_EXTENSION_NAME),
            Set.of(
                    new VulkanFeature(MESH_SHADER_FEATURES_STRUCT, "taskShader"),
                    new VulkanFeature(MESH_SHADER_FEATURES_STRUCT, "meshShader")));

    static final int QUADS_PER_MESHLET = 8;
    private static final int PUSH_CONSTANT_BYTES = 16;
    private static final int PACK_PUSH_CONSTANT_BYTES = 80;
    private static final int NATIVE_SOLID_PUSH_CONSTANT_BYTES = 88;
    private static final int MIN_PUSH_DESCRIPTORS = 22;

    private final VulkanDevice device;
    private final VulkanVisibility.ComputePipeline indirectPipeline;
    private final VulkanVisibility.ComputePipeline splitIndirectPipeline;
    private final VulkanVisibility.ComputePipeline nativeSolidSplitIndirectPipeline;
    private final boolean nativeEnabled;
    private final boolean packEnabled;
    private final boolean useTaskShader;
    private final int quadsPerMeshlet;
    private final int nativeSolidQuadsPerMeshlet;
    private final int maxPushDescriptors;
    private final int maxDrawsPerBatch;
    private final boolean subgroupTask32;
    private final boolean subgroupMeshShuffle;
    private final boolean quadCullEnabled = Boolean.getBoolean("farfield.meshQuadCull");
    private final IdentityHashMap<VulkanRenderPipeline, MeshPipeline> pipelines = new IdentityHashMap<>();
    private final IdentityHashMap<VulkanRenderPipeline, MeshPipeline> packPipelines = new IdentityHashMap<>();
    private final IdentityHashMap<VulkanRenderPipeline, MeshPipeline> packVisPipelines = new IdentityHashMap<>();
    private final IdentityHashMap<VulkanRenderPipeline, MeshPipeline> packCutoutVisPipelines = new IdentityHashMap<>();
    private final IdentityHashMap<VulkanRenderPipeline, MeshPipeline> nativeSolidPipelines = new IdentityHashMap<>();
    private String failure = "";
    private String packFailure = "";
    private String nativeSolidFailure = "";
    private boolean disabled;
    private boolean packDisabled;
    private boolean nativeSolidDisabled;
    private boolean loggedPackActive;
    private boolean loggedNativeSolidActive;
    private long draws;
    private long packDraws;
    private long nativeSolidDraws;

    static VulkanMeshShader create(VulkanDevice device, boolean indirectCount, int maxDrawsPerBatch) {
        if (device == null || Boolean.getBoolean("farfield.disableMeshShader")) return null;
        boolean wantNative = Boolean.getBoolean("farfield.meshShader");
        if (!(device instanceof VulkanDeviceAccessor accessor) || !accessor.farfield$enabledFeatures().contains(FEATURE)) {
            return null;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var meshProps = VkPhysicalDeviceMeshShaderPropertiesEXT.calloc(stack).sType$Default();
            var pushProps = VkPhysicalDevicePushDescriptorPropertiesKHR.calloc(stack).sType$Default();
            var subgroupProps = VkPhysicalDeviceSubgroupProperties.calloc(stack).sType$Default();
            meshProps.pNext(pushProps.address());
            pushProps.pNext(subgroupProps.address());
            var props2 = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(meshProps.address());
            vkGetPhysicalDeviceProperties2(device.vkDevice().getPhysicalDevice(), props2);

            int maxPushDesc = pushProps.maxPushDescriptors();
            int maxTaskPayload = meshProps.maxTaskPayloadSize();
            int maxTaskInv = meshProps.maxTaskWorkGroupInvocations();
            int maxMeshInv = meshProps.maxMeshWorkGroupInvocations();
            int maxVerts = meshProps.maxMeshOutputVertices();
            int maxPrims = meshProps.maxMeshOutputPrimitives();
            int maxOutMem = meshProps.maxMeshOutputMemorySize();
            int maxTaskGx = meshProps.maxTaskWorkGroupCount().get(0);
            int maxMeshGx = meshProps.maxMeshWorkGroupCount().get(0);

            boolean wantsTask = !indirectCount
                    || !device.getDeviceInfo().features().shaderDrawParameters()
                    || maxDrawsPerBatch < 65536
                    || Boolean.getBoolean("farfield.meshTaskShader");

            boolean nativeCapable = Integer.compareUnsigned(maxPushDesc, MIN_PUSH_DESCRIPTORS) >= 0
                    && Integer.compareUnsigned(maxMeshInv, 32) >= 0
                    && Integer.compareUnsigned(maxVerts, 32) >= 0
                    && Integer.compareUnsigned(maxPrims, 16) >= 0
                    && Integer.compareUnsigned(maxMeshGx, 65535) >= 0
                    && (!wantsTask || (Integer.compareUnsigned(maxTaskPayload, 512) >= 0
                        && Integer.compareUnsigned(maxTaskInv, 32) >= 0
                        && Integer.compareUnsigned(maxTaskGx, 65535) >= 0));
            if (wantNative && !nativeCapable) {
                FarField.LOGGER.warn("FarField VK_EXT_mesh_shader native limits below minimum (pushDesc={}, taskInv={}, meshInv={}, verts={}, prims={}, meshGx={}); retaining vertex pulling",
                        maxPushDesc, maxTaskInv, maxMeshInv, maxVerts, maxPrims, maxMeshGx);
                wantNative = false;
            }

            int requestedQuads = Integer.getInteger("farfield.meshletQuads", QUADS_PER_MESHLET) >= 16 ? 16 : QUADS_PER_MESHLET;
            int quads = (requestedQuads == 16
                    && Integer.compareUnsigned(maxMeshInv, 64) >= 0
                    && Integer.compareUnsigned(maxVerts, 64) >= 0
                    && Integer.compareUnsigned(maxPrims, 32) >= 0) ? 16 : QUADS_PER_MESHLET;

            int sgSize = subgroupProps.subgroupSize();
            boolean sgArith = sgSize >= 32
                    && (subgroupProps.supportedStages() & EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT) != 0
                    && (subgroupProps.supportedOperations() & VK_SUBGROUP_FEATURE_ARITHMETIC_BIT) != 0;
            int requiredShuffle = VK_SUBGROUP_FEATURE_BASIC_BIT | VK_SUBGROUP_FEATURE_BALLOT_BIT | VK_SUBGROUP_FEATURE_SHUFFLE_BIT;
            boolean sgShuffle = sgSize >= 32
                    && (subgroupProps.supportedStages() & EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT) != 0
                    && (subgroupProps.supportedOperations() & requiredShuffle) == requiredShuffle;

            boolean packCapable = indirectCount
                    && VulkanBda.isEnabled(device)
                    && device.getDeviceInfo().features().shaderDrawParameters()
                    && maxDrawsPerBatch >= 65536
                    && sgShuffle
                    && Integer.compareUnsigned(maxPushDesc, 16) >= 0
                    && Integer.compareUnsigned(maxMeshInv, 32) >= 0
                    && Integer.compareUnsigned(maxVerts, 32) >= 0
                    && Integer.compareUnsigned(maxPrims, 16) >= 0
                    && Integer.compareUnsigned(maxMeshGx, 65535) >= 0;
            if (!packCapable) {
                FarField.LOGGER.info("FarField shader-pack VK_EXT_mesh_shader unavailable (indirectCount={}, bda={}, drawParams={}, maxDraws={}, sgShuffle={}, pushDesc={}); retaining vertex pulling",
                        indirectCount, VulkanBda.isEnabled(device), device.getDeviceInfo().features().shaderDrawParameters(),
                        maxDrawsPerBatch, sgShuffle, maxPushDesc);
            }
            if (!wantNative && !packCapable) {
                return null;
            }

            int nativeSolidQuads = (Integer.compareUnsigned(maxMeshInv, 64) >= 0
                    && Integer.compareUnsigned(maxVerts, 64) >= 0
                    && Integer.compareUnsigned(maxPrims, 32) >= 0
                    && !Boolean.getBoolean("farfield.nativeSolidMesh8")) ? 16 : QUADS_PER_MESHLET;

            VulkanVisibility.ComputePipeline compute = null;
            VulkanVisibility.ComputePipeline splitCompute = null;
            VulkanVisibility.ComputePipeline nativeSolidSplitCompute = null;
            try {
                if (wantNative) {
                    compute = wantsTask
                            ? new VulkanVisibility.ComputePipeline(
                                    device, "mesh_dispatch.comp",
                                    new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                                    12)
                            : new VulkanVisibility.ComputePipeline(
                                    device, "mesh_indirect.comp",
                                    new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                                    16,
                                    "QUADS_PER_MESHLET=" + quads);
                }
                if (packCapable) {
                    int[] splitTypes = new int[]{
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                            VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                    };
                    splitCompute = new VulkanVisibility.ComputePipeline(
                            device, "mesh_split_indirect.comp", splitTypes, 28,
                            "QUADS_PER_MESHLET=" + QUADS_PER_MESHLET);
                    if (nativeSolidQuads != QUADS_PER_MESHLET) {
                        nativeSolidSplitCompute = new VulkanVisibility.ComputePipeline(
                                device, "mesh_split_indirect.comp", splitTypes, 28,
                                "QUADS_PER_MESHLET=" + nativeSolidQuads);
                    }
                }
            } catch (RuntimeException | Error initFailure) {
                if (compute != null) compute.destroy();
                if (splitCompute != null) splitCompute.destroy();
                if (nativeSolidSplitCompute != null) nativeSolidSplitCompute.destroy();
                throw initFailure;
            }

            if (wantNative) {
                String mode = wantsTask ? "task+mesh" : "mesh-only";
                FarField.LOGGER.info(
                        "FarField VK_EXT_mesh_shader enabled: mode={}, quadsPerMeshlet={}, subgroupSize={}, meshSubgroupShuffle={}, taskSubgroupArith={}, maxPushDescriptors={}, maxOutputVertices={}, maxOutputPrimitives={}, maxOutputMem={}B, quadCull={}",
                        mode, quads, sgSize, sgShuffle, sgArith, maxPushDesc, maxVerts, maxPrims, maxOutMem,
                        Boolean.getBoolean("farfield.meshQuadCull"));
            }
            if (packCapable) {
                FarField.LOGGER.info(
                        "FarField shader-pack VK_EXT_mesh_shader ready: quadsPerMeshlet={}, nativeSolidQuads={}, subgroupSize={}, maxPushDescriptors={}, maxOutputMem={}B, enabled={}, meshletTable={}, subpixelCull={}, quadCull={}",
                        QUADS_PER_MESHLET, nativeSolidQuads, sgSize, maxPushDesc, maxOutMem,
                        PipelineOptions.liveEnabled("farfield.packMeshShader", true),
                        PipelineOptions.liveEnabled("farfield.packMeshletTable", true),
                        PipelineOptions.liveEnabled("farfield.packMeshSubpixelCull", true),
                        PipelineOptions.liveEnabled("farfield.packMeshQuadCull", true));
            }
            return new VulkanMeshShader(device, compute, splitCompute, nativeSolidSplitCompute,
                    wantNative, packCapable, wantsTask, quads, nativeSolidQuads,
                    maxPushDesc, maxDrawsPerBatch, sgArith, sgShuffle);
        } catch (RuntimeException | LinkageError error) {
            FarField.LOGGER.warn("FarField VK_EXT_mesh_shader initialization failed; retaining vertex pulling", error);
            return null;
        }
    }

    private VulkanMeshShader(VulkanDevice device,
                             VulkanVisibility.ComputePipeline indirectPipeline,
                             VulkanVisibility.ComputePipeline splitIndirectPipeline,
                             VulkanVisibility.ComputePipeline nativeSolidSplitIndirectPipeline,
                             boolean nativeEnabled,
                             boolean packEnabled,
                             boolean useTaskShader,
                             int quadsPerMeshlet,
                             int nativeSolidQuadsPerMeshlet,
                             int maxPushDescriptors,
                             int maxDrawsPerBatch,
                             boolean subgroupTask32,
                             boolean subgroupMeshShuffle) {
        this.device = device;
        this.indirectPipeline = indirectPipeline;
        this.splitIndirectPipeline = splitIndirectPipeline;
        this.nativeSolidSplitIndirectPipeline = nativeSolidSplitIndirectPipeline;
        this.nativeEnabled = nativeEnabled;
        this.packEnabled = packEnabled;
        this.useTaskShader = useTaskShader;
        this.quadsPerMeshlet = quadsPerMeshlet;
        this.nativeSolidQuadsPerMeshlet = nativeSolidQuadsPerMeshlet;
        this.maxPushDescriptors = maxPushDescriptors;
        this.maxDrawsPerBatch = maxDrawsPerBatch;
        this.subgroupTask32 = subgroupTask32;
        this.subgroupMeshShuffle = subgroupMeshShuffle;
    }

    boolean isActive() { return nativeEnabled && !disabled; }
    boolean packCapable() { return packEnabled; }
    int maxPushDescriptors() { return maxPushDescriptors; }
    boolean packActive() { return packEnabled && !packDisabled && PipelineOptions.liveEnabled("farfield.packMeshShader", true); }
    boolean nativeSolidCapable() {
        return packEnabled
                && Boolean.getBoolean("farfield.nativeSolidMesh")
                && !Boolean.getBoolean("farfield.disableSolidCompactIo");
    }
    boolean nativeSolidActive() { return nativeSolidCapable() && !nativeSolidDisabled; }
    boolean packMeshletTableEnabled() { return PipelineOptions.liveEnabled("farfield.packMeshletTable", true); }
    boolean packSubpixelCullEnabled() { return PipelineOptions.liveEnabled("farfield.packMeshSubpixelCull", true); }
    boolean packQuadCullEnabled() { return PipelineOptions.liveEnabled("farfield.packMeshQuadCull", true); }
    boolean nativeSolidMeshletTableEnabled() { return Boolean.getBoolean("farfield.nativeSolidMeshletTable"); }
    boolean nativeSolidSubpixelCullEnabled() { return !"false".equalsIgnoreCase(System.getProperty("farfield.nativeSolidSubpixelCull")); }
    boolean nativeSolidQuadCullEnabled() { return !"false".equalsIgnoreCase(System.getProperty("farfield.nativeSolidQuadCull")); }
    boolean nativeUsesTaskShader() { return isActive() && useTaskShader; }
    boolean nativeUsesMeshIndirect() { return isActive() && !useTaskShader; }
    boolean usesTaskShader() { return nativeEnabled && useTaskShader; }
    String mode() {
        String suffix = (packActive() ? "+pack-mesh" : "") + (nativeSolidActive() ? "+native-solid" : "");
        if (nativeEnabled && !disabled) {
            return (useTaskShader ? "task+mesh" : "mesh-only") + suffix;
        }
        return !suffix.isEmpty() ? suffix.substring(1) : "fallback";
    }
    String failure() {
        if (!failure.isEmpty()) return failure;
        return !packFailure.isEmpty() ? packFailure : nativeSolidFailure;
    }
    long draws() { return draws + packDraws + nativeSolidDraws; }
    long nativeSolidDraws() { return nativeSolidDraws; }
    int quadsPerMeshlet() { return quadsPerMeshlet; }

    void convertSplitIndirect(VkCommandBuffer command,
                              VulkanVisibility.NativeBuffer solidDraws,
                              VulkanVisibility.NativeBuffer discardDraws,
                              VulkanVisibility.NativeBuffer splitCounts,
                              VulkanVisibility.NativeBuffer packMeshIndirect,
                              VulkanVisibility.NativeBuffer packFlatMeshlets,
                              int count,
                              int batches,
                              int splitOffset,
                              int maxMeshlets,
                              MemoryStack stack) {
        convertSplitIndirect(command, solidDraws, discardDraws, splitCounts,
                packMeshIndirect, packFlatMeshlets, count, batches, splitOffset, maxMeshlets, false, stack);
    }

    void convertSplitIndirect(VkCommandBuffer command,
                              VulkanVisibility.NativeBuffer solidDraws,
                              VulkanVisibility.NativeBuffer discardDraws,
                              VulkanVisibility.NativeBuffer splitCounts,
                              VulkanVisibility.NativeBuffer packMeshIndirect,
                              VulkanVisibility.NativeBuffer packFlatMeshlets,
                              int count,
                              int batches,
                              int splitOffset,
                              int maxMeshlets,
                              boolean nativeSolid,
                              MemoryStack stack) {
        convertSplitIndirect(command, solidDraws, discardDraws, splitCounts,
                null, null, packMeshIndirect, packFlatMeshlets,
                count, batches, splitOffset, 0, maxMeshlets, nativeSolid, stack);
    }

    void convertSplitIndirect(VkCommandBuffer command,
                              VulkanVisibility.NativeBuffer solidDraws,
                              VulkanVisibility.NativeBuffer discardDraws,
                              VulkanVisibility.NativeBuffer splitCounts,
                              VulkanVisibility.NativeBuffer cutoutDraws,
                              VulkanVisibility.NativeBuffer cutoutCounts,
                              VulkanVisibility.NativeBuffer packMeshIndirect,
                              VulkanVisibility.NativeBuffer packFlatMeshlets,
                              int count,
                              int batches,
                              int splitOffset,
                              int cutoutSlotBase,
                              int maxMeshlets,
                              boolean nativeSolid,
                              MemoryStack stack) {
        VulkanVisibility.ComputePipeline pipe = (nativeSolid && nativeSolidSplitIndirectPipeline != null)
                ? nativeSolidSplitIndirectPipeline : splitIndirectPipeline;
        if ((!packActive() && !nativeSolidActive()) || pipe == null || count <= 0 || batches <= 0 || maxMeshlets <= 0) return;
        int capacity = batches <= 65535 && count % batches == 0 ? count / batches : 0;
        if (capacity <= 0) return;
        boolean hasDiscard = !nativeSolid && Boolean.getBoolean("farfield.packMeshDiscard");
        boolean hasCutout = !nativeSolid && cutoutDraws != null && cutoutCounts != null && cutoutSlotBase > 0;
        int streamFlags = 1 | (hasDiscard ? 2 : 0) | (hasCutout ? 4 : 0);
        VulkanVisibility.NativeBuffer boundCutoutDraws = hasCutout ? cutoutDraws : solidDraws;
        VulkanVisibility.NativeBuffer boundCutoutCounts = hasCutout ? cutoutCounts : splitCounts;
        VulkanVisibility.barrier(command,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT, stack);
        vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_COMPUTE, pipe.pipeline);
        var writes = VkWriteDescriptorSet.calloc(7, stack);
        VulkanVisibility.bufferDescriptor(writes.get(0), 0, solidDraws, 0, solidDraws.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        VulkanVisibility.bufferDescriptor(writes.get(1), 1, discardDraws, 0, discardDraws.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        VulkanVisibility.bufferDescriptor(writes.get(2), 2, splitCounts, 0, splitCounts.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        VulkanVisibility.bufferDescriptor(writes.get(3), 3, packMeshIndirect, 0, packMeshIndirect.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        VulkanVisibility.bufferDescriptor(writes.get(4), 4, packFlatMeshlets, 0, packFlatMeshlets.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        VulkanVisibility.bufferDescriptor(writes.get(5), 5, boundCutoutDraws, 0, boundCutoutDraws.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        VulkanVisibility.bufferDescriptor(writes.get(6), 6, boundCutoutCounts, 0, boundCutoutCounts.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command, VK_PIPELINE_BIND_POINT_COMPUTE, pipe.layout, 0, writes);
        vkCmdPushConstants(command, pipe.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                stack.ints(capacity, batches, splitOffset, maxMeshlets, streamFlags, cutoutSlotBase, splitOffset));
        vkCmdDispatch(command, batches, hasCutout ? 3 : (hasDiscard ? 2 : 1), 1);
    }

    void convertIndirect(VkCommandBuffer command,
                         VulkanVisibility.NativeBuffer sourceCommands,
                         VulkanVisibility.NativeBuffer targetMeshIndirect,
                         int count,
                         VulkanVisibility.NativeBuffer counts,
                         int batches,
                         int counterWord,
                         MemoryStack stack) {
        if (!isActive() || useTaskShader || indirectPipeline == null) return;
        VulkanVisibility.barrier(command,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT, stack);
        vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_COMPUTE, indirectPipeline.pipeline);
        var writes = VkWriteDescriptorSet.calloc(3, stack);
        VulkanVisibility.bufferDescriptor(writes.get(0), 0, sourceCommands, 0, sourceCommands.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        VulkanVisibility.bufferDescriptor(writes.get(1), 1, targetMeshIndirect, 0, targetMeshIndirect.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        VulkanVisibility.bufferDescriptor(writes.get(2), 2, counts, 0, counts.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command, VK_PIPELINE_BIND_POINT_COMPUTE, indirectPipeline.layout, 0, writes);
        int capacity = batches > 0 && batches <= 65535 && count % batches == 0
                && !Boolean.getBoolean("farfield.fullCommandConversion") ? count / batches : 0;
        vkCmdPushConstants(command, indirectPipeline.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                stack.ints(count, capacity, counterWord, batches));
        if (capacity != 0) vkCmdDispatch(command, batches, 4, 1);
        else {
            int groups = (count + 63) / 64;
            vkCmdDispatch(command, Math.min(groups, 65535), (groups + 65534) / 65535, 1);
        }
    }

    void dispatchIndirect(VkCommandBuffer command,
                          VulkanVisibility.NativeBuffer control,
                          VulkanVisibility.NativeBuffer meshIndirect,
                          int batches,
                          int counterWord,
                          int dstBase,
                          MemoryStack stack) {
        if (!isActive() || !useTaskShader || indirectPipeline == null || batches <= 0) return;
        vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_COMPUTE, indirectPipeline.pipeline);
        var writes = VkWriteDescriptorSet.calloc(2, stack);
        VulkanVisibility.bufferDescriptor(writes.get(0), 0, control, 0, control.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        VulkanVisibility.bufferDescriptor(writes.get(1), 1, meshIndirect, 0, meshIndirect.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command, VK_PIPELINE_BIND_POINT_COMPUTE, indirectPipeline.layout, 0, writes);
        vkCmdPushConstants(command, indirectPipeline.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                stack.ints(batches, counterWord, dstBase));
        vkCmdDispatch(command, (batches + 63) / 64, 1, 1);
    }

    static void writeUniformDescriptor(BindGroupLayout.UniformDescription desc,
                                       int dstBinding,
                                       Object val,
                                       VulkanRenderPassAccess rp,
                                       VkWriteDescriptorSet write,
                                       MemoryStack stack) {
        if (val == null) {
            throw new IllegalStateException("Missing bound uniform for shader: " + desc.name());
        }
        write.sType$Default().dstBinding(dstBinding).dstArrayElement(0).descriptorCount(1);
        switch (desc.type()) {
            case UNIFORM_BUFFER -> {
                var slice = (com.mojang.renderpearl.api.buffers.GpuBufferSlice) val;
                var vkBuf = ((VulkanGpuBuffer) slice.buffer()).vkBuffer();
                var bufInfo = VkDescriptorBufferInfo.calloc(1, stack)
                        .buffer(vkBuf).offset(slice.offset()).range(slice.length());
                write.descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(bufInfo);
            }
            case COMBINED_IMAGE_SAMPLER -> {
                var tv = (TextureViewAndSampler) val;
                long sampler = ((VulkanGpuSampler) tv.sampler()).vkSampler();
                long view = ((VulkanGpuTextureView) tv.view()).vkImageView();
                var imgInfo = VkDescriptorImageInfo.calloc(1, stack)
                        .sampler(sampler).imageView(view).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
                write.descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(imgInfo);
            }
            case TEXEL_BUFFER -> {
                var slice = (com.mojang.renderpearl.api.buffers.GpuBufferSlice) val;
                var vkBuf = (VulkanGpuBuffer) slice.buffer();
                int vkFormat = VulkanConst.toVk(desc.gpuFormat());
                long bv = resolveBufferView(rp, vkBuf, vkFormat, slice.offset(), slice.length(), stack);
                write.descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER).pTexelBufferView(stack.longs(bv));
            }
        }
    }

    static void pushBaseUniforms(List<BindGroupLayout.UniformDescription> baseUniforms,
                                 VulkanRenderPassAccess rp,
                                 VkWriteDescriptorSet.Buffer writes,
                                 MemoryStack stack) {
        var passUniforms = rp.farfield$uniforms();
        int baseCount = baseUniforms.size();
        for (int i = 0; i < baseCount; i++) {
            writeUniformDescriptor(baseUniforms.get(i), i, passUniforms.get(i), rp, writes.get(i), stack);
        }
    }

    static long resolveSliceBda(VulkanDevice device, List<?> uniforms, int index) {
        if (index < 0 || index >= uniforms.size()) return 0L;
        Object val = uniforms.get(index);
        if (!(val instanceof com.mojang.renderpearl.api.buffers.GpuBufferSlice slice)) return 0L;
        if (!(slice.buffer() instanceof VulkanGpuBuffer buf)) return 0L;
        long base = VulkanBda.bufferAddress(device, buf);
        return base == 0L ? 0L : base + slice.offset();
    }

    static void pushBankUniforms(List<BindGroupLayout.UniformDescription> baseUniforms,
                                 int[] bankIndices,
                                 VulkanRenderPassAccess rp,
                                 VkWriteDescriptorSet.Buffer writes,
                                 MemoryStack stack) {
        var passUniforms = rp.farfield$uniforms();
        for (int k = 0; k < bankIndices.length; k++) {
            int i = bankIndices[k];
            var desc = baseUniforms.get(i);
            Object val = passUniforms.get(i);
            if (val == null) {
                throw new IllegalStateException("Missing bound bank uniform for mesh shader: " + desc.name());
            }
            var slice = (com.mojang.renderpearl.api.buffers.GpuBufferSlice) val;
            var vkBuf = (VulkanGpuBuffer) slice.buffer();
            int vkFormat = VulkanConst.toVk(desc.gpuFormat());
            long bv = resolveBufferView(rp, vkBuf, vkFormat, slice.offset(), slice.length(), stack);
            writes.get(k).sType$Default().dstBinding(i).dstArrayElement(0).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER)
                    .pTexelBufferView(stack.longs(bv));
        }
    }

    boolean drawBatch(RenderPass pass,
                      boolean preDepth,
                      VulkanVisibility.NativeBuffer commands,
                      VulkanVisibility.NativeBuffer transitions,
                      VulkanVisibility.NativeBuffer control,
                      VulkanVisibility.NativeBuffer meshIndirect,
                      long taskIndirectOffset,
                      VulkanGpuBuffer instancesBuf,
                      int batchFirst,
                      int batchCapacity,
                      int controlWord) {
        if (!isActive() || commands == null || transitions == null || control == null
                || meshIndirect == null || instancesBuf == null) {
            return false;
        }
        if (!useTaskShader && batchCapacity > maxDrawsPerBatch) {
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
        try {
            MeshPipeline mp = pipelineFor(base, preDepth);
            rp.farfield$bindMeshPipeline(mp.pipeline);

            try (MemoryStack stack = MemoryStack.stackPush()) {
                List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
                int baseCount = baseUniforms.size();
                int extraBindings = useTaskShader ? 4 : 3;
                var writes = VkWriteDescriptorSet.calloc(baseCount + extraBindings, stack);
                pushBaseUniforms(baseUniforms, rp, writes, stack);

                // Binding N+0: MeshCommands (SSBO)
                writes.get(baseCount).sType$Default().dstBinding(baseCount).dstArrayElement(0).descriptorCount(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(commands.vkBuffer()).offset(0).range(commands.size()));
                // Binding N+1: MeshTransitions (SSBO)
                writes.get(baseCount + 1).sType$Default().dstBinding(baseCount + 1).dstArrayElement(0).descriptorCount(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(transitions.vkBuffer()).offset(0).range(transitions.size()));
                // Binding N+2: MeshInstances (RGBA32_UINT texel buffer over frameStream)
                long instView = resolveBufferView(rp, instancesBuf, VK_FORMAT_R32G32B32A32_UINT, 0L, instancesBuf.size(), stack);
                writes.get(baseCount + 2).sType$Default().dstBinding(baseCount + 2).dstArrayElement(0).descriptorCount(1)
                        .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER)
                        .pTexelBufferView(stack.longs(instView));
                if (useTaskShader) {
                    // Binding N+3: MeshControl (SSBO, Task+Mesh mode only)
                    writes.get(baseCount + 3).sType$Default().dstBinding(baseCount + 3).dstArrayElement(0).descriptorCount(1)
                            .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                            .pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(control.vkBuffer()).offset(0).range(control.size()));
                }

                VkCommandBuffer cmd = rp.farfield$commandBuffer();
                KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, mp.layout, 0, writes);
                int pushFlags = quadCullEnabled ? 2 : 0;
                int pushStages = useTaskShader
                        ? (EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT | EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT)
                        : EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT;
                vkCmdPushConstants(cmd, mp.layout, pushStages, 0,
                        stack.ints(batchFirst, batchCapacity, controlWord, pushFlags));
                if (useTaskShader) {
                    EXTMeshShader.vkCmdDrawMeshTasksIndirectEXT(cmd, meshIndirect.vkBuffer(), taskIndirectOffset, 1, 16);
                } else {
                    EXTMeshShader.vkCmdDrawMeshTasksIndirectCountEXT(
                            cmd,
                            meshIndirect.vkBuffer(),
                            batchFirst * 16L,
                            control.vkBuffer(),
                            controlWord * 4L,
                            batchCapacity,
                            16);
                }
                draws++;
                return true;
            }
        } catch (RuntimeException | LinkageError error) {
            disabled = true;
            failure = error.toString();
            FarField.LOGGER.warn("FarField VK_EXT_mesh_shader draw failed; falling back to vertex pulling", error);
            rp.farfield$restorePipeline();
            return false;
        }
    }

    boolean drawPackSplitBatch(RenderPass pass,
                               String meshSource,
                               boolean solid,
                               int colorVkFormat,
                               int depthVkFormat,
                               VulkanVisibility.NativeBuffer packMeshIndirect,
                               VulkanVisibility.NativeBuffer packFlatMeshlets,
                               VulkanVisibility.NativeBuffer transitions,
                               VulkanGpuBuffer instancesBuf,
                               long instanceByteOffset,
                               int batchSlot) {
        return drawPackSplitBatch(pass, meshSource, solid, false, colorVkFormat, depthVkFormat,
                packMeshIndirect, packFlatMeshlets, transitions, instancesBuf, instanceByteOffset, batchSlot);
    }

    boolean drawPackSplitBatch(RenderPass pass,
                               String meshSource,
                               boolean solid,
                               boolean visBuffer,
                               int colorVkFormat,
                               int depthVkFormat,
                               VulkanVisibility.NativeBuffer packMeshIndirect,
                               VulkanVisibility.NativeBuffer packFlatMeshlets,
                               VulkanVisibility.NativeBuffer transitions,
                               VulkanGpuBuffer instancesBuf,
                               long instanceByteOffset,
                               int batchSlot) {
        return drawPackSplitBatch(pass, meshSource, solid, visBuffer, false, colorVkFormat, depthVkFormat,
                packMeshIndirect, packFlatMeshlets, transitions, instancesBuf, instanceByteOffset, batchSlot);
    }

    boolean drawPackSplitBatch(RenderPass pass,
                               String meshSource,
                               boolean solid,
                               boolean visBuffer,
                               boolean cutoutVis,
                               int colorVkFormat,
                               int depthVkFormat,
                               VulkanVisibility.NativeBuffer packMeshIndirect,
                               VulkanVisibility.NativeBuffer packFlatMeshlets,
                               VulkanVisibility.NativeBuffer transitions,
                               VulkanGpuBuffer instancesBuf,
                               long instanceByteOffset,
                               int batchSlot) {
        if (!packActive() || meshSource == null || packMeshIndirect == null
                || packFlatMeshlets == null || transitions == null || instancesBuf == null) {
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
        long meshletAddr = packFlatMeshlets.deviceAddress();
        long metaAddr = packMeshIndirect.deviceAddress();
        long transAddr = transitions.deviceAddress();
        long instBaseAddr = VulkanBda.bufferAddress(device, instancesBuf);
        if (meshletAddr == 0L || metaAddr == 0L || transAddr == 0L || instBaseAddr == 0L) {
            return false;
        }
        long instAddr = instBaseAddr + instanceByteOffset;
        try {
            MeshPipeline mp = cutoutVis
                    ? packCutoutVisPipelineFor(base, meshSource, depthVkFormat)
                    : (visBuffer
                            ? packVisPipelineFor(base, meshSource, depthVkFormat)
                            : packPipelineFor(base, meshSource, solid, colorVkFormat, depthVkFormat));
            boolean newlyBound = rp.farfield$bindMeshPipeline(mp.pipeline);
            var passUniforms = rp.farfield$uniforms();
            long pagesAddr = 0L, slab0Addr = 0L, slab1Addr = 0L, slab2Addr = 0L, slab3Addr = 0L;
            boolean bdaGeometryOk = false;
            if (mp.bankUniformIndices != null) {
                pagesAddr = resolveSliceBda(device, passUniforms, mp.bankUniformIndices[0]);
                slab0Addr = resolveSliceBda(device, passUniforms, mp.bankUniformIndices[1]);
                slab1Addr = resolveSliceBda(device, passUniforms, mp.bankUniformIndices[2]);
                slab2Addr = resolveSliceBda(device, passUniforms, mp.bankUniformIndices[3]);
                slab3Addr = resolveSliceBda(device, passUniforms, mp.bankUniformIndices[4]);
                bdaGeometryOk = pagesAddr != 0L && slab0Addr != 0L && slab1Addr != 0L && slab2Addr != 0L && slab3Addr != 0L;
            }

            try (MemoryStack stack = MemoryStack.stackPush()) {
                List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
                VkCommandBuffer cmd = rp.farfield$commandBuffer();
                if (newlyBound || mp.bankUniformIndices == null) {
                    int baseCount = baseUniforms.size();
                    var writes = VkWriteDescriptorSet.calloc(baseCount, stack);
                    pushBaseUniforms(baseUniforms, rp, writes, stack);
                    KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, mp.layout, 0, writes);
                } else {
                    int[] bankIndices = mp.bankUniformIndices;
                    var writes = VkWriteDescriptorSet.calloc(bankIndices.length, stack);
                    pushBankUniforms(baseUniforms, bankIndices, rp, writes, stack);
                    KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, mp.layout, 0, writes);
                }

                int pushFlags = (packSubpixelCullEnabled() ? 1 : 0)
                        | (packQuadCullEnabled() ? 2 : 0)
                        | (packMeshletTableEnabled() ? 4 : 0)
                        | (bdaGeometryOk ? 8 : 0);
                ByteBuffer pc = stack.malloc(PACK_PUSH_CONSTANT_BYTES).order(ByteOrder.nativeOrder());
                pc.putInt((int) meshletAddr).putInt((int) (meshletAddr >>> 32));
                pc.putInt((int) transAddr).putInt((int) (transAddr >>> 32));
                pc.putInt((int) instAddr).putInt((int) (instAddr >>> 32));
                pc.putInt((int) metaAddr).putInt((int) (metaAddr >>> 32));
                pc.putInt(batchSlot).putInt(pushFlags);
                pc.putInt((int) pagesAddr).putInt((int) (pagesAddr >>> 32));
                pc.putInt((int) slab0Addr).putInt((int) (slab0Addr >>> 32));
                pc.putInt((int) slab1Addr).putInt((int) (slab1Addr >>> 32));
                pc.putInt((int) slab2Addr).putInt((int) (slab2Addr >>> 32));
                pc.putInt((int) slab3Addr).putInt((int) (slab3Addr >>> 32));
                pc.flip();
                vkCmdPushConstants(cmd, mp.layout,
                        EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT, 0, pc);
                EXTMeshShader.vkCmdDrawMeshTasksIndirectEXT(
                        cmd,
                        packMeshIndirect.vkBuffer(),
                        (1L + batchSlot * 2L) * 16L,
                        1,
                        16);
                packDraws++;
                return true;
            }
        } catch (RuntimeException | LinkageError error) {
            packDisabled = true;
            packFailure = error.toString();
            FarField.LOGGER.warn("FarField shader-pack VK_EXT_mesh_shader draw failed; falling back to indexed draws", error);
            rp.farfield$restorePipeline();
            return false;
        }
    }

    boolean drawNativeSolidSplitBatch(RenderPass pass,
                                      boolean preDepth,
                                      VulkanVisibility.NativeBuffer packMeshIndirect,
                                      VulkanVisibility.NativeBuffer packFlatMeshlets,
                                      VulkanVisibility.NativeBuffer transitions,
                                      VulkanGpuBuffer instancesBuf,
                                      long instanceByteOffset,
                                      int batchSlot) {
        if (!nativeSolidActive() || packMeshIndirect == null
                || packFlatMeshlets == null || transitions == null || instancesBuf == null) {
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
        long meshletAddr = packFlatMeshlets.deviceAddress();
        long metaAddr = packMeshIndirect.deviceAddress();
        long transAddr = transitions.deviceAddress();
        long instBaseAddr = VulkanBda.bufferAddress(device, instancesBuf);
        if (meshletAddr == 0L || metaAddr == 0L || transAddr == 0L || instBaseAddr == 0L) {
            return false;
        }
        int colorVkFormat = VK_FORMAT_R8G8B8A8_UNORM;
        int depthVkFormat = VK_FORMAT_D32_SFLOAT;
        float screenW = 0.0f;
        float screenH = 0.0f;
        RenderPassDescriptor desc = VulkanPassHooks.descriptor(pass);
        if (desc != null) {
            int detectedColor = 0;
            for (var att : desc.colorAttachments()) {
                if (att != null && att.textureView() instanceof VulkanGpuTextureView cv) {
                    detectedColor = VulkanConst.toVk(cv.texture().getFormat());
                    if (screenW <= 0.0f) {
                        screenW = cv.getWidth(0);
                        screenH = cv.getHeight(0);
                    }
                    break;
                }
            }
            colorVkFormat = detectedColor;
            if (desc.depthAttachment() != null && desc.depthAttachment().textureView() instanceof VulkanGpuTextureView dv) {
                depthVkFormat = VulkanConst.toVk(dv.texture().getFormat());
                if (screenW <= 0.0f) {
                    screenW = dv.getWidth(0);
                    screenH = dv.getHeight(0);
                }
            }
        }
        long instAddr = instBaseAddr + instanceByteOffset;
        try {
            MeshPipeline mp = nativeSolidPipelineFor(base, preDepth, colorVkFormat, depthVkFormat);
            boolean newlyBound = rp.farfield$bindMeshPipeline(mp.pipeline);
            var passUniforms = rp.farfield$uniforms();
            long pagesAddr = 0L, slab0Addr = 0L, slab1Addr = 0L, slab2Addr = 0L, slab3Addr = 0L;
            boolean bdaGeometryOk = false;
            if (mp.bankUniformIndices != null) {
                pagesAddr = resolveSliceBda(device, passUniforms, mp.bankUniformIndices[0]);
                slab0Addr = resolveSliceBda(device, passUniforms, mp.bankUniformIndices[1]);
                slab1Addr = resolveSliceBda(device, passUniforms, mp.bankUniformIndices[2]);
                slab2Addr = resolveSliceBda(device, passUniforms, mp.bankUniformIndices[3]);
                slab3Addr = resolveSliceBda(device, passUniforms, mp.bankUniformIndices[4]);
                bdaGeometryOk = pagesAddr != 0L && slab0Addr != 0L && slab1Addr != 0L && slab2Addr != 0L && slab3Addr != 0L;
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
                VkCommandBuffer cmd = rp.farfield$commandBuffer();
                if (newlyBound || mp.bankUniformIndices == null) {
                    int baseCount = baseUniforms.size();
                    var writes = VkWriteDescriptorSet.calloc(baseCount, stack);
                    pushBaseUniforms(baseUniforms, rp, writes, stack);
                    KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, mp.layout, 0, writes);
                } else {
                    int[] bankIndices = mp.bankUniformIndices;
                    var writes = VkWriteDescriptorSet.calloc(bankIndices.length, stack);
                    pushBankUniforms(baseUniforms, bankIndices, rp, writes, stack);
                    KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, mp.layout, 0, writes);
                }
                int pushFlags = (nativeSolidSubpixelCullEnabled() ? 1 : 0)
                        | (nativeSolidQuadCullEnabled() ? 2 : 0)
                        | (nativeSolidMeshletTableEnabled() ? 4 : 0)
                        | (bdaGeometryOk ? 8 : 0);
                ByteBuffer pc = stack.malloc(NATIVE_SOLID_PUSH_CONSTANT_BYTES).order(ByteOrder.nativeOrder());
                pc.putInt((int) meshletAddr).putInt((int) (meshletAddr >>> 32));
                pc.putInt((int) transAddr).putInt((int) (transAddr >>> 32));
                pc.putInt((int) instAddr).putInt((int) (instAddr >>> 32));
                pc.putInt((int) metaAddr).putInt((int) (metaAddr >>> 32));
                pc.putInt(batchSlot).putInt(pushFlags);
                pc.putInt((int) pagesAddr).putInt((int) (pagesAddr >>> 32));
                pc.putInt((int) slab0Addr).putInt((int) (slab0Addr >>> 32));
                pc.putInt((int) slab1Addr).putInt((int) (slab1Addr >>> 32));
                pc.putInt((int) slab2Addr).putInt((int) (slab2Addr >>> 32));
                pc.putInt((int) slab3Addr).putInt((int) (slab3Addr >>> 32));
                pc.putFloat(screenW).putFloat(screenH);
                pc.flip();
                vkCmdPushConstants(cmd, mp.layout, EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT, 0, pc);
                EXTMeshShader.vkCmdDrawMeshTasksIndirectEXT(
                        cmd,
                        packMeshIndirect.vkBuffer(),
                        (1L + batchSlot * 2L) * 16L,
                        1,
                        16);
                nativeSolidDraws++;
                return true;
            }
        } catch (RuntimeException | LinkageError error) {
            nativeSolidDisabled = true;
            nativeSolidFailure = error.toString();
            FarField.LOGGER.warn("FarField native solid VK_EXT_mesh_shader draw failed; falling back to indexed draws", error);
            rp.farfield$restorePipeline();
            return false;
        }
    }

    void restorePass(RenderPass pass) {
        if (pass instanceof FrontendRenderPassAccessor front
                && front.farfield$backend() instanceof VulkanRenderPassAccess rp) {
            rp.farfield$restorePipeline();
        }
    }

    private MeshPipeline pipelineFor(VulkanRenderPipeline base, boolean preDepth) {
        pruneClosedPipelines(pipelines);
        MeshPipeline existing = pipelines.get(base);
        if (existing != null && existing.preDepth == preDepth) {
            return existing;
        }
        if (existing != null) {
            pipelines.remove(base);
            device.createCommandEncoder().queueForDestroy(existing::destroy);
        }
        MeshPipeline created = createMeshPipeline(base, preDepth);
        pipelines.put(base, created);
        return created;
    }

    void preparePackVisPipeline(VulkanRenderPipeline base, String meshSource, int depthVkFormat) {
        packVisPipelineFor(base, meshSource, depthVkFormat);
    }

    void preparePackCutoutVisPipeline(VulkanRenderPipeline base, String meshSource, int depthVkFormat) {
        packCutoutVisPipelineFor(base, meshSource, depthVkFormat);
    }

    private MeshPipeline packCutoutVisPipelineFor(VulkanRenderPipeline base, String meshSource, int depthVkFormat) {
        int effDepth = depthVkFormat != 0 ? depthVkFormat : VK_FORMAT_D32_SFLOAT;
        MeshPipeline existing = packCutoutVisPipelines.get(base);
        if (existing != null && !existing.solid && existing.colorVkFormat == VK_FORMAT_R32G32B32A32_UINT
                && existing.depthVkFormat == effDepth
                && (meshSource == existing.source || meshSource.equals(existing.source))) {
            return existing;
        }
        pruneClosedPipelines(packCutoutVisPipelines);
        if (existing != null) {
            packCutoutVisPipelines.remove(base);
            device.createCommandEncoder().queueForDestroy(existing::destroy);
        }
        MeshPipeline created = createPackMeshPipeline(base, meshSource, false, VK_FORMAT_R32G32B32A32_UINT, effDepth, true, true);
        packCutoutVisPipelines.put(base, created);
        return created;
    }

    private MeshPipeline packVisPipelineFor(VulkanRenderPipeline base, String meshSource, int depthVkFormat) {
        int effDepth = depthVkFormat != 0 ? depthVkFormat : VK_FORMAT_D32_SFLOAT;
        MeshPipeline existing = packVisPipelines.get(base);
        if (existing != null && existing.solid && existing.colorVkFormat == VK_FORMAT_R32G32B32A32_UINT
                && existing.depthVkFormat == effDepth
                && (meshSource == existing.source || meshSource.equals(existing.source))) {
            return existing;
        }
        pruneClosedPipelines(packVisPipelines);
        if (existing != null) {
            packVisPipelines.remove(base);
            device.createCommandEncoder().queueForDestroy(existing::destroy);
        }
        MeshPipeline created = createPackMeshPipeline(base, meshSource, true, VK_FORMAT_R32G32B32A32_UINT, effDepth, true, false);
        packVisPipelines.put(base, created);
        return created;
    }

    private MeshPipeline packPipelineFor(VulkanRenderPipeline base, String meshSource,
                                         boolean solid, int colorVkFormat, int depthVkFormat) {
        int effColor = colorVkFormat != 0 ? colorVkFormat : VK_FORMAT_R8G8B8A8_UNORM;
        int effDepth = depthVkFormat != 0 ? depthVkFormat : VK_FORMAT_D32_SFLOAT;
        MeshPipeline existing = packPipelines.get(base);
        if (existing != null && existing.solid == solid && existing.colorVkFormat == effColor
                && existing.depthVkFormat == effDepth
                && (meshSource == existing.source || meshSource.equals(existing.source))) {
            return existing;
        }
        pruneClosedPipelines(packPipelines);
        if (existing != null) {
            packPipelines.remove(base);
            device.createCommandEncoder().queueForDestroy(existing::destroy);
        }
        MeshPipeline created = createPackMeshPipeline(base, meshSource, solid, effColor, effDepth, false, false);
        packPipelines.put(base, created);
        return created;
    }

    private MeshPipeline nativeSolidPipelineFor(VulkanRenderPipeline base, boolean preDepth,
                                                int colorVkFormat, int depthVkFormat) {
        int effDepth = depthVkFormat != 0 ? depthVkFormat : VK_FORMAT_D32_SFLOAT;
        MeshPipeline existing = nativeSolidPipelines.get(base);
        if (existing != null && existing.preDepth == preDepth
                && existing.colorVkFormat == colorVkFormat
                && existing.depthVkFormat == effDepth) {
            return existing;
        }
        pruneClosedPipelines(nativeSolidPipelines);
        if (existing != null) {
            nativeSolidPipelines.remove(base);
            device.createCommandEncoder().queueForDestroy(existing::destroy);
        }
        MeshPipeline created = createNativeSolidPipeline(base, preDepth, colorVkFormat, effDepth);
        nativeSolidPipelines.put(base, created);
        return created;
    }

    private MeshPipeline createNativeSolidPipeline(VulkanRenderPipeline base, boolean preDepth,
                                                   int colorVkFormat, int depthVkFormat) {
        List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
        int baseCount = baseUniforms.size();
        if (baseCount > maxPushDescriptors) {
            throw new IllegalStateException("Native solid mesh push descriptor count " + baseCount
                    + " exceeds maxPushDescriptors " + maxPushDescriptors);
        }
        var modules = ((VulkanRenderPipelineAccessor) (Object) base).farfield$shaderModules();
        if (modules == null || modules.size() != 2) {
            throw new IllegalStateException("Expected 2 shader modules in base pipeline, found " + (modules == null ? 0 : modules.size()));
        }
        long borrowedFragmentModule = modules.getLong(1);

        Map<String, String> defines = new HashMap<>();
        defines.put("QUADS_PER_MESHLET", Integer.toString(nativeSolidQuadsPerMeshlet));
        if (preDepth) defines.put("LOD_DEPTH_ONLY", "1");
        int[] bankIndices = new int[5];
        int bankFound = 0;
        for (int i = 0; i < baseCount; i++) {
            String name = baseUniforms.get(i).name();
            String idx = Integer.toString(i);
            switch (name) {
                case "Projection" -> defines.put("BIND_PROJECTION", idx);
                case "DynamicTransforms" -> defines.put("BIND_DYNAMIC_TRANSFORMS", idx);
                case "SectionReadiness" -> defines.put("BIND_SECTION_READINESS", idx);
                case "LodCamera" -> defines.put("BIND_LOD_CAMERA", idx);
                case "MaterialFaces" -> defines.put("BIND_MATERIAL_FACES", idx);
                case "GeometryPages" -> { defines.put("BIND_GEOMETRY_PAGES", idx); bankIndices[0] = i; bankFound++; }
                case "QuadRecords0" -> { defines.put("BIND_QUAD_RECORDS_0", idx); bankIndices[1] = i; bankFound++; }
                case "QuadRecords1" -> { defines.put("BIND_QUAD_RECORDS_1", idx); bankIndices[2] = i; bankFound++; }
                case "QuadRecords2" -> { defines.put("BIND_QUAD_RECORDS_2", idx); bankIndices[3] = i; bankFound++; }
                case "QuadRecords3" -> { defines.put("BIND_QUAD_RECORDS_3", idx); bankIndices[4] = i; bankFound++; }
                default -> { }
            }
        }
        for (String req : new String[]{
                "BIND_PROJECTION", "BIND_DYNAMIC_TRANSFORMS", "BIND_SECTION_READINESS",
                "BIND_MATERIAL_FACES", "BIND_GEOMETRY_PAGES",
                "BIND_QUAD_RECORDS_0", "BIND_QUAD_RECORDS_1", "BIND_QUAD_RECORDS_2", "BIND_QUAD_RECORDS_3"
        }) {
            if (!defines.containsKey(req)) {
                throw new IllegalStateException("Base native solid pipeline missing uniform macro " + req);
            }
        }
        int[] resolvedBankIndices = bankFound == 5 ? bankIndices : null;

        long meshModule = 0L, descLayout = 0L, pipeLayout = 0L, vkPipeline = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            String fileName = preDepth ? "lod_solid_predepth.mesh" : "lod_solid.mesh";
            meshModule = compileMeshStage(device, "/assets/farfield/shaders/mesh/lod_solid.mesh",
                    Shaderc.shaderc_mesh_shader, fileName, defines);

            var bindings = VkDescriptorSetLayoutBinding.calloc(baseCount, stack);
            int sharedStages = EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT | VK_SHADER_STAGE_FRAGMENT_BIT;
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
            var outLong = stack.mallocLong(1);
            VulkanVisibility.check(vkCreateDescriptorSetLayout(device.vkDevice(), descInfo, null, outLong),
                    "create native solid mesh descriptor set layout");
            descLayout = outLong.get(0);

            var pushRange = VkPushConstantRange.calloc(1, stack)
                    .stageFlags(EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT)
                    .offset(0)
                    .size(NATIVE_SOLID_PUSH_CONSTANT_BYTES);
            var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(descLayout))
                    .pPushConstantRanges(pushRange);
            VulkanVisibility.check(vkCreatePipelineLayout(device.vkDevice(), layoutInfo, null, outLong),
                    "create native solid mesh pipeline layout");
            pipeLayout = outLong.get(0);

            var mainName = stack.UTF8("main");
            var stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
            stages.get(0).sType$Default().stage(EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT).module(meshModule).pName(mainName);
            stages.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(borrowedFragmentModule).pName(mainName);

            var raster = VkPipelineRasterizationStateCreateInfo.calloc(stack).sType$Default()
                    .polygonMode(VK_POLYGON_MODE_FILL)
                    .cullMode(VK_CULL_MODE_BACK_BIT)
                    .frontFace(VK_FRONT_FACE_CLOCKWISE)
                    .lineWidth(1.0f);
            var depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default()
                    .depthTestEnable(true)
                    .depthWriteEnable(true)
                    .depthCompareOp(VK_COMPARE_OP_GREATER_OR_EQUAL);
            var blend = VkPipelineColorBlendStateCreateInfo.calloc(stack).sType$Default();
            if (colorVkFormat != 0) {
                var blendAtt = VkPipelineColorBlendAttachmentState.calloc(1, stack);
                blendAtt.get(0).colorWriteMask(preDepth ? 0 : 0xF).blendEnable(false);
                blend.pAttachments(blendAtt);
            }
            var viewport = VkPipelineViewportStateCreateInfo.calloc(stack).sType$Default().viewportCount(1).scissorCount(1);
            var msaa = VkPipelineMultisampleStateCreateInfo.calloc(stack).sType$Default()
                    .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT).sampleShadingEnable(false);
            var dyn = VkPipelineDynamicStateCreateInfo.calloc(stack).sType$Default()
                    .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_SCISSOR, VK_DYNAMIC_STATE_VIEWPORT));
            var rendering = VkPipelineRenderingCreateInfoKHR.calloc(stack).sType$Default()
                    .depthAttachmentFormat(depthVkFormat);
            if (colorVkFormat != 0) {
                rendering.pColorAttachmentFormats(stack.ints(colorVkFormat));
            }

            var pipeInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack).sType$Default()
                    .flags(0)
                    .pStages(stages)
                    .pRasterizationState(raster)
                    .pDepthStencilState(depth)
                    .pColorBlendState(blend)
                    .pViewportState(viewport)
                    .pMultisampleState(msaa)
                    .pDynamicState(dyn)
                    .layout(pipeLayout)
                    .pNext(rendering.address());
            VulkanVisibility.check(vkCreateGraphicsPipelines(device.vkDevice(), VK_NULL_HANDLE, pipeInfo, null, outLong),
                    "create native solid mesh graphics pipeline");
            vkPipeline = outLong.get(0);
            if (!loggedNativeSolidActive) {
                loggedNativeSolidActive = true;
                FarField.LOGGER.info(
                        "FarField native solid VK_EXT_mesh_shader (Mesh-Only + compact IO) active: quadsPerMeshlet={}, preDepth={}, colorFormat={}, depthFormat={}, baseUniforms={}, subpixelCull={}, quadCull={}, meshletTable={}",
                        nativeSolidQuadsPerMeshlet, preDepth, colorVkFormat, depthVkFormat, baseCount,
                        nativeSolidSubpixelCullEnabled(), nativeSolidQuadCullEnabled(), nativeSolidMeshletTableEnabled());
            }
            MeshPipeline mp = new MeshPipeline(preDepth, true, colorVkFormat, depthVkFormat, null,
                    resolvedBankIndices, descLayout, pipeLayout, vkPipeline);
            descLayout = pipeLayout = vkPipeline = 0L;
            return mp;
        } finally {
            if (meshModule != 0L) vkDestroyShaderModule(device.vkDevice(), meshModule, null);
            if (vkPipeline != 0L) vkDestroyPipeline(device.vkDevice(), vkPipeline, null);
            if (pipeLayout != 0L) vkDestroyPipelineLayout(device.vkDevice(), pipeLayout, null);
            if (descLayout != 0L) vkDestroyDescriptorSetLayout(device.vkDevice(), descLayout, null);
        }
    }

    private void pruneClosedPipelines(IdentityHashMap<VulkanRenderPipeline, MeshPipeline> map) {
        var it = map.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (entry.getKey().isClosed()) {
                it.remove();
                MeshPipeline dead = entry.getValue();
                device.createCommandEncoder().queueForDestroy(dead::destroy);
            }
        }
    }

    static String sanitizeBindName(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            sb.append((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' ? c : '_');
        }
        return sb.toString();
    }

    private MeshPipeline createPackMeshPipeline(VulkanRenderPipeline base, String meshSource,
                                                boolean solid, int colorVkFormat, int depthVkFormat,
                                                boolean visBuffer, boolean cutoutVis) {
        List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
        int baseCount = baseUniforms.size();
        if (baseCount > maxPushDescriptors) {
            throw new IllegalStateException("Pack mesh push descriptor count " + baseCount
                    + " exceeds maxPushDescriptors " + maxPushDescriptors);
        }
        var modules = ((VulkanRenderPipelineAccessor) (Object) base).farfield$shaderModules();
        if (modules == null || modules.size() != 2) {
            throw new IllegalStateException("Expected 2 shader modules in base pipeline, found " + (modules == null ? 0 : modules.size()));
        }
        long borrowedFragmentModule = modules.getLong(1);

        Map<String, String> defines = new HashMap<>();
        defines.put("LOD_SHADER_PACK", "1");
        defines.put("LOD_PACK_MATERIAL", "1");
        defines.put("LOD_PAGED_GEOMETRY", "1");
        if (solid) defines.put("LOD_EARLY_Z_SOLID", "1");
        if (visBuffer) defines.put("FF_VISIBILITY_BUFFER", "1");
        if (cutoutVis) defines.put("FF_CUTOUT_VIS_PASS", "1");
        int[] bankIndices = new int[5];
        int bankFound = 0;
        for (int i = 0; i < baseCount; i++) {
            String uName = baseUniforms.get(i).name();
            defines.put("BIND_" + sanitizeBindName(uName), Integer.toString(i));
            if ("LodCamera".equals(uName)) {
                defines.put("LOD_CAMERA_UNIFORM", "1");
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
        boolean needsDedicatedFrag = meshSource.contains("FF_PACK_FRAGMENT_STAGE");
        String[] reqMacros = needsDedicatedFrag
                ? new String[]{
                        "BIND_SectionReadiness", "BIND_MaterialFaces", "BIND_ExtraLayers",
                        "BIND_BlockAtlas", "BIND_ModelBakeAtlas", "BIND_GeometryPages",
                        "BIND_QuadRecords0", "BIND_QuadRecords1", "BIND_QuadRecords2", "BIND_QuadRecords3",
                        "BIND_DistantFrame"
                }
                : new String[]{
                        "BIND_SectionReadiness", "BIND_MaterialFaces", "BIND_GeometryPages",
                        "BIND_QuadRecords0", "BIND_QuadRecords1", "BIND_QuadRecords2", "BIND_QuadRecords3",
                        "BIND_DistantFrame"
                };
        for (String req : reqMacros) {
            if (!defines.containsKey(req)) {
                throw new IllegalStateException("Base pack pipeline missing required uniform macro " + req);
            }
        }

        long meshModule = 0L, fragModule = 0L, descLayout = 0L, pipeLayout = 0L, vkPipeline = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var outMod = stack.mallocLong(1);
            String fileName = cutoutVis ? "pack_vis_cutout.mesh"
                    : (visBuffer ? "pack_vis_solid.mesh" : (solid ? "pack_opaque_solid.mesh" : "pack_opaque_discard.mesh"));
            ByteBuffer spv = compilePackMeshSpirv(meshSource, Shaderc.shaderc_mesh_shader, fileName, defines);
            var modInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spv);
            VulkanVisibility.check(vkCreateShaderModule(device.vkDevice(), modInfo, null, outMod),
                    "create pack mesh shader module " + fileName);
            meshModule = outMod.get(0);

            long fragmentModule = borrowedFragmentModule;
            if (needsDedicatedFrag) {
                String fragFileName = cutoutVis ? "pack_vis_cutout.frag"
                        : (visBuffer ? "pack_vis_solid.frag" : (solid ? "pack_opaque_solid.frag" : "pack_opaque_discard.frag"));
                Map<String, String> fragDefines = new HashMap<>(defines);
                fragDefines.put("FF_PACK_FRAGMENT_STAGE", "1");
                ByteBuffer fragSpv = compilePackMeshSpirv(meshSource, Shaderc.shaderc_glsl_fragment_shader, fragFileName, fragDefines);
                var fragModInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(fragSpv);
                VulkanVisibility.check(vkCreateShaderModule(device.vkDevice(), fragModInfo, null, outMod),
                        "create pack mesh fragment module " + fragFileName);
                fragModule = outMod.get(0);
                fragmentModule = fragModule;
            }

            var bindings = VkDescriptorSetLayoutBinding.calloc(baseCount, stack);
            int sharedStages = EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT | VK_SHADER_STAGE_FRAGMENT_BIT;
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
            var outLong = stack.mallocLong(1);
            VulkanVisibility.check(vkCreateDescriptorSetLayout(device.vkDevice(), descInfo, null, outLong),
                    "create pack mesh descriptor set layout");
            descLayout = outLong.get(0);

            var pushRange = VkPushConstantRange.calloc(1, stack)
                    .stageFlags(EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT)
                    .offset(0)
                    .size(PACK_PUSH_CONSTANT_BYTES);
            var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(descLayout))
                    .pPushConstantRanges(pushRange);
            VulkanVisibility.check(vkCreatePipelineLayout(device.vkDevice(), layoutInfo, null, outLong),
                    "create pack mesh pipeline layout");
            pipeLayout = outLong.get(0);

            var mainName = stack.UTF8("main");
            var stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
            stages.get(0).sType$Default().stage(EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT).module(meshModule).pName(mainName);
            stages.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fragmentModule).pName(mainName);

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
                    .pColorAttachmentFormats(stack.ints(colorVkFormat))
                    .depthAttachmentFormat(depthVkFormat);

            var pipeInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack).sType$Default()
                    .flags(0)
                    .pStages(stages)
                    .pRasterizationState(raster)
                    .pDepthStencilState(depth)
                    .pColorBlendState(blend)
                    .pViewportState(viewport)
                    .pMultisampleState(msaa)
                    .pDynamicState(dyn)
                    .layout(pipeLayout)
                    .pNext(rendering.address());
            VulkanVisibility.check(vkCreateGraphicsPipelines(device.vkDevice(), VK_NULL_HANDLE, pipeInfo, null, outLong),
                    "create pack mesh graphics pipeline");
            vkPipeline = outLong.get(0);
            if (!loggedPackActive) {
                loggedPackActive = true;
                FarField.LOGGER.info(
                        "FarField shader-pack VK_EXT_mesh_shader (Mesh-Only + perprimitiveEXT) active: solid={}, colorFormat={}, depthFormat={}, baseUniforms={}, subpixelCull={}, quadCull={}, meshletTable={}",
                        solid, colorVkFormat, depthVkFormat, baseCount,
                        packSubpixelCullEnabled(), packQuadCullEnabled(), packMeshletTableEnabled());
            }
            MeshPipeline mp = new MeshPipeline(false, solid, colorVkFormat, depthVkFormat, meshSource,
                    resolvedBankIndices, descLayout, pipeLayout, vkPipeline);
            descLayout = pipeLayout = vkPipeline = 0L;
            return mp;
        } finally {
            if (fragModule != 0L) vkDestroyShaderModule(device.vkDevice(), fragModule, null);
            if (meshModule != 0L) vkDestroyShaderModule(device.vkDevice(), meshModule, null);
            if (vkPipeline != 0L) vkDestroyPipeline(device.vkDevice(), vkPipeline, null);
            if (pipeLayout != 0L) vkDestroyPipelineLayout(device.vkDevice(), pipeLayout, null);
            if (descLayout != 0L) vkDestroyDescriptorSetLayout(device.vkDevice(), descLayout, null);
        }
    }

    private static final ConcurrentHashMap<String, String> INCLUDE_CACHE = new ConcurrentHashMap<>();

    private static String loadFarfieldInclude(String name) {
        return INCLUDE_CACHE.computeIfAbsent(name, key -> {
            String resPath = "/assets/farfield/shaders/include/" + key;
            try (var input = VulkanMeshShader.class.getResourceAsStream(resPath)) {
                if (input == null) {
                    throw new IllegalStateException("Missing FarField shader include: " + resPath);
                }
                return new String(input.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("Failed to read FarField shader include: " + resPath, e);
            }
        });
    }

    static String expandFarfieldIncludes(String source) {
        String current = source;
        for (int depth = 0; depth < 4; depth++) {
            int marker = current.indexOf("#include <farfield:");
            if (marker < 0) {
                return current;
            }
            StringBuilder out = new StringBuilder(current.length() + 16384);
            int cursor = 0;
            while (marker >= 0) {
                out.append(current, cursor, marker);
                int nameStart = marker + "#include <farfield:".length();
                int endBracket = current.indexOf('>', nameStart);
                if (endBracket < 0) {
                    throw new IllegalStateException("Malformed #include <farfield:...> directive");
                }
                String name = current.substring(nameStart, endBracket).trim();
                out.append(loadFarfieldInclude(name));
                cursor = endBracket + 1;
                marker = current.indexOf("#include <farfield:", cursor);
            }
            out.append(current, cursor, current.length());
            current = out.toString();
        }
        return current;
    }

    static ByteBuffer compilePackMeshSpirv(String source, String fileName, Map<String, String> defines) {
        return compilePackMeshSpirv(source, Shaderc.shaderc_mesh_shader, fileName, defines);
    }

    static ByteBuffer compilePackMeshSpirv(String source, int shadercKind, String fileName, Map<String, String> defines) {
        return compileGlslToSpirv14(expandFarfieldIncludes(source), shadercKind, fileName, defines);
    }

    /** Compiles GLSL into SPIR-V 1.4 via heap-allocated UTF-8 source buffers so large expanded sources never overflow LWJGL's 64 KiB MemoryStack. */
    private static ByteBuffer compileGlslToSpirv14(String glslSource, int shadercKind, String fileName, Map<String, String> defines) {
        long compiler = Shaderc.shaderc_compiler_initialize();
        long options = Shaderc.shaderc_compile_options_initialize();
        long result = 0L;
        ByteBuffer sourceBuf = null;
        try {
            Shaderc.shaderc_compile_options_set_target_env(options, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_2);
            Shaderc.shaderc_compile_options_set_target_spirv(options, Shaderc.shaderc_spirv_version_1_4);
            Shaderc.shaderc_compile_options_set_optimization_level(options, Shaderc.shaderc_optimization_level_performance);
            for (var entry : defines.entrySet()) {
                Shaderc.shaderc_compile_options_add_macro_definition(options, entry.getKey(), entry.getValue());
            }
            sourceBuf = MemoryUtil.memUTF8(glslSource, false);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                result = Shaderc.shaderc_compile_into_spv(
                        compiler, sourceBuf, shadercKind, stack.UTF8(fileName), stack.UTF8("main"), options);
            }
            if (Shaderc.shaderc_result_get_compilation_status(result) != Shaderc.shaderc_compilation_status_success) {
                throw new IllegalStateException("Failed to compile " + fileName + ": " + Shaderc.shaderc_result_get_error_message(result));
            }
            ByteBuffer spv = Shaderc.shaderc_result_get_bytes(result);
            ByteBuffer copy = ByteBuffer.allocateDirect(spv.remaining());
            copy.put(spv).flip();
            return copy;
        } finally {
            if (sourceBuf != null) MemoryUtil.memFree(sourceBuf);
            if (result != 0L) Shaderc.shaderc_result_release(result);
            Shaderc.shaderc_compile_options_release(options);
            Shaderc.shaderc_compiler_release(compiler);
        }
    }

    private MeshPipeline createMeshPipeline(VulkanRenderPipeline base, boolean preDepth) {
        List<BindGroupLayout.UniformDescription> baseUniforms = base.uniforms();
        int baseCount = baseUniforms.size();
        int extraBindings = useTaskShader ? 4 : 3;
        if (baseCount + extraBindings > maxPushDescriptors) {
            throw new IllegalStateException("Push descriptor count " + (baseCount + extraBindings)
                    + " exceeds maxPushDescriptors " + maxPushDescriptors);
        }
        var modules = ((VulkanRenderPipelineAccessor) (Object) base).farfield$shaderModules();
        if (modules == null || modules.size() != 2) {
            throw new IllegalStateException("Expected 2 shader modules in base pipeline, found " + (modules == null ? 0 : modules.size()));
        }
        long borrowedFragmentModule = modules.getLong(1);

        Map<String, String> defines = new HashMap<>();
        defines.put("QUADS_PER_MESHLET", Integer.toString(quadsPerMeshlet));
        if (!useTaskShader) defines.put("MESH_DIRECT_DRAW", "1");
        if (subgroupTask32) defines.put("MESH_SUBGROUP_32", "1");
        if (subgroupMeshShuffle) defines.put("MESH_SUBGROUP_SHUFFLE", "1");
        if (quadCullEnabled) defines.put("MESH_QUAD_CULL", "1");
        if (preDepth) defines.put("LOD_MESH_DEPTH_ONLY", "1");

        for (int i = 0; i < baseCount; i++) {
            String name = baseUniforms.get(i).name();
            String idx = Integer.toString(i);
            switch (name) {
                case "Projection" -> defines.put("BIND_PROJECTION", idx);
                case "DynamicTransforms" -> defines.put("BIND_DYNAMIC_TRANSFORMS", idx);
                case "SectionReadiness" -> defines.put("BIND_SECTION_READINESS", idx);
                case "LodCamera" -> defines.put("BIND_LOD_CAMERA", idx);
                case "MaterialFaces" -> defines.put("BIND_MATERIAL_FACES", idx);
                case "Lightmap" -> defines.put("BIND_LIGHTMAP", idx);
                case "GeometryPages" -> defines.put("BIND_GEOMETRY_PAGES", idx);
                case "QuadRecords0" -> defines.put("BIND_QUAD_RECORDS_0", idx);
                case "QuadRecords1" -> defines.put("BIND_QUAD_RECORDS_1", idx);
                case "QuadRecords2" -> defines.put("BIND_QUAD_RECORDS_2", idx);
                case "QuadRecords3" -> defines.put("BIND_QUAD_RECORDS_3", idx);
                default -> { }
            }
        }
        for (String req : new String[]{
                "BIND_PROJECTION", "BIND_DYNAMIC_TRANSFORMS", "BIND_SECTION_READINESS",
                "BIND_MATERIAL_FACES", "BIND_GEOMETRY_PAGES",
                "BIND_QUAD_RECORDS_0", "BIND_QUAD_RECORDS_1", "BIND_QUAD_RECORDS_2", "BIND_QUAD_RECORDS_3"
        }) {
            if (!defines.containsKey(req)) {
                throw new IllegalStateException("Base pipeline missing uniform macro " + req);
            }
        }
        defines.put("BIND_MESH_COMMANDS", Integer.toString(baseCount));
        defines.put("BIND_MESH_TRANSITIONS", Integer.toString(baseCount + 1));
        defines.put("BIND_MESH_INSTANCES", Integer.toString(baseCount + 2));
        if (useTaskShader) {
            defines.put("BIND_MESH_CONTROL", Integer.toString(baseCount + 3));
        }

        long taskModule = 0L, meshModule = 0L, descLayout = 0L, pipeLayout = 0L, vkPipeline = 0L;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (useTaskShader) {
                taskModule = compileMeshStage(device, "/assets/farfield/shaders/mesh/lod_opaque.task",
                        Shaderc.shaderc_task_shader, "lod_opaque.task", defines);
            }
            meshModule = compileMeshStage(device, "/assets/farfield/shaders/mesh/lod_opaque.mesh",
                    Shaderc.shaderc_mesh_shader, "lod_opaque.mesh", defines);

            int totalBindings = baseCount + extraBindings;
            var bindings = VkDescriptorSetLayoutBinding.calloc(totalBindings, stack);
            int sharedStages = (useTaskShader ? EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT : 0)
                    | EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT
                    | VK_SHADER_STAGE_FRAGMENT_BIT;
            for (int i = 0; i < baseCount; i++) {
                int descType = switch (baseUniforms.get(i).type()) {
                    case UNIFORM_BUFFER -> VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
                    case COMBINED_IMAGE_SAMPLER -> VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
                    case TEXEL_BUFFER -> VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER;
                };
                bindings.get(i).binding(i).descriptorType(descType).descriptorCount(1).stageFlags(sharedStages);
            }
            bindings.get(baseCount).binding(baseCount).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .descriptorCount(1).stageFlags((useTaskShader ? EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT : 0)
                            | EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT);
            bindings.get(baseCount + 1).binding(baseCount + 1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .descriptorCount(1).stageFlags(EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT);
            bindings.get(baseCount + 2).binding(baseCount + 2).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER)
                    .descriptorCount(1).stageFlags(EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT);
            if (useTaskShader) {
                bindings.get(baseCount + 3).binding(baseCount + 3).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                        .descriptorCount(1).stageFlags(EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT);
            }

            var descInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                    .pBindings(bindings);
            var outLong = stack.mallocLong(1);
            VulkanVisibility.check(vkCreateDescriptorSetLayout(device.vkDevice(), descInfo, null, outLong),
                    "create mesh descriptor set layout");
            descLayout = outLong.get(0);

            int pushStageFlags = useTaskShader
                    ? (EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT | EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT)
                    : EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT;
            var pushRange = VkPushConstantRange.calloc(1, stack)
                    .stageFlags(pushStageFlags)
                    .offset(0)
                    .size(PUSH_CONSTANT_BYTES);
            var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(descLayout))
                    .pPushConstantRanges(pushRange);
            VulkanVisibility.check(vkCreatePipelineLayout(device.vkDevice(), layoutInfo, null, outLong),
                    "create mesh pipeline layout");
            pipeLayout = outLong.get(0);

            var mainName = stack.UTF8("main");
            int stageCount = useTaskShader ? 3 : 2;
            var stages = VkPipelineShaderStageCreateInfo.calloc(stageCount, stack);
            if (useTaskShader) {
                stages.get(0).sType$Default().stage(EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT).module(taskModule).pName(mainName);
                stages.get(1).sType$Default().stage(EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT).module(meshModule).pName(mainName);
                stages.get(2).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(borrowedFragmentModule).pName(mainName);
            } else {
                stages.get(0).sType$Default().stage(EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT).module(meshModule).pName(mainName);
                stages.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(borrowedFragmentModule).pName(mainName);
            }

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
            blendAtt.get(0).colorWriteMask(preDepth ? 0 : 0xF).blendEnable(false);
            var blend = VkPipelineColorBlendStateCreateInfo.calloc(stack).sType$Default().pAttachments(blendAtt);
            var viewport = VkPipelineViewportStateCreateInfo.calloc(stack).sType$Default().viewportCount(1).scissorCount(1);
            var msaa = VkPipelineMultisampleStateCreateInfo.calloc(stack).sType$Default()
                    .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT).sampleShadingEnable(false);
            var dyn = VkPipelineDynamicStateCreateInfo.calloc(stack).sType$Default()
                    .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_SCISSOR, VK_DYNAMIC_STATE_VIEWPORT));
            var rendering = VkPipelineRenderingCreateInfoKHR.calloc(stack).sType$Default()
                    .pColorAttachmentFormats(stack.ints(VK_FORMAT_R8G8B8A8_UNORM))
                    .depthAttachmentFormat(VK_FORMAT_D32_SFLOAT);

            var pipeInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack).sType$Default()
                    .flags(0)
                    .pStages(stages)
                    .pRasterizationState(raster)
                    .pDepthStencilState(depth)
                    .pColorBlendState(blend)
                    .pViewportState(viewport)
                    .pMultisampleState(msaa)
                    .pDynamicState(dyn)
                    .layout(pipeLayout)
                    .pNext(rendering.address());
            VulkanVisibility.check(vkCreateGraphicsPipelines(device.vkDevice(), VK_NULL_HANDLE, pipeInfo, null, outLong),
                    "create mesh graphics pipeline");
            vkPipeline = outLong.get(0);
            MeshPipeline mp = new MeshPipeline(preDepth, descLayout, pipeLayout, vkPipeline);
            descLayout = pipeLayout = vkPipeline = 0L;
            return mp;
        } finally {
            if (taskModule != 0L) vkDestroyShaderModule(device.vkDevice(), taskModule, null);
            if (meshModule != 0L) vkDestroyShaderModule(device.vkDevice(), meshModule, null);
            if (vkPipeline != 0L) vkDestroyPipeline(device.vkDevice(), vkPipeline, null);
            if (pipeLayout != 0L) vkDestroyPipelineLayout(device.vkDevice(), pipeLayout, null);
            if (descLayout != 0L) vkDestroyDescriptorSetLayout(device.vkDevice(), descLayout, null);
        }
    }

    static ByteBuffer compileMeshSpirv(String resourcePath, int shadercKind, String fileName, Map<String, String> defines) {
        String source;
        try (var input = VulkanMeshShader.class.getResourceAsStream(resourcePath)) {
            if (input == null) throw new IOException("Missing mesh shader resource: " + resourcePath);
            source = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return compileGlslToSpirv14(source, shadercKind, fileName, defines);
    }

    private static long compileMeshStage(VulkanDevice device, String resourcePath, int shadercKind,
                                         String fileName, Map<String, String> defines) {
        ByteBuffer spv = compileMeshSpirv(resourcePath, shadercKind, fileName, defines);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var info = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spv);
            var out = stack.mallocLong(1);
            VulkanVisibility.check(vkCreateShaderModule(device.vkDevice(), info, null, out),
                    "create shader module " + fileName);
            return out.get(0);
        }
    }

    private static long resolveBufferView(VulkanRenderPassAccess rp, VulkanGpuBuffer buf,
                                          int vkFormat, long offset, long range, MemoryStack stack) {
        if (buf instanceof VulkanTexelViewAccess owner) {
            TexelBufferViews views = owner.farfield$texelViews();
            long existing = views.find(vkFormat, offset, range);
            if (existing != 0L) {
                TexelBufferViews.hit();
                return existing;
            }
            long created = createBufferView(rp.farfield$device(), buf.vkBuffer(), vkFormat, offset, range, stack);
            if (views.remember(vkFormat, offset, range, created)) {
                TexelBufferViews.retained();
                return created;
            }
            rp.farfield$encoder().queueForDestroy(() -> vkDestroyBufferView(rp.farfield$device().vkDevice(), created, null));
            return created;
        }
        long created = createBufferView(rp.farfield$device(), buf.vkBuffer(), vkFormat, offset, range, stack);
        rp.farfield$encoder().queueForDestroy(() -> vkDestroyBufferView(rp.farfield$device().vkDevice(), created, null));
        return created;
    }

    private static long createBufferView(VulkanDevice device, long vkBuffer, int vkFormat,
                                         long offset, long range, MemoryStack stack) {
        var info = VkBufferViewCreateInfo.calloc(stack).sType$Default()
                .buffer(vkBuffer).offset(offset).range(range).format(vkFormat);
        var out = stack.mallocLong(1);
        VulkanVisibility.check(vkCreateBufferView(device.vkDevice(), info, null, out),
                "create mesh buffer view");
        TexelBufferViews.created();
        return out.get(0);
    }

    @Override
    public void close() {
        var toDestroy = List.copyOf(pipelines.values());
        var packToDestroy = List.copyOf(packPipelines.values());
        var visToDestroy = List.copyOf(packVisPipelines.values());
        var cutoutVisToDestroy = List.copyOf(packCutoutVisPipelines.values());
        var nativeSolidToDestroy = List.copyOf(nativeSolidPipelines.values());
        pipelines.clear();
        packPipelines.clear();
        packVisPipelines.clear();
        packCutoutVisPipelines.clear();
        nativeSolidPipelines.clear();
        device.createCommandEncoder().queueForDestroy(() -> {
            if (indirectPipeline != null) indirectPipeline.destroy();
            if (splitIndirectPipeline != null) splitIndirectPipeline.destroy();
            if (nativeSolidSplitIndirectPipeline != null) nativeSolidSplitIndirectPipeline.destroy();
            for (MeshPipeline p : toDestroy) {
                p.destroy();
            }
            for (MeshPipeline p : packToDestroy) {
                p.destroy();
            }
            for (MeshPipeline p : visToDestroy) {
                p.destroy();
            }
            for (MeshPipeline p : cutoutVisToDestroy) {
                p.destroy();
            }
            for (MeshPipeline p : nativeSolidToDestroy) {
                p.destroy();
            }
        });
    }

    private final class MeshPipeline {
        final boolean preDepth;
        final boolean solid;
        final int colorVkFormat;
        final int depthVkFormat;
        final String source;
        final int[] bankUniformIndices;
        long descriptorLayout;
        long layout;
        long pipeline;

        MeshPipeline(boolean preDepth, long descriptorLayout, long layout, long pipeline) {
            this(preDepth, false, 0, 0, null, null, descriptorLayout, layout, pipeline);
        }

        MeshPipeline(boolean preDepth, boolean solid, int colorVkFormat, int depthVkFormat,
                     String source, int[] bankUniformIndices, long descriptorLayout, long layout, long pipeline) {
            this.preDepth = preDepth;
            this.solid = solid;
            this.colorVkFormat = colorVkFormat;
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
}
