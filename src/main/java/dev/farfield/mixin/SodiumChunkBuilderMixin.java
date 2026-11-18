package dev.farfield.mixin;

import dev.farfield.client.SodiumBorrowBridge;
import net.caffeinemc.mods.sodium.client.render.chunk.compile.executor.ChunkBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Publishes Sodium's active builder thread count to {@link SodiumBorrowBridge} across reloads. */
@Mixin(value = ChunkBuilder.class, remap = false)
abstract class SodiumChunkBuilderMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void farfield$onInit(CallbackInfo ci) {
        SodiumBorrowBridge.registerBuilder(this, ((ChunkBuilder) (Object) this).getTotalThreadCount());
    }

    @Inject(method = "shutdown", at = @At("RETURN"))
    private void farfield$onShutdown(CallbackInfo ci) {
        SodiumBorrowBridge.unregisterBuilder(this);
    }
}
