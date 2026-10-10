package dev.farfield.client.importer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.regex.Pattern;

/** Anvil sector reader. Never creates, repairs, pads, locks, or writes a source file. */
public final class ReadOnlyRegionFile implements AutoCloseable {
    public static final int MAX_COMPRESSED_BYTES = 16 * 1024 * 1024;
    private static final Pattern NAME = Pattern.compile("r\\.(-?[0-9]+)\\.(-?[0-9]+)\\.mca");
    private final Path path;
    private final FileChannel file;
    private final int regionX, regionZ;
    private final int[] offsets = new int[1024];
    @FunctionalInterface interface ExternalReader { byte[] read(int chunkX,int chunkZ)throws IOException; }
    private final ExternalReader externalReader;

    public record ChunkPayload(int chunkX, int chunkZ, int compression, byte[] bytes) {}

    public ReadOnlyRegionFile(Path path) throws IOException {
        this(path,null);
    }

    ReadOnlyRegionFile(Path path,ExternalReader externalReader) throws IOException {
        this.path = path.toRealPath();
        this.externalReader=externalReader;
        var match = NAME.matcher(path.getFileName().toString());
        if (!match.matches()) throw new IOException("Invalid region filename: " + path.getFileName());
        try {
            regionX = Integer.parseInt(match.group(1)); regionZ = Integer.parseInt(match.group(2));
            Math.addExact(Math.multiplyExact(regionX, 32), 31);
            Math.addExact(Math.multiplyExact(regionZ, 32), 31);
            Math.addExact(Math.multiplyExact(regionX, 512), 511);
            Math.addExact(Math.multiplyExact(regionZ, 512), 511);
        } catch (IllegalArgumentException | ArithmeticException ex) { throw new IOException("Region coordinates overflow", ex); }
        file = FileChannel.open(this.path, StandardOpenOption.READ);
        try {
            if (file.size() < 8192) throw new IOException("Truncated region header");
            ByteBuffer header = ByteBuffer.allocate(4096);
            readFully(file, header, 0);
            header.flip();
            for (int slot = 0; slot < 1024; slot++) offsets[slot] = header.getInt();
        } catch (IOException failure) { file.close(); throw failure; }
    }

    public boolean present(int slot) { checkSlot(slot); return offsets[slot] != 0; }

    public ChunkPayload read(int slot) throws IOException {
        checkSlot(slot);
        int offset = offsets[slot];
        if (offset == 0) return null;
        int sector = offset >>> 8, count = offset & 255;
        if (sector < 2 || count == 0 || (long) sector * 4096 + 5 > file.size()) throw new IOException("Invalid chunk sector header");
        ByteBuffer prefix = ByteBuffer.allocate(5);
        readFully(file, prefix, (long) sector * 4096);
        prefix.flip();
        int length = prefix.getInt(), type = Byte.toUnsignedInt(prefix.get());
        if (length < 1 || length > MAX_COMPRESSED_BYTES + 1) throw new IOException("Invalid compressed chunk length");
        int x = regionX * 32 + (slot & 31), z = regionZ * 32 + (slot >>> 5);
        byte[] payload;
        if ((type & 128) != 0) {
            if (length != 1) throw new IOException("External chunk also declares inline data");
            if(externalReader!=null){
                payload=externalReader.read(x,z);
                if(payload.length<1||payload.length>MAX_COMPRESSED_BYTES)throw new IOException("External chunk exceeds size limit");
            }else{
            Path external = path.getParent().resolve("c." + x + "." + z + ".mcc");
            if (!Files.isRegularFile(external, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing external chunk stream");
            long size = Files.size(external);
            if (size < 1 || size > MAX_COMPRESSED_BYTES) throw new IOException("External chunk exceeds size limit");
            payload = new byte[(int) size];
            try (var input = FileChannel.open(external, StandardOpenOption.READ)) { readFully(input, ByteBuffer.wrap(payload), 0); }
            }
        } else {
            if ((long) length + 4 > (long) count * 4096 || (long) sector * 4096 + 4 + length > file.size()) {
                throw new IOException("Chunk stream exceeds its allocated sectors");
            }
            payload = new byte[length - 1];
            readFully(file, ByteBuffer.wrap(payload), (long) sector * 4096 + 5);
        }
        // A running integrated server may save concurrently. Reject a moved chunk instead of importing mixed data.
        ByteBuffer current = ByteBuffer.allocate(4);
        readFully(file, current, (long) slot * 4);
        current.flip();
        if (current.getInt() != offset) throw new IOException("Source chunk changed while it was being read; retry later");
        return new ChunkPayload(x, z, type & 127, payload);
    }

    private static void readFully(FileChannel channel, ByteBuffer buffer, long offset) throws IOException {
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, offset);
            if (read <= 0) throw new IOException("Truncated chunk stream");
            offset += read;
        }
    }

    private static void checkSlot(int slot) { if (slot < 0 || slot >= 1024) throw new IndexOutOfBoundsException(slot); }
    @Override public void close() throws IOException { file.close(); }
}
