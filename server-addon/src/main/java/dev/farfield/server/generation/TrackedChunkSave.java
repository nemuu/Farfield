package dev.farfield.server.generation;

import java.util.concurrent.CompletableFuture;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.chunk.LevelChunk;

/** Implemented on ChunkMap. Result completes after the vanilla region writer succeeds. */
public interface TrackedChunkSave {
    CompletableFuture<CompoundTag> farfield$saveSnapshot(LevelChunk chunk);
}
