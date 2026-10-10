package dev.farfield.client.material;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Static atlas-independent identity. Per-position color/light belongs to QuadMesh. */
public final class DetailMaterialKey {
    private static final String PREFIX = "farfield-detail:v3|";
    private DetailMaterialKey() {}
    public record Descriptor(String sourceState, String sprite, int layer, float[] uv) {
        public Descriptor {
            if (sourceState.isEmpty() || sprite.isEmpty() || layer < 0 || layer > 2 || uv.length != 8)
                throw new IllegalArgumentException("Invalid detail material");
            uv = uv.clone();
            for (float value : uv) if (!Float.isFinite(value) || Math.abs(value) > 32)
                throw new IllegalArgumentException("Invalid local detail UV");
        }
        @Override public float[] uv() { return uv.clone(); }
    }
    public static boolean isDetail(String key) { return key.startsWith(PREFIX); }
    public static String encode(String state, String sprite, int layer, float[] uv) {
        Descriptor descriptor = new Descriptor(state, sprite, layer, uv);
        var result = new StringBuilder(PREFIX).append(text(state)).append('|').append(text(sprite)).append('|').append(layer);
        for (float value : descriptor.uv) result.append('|').append(Integer.toHexString(Float.floatToIntBits(value == 0 ? 0 : value)));
        return result.toString();
    }
    public static Descriptor decode(String key) {
        if (!isDetail(key)) throw new IllegalArgumentException("Not a detail material");
        String[] fields = key.substring(PREFIX.length()).split("\\|", -1);
        if (fields.length != 11) throw new IllegalArgumentException("Invalid detail material fields");
        float[] uv = new float[8];
        for (int i = 0; i < 8; i++) uv[i] = Float.intBitsToFloat(Integer.parseUnsignedInt(fields[i + 3], 16));
        return new Descriptor(untext(fields[0]), untext(fields[1]), Integer.parseInt(fields[2]), uv);
    }
    public static String sourceStateKey(String key) { return isDetail(key) ? decode(key).sourceState() : key; }
    private static String text(String value) { return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8)); }
    private static String untext(String value) { return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8); }
}
