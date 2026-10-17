package dev.farfield.server.storage;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;

/** Server identity belongs to the installation; world identity travels with its save. */
public record SourceIdentity(UUID server, UUID world, long epoch) {
    public SourceIdentity {
        Objects.requireNonNull(server); Objects.requireNonNull(world);
        if (epoch < 0) throw new IllegalArgumentException("Negative source epoch");
    }
    public static SourceIdentity open(Path serverConfig, Path worldRoot) throws IOException {
        UUID server = readOrCreate(serverConfig.resolve("farfield-server-id.properties"));
        UUID world = readOrCreate(worldRoot.resolve("farfield-server/source-id.properties"));
        return new SourceIdentity(server, world, 0);
    }
    /** Explicit administrator recovery after restoring both world and installation metadata. No terrain is deleted. */
    public static void resetWorld(Path worldRoot)throws IOException{
        Path file=worldRoot.resolve("farfield-server/source-id.properties");Files.createDirectories(file.getParent());
        Path tmp=Files.createTempFile(file.getParent(),"identity-",".tmp");
        try{
            Files.writeString(tmp,"uuid="+UUID.randomUUID()+"\n",StandardOpenOption.TRUNCATE_EXISTING);
            try(var channel=FileChannel.open(tmp,StandardOpenOption.WRITE)){channel.force(true);}
            Files.move(tmp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(tmp);}
    }
    private static UUID readOrCreate(Path file) throws IOException {
        if (Files.exists(file)) {
            var properties = new Properties();
            try (var input = Files.newInputStream(file)) { properties.load(input); }
            try { return UUID.fromString(properties.getProperty("uuid", "")); }
            catch (IllegalArgumentException invalid) { throw new IOException("Invalid source identity: " + file, invalid); }
        }
        Files.createDirectories(file.getParent());
        UUID id = UUID.randomUUID();
        Path temporary = Files.createTempFile(file.getParent(), "identity-", ".tmp");
        try {
            Files.writeString(temporary, "uuid=" + id + "\n", StandardOpenOption.TRUNCATE_EXISTING);
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(temporary); }
        return id;
    }
}
