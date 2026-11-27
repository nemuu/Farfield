package dev.farfield.mixin;

import dev.farfield.client.SodiumBridge;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Clears cached Sodium built-section readiness only when Sodium actually tears down its renderer state. */
@Mixin(value = SodiumWorldRenderer.class, remap = false)
abstract class SodiumWorldRendererMixin {
    @Inject(method = "deleteRendererState", at = @At("RETURN"))
    private void farfield$onDeleteRendererState(CallbackInfo ci) {
        SodiumBridge.onSodiumRendererCleared();
    }
}
