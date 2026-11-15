package dev.farfield.server.mixin;

import dev.farfield.server.worldgen.FeatureTiming;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Feature step CPU time when farfield.server.featureTiming is set (worldgen.FeatureTiming). */
@Mixin(ChunkGenerator.class)
abstract class FeatureTimingMixin {
    @Inject(method = "applyBiomeDecoration", at = @At("HEAD"))
    private void farfield$enter(WorldGenLevel level, ChunkAccess chunk, StructureManager structures, CallbackInfo info) { if (FeatureTiming.ENABLED) FeatureTiming.enter(); }

    @Inject(method = "applyBiomeDecoration", at = @At("RETURN"))
    private void farfield$exit(WorldGenLevel level, ChunkAccess chunk, StructureManager structures, CallbackInfo info) { if (FeatureTiming.ENABLED) FeatureTiming.exit(); }
}
