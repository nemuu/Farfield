package dev.farfield.client.importer;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

/** Uses NBT/codec I/O only; deliberately does not load game worlds, registries, models, or run DFU. */
final class ChunkNbtDecoder {
    static final int MIN_DATA_VERSION = 2860;
    private static final int MAX_NBT_BYTES = 32 * 1024 * 1024;

    static RawChunkData decode(ReadOnlyRegionFile.ChunkPayload payload, int minY, int height,
                               boolean hasSky, int currentDataVersion) throws IOException {
        var compression = RegionFileVersion.fromId(payload.compression());
        if (compression == null || payload.compression() == 127) throw new IOException("Unsupported region compression " + payload.compression());
        CompoundTag nbt;
        try (InputStream compressed = new ByteArrayInputStream(payload.bytes());
             var input = new DataInputStream(new LimitedInput(compression.wrap(compressed)))) {
            nbt = NbtIo.read(input, NbtAccounter.create(MAX_NBT_BYTES));
        }
        int version = nbt.getIntOr("DataVersion", -1);
        if (version < MIN_DATA_VERSION || version > currentDataVersion) {
            throw new IOException("Unsupported DataVersion " + version + "; import supports modern 1.18+ schema through " + currentDataVersion + " without DFU");
        }
        String status = nbt.getStringOr("Status", "");
        if (!status.equals("full") && !status.equals("minecraft:full")) throw new IOException("Chunk is not fully generated: " + status);
        if (!nbt.getBooleanOr("isLightOn", false)) {
            throw new IOException("Source chunk lighting is not complete (isLightOn missing or false); open and save it in Minecraft first");
        }
        if (nbt.getIntOr("xPos", Integer.MIN_VALUE) != payload.chunkX()
                || nbt.getIntOr("zPos", Integer.MIN_VALUE) != payload.chunkZ()) throw new IOException("Chunk coordinates do not match region slot");
        if (nbt.getIntOr("yPos", Integer.MIN_VALUE) != Math.floorDiv(minY, 16)) {
            throw new IOException("Source minY does not match the destination dimension");
        }
        var sourceSections = nbt.getList("sections").orElseThrow(() -> new IOException("Missing modern sections list"));
        if (sourceSections.size() > height / 16 + 2) throw new IOException("Source section count exceeds destination height");
        Map<Integer, RawChunkData.Section> sections = new HashMap<>();
        for (int i = 0; i < sourceSections.size(); i++) {
            var section = sourceSections.getCompound(i).orElseThrow(() -> new IOException("Malformed section entry"));
            int y = section.getInt("Y").orElseThrow(() -> new IOException("Missing section Y"));
            if (y < Math.floorDiv(minY, 16) - 1 || y > Math.floorDiv(minY + height - 1, 16) + 1) {
                throw new IOException("Source section lies outside destination dimension");
            }
            String[] blockKeys = new String[0], biomeKeys = new String[0];
            long[] blockData = new long[0], biomeData = new long[0];
            if (section.contains("block_states")) {
                if (y * 16 < minY || y * 16 >= minY + height) throw new IOException("Block section exceeds destination height");
                var blocks = section.getCompound("block_states").orElseThrow(() -> new IOException("Malformed block_states"));
                var palette = blocks.getList("palette").orElseThrow(() -> new IOException("Missing block palette"));
                if (palette.size() < 1 || palette.size() > 4096) throw new IOException("Invalid block palette size");
                blockKeys = new String[palette.size()];
                for (int p = 0; p < blockKeys.length; p++) blockKeys[p] = stateKey(palette.getCompound(p).orElseThrow(() -> new IOException("Malformed block palette entry")));
                blockData = packedData(blocks);
                PackedPalette.validate(blockKeys.length, 4, 4096, blockData);
            }
            if (section.contains("biomes")) {
                var biomes = section.getCompound("biomes").orElseThrow(() -> new IOException("Malformed biomes"));
                var palette = biomes.getList("palette").orElseThrow(() -> new IOException("Missing biome palette"));
                if (palette.size() < 1 || palette.size() > 64) throw new IOException("Invalid biome palette size");
                biomeKeys = new String[palette.size()];
                for (int p = 0; p < biomeKeys.length; p++) biomeKeys[p] = palette.getString(p).orElseThrow(() -> new IOException("Malformed biome palette entry"));
                biomeData = packedData(biomes);
                PackedPalette.validate(biomeKeys.length, 1, 64, biomeData);
            }
            var decoded = new RawChunkData.Section(blockKeys, blockData, biomeKeys, biomeData,
                    light(section, "BlockLight"), light(section, "SkyLight"));
            if (sections.put(y, decoded) != null) throw new IOException("Duplicate source section Y");
        }
        return new RawChunkData(payload.chunkX(), payload.chunkZ(), minY, height, hasSky, sections);
    }

    private static String stateKey(CompoundTag state) throws IOException {
        String name = state.getString("Name").orElseThrow(() -> new IOException("Missing block name"));
        if (name.length() > 256 || name.isEmpty()) throw new IOException("Invalid block name length");
        var properties = state.getCompound("Properties").orElse(null);
        if (properties == null || properties.isEmpty()) return name;
        if (properties.size() > 64) throw new IOException("Too many block properties");
        Map<String, String> ordered = new TreeMap<>();
        for (String key : properties.keySet()) ordered.put(key, properties.getString(key).orElseThrow(() -> new IOException("Non-string block property")));
        StringBuilder key = new StringBuilder(name).append('[');
        for (var entry : ordered.entrySet()) {
            if (key.charAt(key.length() - 1) != '[') key.append(',');
            key.append(entry.getKey()).append('=').append(entry.getValue());
        }
        if (key.length() > 4096) throw new IOException("Block state key too long");
        return key.append(']').toString();
    }

    private static byte[] light(CompoundTag section, String key) throws IOException {
        byte[] data = section.getByteArray(key).orElse(null);
        if (section.contains(key) && data == null) throw new IOException("Malformed " + key + " tag type");
        if (data != null && data.length != 2048) throw new IOException("Malformed " + key + " nibble array");
        return data;
    }

    private static long[] packedData(CompoundTag container) throws IOException {
        if (!container.contains("data")) return new long[0];
        return container.getLongArray("data").orElseThrow(() -> new IOException("Malformed packed palette data tag type"));
    }

    private static final class LimitedInput extends FilterInputStream {
        private long remaining = MAX_NBT_BYTES;
        private LimitedInput(InputStream input) { super(input); }
        @Override public int read() throws IOException {
            if (remaining == 0) throw new IOException("Decompressed chunk exceeds size limit");
            int value = super.read(); if (value >= 0) remaining--; return value;
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (remaining == 0) throw new IOException("Decompressed chunk exceeds size limit");
            int read = in.read(bytes, offset, (int) Math.min(length, remaining));
            if (read > 0) remaining -= read;
            return read;
        }
    }
}
