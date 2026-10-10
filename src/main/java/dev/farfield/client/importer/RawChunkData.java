package dev.farfield.client.importer;

import java.util.Map;

/** Bounded decoded source data; contains no world, registry, renderer, or mutable game objects. */
final class RawChunkData {
    record Section(String[] blocks, long[] blockData, String[] biomes, long[] biomeData,
                   byte[] blockLight, byte[] skyLight) {}
    final int x, z, minY, height;
    final boolean hasSky;
    final Map<Integer, Section> sections;

    RawChunkData(int x, int z, int minY, int height, boolean hasSky, Map<Integer, Section> sections) {
        this.x = x; this.z = z; this.minY = minY; this.height = height; this.hasSky = hasSky;
        this.sections = Map.copyOf(sections);
    }

    String block(int x, int y, int z) {
        if (x < 0 || x > 15 || z < 0 || z > 15 || y < minY || y >= minY + height) return "minecraft:air";
        Section section = sections.get(Math.floorDiv(y, 16));
        if (section == null || section.blocks().length == 0) return "minecraft:air";
        int index = x + z * 16 + Math.floorMod(y, 16) * 256;
        return section.blocks()[PackedPalette.get(section.blocks().length, 4, section.blockData(), index)];
    }

    String biome(int x, int y, int z) {
        Section section = sections.get(Math.floorDiv(y, 16));
        if (section == null || section.biomes().length == 0) return "minecraft:plains";
        int index = (Math.floorMod(x, 16) >> 2) + (Math.floorMod(z, 16) >> 2) * 4 + (Math.floorMod(y, 16) >> 2) * 16;
        return section.biomes()[PackedPalette.get(section.biomes().length, 1, section.biomeData(), index)];
    }

    int light(int x, int y, int z, boolean sky) {
        if (sky && !hasSky) return 0;
        if (y < minY) return 0;
        if (y >= minY + height) return sky ? 15 : 0;
        x = Math.clamp(x, 0, 15); z = Math.clamp(z, 0, 15);
        int sectionY = Math.floorDiv(y, 16);
        Section section = sections.get(sectionY);
        byte[] data = section == null ? null : sky ? section.skyLight() : section.blockLight();
        if (data != null) return nibble(data, x + z * 16 + Math.floorMod(y, 16) * 256);
        if (!sky) return 0;
        // An absent sky layer inherits the bottom value of the first layer above it, or open sky.
        for (int above = sectionY + 1; above <= Math.floorDiv(minY + height - 1, 16) + 1; above++) {
            section = sections.get(above);
            if (section != null && section.skyLight() != null) return nibble(section.skyLight(), x + z * 16);
        }
        return 15;
    }

    private static int nibble(byte[] values, int index) { return (values[index >>> 1] >>> ((index & 1) * 4)) & 15; }
}
