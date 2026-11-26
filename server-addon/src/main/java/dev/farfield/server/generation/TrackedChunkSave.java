package dev.farfield.server.generation;

import java.util.concurrent.CompletableFuture;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.chunk.LevelChunk;

/** Implemented on ChunkMap. */
public interface TrackedChunkSave {
    /**
     * tag: exactly what the region writer accepted (shared: read it, never modify it); from then on its pending write answers reads of the chunk.
     * written: completes once the region writer has stored it. The writer runs writes only once no load is queued, so
     * while chunks generate the receipt can trail the copy by seconds.
     */
    record Snapshot(CompletableFuture<CompoundTag> tag, CompletableFuture<Void> written) {
        public static Snapshot failed(Throwable error) { return new Snapshot(CompletableFuture.failedFuture(error), CompletableFuture.failedFuture(error)); }
    }
    Snapshot farfield$saveSnapshot(LevelChunk chunk);
    default void farfield$markDirectSnapshot(long chunkPos) {}
    default void farfield$clearDirectSnapshot(long chunkPos) {}
}
