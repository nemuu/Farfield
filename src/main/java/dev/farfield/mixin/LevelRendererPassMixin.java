package dev.farfield.mixin;

import com.mojang.renderpearl.api.commands.RenderPass;
import dev.farfield.client.render.VulkanPassHooks;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Preserve opaque-before-water ordering on both cached and freshly culled frames. */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererPassMixin {
    @Shadow private void executeClassicTransparency(ChunkSectionsToRender chunks,FeatureRenderDispatcher.PreparedFrame features,RenderPass pass){throw new AssertionError();}
    @Redirect(method="lambda$addMainPass$0",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/LevelRenderer;executeClassicTransparency(Lnet/minecraft/client/renderer/chunk/ChunkSectionsToRender;Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;Lcom/mojang/renderpearl/api/commands/RenderPass;)V"))
    private void farfield$completeOpaque(LevelRenderer owner,ChunkSectionsToRender chunks,FeatureRenderDispatcher.PreparedFrame features,RenderPass pass) {
        VulkanPassHooks.beforeClassic(pass,resumed->executeClassicTransparency(chunks,features,resumed));
    }
}
