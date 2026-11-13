package dev.farfield.lod.facts;

/** Minecraft 26.3's seeded quart selection, operating only on copied coordinates and a seed. */
public class BiomeZoomSampler {
    private final int minX, minY, minZ, extent;
    private final long seed;
    /** Per quart, three offsets, computed on first use: a bake window reads well under half of the quarts. */
    private final double[] offsets;
    /** 1 once a quart's offsets are written; release/acquire publishes them to other threads sharing this sampler. */
    private final byte[] ready;
    private static final java.lang.invoke.VarHandle READY=java.lang.invoke.MethodHandles.arrayElementVarHandle(byte[].class);

    public BiomeZoomSampler(long seed, int minX, int minY, int minZ, int extent) {
        this.minX = minX; this.minY = minY; this.minZ = minZ; this.extent = extent; this.seed = seed;
        int quarts = Math.multiplyExact(extent * extent, extent);
        offsets = new double[Math.multiplyExact(quarts, 3)];
        ready = new byte[quarts];
    }
    /** offsets[] position of a quart's three offsets, computing them first if needed (a racing thread writes the same values). */
    private int offset(int index) {
        if ((byte) READY.getAcquire(ready, index) == 0) {
            int x = index % extent, z = index / extent % extent, y = index / (extent * extent);
            long random = seed;
            random = next(random, x + minX); random = next(random, y + minY); random = next(random, z + minZ);
            random = next(random, x + minX); random = next(random, y + minY); random = next(random, z + minZ);
            int at = index * 3;
            offsets[at] = fiddle(random);
            offsets[at + 1] = fiddle(random = next(random, seed));
            offsets[at + 2] = fiddle(next(random, seed));
            READY.setRelease(ready, index, (byte) 1);
        }
        return index * 3;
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
            int index = nx + nz * extent + ny * extent * extent, offset = offset(index);
            double xx = fx - dx + offsets[offset], yy = fy - dy + offsets[offset + 1], zz = fz - dz + offsets[offset + 2];
            // Keep vanilla's sum order and strict comparison, including ties.
            double distance = zz * zz + yy * yy + xx * xx;
            if (minimum > distance) { minimum = distance; selected = index; }
        }
        return selected;
    }

    /**
     * For an in-bounds {@code base} (see {@link #baseIndex}): each corner's squared x, y and z terms of {@link #index}
     * for the four positions a sample can take along each axis, laid out [(corner * 3 + axis) * 4 + position] with axis
     * 0 = x, 1 = y, 2 = z. Every term is computed exactly as index() computes it.
     */
    public double[] cornerSquares(int base) {
        var squares = new double[96];
        for (int corner = 0; corner < 8; corner++) {
            int dx = corner >> 2 & 1, dy = corner >> 1 & 1, dz = corner & 1;
            int offset = offset(base + dx + dz * extent + dy * extent * extent);
            for (int f = 0; f < 4; f++) {
                double position = f / 4.0;
                double xx = position - dx + offsets[offset], yy = position - dy + offsets[offset + 1], zz = position - dz + offsets[offset + 2];
                squares[corner * 12 + f] = xx * xx; squares[corner * 12 + 4 + f] = yy * yy; squares[corner * 12 + 8 + f] = zz * zz;
            }
        }
        return squares;
    }
    /** {@link #index} of sample (x, y, z) whose base is {@code base}, from {@link #cornerSquares}: the same sums, order and ties. */
    public int index(int base, double[] squares, int x, int y, int z) {
        int fx = (x - 2) & 3, fy = (y - 2) & 3, fz = (z - 2) & 3;
        double minimum = Double.POSITIVE_INFINITY;
        int selected = -1;
        for (int corner = 0; corner < 8; corner++) {
            double distance = squares[corner * 12 + 8 + fz] + squares[corner * 12 + 4 + fy] + squares[corner * 12 + fx];
            if (minimum > distance) { minimum = distance; selected = corner; }
        }
        return base + (selected >> 2 & 1) + (selected & 1) * extent + (selected >> 1 & 1) * extent * extent;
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
