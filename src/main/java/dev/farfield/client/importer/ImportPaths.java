package dev.farfield.client.importer;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/** Source resolution is read-only; imports always target the caller's separate FarField cache. */
public final class ImportPaths {
    private static final Pattern NAMESPACE = Pattern.compile("[a-z0-9_.-]+");
    private static final Pattern DIMENSION_PATH = Pattern.compile("[a-z0-9_./-]+");
    private ImportPaths() {}

    /** ZIP inspection and all decompression are deferred to the import reader thread. */
    public static ImportSource resolveWorldSource(Path worldRoot, String dimensionId, Path destinationCacheRoot) throws IOException {
        Path root=worldRoot.toRealPath();
        if(Files.isDirectory(root))return ImportSource.directory(resolveWorldRegion(root,dimensionId,destinationCacheRoot));
        rejectDestination(root,destinationCacheRoot);
        if(!Files.isRegularFile(root)||!root.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".zip"))
            throw new IOException("World source must be a saved-world directory or ZIP archive");
        return ImportSource.archive(root,dimensionRegionPath(dimensionId));
    }

    public static Path resolveWorldRegion(Path worldRoot, String dimensionId, Path destinationCacheRoot) throws IOException {
        Path root = worldRoot.toRealPath();
        if (!Files.isRegularFile(root.resolve("level.dat"))) throw new IOException("Source is not a saved world (level.dat missing)");
        Path region = root.resolve(dimensionRegionPath(dimensionId));
        Path resolved = resolveRawRegion(region, destinationCacheRoot);
        if (!resolved.startsWith(root)) throw new IOException("Dimension region path escapes the selected world");
        return resolved;
    }

    static String dimensionRegionPath(String dimensionId) throws IOException {
        String[] id = dimensionId.split(":", -1);
        if (id.length != 2 || !NAMESPACE.matcher(id[0]).matches() || !DIMENSION_PATH.matcher(id[1]).matches()
                || id[1].startsWith("/") || id[1].endsWith("/")) throw new IOException("Invalid dimension identifier");
        for (String segment : id[1].split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) throw new IOException("Invalid dimension path");
        }
        return switch (dimensionId) {
            case "minecraft:overworld" -> "region";
            case "minecraft:the_nether" -> "DIM-1/region";
            case "minecraft:the_end" -> "DIM1/region";
            default -> "dimensions/"+id[0]+"/"+id[1]+"/region";
        };
    }

    public static Path resolveRawRegion(Path region, Path destinationCacheRoot) throws IOException {
        Path resolved = region.toRealPath();
        if (!Files.isDirectory(resolved)) throw new IOException("Region source is not a directory");
        rejectDestination(resolved,destinationCacheRoot);
        return resolved;
    }

    private static void rejectDestination(Path resolved,Path destinationCacheRoot)throws IOException{
        Path destination = destinationCacheRoot.toAbsolutePath().normalize();
        if (Files.exists(destination)) destination = destination.toRealPath();
        if (resolved.startsWith(destination)) throw new IOException("Cannot import the destination FarField cache as a source");
    }
}
