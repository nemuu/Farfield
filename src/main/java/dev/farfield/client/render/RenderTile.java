package dev.farfield.client.render;

import dev.farfield.lod.QuadMesh;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Objects;

/** A mesh whose local origin is (chunkX * 16, minY, chunkZ * 16). */
public record RenderTile(LodNodeKey key, int minY, QuadMesh mesh) {
    public RenderTile {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(mesh, "mesh");
        if (key.level() > GpuHierarchy.ROOT_LEVEL) throw new IllegalArgumentException("Renderer supports hierarchy levels 0 through " + GpuHierarchy.ROOT_LEVEL);
    }

    public int chunkX() { return key.originChunkX(); }
    public int chunkZ() { return key.originChunkZ(); }
}
