package dev.farfield.client.cache;

import dev.farfield.lod.hierarchy.RocksDerivedStorage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** Stable resource namespace. Individual database records validate against source node stamps. */
public final class DerivedCacheState {
    private final Path directory;
    private DerivedCacheState(Path directory){this.directory=directory;}
    public static DerivedCacheState open(Path resourceRoot)throws IOException{
        Path root=CachePaths.unlinked(resourceRoot);Files.createDirectories(root);
        Path directory=CachePaths.unlinked(root.resolve("baked-v"+RocksDerivedStorage.BAKER_SCHEMA));
        Files.createDirectories(directory);return new DerivedCacheState(directory);
    }
    /** World revision deliberately does not participate in resource namespace identity. */
    public static DerivedCacheState open(Path resourceRoot,String revision)throws IOException{
        Objects.requireNonNull(revision);return open(resourceRoot);
    }
    public Path directory(){return directory;}
}
