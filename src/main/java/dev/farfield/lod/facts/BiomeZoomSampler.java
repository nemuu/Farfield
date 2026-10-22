package dev.farfield.lod.facts;

/** Minecraft 26.3's seeded quart selection, operating only on copied coordinates and a seed. */
public class BiomeZoomSampler {
    private final int minX, minY, minZ, extent;
    private final double[] offsets;

    public BiomeZoomSampler(long seed, int minX, int minY, int minZ, int extent) {
        this.minX = minX; this.minY = minY; this.minZ = minZ; this.extent = extent;
        offsets = new double[Math.multiplyExact(Math.multiplyExact(extent * extent, extent), 3)];
        for (int y = 0; y < extent; y++) for (int z = 0; z < extent; z++) for (int x = 0; x < extent; x++) {
            long random = seed;
            random = next(random, x + minX); random = next(random, y + minY); random = next(random, z + minZ);
            random = next(random, x + minX); random = next(random, y + minY); random = next(random, z + minZ);
            int index = (x + z * extent + y * extent * extent) * 3;
            offsets[index] = fiddle(random);
            offsets[index + 1] = fiddle(random = next(random, seed));
            offsets[index + 2] = fiddle(next(random, seed));
        }
    }

    public int index(int x, int y, int z) {
        int ax = x - 2, ay = y - 2, az = z - 2;
        int px = ax >> 2, py = ay >> 2, pz = az >> 2;
        double fx = (ax & 3) / 4.0, fy = (ay & 3) / 4.0, fz = (az & 3) / 4.0;
        double minimum = Double.POSITIVE_INFINITY;
        int selected = -1;
        for (int corner = 0; corner < 8; corner++) {
            int dx = corner >> 2 & 1, dy = corner >> 1 & 1, dz = corner & 1;
            int nx = px + dx - minX, ny = py + dy - minY, nz = pz + dz - minZ;
            if (nx < 0 || nx >= extent || ny < 0 || ny >= extent || nz < 0 || nz >= extent)
                throw new IllegalArgumentException("Biome zoom escaped captured quart bounds");
            int index = nx + nz * extent + ny * extent * extent, offset = index * 3;
            double xx = fx - dx + offsets[offset], yy = fy - dy + offsets[offset + 1], zz = fz - dz + offsets[offset + 2];
            // Keep vanilla's sum order and strict comparison, including ties.
            double distance = zz * zz + yy * yy + xx * xx;
            if (minimum > distance) { minimum = distance; selected = index; }
        }
        return selected;
    }

    /** Offset-table index of the (0,0,0) corner for this sample, or -1 when any of its 8 corners is out of bounds. */
    public int baseIndex(int x, int y, int z) {
        int nx = ((x - 2) >> 2) - minX, ny = ((y - 2) >> 2) - minY, nz = ((z - 2) >> 2) - minZ;
        if (nx < 0 || nx + 1 >= extent || ny < 0 || ny + 1 >= extent || nz < 0 || nz + 1 >= extent) return -1;
        return nx + nz * extent + ny * extent * extent;
    }
    /** Whether all 8 corners from {@code base} hold equal values: then every corner {@link #index} can pick is equivalent. */
    public boolean cornersEqual(int base, Object[] values) {
        Object first = values[base];
        for (int corner = 1; corner < 8; corner++) {
            int index = base + (corner >> 2 & 1) + (corner & 1) * extent + (corner >> 1 & 1) * extent * extent;
            if (!java.util.Objects.equals(first, values[index])) return false;
        }
        return true;
    }
    public int cells() { return extent * extent * extent; }

    private static long next(long value, long salt) { return value * (value * 6364136223846793005L + 1442695040888963407L) + salt; }
    private static double fiddle(long value) { return (Math.floorMod(value >> 24, 1024) / 1024.0 - 0.5) * 0.9; }
}
