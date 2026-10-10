package dev.farfield.mixin;

import dev.farfield.client.SodiumBridge;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Invalidate FarField masks after Sodium changes the built state it reports to us. */
@Mixin(value = RenderSection.class, remap = false)
abstract class SodiumRenderSectionMixin {
    @Inject(method = "setRenderState", at = @At("RETURN"))
    private void farfield$built(BuiltSectionInfo info, CallbackInfoReturnable<Integer> cir) {
        var section=(RenderSection)(Object)this;
        SodiumBridge.sectionReadinessChanged(section.getChunkX(),section.getChunkZ());
    }

    @Inject(method = "clearRenderState", at = @At("RETURN"))
    private void farfield$cleared(CallbackInfoReturnable<Integer> cir) {
        var section=(RenderSection)(Object)this;
        SodiumBridge.sectionReadinessChanged(section.getChunkX(),section.getChunkZ());
    }
}
