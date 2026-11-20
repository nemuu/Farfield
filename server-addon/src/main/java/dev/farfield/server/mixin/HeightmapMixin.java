package dev.farfield.server.mixin;

import dev.farfield.server.worldgen.HeightmapBound;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keeps an upper bound of the stored heights (worldgen.HeightmapBound). setHeight and setRawData are the only writers of data. */
@Mixin(Heightmap.class)
abstract class HeightmapMixin implements HeightmapBound {
    @Shadow @Final private BitStorage data;
    @Shadow @Final private ChunkAccess chunk;
    /** Upper bound of the raw stored values, or -1 while unknown. */
    @Unique private volatile int farfield$maxStored = -1;

    @Inject(method = "setHeight", at = @At("TAIL"))
    private void farfield$raise(int x, int z, int height, CallbackInfo info) {
        int stored = height - chunk.getMinY();
        int prev = farfield$maxStored;
        if (prev >= 0 && stored > prev) farfield$maxStored = stored;
    }

    @Inject(method = "setRawData", at = @At("TAIL"))
    private void farfield$forget(ChunkAccess chunk, Heightmap.Types type, long[] raw, CallbackInfo info) { farfield$maxStored = -1; }

    @Override
    public int farfield$maxFirstAvailable() {
        int max = farfield$maxStored;
        if (max < 0) {
            max = 0;
            for (int i = 0; i < 256; i++) max = Math.max(max, data.get(i));
            farfield$maxStored = max;
        }
        return max + chunk.getMinY();
    }
}
