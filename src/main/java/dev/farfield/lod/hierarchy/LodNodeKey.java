package dev.farfield.lod.hierarchy;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** XYZ octree coordinates. Every node contains a 16-cubed voxel brick at its own resolution. */
public record LodNodeKey(int level, int x, int y, int z) {
    public static final int MAX_LEVEL = 20;
    public LodNodeKey {
        if (level < 0 || level > MAX_LEVEL) throw new IllegalArgumentException("Invalid LOD level: " + level);
        long span = 1L << level;
        for (int coordinate : new int[]{x, y, z}) {
            long origin = coordinate * span * 16;
            if (origin < Integer.MIN_VALUE || origin + span * 16 > (long) Integer.MAX_VALUE + 1)
                throw new IllegalArgumentException("Brick bounds exceed block coordinates");
        }
    }
    public static LodNodeKey fromSection(int level, int sectionX, int sectionY, int sectionZ) {
        if (level < 0 || level > MAX_LEVEL) throw new IllegalArgumentException("Invalid LOD level");
        int span = 1 << level;
        return new LodNodeKey(level, Math.floorDiv(sectionX, span), Math.floorDiv(sectionY, span), Math.floorDiv(sectionZ, span));
    }
    /**
     * Mix each coordinate before combining it. The record's default polynomial
     * gives nearby grid nodes correlated hashes (and identical hashes for e.g.
     * y + 1, z - 31). Immutable sets use linear probing, so a live resident
     * snapshot can otherwise spend hundreds of milliseconds probing clusters.
     * Storage keys still encode the four coordinates directly.
     */
    @Override public int hashCode() {
        return hashOf(level, x, y, z);
    }
    public static int hashPacked(long packed) {
        return hashOf(unpackLevel(packed), unpackX(packed), unpackY(packed), unpackZ(packed));
    }
    private static int hashOf(int level, int x, int y, int z) {
        int hash = mixCoordinate(0, level);
        hash = mixCoordinate(hash, x);
        hash = mixCoordinate(hash, y);
        hash = mixCoordinate(hash, z);
        hash ^= 16;
        hash ^= hash >>> 16;
        hash *= 0x85ebca6b;
        hash ^= hash >>> 13;
        hash *= 0xc2b2ae35;
        return hash ^ (hash >>> 16);
    }
    /** Plain field compare: the record default dispatches through method handles in hot hash probes. */
    @Override public boolean equals(Object other) {
        return this == other || other instanceof LodNodeKey key && level == key.level && x == key.x && y == key.y && z == key.z;
    }
    private static int mixCoordinate(int hash, int coordinate) {
        int mixed = Integer.rotateLeft(coordinate * 0xcc9e2d51, 15) * 0x1b873593;
        return Integer.rotateLeft(hash ^ mixed, 13) * 5 + 0xe6546b64;
    }
    /** {@link #packed()} for keys outside the packed ranges. Its level bits (31) exceed {@link #MAX_LEVEL}. */
    public static final long UNPACKED = -1L;
    /**
     * Exact 64-bit identity: level 5 bits, y 9, x 25 and z 25 (two's complement). Covers |y| &lt; 256 sections
     * and |x|, |z| &lt; 2^24 nodes, beyond any vanilla world border; other keys return {@link #UNPACKED}.
     */
    public long packed() {
        return pack(level, x, y, z);
    }
    public static long pack(int level, int x, int y, int z) {
        if (y < -256 || y > 255 || x < -(1 << 24) || x >= 1 << 24 || z < -(1 << 24) || z >= 1 << 24) return UNPACKED;
        return (long) level << 59 | (long) (y & 0x1ff) << 50 | (long) (x & 0x1ffffff) << 25 | (z & 0x1ffffffL);
    }
    public static int unpackLevel(long packed) { return (int) (packed >>> 59); }
    public static int unpackY(long packed) { return (int) (packed << 5 >> 55); }
    public static int unpackX(long packed) { return (int) (packed << 14 >> 39); }
    public static int unpackZ(long packed) { return (int) (packed << 39 >> 39); }
    public static LodNodeKey unpack(long packed) {
        return new LodNodeKey(unpackLevel(packed), unpackX(packed), unpackY(packed), unpackZ(packed));
    }
    public static long parentPacked(long packed) {
        if (packed == UNPACKED) return UNPACKED;
        int level = unpackLevel(packed);
        if (level >= MAX_LEVEL) throw new IllegalStateException("Maximum level has no parent");
        int px = unpackX(packed) >> 1;
        int py = unpackY(packed) >> 1;
        int pz = unpackZ(packed) >> 1;
        return (long) (level + 1) << 59 | (long) (py & 0x1ff) << 50 | (long) (px & 0x1ffffff) << 25 | (pz & 0x1ffffffL);
    }
    public static long childPacked(long packed, int octant) {
        if (packed == UNPACKED) return UNPACKED;
        int level = unpackLevel(packed);
        if (level <= 0) throw new IllegalStateException("Leaf has no children");
        int x = unpackX(packed), y = unpackY(packed), z = unpackZ(packed);
        return pack(level - 1, (x << 1) + (octant & 1), (y << 1) + (octant >>> 2), (z << 1) + ((octant >>> 1) & 1));
    }
    public static int childOctantPacked(long packed) {
        return (int) (((packed >>> 25) & 1L) | ((packed & 1L) << 1) | (((packed >>> 50) & 1L) << 2));
    }
    public LodNodeKey parent() {
        if (level == MAX_LEVEL) throw new IllegalStateException("Maximum level has no parent");
        return new LodNodeKey(level + 1, Math.floorDiv(x, 2), Math.floorDiv(y, 2), Math.floorDiv(z, 2));
    }
    /** x is bit zero, z bit one, y bit two. Empty children still occupy their octant. */
    public List<LodNodeKey> children() {
        if (level == 0) throw new IllegalStateException("Leaf has no children");
        var result = new ArrayList<LodNodeKey>(8);
        for (int i = 0; i < 8; i++) result.add(new LodNodeKey(level - 1,
                x * 2 + (i & 1), y * 2 + (i >>> 2), z * 2 + ((i >>> 1) & 1)));
        return List.copyOf(result);
    }
    public int spanChunks() { return 1 << level; }
    public int spanSections() { return 1 << level; }
    public int spanBlocks() { return 16 << level; }
    public long volumeSections() { return (long) spanSections() * spanSections() * spanSections(); }
    public int originChunkX() { return x * spanSections(); }
    public int originSectionY() { return y * spanSections(); }
    public int originChunkZ() { return z * spanSections(); }
    public int originBlockY() { return originSectionY() * 16; }
    public boolean contains(int sectionX, int sectionY, int sectionZ) {
        return Math.floorDiv(sectionX, spanSections()) == x && Math.floorDiv(sectionY, spanSections()) == y
                && Math.floorDiv(sectionZ, spanSections()) == z;
    }
    /** Horizontal footprint only, for column diagnostics. */
    public boolean contains(int chunkX, int chunkZ) {
        return Math.floorDiv(chunkX, spanSections()) == x && Math.floorDiv(chunkZ, spanSections()) == z;
    }
    public boolean contains(LodNodeKey other) {
        Objects.requireNonNull(other);
        return level >= other.level && contains(other.originChunkX(), other.originSectionY(), other.originChunkZ());
    }
    public boolean intersects(LodNodeKey other) { return contains(other) || other.contains(this); }
    public boolean intersects(int minX, int minZ, int maxX, int maxZ) {
        return minX < maxX && minZ < maxZ && originChunkX() < maxX && (long) originChunkX() + spanSections() > minX
                && originChunkZ() < maxZ && (long) originChunkZ() + spanSections() > minZ;
    }
    public double distanceSquaredTo(double bx, double bz) {
        return axisDistance(bx, originChunkX() * 16.0, spanBlocks()) + axisDistance(bz, originChunkZ() * 16.0, spanBlocks());
    }
    public double distanceSquaredTo(double bx, double by, double bz) {
        return distanceSquaredTo(level, x, y, z, bx, by, bz);
    }
    public static double distanceSquaredTo(int level, int x, int y, int z, double bx, double by, double bz) {
        if (!Double.isFinite(bx) || !Double.isFinite(by) || !Double.isFinite(bz))
            throw new IllegalArgumentException("Position must be finite");
        return distanceSquaredToFinite(level, x, y, z, bx, by, bz);
    }
    public static double distanceSquaredToFinite(int level, int x, int y, int z, double bx, double by, double bz) {
        double span = 16L << level;
        return axisDistanceFinite(bx, x * span, span)
                + axisDistanceFinite(bz, z * span, span)
                + axisDistanceFinite(by, y * span, span);
    }
    public static double distanceSquaredToPacked(long packed, double bx, double by, double bz) {
        return distanceSquaredTo(unpackLevel(packed), unpackX(packed), unpackY(packed), unpackZ(packed), bx, by, bz);
    }
    private static double axisDistance(double p, double min, double span) {
        if (!Double.isFinite(p)) throw new IllegalArgumentException("Position must be finite");
        return axisDistanceFinite(p, min, span);
    }
    private static double axisDistanceFinite(double p, double min, double span) {
        double distance = Math.max(Math.max(min - p, 0), p - min - span);
        return distance * distance;
    }
}
