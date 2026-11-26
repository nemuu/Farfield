package dev.farfield.server.mixin;

import dev.farfield.server.generation.TrackedChunkSave;
import java.util.concurrent.CompletableFuture;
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
    @Unique private static final ThreadLocal<Boolean> farfield$tracking = new ThreadLocal<>();
    @Unique private static final ThreadLocal<TrackedChunkSave.Snapshot> farfield$write = new ThreadLocal<>();
    @Unique private final java.util.Set<Long> farfield$directSnapshots = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Override
    public void farfield$markDirectSnapshot(long chunkPos) {
        if (farfield$directSnapshots.size() > 65536) farfield$directSnapshots.clear();
        farfield$directSnapshots.add(chunkPos);
    }

    @Override
    public void farfield$clearDirectSnapshot(long chunkPos) {
        farfield$directSnapshots.remove(chunkPos);
    }

    @Override
    public TrackedChunkSave.Snapshot farfield$saveSnapshot(LevelChunk chunk) {
        // Force one normal save even for a clean loaded chunk, so the cache has a precise write receipt.
        chunk.markUnsaved();
        boolean prevTracking = Boolean.TRUE.equals(farfield$tracking.get());
        TrackedChunkSave.Snapshot prevWrite = farfield$write.get();
        farfield$tracking.set(Boolean.TRUE);
        farfield$write.remove();
        try {
            TrackedChunkSave.Snapshot recorded;
            if (!save(chunk) || (recorded = farfield$write.get()) == null)
                return TrackedChunkSave.Snapshot.failed(new IllegalStateException("Vanilla did not submit the requested chunk save"));
            return recorded;
        } finally {
            if (prevTracking) farfield$tracking.set(Boolean.TRUE);
            else farfield$tracking.remove();
            if (prevWrite != null) farfield$write.set(prevWrite);
            else farfield$write.remove();
        }
    }

    @Redirect(method = "save", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/server/level/ChunkMap;write(Lnet/minecraft/world/level/ChunkPos;Ljava/util/function/Supplier;)Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<Void> farfield$observeWrite(ChunkMap storage, ChunkPos pos, Supplier<CompoundTag> supplier) {
        if (!Boolean.TRUE.equals(farfield$tracking.get())) {
            if (farfield$directSnapshots.remove(ChunkPos.pack(pos.x(), pos.z()))) {
                dev.farfield.server.FarFieldServer.trackedSave(level,pos.x(),pos.z());
                var write=storage.write(pos,supplier);
                write.thenRun(()->level.getServer().execute(()->dev.farfield.server.FarFieldServer.saved(level,pos.x(),pos.z())));
                return write;
            }
            // Also catches biome edits and mod changes which only mark the chunk unsaved.
            dev.farfield.server.FarFieldServer.changed(level,pos.x(),pos.z(),dev.farfield.server.FarFieldServer.SAVE);
            var write=storage.write(pos,supplier);
            write.thenRun(()->level.getServer().execute(()->dev.farfield.server.FarFieldServer.saved(level,pos.x(),pos.z())));
            return write;
        }
        dev.farfield.server.FarFieldServer.trackedSave(level,pos.x(),pos.z());
        var copy = new CompletableFuture<CompoundTag>();
        var write = storage.write(pos, () -> {
            // Shared, not copied: the writer and the pending-write reads only read it (a pending load copies it), and
            // the FarField decoder only reads it too. Copying cost 39 MB/s of allocation on the writer thread.
            try { CompoundTag tag = supplier.get(); copy.complete(tag); return tag; }
            catch (RuntimeException | Error failure) { copy.completeExceptionally(failure); throw failure; }
        });
        // A writer that dropped or finished the write without running the supplier never completes the copy on its own.
        write.whenComplete((ignored, error) -> {
            if (error != null) copy.completeExceptionally(error);
            else if (!copy.isDone()) copy.completeExceptionally(new IllegalStateException("Chunk write finished without encoding snapshot"));
        });
        farfield$write.set(new TrackedChunkSave.Snapshot(copy, write));
        return write;
    }
}
