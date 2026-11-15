package dev.farfield.server.mixin;

import dev.farfield.server.worldgen.FeatureFastPaths;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** BiomeFilter's biome lookup through the decorated chunk's ZoomedBiomes (worldgen.FeatureFastPaths). */
@Mixin(BiomeFilter.class)
abstract class BiomeFilterMixin {
    @Redirect(method = "shouldPlace", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/WorldGenLevel;getBiome(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/Holder;"))
    private Holder<Biome> farfield$biome(WorldGenLevel level, BlockPos pos) {
        return FeatureFastPaths.ENABLED ? FeatureFastPaths.biome(level, pos) : level.getBiome(pos);
    }
}
