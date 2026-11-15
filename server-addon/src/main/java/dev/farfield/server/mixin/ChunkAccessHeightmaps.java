package dev.farfield.server.mixin;

import java.util.Map;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** A chunk's heightmaps without priming a missing one (ChunkAccess.getHeight primes; see worldgen.FeatureFastPaths). */
@Mixin(ChunkAccess.class)
public interface ChunkAccessHeightmaps {
    @Accessor("heightmaps") Map<Heightmap.Types, Heightmap> farfield$heightmaps();
}
