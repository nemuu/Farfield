package dev.farfield.server.mixin;

import dev.farfield.server.worldgen.SurfacePruning;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Exact surface building with provably dead rules skipped and uniform biome lookups shortened (worldgen.SurfacePruning). */
@Mixin(MaterialSystem.class)
abstract class MaterialSystemMixin {
    @Inject(method = "buildSurface", at = @At("HEAD"))
    private void farfield$begin(RandomState randomState, BiomeManager biomeManager, WorldGenerationContext generationContext, ChunkAccess protoChunk,
            NoiseChunk noiseChunk, MaterialRule ruleSource, Set<Holder<Biome>> possibleBiomes, CallbackInfo info) {
        SurfacePruning.begin(biomeManager, protoChunk);
    }

    @ModifyArg(method = "buildSurface", index = 4, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/levelgen/material/MaterialRuleContext;<init>(Lnet/minecraft/world/level/levelgen/material/MaterialSystem;Lnet/minecraft/world/level/levelgen/RandomState;Lnet/minecraft/world/level/levelgen/densityfunction/DensityVolume;Lnet/minecraft/world/level/levelgen/densityfunction/DensitySamplerSet;Ljava/util/function/Function;Lnet/minecraft/world/level/levelgen/WorldGenerationContext;Ljava/util/Set;)V"))
    private Function<BlockPos, Holder<Biome>> farfield$biomes(Function<BlockPos, Holder<Biome>> original) {
        return SurfacePruning.biomes(original);
    }

    @Redirect(method = "buildSurface", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/levelgen/material/rule/MaterialRule;compile(Lnet/minecraft/world/level/levelgen/material/MaterialRuleContext;)Lnet/minecraft/world/level/levelgen/material/rule/RuleEvaluator;"))
    private RuleEvaluator farfield$compile(MaterialRule rule, MaterialRuleContext context) {
        return SurfacePruning.compile(rule, context);
    }

    @Inject(method = "buildSurface", at = @At("RETURN"))
    private void farfield$end(RandomState randomState, BiomeManager biomeManager, WorldGenerationContext generationContext, ChunkAccess protoChunk,
            NoiseChunk noiseChunk, MaterialRule ruleSource, Set<Holder<Biome>> possibleBiomes, CallbackInfo info) {
        SurfacePruning.end();
    }
}
