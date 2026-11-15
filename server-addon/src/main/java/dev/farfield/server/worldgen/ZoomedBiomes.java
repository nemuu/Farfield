package dev.farfield.server.worldgen;

/**
 * Block biome lookups (vanilla BiomeManager.getBiome) for one chunk's surface pass. Vanilla picks, by fiddled distance,
 * one of the eight noise cells around a position and returns that cell's biome. When all eight cells hold the same
 * biome that biome is the answer whatever the distances, so it is returned at once; every other position, and every
 * position outside the chunk's cells, runs the exact lookup. Underground surface rules ask for a biome at every stone
 * block (minecraft:sulfur_caves), which made zoom lookups 4% of world generation.
 */
final class ZoomedBiomes<T> {
    @FunctionalInterface interface NoiseSource<T> { T get(int quartX, int quartY, int quartZ); }
    @FunctionalInterface interface Exact<T> { T get(int blockX, int blockY, int blockZ); }

    private final NoiseSource<T> source;
    private final Exact<T> exact;
    /** Noise cells span quart x/z [origin, origin + 5] around the chunk and quart y [qy0, qy0 + ny). */
    private final int qx0, qz0, qy0, ny;
    private Object[] cells;
    private boolean[] uniform;
    long fast, slow;

    ZoomedBiomes(NoiseSource<T> source, Exact<T> exact, int chunkX, int chunkZ, int minY, int maxY) {
        this.source = source; this.exact = exact;
        qx0 = chunkX * 4 - 1; qz0 = chunkZ * 4 - 1;
        qy0 = (minY - 2) >> 2; ny = ((maxY - 2) >> 2) + 2 - qy0;
    }

    @SuppressWarnings("unchecked")
    T get(int x, int y, int z) {
        int ix = ((x - 2) >> 2) - qx0, iy = ((y - 2) >> 2) - qy0, iz = ((z - 2) >> 2) - qz0;
        if (ix >= 0 && ix < 5 && iz >= 0 && iz < 5 && iy >= 0 && iy < ny - 1) {
            if (cells == null) fill();
            if (uniform[(iy * 5 + iz) * 5 + ix]) { fast++; return (T) cells[cell(ix, iy, iz)]; }
        }
        slow++;
        return exact.get(x, y, z);
    }

    private int cell(int ix, int iy, int iz) { return (iy * 6 + iz) * 6 + ix; }

    private void fill() {
        var values = new Object[6 * 6 * ny];
        for (int iy = 0; iy < ny; iy++) for (int iz = 0; iz < 6; iz++) for (int ix = 0; ix < 6; ix++)
            values[cell(ix, iy, iz)] = source.get(qx0 + ix, qy0 + iy, qz0 + iz);
        var flags = new boolean[5 * 5 * (ny - 1)];
        for (int iy = 0; iy < ny - 1; iy++) for (int iz = 0; iz < 5; iz++) for (int ix = 0; ix < 5; ix++) {
            Object first = values[cell(ix, iy, iz)]; boolean same = true;
            for (int corner = 1; corner < 8 && same; corner++)
                same = values[cell(ix + (corner >> 2 & 1), iy + (corner >> 1 & 1), iz + (corner & 1))] == first;
            flags[(iy * 5 + iz) * 5 + ix] = same;
        }
        cells = values; uniform = flags;
    }
}
