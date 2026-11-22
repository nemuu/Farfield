package dev.farfield.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import dev.farfield.client.render.LodRenderer;
import dev.farfield.client.render.VulkanPassHooks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = FrontendCommandEncoder.class, remap = false)
public abstract class FrontendCommandEncoderMixin {
    @Unique
    private long farfield$submitStartNs;

    @Inject(method = "createRenderPass(Lcom/mojang/renderpearl/api/commands/RenderPassDescriptor;)Lcom/mojang/renderpearl/api/commands/RenderPass;", at = @At("RETURN"))
    private void farfield$rememberAttachments(RenderPassDescriptor descriptor, CallbackInfoReturnable<RenderPass> cir) {
        VulkanPassHooks.created(cir.getReturnValue(), descriptor);
    }

    @Inject(method = "submit()V", at = @At("HEAD"))
    private void farfield$beginSubmit(CallbackInfo ci) {
        if (LodRenderer.gpuDiagnosticsEnabled()) {
            farfield$submitStartNs = System.nanoTime();
        }
    }

    @Inject(method = "submit()V", at = @At("RETURN"))
    private void farfield$endSubmit(CallbackInfo ci) {
        long start = farfield$submitStartNs;
        if (start != 0L) {
            farfield$submitStartNs = 0L;
            LodRenderer.recordEncoderSubmit(System.nanoTime() - start);
        }
    }
}
