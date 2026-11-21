package dev.farfield.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import it.unimi.dsi.fastutil.longs.LongList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = VulkanRenderPipeline.class, remap = false)
public interface VulkanRenderPipelineAccessor {
    @Accessor("shaderModules") LongList farfield$shaderModules();
}
