package dev.farfield.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import dev.farfield.client.render.VulkanPassHooks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = FrontendRenderPass.class, remap = false)
public abstract class FrontendRenderPassMixin {
    @Inject(method = "close", at = @At("TAIL"))
    private void farfield$afterRenderingEnds(CallbackInfo ci) {
        VulkanPassHooks.closed((RenderPass) (Object) this);
    }
}
