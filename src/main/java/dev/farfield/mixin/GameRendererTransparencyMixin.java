package dev.farfield.mixin;

import dev.farfield.client.FarFieldClient;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Select the game's shared OIT pipeline for intersecting distant translucent surfaces. */
@Mixin(GameRenderer.class)
public abstract class GameRendererTransparencyMixin {
    @Inject(method="useImprovedTransparency",at=@At("RETURN"),cancellable=true)
    private void farfield$preferOit(CallbackInfoReturnable<Boolean> result) {
        if(result.getReturnValue())return;
        var renderer=(GameRenderer)(Object)this;
        if(FarFieldClient.qualityTransparencyRequested()
                && !renderer.gameRenderState().levelRenderState.renderWireframeTerrain)
            result.setReturnValue(true);
    }
}
