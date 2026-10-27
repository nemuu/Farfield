package dev.farfield.client.render;

import dev.farfield.lod.VoxelMemory;

/** Logical CPU ownership; shared palettes and ancestor paths are conservatively charged per owner. */
public final class CpuResidentCost {
    private CpuResidentCost() {}
    // Maps, scheduling entries and the two resident ancestry indexes. These are
    // estimates, not a measurement of the entire Java heap or renderer metadata.
    private static final long NODE_STATE_BYTES=1024, ANCESTOR_STATE_BYTES=256;
    /** A GPU-only key still owns CPU demand/planning state after its source cache entry is removed. */
    public static final long GPU_ONLY_STATE_BYTES=512;
    public static long metadataBytes(RenderTile tile) {
        return NODE_STATE_BYTES+ANCESTOR_STATE_BYTES*(GpuHierarchy.ROOT_LEVEL-tile.key().level()+1L);
    }
    public static long estimatedBytes(RenderTile tile) {
        return metadataBytes(tile)+VoxelMemory.estimatedBytes(tile.mesh())
                +(tile.artifact()==null?0:tile.artifact().estimatedBytes());
    }
    /** Reserve the surviving GPU-only CPU state even before the upload receipt arrives. */
    public static long retainedAfterEviction(RenderTile tile) {
        // GPU-resident empty certificates also retain demand state after CPU eviction.
        return GPU_ONLY_STATE_BYTES;
    }
}
