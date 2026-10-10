package dev.farfield.client.facts;

import dev.farfield.lod.VoxelMemory;
import dev.farfield.lod.VoxelTile;
import dev.farfield.lod.facts.WorldSectionFacts;
import java.util.List;
import java.util.Objects;

/** A durable source snapshot and the current resource generation's disposable rendering. */
public record CapturedTerrain(List<WorldSectionFacts> facts, VoxelTile tile) {
    public CapturedTerrain {
        facts = List.copyOf(facts);
        Objects.requireNonNull(tile);
        if (facts.isEmpty()) throw new IllegalArgumentException("Captured terrain needs source facts");
    }

    public long estimatedBytes() {
        long bytes = 64L + facts.size() * 8L + VoxelMemory.estimatedBytes(tile);
        for (var fact : facts) bytes = Math.addExact(bytes, fact.estimatedBytes());
        return bytes;
    }
}
