package dev.farfield.server.mixin;

import dev.farfield.server.FarFieldServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LightLayer;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerChunkCache.class)
abstract class ServerChunkChangesMixin {
    @Shadow @Final private ServerLevel level;
    @Inject(method="blockChanged",at=@At("HEAD"))
    private void farfield$block(BlockPos pos,CallbackInfo ci){FarFieldServer.changed(level,pos.getX()>>4,pos.getZ()>>4,FarFieldServer.BLOCK);}
    @Inject(method="onLightUpdate",at=@At("HEAD"))
    private void farfield$light(LightLayer layer,SectionPos pos,CallbackInfo ci){FarFieldServer.changed(level,pos.x(),pos.z(),FarFieldServer.LIGHT);}
}
