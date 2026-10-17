package dev.farfield.server.mixin;

import dev.farfield.server.generation.TrackedChunkSave;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Use the normal serializer, mod save events, POI path and region writer, including their failures. */
@Mixin(ChunkMap.class)
abstract class ChunkMapSaveMixin implements TrackedChunkSave {
    @Shadow @org.spongepowered.asm.mixin.Final private net.minecraft.server.level.ServerLevel level;
    @Shadow private boolean save(ChunkAccess chunk) { throw new AssertionError(); }
    @Unique private boolean farfield$tracking;
    @Unique private CompletableFuture<CompoundTag> farfield$write;

    @Override
    public CompletableFuture<CompoundTag> farfield$saveSnapshot(LevelChunk chunk) {
        // Force one normal save even for a clean loaded chunk, so the cache has a precise write receipt.
        chunk.markUnsaved();
        farfield$tracking = true; farfield$write = null;
        try {
            if (!save(chunk) || farfield$write == null)
                return CompletableFuture.failedFuture(new IllegalStateException("Vanilla did not submit the requested chunk save"));
            return farfield$write;
        } finally { farfield$tracking = false; farfield$write = null; }
    }

    @Redirect(method = "save", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/server/level/ChunkMap;write(Lnet/minecraft/world/level/ChunkPos;Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Void> farfield$observeWrite(ChunkMap storage, ChunkPos pos, Supplier<CompoundTag> supplier) {
        if (!farfield$tracking) {
            // Also catches biome edits and mod changes which only mark the chunk unsaved.
            dev.farfield.server.FarFieldServer.changed(level,pos.x(),pos.z());
            var write=storage.write(pos,supplier);
            write.thenRun(()->level.getServer().execute(()->dev.farfield.server.FarFieldServer.saved(level,pos.x(),pos.z())));
            return write;
        }
        dev.farfield.server.FarFieldServer.trackedSave(level,pos.x(),pos.z());
        var copy = new AtomicReference<CompoundTag>();
        var write = storage.write(pos, () -> {
            CompoundTag tag = supplier.get(); copy.set(tag.copy()); return tag;
        });
        farfield$write = write.thenApply(ignored -> copy.get());
        return write;
    }
}
