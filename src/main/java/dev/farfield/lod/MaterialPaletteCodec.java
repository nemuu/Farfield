package dev.farfield.lod;

import dev.farfield.client.material.DetailMaterialKey;
import dev.farfield.client.material.TintMaterialKey;
import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.TreeMap;
import java.util.function.IntFunction;

/** Brick-local string sharing and lossless binary forms of generated material descriptors. */
final class MaterialPaletteCodec {
    private static final int RAW = 0, DETAIL = 1, TINT = 2;
    private static final int MAX_STRINGS = VoxelTile.MAX_MATERIALS * 6;
    private static final int MAX_DICTIONARY_BYTES = VoxelTile.MAX_PALETTE_BYTES * 3;
    private MaterialPaletteCodec() {}

    static final class Writer {
        private final LinkedHashMap<String, Integer> strings = new LinkedHashMap<>();
        private final HashMap<String, Entry> entries = new HashMap<>();

        void addPalette(int count, IntFunction<String> keys) {
            for (int index = 0; index < count; index++) {
                String key = keys.apply(index);
                if (entries.containsKey(key)) continue;
                Entry entry = entry(key); entries.put(key, entry);
                if (entry.detail != null) { intern(entry.detail.sourceState()); intern(entry.detail.sprite()); }
                else if (entry.tint != null) intern(entry.tint.sourceState());
                else intern(key);
            }
        }
        private void intern(String value) { strings.computeIfAbsent(value, ignored -> strings.size()); }
        void writeDictionary(DataOutput out) throws IOException {
            if (strings.size() > MAX_STRINGS) throw new IOException("Too many material dictionary strings");
            IntVectorCodec.writeVarInt(out, strings.size());
            long total = 0;
            for (String value : strings.keySet()) {
                byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
                total += bytes.length;
                if (bytes.length > VoxelTile.MAX_MATERIAL_KEY_BYTES || total > MAX_DICTIONARY_BYTES)
                    throw new IOException("Material dictionary exceeds byte limit");
                IntVectorCodec.writeVarInt(out, bytes.length); out.write(bytes);
            }
        }
        void writePalette(DataOutput out, int count, IntFunction<String> keys) throws IOException {
            IntVectorCodec.writeVarInt(out, count);
            for (int index = 0; index < count; index++) {
                String key = keys.apply(index); Entry entry = entries.get(key);
                if (entry == null) throw new IOException("Material missing from brick dictionary");
                if (entry.detail != null) {
                    out.writeByte(DETAIL); var detail = entry.detail;
                    reference(out, detail.sourceState()); reference(out, detail.sprite()); out.writeByte(detail.layer());
                    for (float uv : detail.uv()) out.writeFloat(uv);
                } else if (entry.tint != null) {
                    out.writeByte(TINT); reference(out, entry.tint.sourceState());
                    out.writeByte(entry.tint.colors().size());
                    for (var color : new TreeMap<>(entry.tint.colors()).entrySet()) {
                        IntVectorCodec.writeVarInt(out, color.getKey()); out.writeInt(color.getValue());
                    }
                } else { out.writeByte(RAW); reference(out, key); }
            }
        }
        private void reference(DataOutput out, String value) throws IOException {
            IntVectorCodec.writeVarInt(out, strings.get(value));
        }
    }

    static final class Reader {
        private final String[] strings;
        Reader(DataInput in) throws IOException {
            int count = IntVectorCodec.readVarInt(in);
            if (count < 1 || count > MAX_STRINGS) throw new IOException("Invalid material dictionary size");
            strings = new String[count];
            var unique = new HashSet<String>();
            var decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            long total = 0;
            for (int index = 0; index < count; index++) {
                int length = IntVectorCodec.readVarInt(in); total += length;
                if (length > VoxelTile.MAX_MATERIAL_KEY_BYTES || total > MAX_DICTIONARY_BYTES)
                    throw new IOException("Material dictionary exceeds byte limit");
                byte[] bytes = new byte[length]; in.readFully(bytes);
                strings[index] = decoder.decode(ByteBuffer.wrap(bytes)).toString();
                if (!unique.add(strings[index])) throw new IOException("Duplicate material dictionary string");
            }
        }
        String[] readPalette(DataInput in) throws IOException {
            int count = IntVectorCodec.readVarInt(in);
            if (count < 1 || count > VoxelTile.MAX_MATERIALS) throw new IOException("Invalid material palette count");
            String[] result = new String[count];
            long total = 0;
            try {
                for (int index = 0; index < count; index++) {
                    result[index] = readEntry(in);
                    int length = result[index].getBytes(StandardCharsets.UTF_8).length; total += length;
                    if (length > VoxelTile.MAX_MATERIAL_KEY_BYTES || total > VoxelTile.MAX_PALETTE_BYTES)
                        throw new IOException("Reconstructed material palette exceeds byte limit");
                }
                return VoxelTile.checkedMaterialKeys(result);
            } catch (IllegalArgumentException error) { throw new IOException("Invalid binary material descriptor", error); }
        }
        private String readEntry(DataInput in) throws IOException {
            return switch (in.readUnsignedByte()) {
                case RAW -> reference(in);
                case DETAIL -> {
                    String source = reference(in), sprite = reference(in); int layer = in.readUnsignedByte();
                    float[] uv = new float[8];
                    for (int corner = 0; corner < 8; corner++) uv[corner] = in.readFloat();
                    yield DetailMaterialKey.encode(source, sprite, layer, uv);
                }
                case TINT -> {
                    String source = reference(in); int count = in.readUnsignedByte();
                    if (count < 1 || count > TintMaterialKey.MAX_TINTS) throw new IOException("Invalid tint descriptor count");
                    var colors = new TreeMap<Integer, Integer>();
                    int previous = -1;
                    for (int tint = 0; tint < count; tint++) {
                        int index = IntVectorCodec.readVarInt(in);
                        if (index <= previous) throw new IOException("Tint indices must be sorted and unique");
                        colors.put(index, in.readInt()); previous = index;
                    }
                    yield TintMaterialKey.encode(source, colors);
                }
                default -> throw new IOException("Unknown material descriptor kind");
            };
        }
        private String reference(DataInput in) throws IOException {
            int reference = IntVectorCodec.readVarInt(in);
            if (reference >= strings.length) throw new IOException("Material string reference outside dictionary");
            return strings[reference];
        }
    }

    private record Entry(DetailMaterialKey.Descriptor detail, TintMaterialKey.Descriptor tint) {}
    private static Entry entry(String key) {
        // Only canonical runtime descriptors use typed encoding. Unknown or noncanonical
        // strings remain byte-for-byte keys, preserving mesh hashes and mod fallback behavior.
        try {
            if (DetailMaterialKey.isDetail(key)) {
                var detail = DetailMaterialKey.decode(key);
                if (key.equals(DetailMaterialKey.encode(detail.sourceState(), detail.sprite(), detail.layer(), detail.uv())))
                    return new Entry(detail, null);
            } else if (TintMaterialKey.isTinted(key)) {
                var tint = TintMaterialKey.decode(key);
                if (key.equals(TintMaterialKey.encode(tint.sourceState(), tint.colors()))) return new Entry(null, tint);
            }
        } catch (IllegalArgumentException ignored) { /* Preserve unknown descriptors as opaque keys. */ }
        return new Entry(null, null);
    }
}
