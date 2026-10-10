package dev.farfield.client.facts;

import dev.farfield.lod.facts.WorldSectionFacts;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Pure source-to-facts conversion. No world, registry, model or client-thread access. */
public final class FactsAssembler {
    private FactsAssembler() {}

    public interface Source {
        String blockState(int x, int y, int z);
        String biome(int x, int y, int z);
        int light(int x, int y, int z, boolean sky);
    }

    public static WorldSectionFacts assemble(LodNodeKey key, int minY, int height, boolean hasSky, Source source) {
        int cells = WorldSectionFacts.SAMPLE_COUNT;
        int[] blocks = new int[cells], biomes = new int[cells];
        byte[] blockLight = new byte[cells], skyLight = new byte[cells];
        Arrays.fill(blocks, -1); Arrays.fill(biomes, -1);
        Arrays.fill(blockLight, (byte) -1); Arrays.fill(skyLight, (byte) -1);
        var blockPalette = new ArrayList<String>(); var biomePalette = new ArrayList<String>();
        var blockIds = new HashMap<String, Integer>(); var biomeIds = new HashMap<String, Integer>();
        // This order is part of the existing canonical facts hash, including unused placeholders.
        paletteId("minecraft:air", blockPalette, blockIds);
        paletteId("minecraft:plains", biomePalette, biomeIds);
        for (int y = -WorldSectionFacts.HALO; y < 16 + WorldSectionFacts.HALO; y++)
            for (int z = -WorldSectionFacts.HALO; z < 16 + WorldSectionFacts.HALO; z++)
                for (int x = -WorldSectionFacts.HALO; x < 16 + WorldSectionFacts.HALO; x++) {
                    int wx = Math.addExact(key.x() * 16, x), wy = Math.addExact(key.originBlockY(), y), wz = Math.addExact(key.z() * 16, z);
                    int index = WorldSectionFacts.index(x, y, z);
                    boolean outside = wy < minY || (long) wy >= (long) minY + height;
                    String block = outside ? "minecraft:air" : source.blockState(wx, wy, wz);
                    String biome = source.biome(wx, wy, wz);
                    if (block != null) {
                        blocks[index] = paletteId(block, blockPalette, blockIds);
                        blockLight[index] = (byte) (outside ? 0 : source.light(wx, wy, wz, false));
                        skyLight[index] = (byte) (outside ? hasSky && wy >= minY ? 15 : 0 : source.light(wx, wy, wz, true));
                    }
                    if (biome != null) biomes[index] = paletteId(biome, biomePalette, biomeIds);
                }
        return new WorldSectionFacts(key, minY, height, hasSky, blockPalette.toArray(String[]::new), blocks,
                biomePalette.toArray(String[]::new), biomes, blockLight, skyLight);
    }

    private static int paletteId(String value, ArrayList<String> palette, Map<String, Integer> ids) {
        return ids.computeIfAbsent(value, key -> { int id = palette.size(); palette.add(key); return id; });
    }
}
