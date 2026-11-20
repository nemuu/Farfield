package dev.farfield.server.mixin;

import dev.farfield.server.worldgen.FeatureFastPaths;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BulkSectionAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.feature.AbstractOreFeature;
import net.minecraft.world.level.levelgen.feature.BlockReplacement;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Exact ore placement shortcuts (worldgen.FeatureFastPaths). Subclasses of OreFeature keep vanilla behaviour. */
@Mixin(OreFeature.class)
abstract class OreFeatureMixin {
    @Shadow protected abstract boolean doPlace(WorldGenLevel level, RandomSource random, double x0, double x1, double z0, double z1, double y0, double y1,
            int xStart, int yStart, int zStart, int sizeXZ, int sizeY);

    @Unique private boolean farfield$fast() { return FeatureFastPaths.ENABLED && ((Object) this).getClass() == OreFeature.class; }

    /** OreFeature.place, statement for statement, with the probe answered by a height bound when it proves no column. */
    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void farfield$place(WorldGenLevel level, ChunkGenerator chunkGenerator, RandomSource random, BlockPos origin, CallbackInfoReturnable<Boolean> info) {
        if (!farfield$fast()) return;
        int size = ((AbstractOreFeature) (Object) this).size();
        float dir = random.nextFloat() * (float) Math.PI;
        float spreadXY = size / 8.0F;
        int maxRadius = Mth.ceil((size / 16.0F * 2.0F + 1.0F) / 2.0F);
        double x0 = origin.getX() + Math.sin(dir) * spreadXY;
        double x1 = origin.getX() - Math.sin(dir) * spreadXY;
        double z0 = origin.getZ() + Math.cos(dir) * spreadXY;
        double z1 = origin.getZ() - Math.cos(dir) * spreadXY;
        double y0 = origin.getY() + random.nextInt(3) - 2;
        double y1 = origin.getY() + random.nextInt(3) - 2;
        int xStart = origin.getX() - Mth.ceil(spreadXY) - maxRadius;
        int yStart = origin.getY() - 2 - maxRadius;
        int zStart = origin.getZ() - Mth.ceil(spreadXY) - maxRadius;
        int sizeXZ = 2 * (Mth.ceil(spreadXY) + maxRadius);
        int sizeY = 2 * (2 + maxRadius);
        boolean found;
        if (FeatureFastPaths.noColumnReaches(level, xStart, zStart, sizeXZ, yStart)) {
            found = false;
            if (FeatureFastPaths.VERIFY) FeatureFastPaths.probeChecked(FeatureFastPaths.anyColumnReaches(level, xStart, zStart, sizeXZ, yStart));
        } else found = FeatureFastPaths.anyColumnReaches(level, xStart, zStart, sizeXZ, yStart);
        if (!found) {
            info.setReturnValue(false);
            return;
        }
        try {
            info.setReturnValue(this.doPlace(level, random, x0, x1, z0, z1, y0, y1, xStart, yStart, zStart, sizeXZ, sizeY));
        } finally {
            FeatureFastPaths.clearSection();
        }
    }

    @Inject(method = "doPlace", at = @At("RETURN"))
    private void farfield$endDoPlace(CallbackInfoReturnable<Boolean> info) {
        if (farfield$fast()) FeatureFastPaths.clearSection();
    }

    @Redirect(method = "doPlace", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/chunk/BulkSectionAccess;getSection(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/chunk/LevelChunkSection;"))
    private LevelChunkSection farfield$section(BulkSectionAccess sections, BlockPos pos) {
        var section = sections.getSection(pos);
        if (farfield$fast()) FeatureFastPaths.section(section, pos);
        return section;
    }

    @Redirect(method = "doPlace", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/levelgen/feature/OreFeature;canPlaceOre(Lnet/minecraft/world/level/block/state/BlockState;Ljava/util/function/Function;Lnet/minecraft/util/RandomSource;Lnet/minecraft/world/level/levelgen/feature/BlockReplacement;Lnet/minecraft/core/BlockPos$MutableBlockPos;)Z"))
    private boolean farfield$canPlaceOre(OreFeature feature, BlockState state, Function<BlockPos, BlockState> blockGetter, RandomSource random,
            BlockReplacement target, BlockPos.MutableBlockPos pos) {
        return farfield$fast() ? FeatureFastPaths.canPlaceOre(feature, state, blockGetter, random, target, pos)
                : feature.canPlaceOre(state, blockGetter, random, target, pos);
    }
}
