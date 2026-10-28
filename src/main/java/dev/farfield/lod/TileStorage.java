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
        int bound = Math.toIntExact(com.github.luben.zstd.Zstd.compressBound(plain.size()));
        byte[] frame = FRAME_BUFFER.get();
        if (frame.length < bound) { frame = new byte[bound]; if (bound <= RETAINED_BUFFER_BYTES) FRAME_BUFFER.set(frame); }
        long size = com.github.luben.zstd.Zstd.compressByteArray(frame, 0, bound, plain.array(), 0, plain.size(), 1);
        // Coarse payloads often pass 1 MiB; dropping the buffer there made every such record regrow it from 64 KiB.
        if (plain.array().length > RETAINED_BUFFER_BYTES) ENCODE_BUFFER.remove();
        if (com.github.luben.zstd.Zstd.isError(size)) throw new IOException("Zstd compression failed: " + com.github.luben.zstd.Zstd.getErrorName(size));
        return java.util.Arrays.copyOf(frame, (int) size);
    }
    private static final int RETAINED_BUFFER_BYTES = 8 << 20, MAX_SINGLE_SHOT_BYTES = 256 << 20;
    private static final ThreadLocal<byte[]> FRAME_BUFFER = ThreadLocal.withInitial(() -> new byte[64 * 1024]);
    private static final ThreadLocal<byte[]> DECODE_BUFFER = ThreadLocal.withInitial(() -> new byte[64 * 1024]);
    private static final ThreadLocal<PlainBuffer> ENCODE_BUFFER = ThreadLocal.withInitial(() -> new PlainBuffer(64 * 1024));
    private static final class PlainBuffer extends ByteArrayOutputStream {
        PlainBuffer(int size) { super(size); }
        byte[] array() { return buf; }
    }
    public static VoxelTile decodeZstd(byte[] compressed, int chunkX, int chunkZ) throws IOException {
        Objects.requireNonNull(compressed, "compressed");
        return decodeZstd(compressed, 0, compressed.length, chunkX, chunkZ);
    }
    /**
     * Single-shot frames record their content size: decode into a reusable thread buffer instead of a stream
     * that allocated its own window and a 32 KiB copy buffer per record. Frames without a size still stream.
     */
    public static VoxelTile decodeZstd(byte[] record, int offset, int length, int chunkX, int chunkZ) throws IOException {
        Objects.requireNonNull(record, "record");
        Objects.checkFromIndexSize(offset, length, record.length);
        long content = com.github.luben.zstd.Zstd.getFrameContentSize(record, offset, length);
        if (content < 0 || content > MAX_SINGLE_SHOT_BYTES) {
            try (var in = new DataInputStream(new BufferedInputStream(new com.github.luben.zstd.ZstdInputStreamNoFinalizer(
                    new ByteArrayInputStream(record, offset, length), com.github.luben.zstd.RecyclingBufferPool.INSTANCE), BUFFER_BYTES))) {
                return TilePayloadCodec.read(in, chunkX, chunkZ, "database record");
            }
        }
        byte[] plain = DECODE_BUFFER.get();
        if (plain.length < content) { plain = new byte[(int) content]; if (content <= RETAINED_BUFFER_BYTES) DECODE_BUFFER.set(plain); }
        long size = com.github.luben.zstd.Zstd.decompressByteArray(plain, 0, (int) content, record, offset, length);
        if (com.github.luben.zstd.Zstd.isError(size)) throw new IOException("Zstd decompression failed: " + com.github.luben.zstd.Zstd.getErrorName(size));
        if (size != content) throw new IOException("Zstd frame size mismatch");
        // The codec copies every value out; the reused buffer never escapes the returned tile.
        try (var in = new DataInputStream(new ByteArrayInputStream(plain, 0, (int) size))) {
            return TilePayloadCodec.read(in, chunkX, chunkZ, "database record");
        }
    }
    private Path file(int chunkX, int chunkZ) { return root.resolve(chunkX + "_" + chunkZ + ".fflod.gz"); }
}
