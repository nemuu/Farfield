package dev.farfield.mixin;

import dev.farfield.client.SodiumBridge;
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSection;
import net.caffeinemc.mods.sodium.client.render.chunk.data.BuiltSectionInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Invalidate FarField masks after Sodium changes the built state it reports to us. Readiness is
 * {@link RenderSection#isBuilt()}; a rebuild of an already built section (neighbour load, lighting)
 * leaves it unchanged and is not reported unless farfield.readinessTransitionsOnly=false.
 */
@Mixin(value = RenderSection.class, remap = false)
abstract class SodiumRenderSectionMixin {
    @Unique private boolean farfield$wasBuilt;

    @Inject(method = "setRenderState", at = @At("HEAD"))
    private void farfield$beforeBuilt(BuiltSectionInfo info, CallbackInfoReturnable<Integer> cir) {
        farfield$wasBuilt=((RenderSection)(Object)this).isBuilt();
    }

    @Inject(method = "setRenderState", at = @At("RETURN"))
    private void farfield$built(BuiltSectionInfo info, CallbackInfoReturnable<Integer> cir) {
        var section=(RenderSection)(Object)this;
        boolean built=section.isBuilt();
        SodiumBridge.sectionReadinessChanged(section.getChunkX(),section.getChunkY(),section.getChunkZ(),farfield$wasBuilt!=built,built);
    }

    @Inject(method = "clearRenderState", at = @At("HEAD"))
    private void farfield$beforeCleared(CallbackInfoReturnable<Integer> cir) {
        farfield$wasBuilt=((RenderSection)(Object)this).isBuilt();
    }

    @Inject(method = "clearRenderState", at = @At("RETURN"))
    private void farfield$cleared(CallbackInfoReturnable<Integer> cir) {
        var section=(RenderSection)(Object)this;
        boolean built=section.isBuilt();
        SodiumBridge.sectionReadinessChanged(section.getChunkX(),section.getChunkY(),section.getChunkZ(),farfield$wasBuilt!=built,built);
    }
}
