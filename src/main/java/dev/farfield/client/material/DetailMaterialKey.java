package dev.farfield.client.material;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Static atlas-independent identity. Per-position color/light belongs to QuadMesh. */
public final class DetailMaterialKey {
    private static final String PREFIX = "farfield-detail:v3|";
    /** Encoded state and sprite names repeat for nearly every quad of a bake; bounded, shared by bake workers. */
    private static final java.util.concurrent.ConcurrentHashMap<String, String> TEXT = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Object, String> SPRITE_NAMES = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<Identity, String> KEYS = new java.util.concurrent.ConcurrentHashMap<>();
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
        // Same checks as Descriptor, without copying the UVs.
        if (state.isEmpty() || sprite.isEmpty() || layer < 0 || layer > 2 || uv.length != 8)
            throw new IllegalArgumentException("Invalid detail material");
        for (float value : uv) if (!Float.isFinite(value) || Math.abs(value) > 32)
            throw new IllegalArgumentException("Invalid local detail UV");
        var id = new Identity(state, sprite, layer, uv);
        String cached = KEYS.get(id);
        if (cached != null) return cached;
        var result = new StringBuilder(160).append(PREFIX).append(cachedText(state)).append('|').append(cachedText(sprite)).append('|').append(layer);
        for (int bits : id.uv) result.append('|').append(Integer.toHexString(bits));
        cached = result.toString();
        if (KEYS.size() > 262_144) KEYS.clear();
        String raced = KEYS.putIfAbsent(id, cached);
        return raced != null ? raced : cached;
    }
    /** Encoding inputs with canonical float bits (negative zero as zero); equal identities encode to equal keys. */
    private static final class Identity {
        private final String state, sprite; private final int layer, hash; private final int[] uv = new int[8];
        Identity(String state, String sprite, int layer, float[] values) {
            this.state = state; this.sprite = sprite; this.layer = layer;
            int h = state.hashCode() * 31 + sprite.hashCode(); h = h * 31 + layer;
            for (int i = 0; i < 8; i++) { uv[i] = Float.floatToIntBits(values[i] == 0 ? 0 : values[i]); h = h * 31 + uv[i]; }
            hash = h;
        }
        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            return other instanceof Identity o && hash == o.hash && layer == o.layer && java.util.Arrays.equals(uv, o.uv)
                    && state.equals(o.state) && sprite.equals(o.sprite);
        }
    }
    /** {@code name.toString()} for a sprite name, cached by name identity. */
    public static String spriteName(Object name) {
        String cached = SPRITE_NAMES.get(name);
        if (cached != null) return cached;
        if (SPRITE_NAMES.size() > 65_536) SPRITE_NAMES.clear();
        cached = name.toString(); SPRITE_NAMES.putIfAbsent(name, cached); return cached;
    }
    private static String cachedText(String value) {
        String cached = TEXT.get(value);
        if (cached != null) return cached;
        if (TEXT.size() > 65_536) TEXT.clear();
        cached = text(value); TEXT.putIfAbsent(value, cached); return cached;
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
