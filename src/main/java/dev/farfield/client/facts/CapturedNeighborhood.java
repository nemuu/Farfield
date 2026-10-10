package dev.farfield.client.facts;

import dev.farfield.lod.facts.WorldSectionFacts;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Objects;

/** Owned immutable input for a background facts assembler. It retains no Minecraft objects. */
public final class CapturedNeighborhood {
    static final int NOISE_EXTENT = WorldSectionFacts.EXTENT / 4 + 2;
    private final LodNodeKey key;
    private final int minY, height;
    private final boolean hasSky;
    private final long biomeSeed;
    private final BlockSection[] blocks;
    private final LightSection[] blockLight, skyLight;
    private final String[] noiseBiomes;
    private final long estimatedBytes;

    CapturedNeighborhood(LodNodeKey key, int minY, int height, boolean hasSky, long biomeSeed,
                         BlockSection[] blocks, LightSection[] blockLight, LightSection[] skyLight, String[] noiseBiomes) {
        if (key.level() != 0 || blocks.length != 27 || blockLight.length != 27 || skyLight.length != 27
                || noiseBiomes.length != NOISE_EXTENT * NOISE_EXTENT * NOISE_EXTENT)
            throw new IllegalArgumentException("Invalid captured neighborhood layout");
        this.key = key; this.minY = minY; this.height = height; this.hasSky = hasSky; this.biomeSeed = biomeSeed;
        this.blocks = blocks.clone(); this.blockLight = blockLight.clone(); this.skyLight = skyLight.clone();
        this.noiseBiomes = noiseBiomes.clone();
        long bytes = 256 + 27L * 24 + noiseBiomes.length * 8L;
        var counted = new IdentityHashMap<Object, Boolean>();
        for (var section : blocks) if (section != null && counted.put(section, true) == null) bytes += section.estimatedBytes();
        for (var layers : new LightSection[][]{blockLight, skyLight}) for (var layer : layers)
            if (layer != null && counted.put(layer, true) == null) bytes += layer.estimatedBytes();
        for (var biome : noiseBiomes) if (biome != null && counted.put(biome, true) == null) bytes += 64L + biome.length() * 2L;
        estimatedBytes = bytes;
    }

    public LodNodeKey key() { return key; }
    /** Conservatively counts section data once per snapshot even when a batch shares it. */
    public long estimatedBytes() { return estimatedBytes; }

    public WorldSectionFacts assemble() {
        int originX = key.x() * 16, originY = key.originBlockY(), originZ = key.z() * 16;
        int quartMinX = (originX - WorldSectionFacts.HALO - 2) >> 2;
        int quartMinY = (originY - WorldSectionFacts.HALO - 2) >> 2;
        int quartMinZ = (originZ - WorldSectionFacts.HALO - 2) >> 2;
        var zoom = new BiomeZoomSampler(biomeSeed, quartMinX, quartMinY, quartMinZ, NOISE_EXTENT);
        return FactsAssembler.assemble(key, minY, height, hasSky, new FactsAssembler.Source() {
            private int section(int x, int y, int z) {
                return ((x - originX + 16) >> 4) + ((z - originZ + 16) >> 4) * 3 + ((y - originY + 16) >> 4) * 9;
            }
            @Override public String blockState(int x, int y, int z) {
                var source = blocks[section(x, y, z)];
                return source == null ? null : source.state(x & 15, y & 15, z & 15);
            }
            @Override public String biome(int x, int y, int z) { return noiseBiomes[zoom.index(x, y, z)]; }
            @Override public int light(int x, int y, int z, boolean sky) {
                var source = (sky ? skyLight : blockLight)[section(x, y, z)];
                return source == null ? -1 : source.value(x & 15, y & 15, z & 15);
            }
        });
    }

    /** Native padded-long packing; global IDs are resolved through a copied sparse string table. */
    static final class BlockSection {
        private final int bits;
        private final String[] palette;
        private final long[] storage;
        private final int[] globalIds;
        BlockSection(int bits, String[] palette, long[] storage, int[] globalIds) {
            if (bits < 0 || bits > 31 || palette.length < 1 || bits == 0 && palette.length != 1)
                throw new IllegalArgumentException("Invalid block snapshot palette");
            int expected = bits == 0 ? 0 : (4096 + 64 / bits - 1) / (64 / bits);
            if (storage.length != expected || globalIds != null && globalIds.length != palette.length)
                throw new IllegalArgumentException("Invalid block snapshot storage");
            for (String state : palette) Objects.requireNonNull(state);
            if (globalIds != null) for (int i = 1; i < globalIds.length; i++)
                if (globalIds[i - 1] >= globalIds[i]) throw new IllegalArgumentException("Unsorted global state IDs");
            this.bits = bits; this.palette = palette.clone(); this.storage = storage.clone();
            this.globalIds = globalIds == null ? null : globalIds.clone();
        }
        String state(int x, int y, int z) {
            int id = packedId(bits, storage, x + z * 16 + y * 256);
            if (globalIds != null) id = Arrays.binarySearch(globalIds, id);
            if (id < 0 || id >= palette.length) throw new IllegalArgumentException("Missing copied block palette entry");
            return palette[id];
        }
        long estimatedBytes() {
            long bytes = 96L + palette.length * 8L + storage.length * 8L + (globalIds == null ? 0 : globalIds.length * 4L);
            for (String name : palette) bytes += 64L + name.length() * 2L;
            return bytes;
        }
        static int packedId(int bits, long[] storage, int index) {
            if (bits == 0) return 0;
            int perLong = 64 / bits;
            return (int) (storage[index / perLong] >>> ((index % perLong) * bits) & ((1L << bits) - 1));
        }
    }

    /** A copied 3-D nibble layer, repeated X/Z plane, or a constant, never a live DataLayer. */
    static final class LightSection {
        private final byte[] values;
        private final int constant;
        private final boolean column;
        private LightSection(byte[] values, int constant, boolean column) {
            if (values == null ? constant < 0 || constant > 15 : values.length != (column ? 128 : 2048))
                throw new IllegalArgumentException("Invalid light snapshot");
            this.values = values == null ? null : values.clone(); this.constant = constant; this.column = column;
        }
        static LightSection constant(int value) { return new LightSection(null, value, false); }
        static LightSection layer(byte[] values) { return new LightSection(values, 0, false); }
        static LightSection column(byte[] values) { return new LightSection(values, 0, true); }
        int value(int x, int y, int z) {
            if (values == null) return constant;
            int index = x + z * 16 + (column ? 0 : y * 256);
            return values[index >> 1] >> ((index & 1) * 4) & 15;
        }
        long estimatedBytes() { return values == null ? 32 : 48 + values.length; }
    }
}
