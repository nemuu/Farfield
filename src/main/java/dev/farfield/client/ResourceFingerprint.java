package dev.farfield.client;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/** Content identity, independent of pack paths, timestamps and resource iteration order. */
final class ResourceFingerprint {
    @FunctionalInterface interface Source { InputStream open() throws IOException; }
    private ResourceFingerprint() {}

    static String compute(String schema, Map<String, Source> sources, long byteLimit) throws IOException {
        if (sources.size() > 131_072 || byteLimit < 0) throw new IOException("Resource fingerprint exceeds bounds");
        MessageDigest digest = sha256();
        field(digest, schema);
        byte[] buffer = new byte[32 * 1024];
        long total = 0;
        for (var entry : new TreeMap<>(sources).entrySet()) {
            field(digest, entry.getKey());
            MessageDigest contents = sha256();
            try (InputStream input = entry.getValue().open()) {
                int count;
                while ((count = input.read(buffer)) != -1) {
                    total = Math.addExact(total, count);
                    if (total > byteLimit) throw new IOException("Resource fingerprint input exceeds byte budget");
                    contents.update(buffer, 0, count);
                }
            }
            digest.update(contents.digest());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void field(MessageDigest digest, String value) {
        byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(encoded.length).array());
        digest.update(encoded);
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException error) { throw new AssertionError(error); }
    }
}
