package dev.farfield.client.cache;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.Objects;
import java.util.UUID;
import java.util.zip.CRC32C;
import static java.nio.file.StandardOpenOption.*;

/** Atomic persistent namespace pointer. Old jobs keep their old paths; reset never deletes data. */
public final class NamespaceGenerations {
    public static final String IDENTITY_NAMESPACE = "worlds-v3";
    private static final int MAGIC = 0x4646474e, VERSION = 1, BYTES = 28;
    // Java rejects overlapping locks within one JVM; serialize the short metadata operation first.
    private static final Object JVM_LOCK = new Object();
    private final Path identityDirectory;

    public NamespaceGenerations(Path cacheRoot, WorldIdentity identity) {
        identityDirectory = Objects.requireNonNull(cacheRoot).toAbsolutePath().normalize()
                .resolve(IDENTITY_NAMESPACE).resolve(Objects.requireNonNull(identity).cacheKey());
    }

    public Path resolve(String resources) throws IOException {
        validateResources(resources);
        UUID generation;
        try { generation = read(); }
        catch (NoSuchFileException missing) { generation = establish(false); }
        return path(generation, resources);
    }

    /** Repairing corrupt or missing metadata also chooses a fresh UUID, never an old generation. */
    public Path reset(String resources) throws IOException {
        validateResources(resources);
        return path(establish(true), resources);
    }

    private UUID establish(boolean reset) throws IOException {
        synchronized (JVM_LOCK) {
            Files.createDirectories(identityDirectory);
            var channel = FileChannel.open(identityDirectory.resolve("generation.lock"), CREATE, WRITE);
            java.nio.channels.FileLock lock = null;
            boolean published = false;
            try {
                lock = channel.lock();
                if (!reset) {
                    try { return read(); }
                    catch (NoSuchFileException missing) { /* first access, or missing pointer: fresh identity */ }
                }
                UUID next = UUID.randomUUID();
                publish(next);
                published = true;
                return next;
            } finally {
                IOException closeFailure = null;
                try { if (lock != null) lock.release(); } catch (IOException error) { closeFailure = error; }
                try { channel.close(); } catch (IOException error) { if (closeFailure == null) closeFailure = error; }
                // Once the atomic pointer move succeeds, report success even if lock cleanup fails.
                // Reporting reset failure after commit could leave the caller rendering the old generation.
                if (!published && closeFailure != null) throw closeFailure;
            }
        }
    }

    private Path path(UUID generation, String resources) {
        return identityDirectory.resolve("generation-" + generation).resolve("resources-" + resources);
    }

    private Path metadata() { return identityDirectory.resolve("generation.bin"); }

    private UUID read() throws IOException {
        Path path = metadata();
        if (Files.size(path) != BYTES) throw new IOException("Invalid FarField cache generation metadata: " + path);
        byte[] bytes = Files.readAllBytes(path);
        if (bytes.length != BYTES) throw new IOException("Truncated FarField cache generation metadata: " + path);
        var data = ByteBuffer.wrap(bytes);
        if (data.getInt() != MAGIC || data.getInt() != VERSION)
            throw new IOException("Unsupported FarField cache generation metadata: " + path);
        UUID generation = new UUID(data.getLong(), data.getLong());
        if (data.getInt() != checksum(bytes)) throw new IOException("FarField cache generation checksum mismatch: " + path);
        return generation;
    }

    private void publish(UUID generation) throws IOException {
        var data = ByteBuffer.allocate(BYTES);
        data.putInt(MAGIC).putInt(VERSION).putLong(generation.getMostSignificantBits()).putLong(generation.getLeastSignificantBits());
        data.putInt(checksum(data.array()));
        Path temporary = Files.createTempFile(identityDirectory,"generation-",".tmp");
        boolean published = false;
        try {
            try (var file = FileChannel.open(temporary,WRITE)) {
                data.flip();
                while (data.hasRemaining()) if (file.write(data) <= 0) throw new IOException("Generation write made no progress");
                file.force(true);
            }
            // Unsupported atomic replacement is a failure; never degrade to a torn pointer update.
            Files.move(temporary,metadata(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            published = true;
        } finally { if (!published) Files.deleteIfExists(temporary); }
    }

    private static int checksum(byte[] data) { var crc = new CRC32C(); crc.update(data,0,BYTES-4); return (int) crc.getValue(); }
    private static void validateResources(String resources) {
        if (resources == null || !resources.matches("[A-Za-z0-9_-]{1,160}"))
            throw new IllegalArgumentException("Invalid resource cache signature");
    }
}
