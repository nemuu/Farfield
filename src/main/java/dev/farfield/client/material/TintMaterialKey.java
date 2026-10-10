package dev.farfield.client.material;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;

/** World-dependent static model tints; atlas coordinates and runtime model IDs are never persisted. */
public final class TintMaterialKey {
    private static final String PREFIX = "farfield-tint:v1|";
    public static final int MAX_TINTS = 8;
    private static final int MAX_KEY_LENGTH = 4096;

    private TintMaterialKey() {}

    public record Descriptor(String sourceState, Map<Integer, Integer> colors) {
        public Descriptor {
            if (sourceState.isBlank() || sourceState.length() > 2048 || colors.isEmpty() || colors.size() > MAX_TINTS)
                throw new IllegalArgumentException("Invalid static model tints");
            for (int index : colors.keySet()) if (index < 0) throw new IllegalArgumentException("Negative tint index");
            colors = Map.copyOf(colors);
        }
    }

    public static boolean isTinted(String key) { return key.startsWith(PREFIX); }

    public static String encode(String state, Map<Integer, Integer> colors) {
        var descriptor = new Descriptor(state, colors);
        var result = new StringBuilder(PREFIX).append(Base64.getUrlEncoder().withoutPadding()
                .encodeToString(descriptor.sourceState().getBytes(StandardCharsets.UTF_8)));
        new TreeMap<>(descriptor.colors()).forEach((index, color) -> result.append('|').append(index)
                .append(':').append(Integer.toHexString(color)));
        if (result.length() > MAX_KEY_LENGTH) throw new IllegalArgumentException("Static model tint key exceeds limit");
        return result.toString();
    }

    public static Descriptor decode(String key) {
        if (!isTinted(key) || key.length() > MAX_KEY_LENGTH) throw new IllegalArgumentException("Invalid static model tint key");
        String[] fields = key.substring(PREFIX.length()).split("\\|", -1);
        if (fields.length < 2 || fields.length > MAX_TINTS + 1) throw new IllegalArgumentException("Invalid static model tint fields");
        String source = new String(Base64.getUrlDecoder().decode(fields[0]), StandardCharsets.UTF_8);
        var colors = new TreeMap<Integer, Integer>();
        for (int i = 1; i < fields.length; i++) {
            String[] pair = fields[i].split(":", -1);
            if (pair.length != 2 || pair[1].length() > 8) throw new IllegalArgumentException("Invalid static model tint pair");
            int index = Integer.parseInt(pair[0]);
            if (colors.putIfAbsent(index, Integer.parseUnsignedInt(pair[1], 16)) != null)
                throw new IllegalArgumentException("Duplicate static model tint index");
        }
        return new Descriptor(source, colors);
    }

    static int multiply(int color, int tint) {
        int result = 0;
        for (int shift = 0; shift < 32; shift += 8)
            result |= (((color >>> shift) & 255) * ((tint >>> shift) & 255) + 127) / 255 << shift;
        return result;
    }
}
