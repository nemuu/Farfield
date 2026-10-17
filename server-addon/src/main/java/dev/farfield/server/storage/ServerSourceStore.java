package dev.farfield.server.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.HexFormat;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;

/** Bootstrap source cache. Saved NBT is private to G0, never accepted as a network payload. */
public final class ServerSourceStore {
    private final Path root;
    private final SourceIdentity identity;
    private final String run;

    public ServerSourceStore(Path worldRoot, SourceIdentity identity, String run) {
        this.root = worldRoot.resolve("farfield-server/snapshots"); this.identity = identity; this.run = run;
    }

    /** Call on the bounded I/O worker only, after a successful vanilla write receipt. */
    public Path write(String dimension, int x, int z, CompoundTag saved) throws IOException {
        var record = new CompoundTag();
        record.putInt("schema", 1);
        record.putString("server", identity.server().toString()); record.putString("world", identity.world().toString());
        record.putLong("epoch", identity.epoch()); record.putString("run", run);
        record.putString("dimension", dimension); record.putInt("x", x); record.putInt("z", z);
        record.put("chunk", saved);
        Path directory = root.resolve(dimensionKey(dimension)); Files.createDirectories(directory);
        Path destination = directory.resolve(x + "." + z + ".nbt");
        Path temporary = Files.createTempFile(directory, "snapshot-", ".tmp");
        try {
            NbtIo.writeCompressed(record, temporary);
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(temporary); }
        return destination;
    }
    private static String dimensionKey(String dimension) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(dimension.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
