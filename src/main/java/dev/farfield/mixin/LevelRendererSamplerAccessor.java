package dev.farfield.mixin;

import com.mojang.renderpearl.api.textures.GpuSampler;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Borrow the current terrain sampler, including the user's anisotropic setting. */
@Mixin(LevelRenderer.class)
public interface LevelRendererSamplerAccessor {
    @Accessor("chunkLayerSampler") GpuSampler farfield$terrainSampler();
}
