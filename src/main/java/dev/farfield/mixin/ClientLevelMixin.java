package dev.farfield.mixin;

import dev.farfield.client.FarFieldClient;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
abstract class ClientLevelMixin {
    @Inject(method = "sendBlockUpdated", at = @At("TAIL"))
    private void farfield$updated(BlockPos pos, BlockState old, BlockState state, int flags, CallbackInfo ci) {
        if (old != state) FarFieldClient.blockChanged((ClientLevel) (Object) this, pos);
    }
    @Inject(method = "setBlocksDirty", at = @At("TAIL"))
    private void farfield$dirty(BlockPos pos, BlockState old, BlockState state, CallbackInfo ci) {
        if (old != state) FarFieldClient.blockChanged((ClientLevel) (Object) this, pos);
    }
    @Inject(method = "setSectionDirtyWithNeighbors", at = @At("TAIL"))
    private void farfield$section(int x, int y, int z, CallbackInfo ci) {
        if (dev.farfield.lod.ids.IdSource.DIRECT_L0) FarFieldClient.sectionChanged((ClientLevel) (Object) this, x, y, z);
        else FarFieldClient.sectionRangeChanged((ClientLevel) (Object) this, x - 1, y - 1, z - 1, x + 1, y + 1, z + 1);
    }
    @Inject(method = "setSectionRangeDirty", at = @At("TAIL"))
    private void farfield$range(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, CallbackInfo ci) {
        FarFieldClient.sectionRangeChanged((ClientLevel) (Object) this, minX, minY, minZ, maxX, maxY, maxZ);
    }
}
