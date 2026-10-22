package dev.farfield.lod;

import dev.farfield.diagnostics.PerformanceMetrics;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Versioned, bounded gzip storage. Call disk operations on a worker thread. */
public final class TileStorage {
    static final int MAGIC = 0x46464c44; // FFLD
    static final int VERSION = 11;
    private static final int BUFFER_BYTES = 32 * 1024;
    private static final Pattern TILE_NAME = Pattern.compile("(-?[0-9]+)_(-?[0-9]+)\\.fflod\\.gz");
    private final Path root;

    public TileStorage(Path root) { this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize(); }

    /** Returns x in the low 32 bits and z in the high 32 bits, matching ChunkPos.asLong. */
    public List<Long> listKeys() throws IOException {
        List<Long> keys = new ArrayList<>();
        try (var files = Files.newDirectoryStream(root, "*.fflod.gz")) {
            for (Path path : files) {
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                String name = path.getFileName().toString();
                Matcher matcher = TILE_NAME.matcher(name);
                if (!matcher.matches()) continue;
                try {
                    int x = Integer.parseInt(matcher.group(1)), z = Integer.parseInt(matcher.group(2));
                    if (file(x, z).getFileName().toString().equals(name)) keys.add((x & 0xffffffffL) | ((long) z << 32));
                } catch (NumberFormatException invalidName) {
                    // A foreign or overflowing filename is not one of our cache entries.
                }
            }
        } catch (NoSuchFileException missing) { return List.of(); }
        keys.sort(Long::compare); return List.copyOf(keys);
    }

    public Optional<VoxelTile> load(int chunkX, int chunkZ) throws IOException {
        long start = PerformanceMetrics.start();
        try { return loadMeasured(chunkX, chunkZ); }
        finally { PerformanceMetrics.end(PerformanceMetrics.Stage.DISK_LOAD, start); }
    }
    private Optional<VoxelTile> loadMeasured(int chunkX, int chunkZ) throws IOException {
        Path file = file(chunkX, chunkZ);
        java.io.InputStream source;
        try { source = Files.newInputStream(file); }
        catch (NoSuchFileException missing) { return Optional.empty(); }
        try (source; var in = new DataInputStream(new BufferedInputStream(
                new GZIPInputStream(new BufferedInputStream(source, BUFFER_BYTES), BUFFER_BYTES), BUFFER_BYTES))) {
            return Optional.of(TilePayloadCodec.read(in, chunkX, chunkZ, file.toString()));
        }
    }

    /** Current payload codec shared by standalone fixtures and indexed region records. */
    public static VoxelTile decode(byte[] compressed, int chunkX, int chunkZ) throws IOException {
        Objects.requireNonNull(compressed, "compressed");
        try (var in = new DataInputStream(new BufferedInputStream(
                new GZIPInputStream(new ByteArrayInputStream(compressed), BUFFER_BYTES), BUFFER_BYTES))) {
            return TilePayloadCodec.read(in, chunkX, chunkZ, "region record");
        }
    }

    public void save(VoxelTile tile) throws IOException {
        long start = PerformanceMetrics.start();
        try { saveMeasured(tile); }
        finally { PerformanceMetrics.end(PerformanceMetrics.Stage.DISK_SAVE, start); }
    }
    private void saveMeasured(VoxelTile tile) throws IOException {
        Objects.requireNonNull(tile, "tile");
        Files.createDirectories(root);
        Path destination = file(tile.chunkX(), tile.chunkZ());
        Path temporary = Files.createTempFile(root, destination.getFileName() + ".", ".tmp");
        try {
            // Buffer ABOVE deflate: per-voxel writes reach the compressor in chunks,
            // rather than invoking it once for every int/byte in the payload.
            try (var out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(temporary), BUFFER_BYTES), BUFFER_BYTES), BUFFER_BYTES))) {
                TilePayloadCodec.write(out, tile);
            }
            try { Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }

    public static byte[] encode(VoxelTile tile) throws IOException {
        Objects.requireNonNull(tile, "tile");
        var bytes = new ByteArrayOutputStream(1024);
        try (var out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(bytes, BUFFER_BYTES), BUFFER_BYTES))) {
            TilePayloadCodec.write(out, tile);
        }
        return bytes.toByteArray();
    }
    /** RocksDB values contain one Zstd frame around the compact payload; no nested gzip container. */
    public static byte[] encodeZstd(VoxelTile tile) throws IOException {
        Objects.requireNonNull(tile, "tile");
        // A reusable plain buffer and one single-shot frame: the stream encoder allocated its window buffers per record.
        var plain = ENCODE_BUFFER.get(); plain.reset();
        var out = new DataOutputStream(plain); TilePayloadCodec.write(out, tile); out.flush();
        byte[] frame = new byte[Math.toIntExact(com.github.luben.zstd.Zstd.compressBound(plain.size()))];
        long size = com.github.luben.zstd.Zstd.compressByteArray(frame, 0, frame.length, plain.array(), 0, plain.size(), 1);
        if (plain.array().length > 1 << 20) ENCODE_BUFFER.remove();
        if (com.github.luben.zstd.Zstd.isError(size)) throw new IOException("Zstd compression failed: " + com.github.luben.zstd.Zstd.getErrorName(size));
        return java.util.Arrays.copyOf(frame, (int) size);
    }
    private static final ThreadLocal<PlainBuffer> ENCODE_BUFFER = ThreadLocal.withInitial(() -> new PlainBuffer(64 * 1024));
    private static final class PlainBuffer extends ByteArrayOutputStream {
        PlainBuffer(int size) { super(size); }
        byte[] array() { return buf; }
    }
    public static VoxelTile decodeZstd(byte[] compressed, int chunkX, int chunkZ) throws IOException {
        Objects.requireNonNull(compressed, "compressed");
        try (var in = new DataInputStream(new BufferedInputStream(
                new com.github.luben.zstd.ZstdInputStream(new ByteArrayInputStream(compressed)), BUFFER_BYTES))) {
            return TilePayloadCodec.read(in, chunkX, chunkZ, "database record");
        }
    }
    private Path file(int chunkX, int chunkZ) { return root.resolve(chunkX + "_" + chunkZ + ".fflod.gz"); }
}
