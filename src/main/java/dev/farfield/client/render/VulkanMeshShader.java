package dev.farfield.client.render;

import com.mojang.renderpearl.api.commands.RenderPass;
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
import dev.farfield.mixin.FrontendRenderPassAccessor;
import dev.farfield.mixin.VulkanDeviceAccessor;
import dev.farfield.mixin.VulkanRenderPipelineAccessor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.lwjgl.system.MemoryStack;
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
    private static final int MIN_PUSH_DESCRIPTORS = 22;

    private final VulkanDevice device;
    private final VulkanVisibility.ComputePipeline indirectPipeline;
    private final boolean useTaskShader;
    private final int quadsPerMeshlet;
    private final int maxPushDescriptors;
    private final int maxDrawsPerBatch;
    private final boolean subgroupTask32;
    private final boolean subgroupMeshShuffle;
    private final boolean quadCullEnabled = Boolean.getBoolean("farfield.meshQuadCull");
    private final IdentityHashMap<VulkanRenderPipeline, MeshPipeline> pipelines = new IdentityHashMap<>();
    private String failure = "";
    private boolean disabled;
    private long draws;

    static VulkanMeshShader create(VulkanDevice device, boolean indirectCount, int maxDrawsPerBatch) {
        if (device == null || !Boolean.getBoolean("farfield.meshShader") || Boolean.getBoolean("farfield.disableMeshShader")) return null;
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

            if (Integer.compareUnsigned(maxPushDesc, MIN_PUSH_DESCRIPTORS) < 0
                    || Integer.compareUnsigned(maxMeshInv, 32) < 0
                    || Integer.compareUnsigned(maxVerts, 32) < 0
                    || Integer.compareUnsigned(maxPrims, 16) < 0
                    || Integer.compareUnsigned(maxMeshGx, 65535) < 0
                    || (wantsTask && (Integer.compareUnsigned(maxTaskPayload, 512) < 0
                        || Integer.compareUnsigned(maxTaskInv, 32) < 0
                        || Integer.compareUnsigned(maxTaskGx, 65535) < 0))) {
                FarField.LOGGER.warn("FarField VK_EXT_mesh_shader limits below minimum (pushDesc={}, taskInv={}, meshInv={}, verts={}, prims={}, meshGx={}); retaining vertex pulling",
                        maxPushDesc, maxTaskInv, maxMeshInv, maxVerts, maxPrims, maxMeshGx);
                return null;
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

            VulkanVisibility.ComputePipeline compute = wantsTask
                    ? new VulkanVisibility.ComputePipeline(
                            device, "mesh_dispatch.comp",
                            new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                            12)
                    : new VulkanVisibility.ComputePipeline(
                            device, "mesh_indirect.comp",
                            new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                            16,
                            "QUADS_PER_MESHLET=" + quads);

            String mode = wantsTask ? "task+mesh" : "mesh-only";
            FarField.LOGGER.info(
                    "FarField VK_EXT_mesh_shader enabled: mode={}, quadsPerMeshlet={}, subgroupSize={}, meshSubgroupShuffle={}, taskSubgroupArith={}, maxPushDescriptors={}, maxOutputVertices={}, maxOutputPrimitives={}, maxOutputMem={}B, quadCull={}",
                    mode, quads, sgSize, sgShuffle, sgArith, maxPushDesc, maxVerts, maxPrims, maxOutMem,
                    Boolean.getBoolean("farfield.meshQuadCull"));
            return new VulkanMeshShader(device, compute, wantsTask, quads, maxPushDesc, maxDrawsPerBatch, sgArith, sgShuffle);
        } catch (RuntimeException | LinkageError error) {
            FarField.LOGGER.warn("FarField VK_EXT_mesh_shader initialization failed; retaining vertex pulling", error);
            return null;
        }
    }

    private VulkanMeshShader(VulkanDevice device, VulkanVisibility.ComputePipeline indirectPipeline,
                             boolean useTaskShader, int quadsPerMeshlet, int maxPushDescriptors, int maxDrawsPerBatch,
                             boolean subgroupTask32, boolean subgroupMeshShuffle) {
        this.device = device;
        this.indirectPipeline = indirectPipeline;
        this.useTaskShader = useTaskShader;
        this.quadsPerMeshlet = quadsPerMeshlet;
        this.maxPushDescriptors = maxPushDescriptors;
        this.maxDrawsPerBatch = maxDrawsPerBatch;
        this.subgroupTask32 = subgroupTask32;
        this.subgroupMeshShuffle = subgroupMeshShuffle;
    }

    boolean isActive() { return !disabled; }
    boolean usesTaskShader() { return useTaskShader; }
    String mode() { return disabled ? "fallback" : (useTaskShader ? "task+mesh" : "mesh-only"); }
    String failure() { return failure; }
    long draws() { return draws; }
    int quadsPerMeshlet() { return quadsPerMeshlet; }

    void convertIndirect(VkCommandBuffer command,
                         VulkanVisibility.NativeBuffer sourceCommands,
                         VulkanVisibility.NativeBuffer targetMeshIndirect,
                         int count,
                         VulkanVisibility.NativeBuffer counts,
                         int batches,
                         int counterWord,
                         MemoryStack stack) {
        if (disabled || useTaskShader) return;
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
        if (disabled || !useTaskShader || batches <= 0) return;
        vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_COMPUTE, indirectPipeline.pipeline);
        var writes = VkWriteDescriptorSet.calloc(2, stack);
        VulkanVisibility.bufferDescriptor(writes.get(0), 0, control, 0, control.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        VulkanVisibility.bufferDescriptor(writes.get(1), 1, meshIndirect, 0, meshIndirect.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command, VK_PIPELINE_BIND_POINT_COMPUTE, indirectPipeline.layout, 0, writes);
        vkCmdPushConstants(command, indirectPipeline.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0,
                stack.ints(batches, counterWord, dstBase));
        vkCmdDispatch(command, (batches + 63) / 64, 1, 1);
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
        if (disabled || commands == null || transitions == null || control == null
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
                var passUniforms = rp.farfield$uniforms();
                int baseCount = baseUniforms.size();
                int extraBindings = useTaskShader ? 4 : 3;
                var writes = VkWriteDescriptorSet.calloc(baseCount + extraBindings, stack);

                for (int i = 0; i < baseCount; i++) {
                    var desc = baseUniforms.get(i);
                    var write = writes.get(i).sType$Default().dstBinding(i).dstArrayElement(0).descriptorCount(1);
                    Object val = passUniforms.get(i);
                    if (val == null) {
                        throw new IllegalStateException("Missing bound uniform for mesh shader: " + desc.name());
                    }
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

    void restorePass(RenderPass pass) {
        if (pass instanceof FrontendRenderPassAccessor front
                && front.farfield$backend() instanceof VulkanRenderPassAccess rp) {
            rp.farfield$restorePipeline();
        }
    }

    private MeshPipeline pipelineFor(VulkanRenderPipeline base, boolean preDepth) {
        var it = pipelines.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (entry.getKey().isClosed()) {
                it.remove();
                MeshPipeline dead = entry.getValue();
                device.createCommandEncoder().queueForDestroy(dead::destroy);
            }
        }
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
        long compiler = Shaderc.shaderc_compiler_initialize();
        long options = Shaderc.shaderc_compile_options_initialize();
        long result = 0L;
        try {
            Shaderc.shaderc_compile_options_set_target_env(options, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_2);
            Shaderc.shaderc_compile_options_set_target_spirv(options, Shaderc.shaderc_spirv_version_1_4);
            Shaderc.shaderc_compile_options_set_optimization_level(options, Shaderc.shaderc_optimization_level_performance);
            for (var entry : defines.entrySet()) {
                Shaderc.shaderc_compile_options_add_macro_definition(options, entry.getKey(), entry.getValue());
            }
            result = Shaderc.shaderc_compile_into_spv(compiler, source, shadercKind, fileName, "main", options);
            if (Shaderc.shaderc_result_get_compilation_status(result) != Shaderc.shaderc_compilation_status_success) {
                throw new IllegalStateException("Failed to compile " + fileName + ": " + Shaderc.shaderc_result_get_error_message(result));
            }
            ByteBuffer spv = Shaderc.shaderc_result_get_bytes(result);
            ByteBuffer copy = ByteBuffer.allocateDirect(spv.remaining());
            copy.put(spv).flip();
            return copy;
        } finally {
            if (result != 0L) Shaderc.shaderc_result_release(result);
            Shaderc.shaderc_compile_options_release(options);
            Shaderc.shaderc_compiler_release(compiler);
        }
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
        pipelines.clear();
        device.createCommandEncoder().queueForDestroy(() -> {
            indirectPipeline.destroy();
            for (MeshPipeline p : toDestroy) {
                p.destroy();
            }
        });
    }

    private final class MeshPipeline {
        final boolean preDepth;
        long descriptorLayout;
        long layout;
        long pipeline;

        MeshPipeline(boolean preDepth, long descriptorLayout, long layout, long pipeline) {
            this.preDepth = preDepth;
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
