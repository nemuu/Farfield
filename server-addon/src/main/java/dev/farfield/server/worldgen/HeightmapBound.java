package dev.farfield.server.worldgen;

/**
 * Implemented on vanilla Heightmap (mixin HeightmapMixin): an upper bound of getFirstAvailable over the chunk's columns.
 * It is computed from the data once, raised on every setHeight, and recomputed after setRawData; a lowered column
 * leaves it high, which keeps it an upper bound.
 */
public interface HeightmapBound {
    int farfield$maxFirstAvailable();
}
