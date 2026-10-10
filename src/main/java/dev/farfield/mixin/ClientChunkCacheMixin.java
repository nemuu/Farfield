package dev.farfield.mixin;

import dev.farfield.client.FarFieldClient;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.LightLayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientChunkCache.class)
abstract class ClientChunkCacheMixin {
    @Shadow @Final private ClientLevel level;

    @Inject(method = "onLightUpdate", at = @At("TAIL"))
    private void farfield$light(LightLayer layer, SectionPos pos, CallbackInfo ci) {
        FarFieldClient.sectionChanged(level, pos.x(), pos.y(), pos.z());
    }

    @Inject(method = "replaceBiomes", at = @At("TAIL"))
    private void farfield$biomes(int x, int z, FriendlyByteBuf buffer, CallbackInfo ci) {
        FarFieldClient.chunkRangeChanged(level, x - 1, z - 1, x + 1, z + 1);
    }
}
