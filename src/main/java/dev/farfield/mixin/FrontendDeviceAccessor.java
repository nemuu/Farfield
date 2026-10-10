package dev.farfield.mixin;

import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Narrow, pinned RenderPearl adapter; never creates a second Vulkan device or queue. */
@Mixin(value = FrontendGpuDevice.class, remap = false)
public interface FrontendDeviceAccessor {
    @Accessor("backend") GpuDeviceBackend farfield$backend();
}
