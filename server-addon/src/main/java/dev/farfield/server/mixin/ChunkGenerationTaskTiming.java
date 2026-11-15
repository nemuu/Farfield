package dev.farfield.server.mixin;

import dev.farfield.server.worldgen.WorldgenBusy;
import java.util.concurrent.CompletableFuture;
import net.minecraft.server.level.ChunkGenerationTask;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Times vanilla's serial generation tasks when farfield.server.worldgenBusy is set (see worldgen.WorldgenBusy). */
@Mixin(ChunkGenerationTask.class)
abstract class ChunkGenerationTaskTiming {
    @Inject(method = "runUntilWait", at = @At("HEAD"))
    private void farfield$enter(CallbackInfoReturnable<CompletableFuture<?>> info) { if (WorldgenBusy.ENABLED) WorldgenBusy.enter(); }

    @Inject(method = "runUntilWait", at = @At("RETURN"))
    private void farfield$exit(CallbackInfoReturnable<CompletableFuture<?>> info) { if (WorldgenBusy.ENABLED) WorldgenBusy.exit(); }
}
