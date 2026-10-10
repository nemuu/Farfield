package dev.farfield.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanQueryPool;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Exposes the game's timestamp pool to FarField's native compute commands. */
@Mixin(value = VulkanQueryPool.class, remap = false)
public interface VulkanQueryPoolAccessor {
    @Invoker("vkQueryPool") long farfield$vkQueryPool();
}
