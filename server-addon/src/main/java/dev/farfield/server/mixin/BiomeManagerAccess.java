package dev.farfield.server.mixin;

import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeResolver;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The noise-biome source behind a zoom lookup (see worldgen.ZoomedBiomes). */
@Mixin(BiomeManager.class)
public interface BiomeManagerAccess {
    @Accessor("noiseBiomeSource") BiomeResolver farfield$noiseBiomeSource();
}
