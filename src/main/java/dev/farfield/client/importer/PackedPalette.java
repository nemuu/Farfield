package dev.farfield.client.importer;

import java.io.IOException;

/** Modern (1.16+) non-straddling palette indices. No registry or game access. */
public final class PackedPalette {
    private PackedPalette() {}

    public static int bits(int paletteSize, int minimum) {
        if (paletteSize < 1) throw new IllegalArgumentException("Empty palette");
        return Math.max(minimum, 32 - Integer.numberOfLeadingZeros(paletteSize - 1));
    }

    public static void validate(int paletteSize, int minimum, int entries, long[] words) throws IOException {
        if (paletteSize < 1 || paletteSize > entries) throw new IOException("Invalid palette size: " + paletteSize);
        if (paletteSize == 1) {
            if (words.length != 0) throw new IOException("Singleton palette must omit packed data");
            return;
        }
        int perWord = 64 / bits(paletteSize, minimum);
        int expected = (entries + perWord - 1) / perWord;
        if (words.length != expected) throw new IOException("Malformed palette data length: " + words.length + ", expected " + expected);
        for (int index = 0; index < entries; index++) {
            if (get(paletteSize, minimum, words, index) >= paletteSize) throw new IOException("Palette index out of bounds");
        }
    }

    public static int get(int paletteSize, int minimum, long[] words, int index) {
        if (paletteSize == 1) return 0;
        int bits = bits(paletteSize, minimum), perWord = 64 / bits;
        return (int) ((words[index / perWord] >>> (index % perWord * bits)) & ((1L << bits) - 1));
    }
}
