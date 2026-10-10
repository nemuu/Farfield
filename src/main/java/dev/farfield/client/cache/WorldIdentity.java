package dev.farfield.client.cache;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;

/** Client-visible world identity. The biome zoom seed is a fingerprint, not the world seed. */
public record WorldIdentity(String source, String dimension, long biomeZoomSeed, int minY, int height) {
    public WorldIdentity {
        Objects.requireNonNull(source); Objects.requireNonNull(dimension);
        if (source.isBlank() || dimension.isBlank() || height <= 0 || minY % 16 != 0 || height % 16 != 0)
            throw new IllegalArgumentException("Invalid world identity");
        Math.addExact(minY,height);
    }

    public static String localSource(Path world) { return "local:" + world.toAbsolutePath().normalize(); }
    public static String serverSource(String address) {
        String normalized = Objects.requireNonNull(address).trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) throw new IllegalArgumentException("Empty server address");
        return "server:" + normalized;
    }

    public String cacheKey() {
        try {
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(bytes)) {
                out.writeInt(2);
                writeString(out, source); writeString(out, dimension);
                out.writeLong(biomeZoomSeed); out.writeInt(minY); out.writeInt(height);
            }
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));
        } catch (IOException | NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8); out.writeInt(bytes.length); out.write(bytes);
    }
}
