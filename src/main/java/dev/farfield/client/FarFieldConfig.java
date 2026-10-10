package dev.farfield.client;

import dev.farfield.FarField;
import net.neoforged.fml.loading.FMLPaths;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.util.Properties;

/** Bounded terrain capture and node residency; section snapshots and residency use explicit current settings. */
public record FarFieldConfig(int distanceChunks, int maxResidentTiles, int maxCpuMemoryMiB, int sectionsPerTick,
                             int refreshSeconds, boolean enabled, boolean captureEnabled,
                             boolean ssaoEnabled, int ssaoStrength, int gpuBudgetMiB, int lodPixels, boolean preferOit) {
    public static final int MIN_DISTANCE_CHUNKS = 8, MAX_DISTANCE_CHUNKS = 2048;
    public FarFieldConfig {
        distanceChunks = Math.clamp(distanceChunks, MIN_DISTANCE_CHUNKS, MAX_DISTANCE_CHUNKS);
        maxResidentTiles = Math.clamp(maxResidentTiles, 64, 4096);
        maxCpuMemoryMiB = Math.clamp(maxCpuMemoryMiB, 32, 1024);
        sectionsPerTick = Math.clamp(sectionsPerTick, 4, 16);
        refreshSeconds = Math.clamp(refreshSeconds, 5, 600);
        ssaoStrength = Math.clamp(ssaoStrength, 0, 100);
        gpuBudgetMiB = Math.clamp(gpuBudgetMiB, 8, 128);
        lodPixels = Math.clamp(lodPixels, 8, 512);
    }

    public FarFieldConfig(int distanceChunks, int maxResidentTiles, int maxCpuMemoryMiB, int sectionsPerTick,
                          int refreshSeconds, boolean enabled, boolean captureEnabled,
                          boolean ssaoEnabled, int ssaoStrength, int gpuBudgetMiB, int lodPixels) {
        this(distanceChunks,maxResidentTiles,maxCpuMemoryMiB,sectionsPerTick,refreshSeconds,
                enabled,captureEnabled,ssaoEnabled,ssaoStrength,gpuBudgetMiB,lodPixels,true);
    }

    public FarFieldConfig(int distanceChunks, int maxResidentTiles, int maxCpuMemoryMiB, int sectionsPerTick,
                          int refreshSeconds, boolean enabled, boolean captureEnabled,
                          boolean ssaoEnabled, int ssaoStrength) {
        this(distanceChunks, maxResidentTiles, maxCpuMemoryMiB, sectionsPerTick, refreshSeconds,
                enabled, captureEnabled, ssaoEnabled, ssaoStrength, 128, 64);
    }

    public FarFieldConfig(int distanceChunks, int maxResidentTiles, int maxCpuMemoryMiB, int sectionsPerTick,
                          int refreshSeconds, boolean enabled, boolean captureEnabled) {
        this(distanceChunks, maxResidentTiles, maxCpuMemoryMiB, sectionsPerTick, refreshSeconds, enabled, captureEnabled, true, 50);
    }

    public FarFieldConfig(int distanceChunks, int maxResidentTiles, int maxCpuMemoryMiB, int sectionsPerTick,
                          int refreshSeconds, boolean enabled) {
        this(distanceChunks, maxResidentTiles, maxCpuMemoryMiB, sectionsPerTick, refreshSeconds, enabled, enabled);
    }

    public static FarFieldConfig defaults() { return new FarFieldConfig(64, 4096, 128, 4, 30, true, true); }

    /** The far limit is an outer bound; always leave at least one LOD chunk beyond native view distance. */
    public int effectiveDistanceChunks(int nativeRenderDistance) {
        return Math.max(distanceChunks, Math.min(MAX_DISTANCE_CHUNKS - 1, Math.max(0, nativeRenderDistance)) + 1);
    }

    public static Path path() { return FMLPaths.CONFIGDIR.get().resolve("farfield.properties"); }

    public static FarFieldConfig load() {
        try {
            var result = read(path());
            result.save(path());
            return result;
        } catch (IOException ex) {
            FarField.LOGGER.warn("Cannot read/write FarField configuration; using defaults", ex);
            return defaults();
        }
    }

    public static FarFieldConfig read(Path path) throws IOException {
        var values = properties(path);
        boolean enabled = bool(values, "enabled", true);
        return new FarFieldConfig(integer(values, "distanceChunks", 64, MIN_DISTANCE_CHUNKS, MAX_DISTANCE_CHUNKS),
                integer(values, "maxResidentTiles", 4096, 64, 4096),
                integer(values, "maxCpuMemoryMiB", 128, 32, 1024),
                integer(values, "sectionsPerTick", 4, 4, 16),
                integer(values, "refreshSeconds", 30, 5, 600), enabled,
                bool(values, "captureEnabled", enabled), bool(values, "ssaoEnabled", true),
                integer(values, "ssaoStrength", 50, 0, 100),
                integer(values, "gpuBudgetMiB", 128, 8, 128), integer(values, "lodPixels", 64, 8, 512),
                bool(values,"preferOit",true));
    }

    /** Replace atomically where supported; preserve unknown keys from later versions. */
    public void save(Path path) throws IOException {
        path = path.toAbsolutePath();
        var values = properties(path);
        values.setProperty("distanceChunks", Integer.toString(distanceChunks));
        values.setProperty("maxResidentTiles", Integer.toString(maxResidentTiles));
        values.setProperty("maxCpuMemoryMiB", Integer.toString(maxCpuMemoryMiB));
        values.setProperty("sectionsPerTick", Integer.toString(sectionsPerTick));
        values.setProperty("refreshSeconds", Integer.toString(refreshSeconds));
        values.setProperty("enabled", Boolean.toString(enabled));
        values.setProperty("captureEnabled", Boolean.toString(captureEnabled));
        values.setProperty("ssaoEnabled", Boolean.toString(ssaoEnabled));
        values.setProperty("ssaoStrength", Integer.toString(ssaoStrength));
        values.setProperty("gpuBudgetMiB", Integer.toString(gpuBudgetMiB));
        values.setProperty("lodPixels", Integer.toString(lodPixels));
        values.setProperty("preferOit", Boolean.toString(preferOit));
        Files.createDirectories(path.getParent());
        var temporary = Files.createTempFile(path.getParent(), ".farfield-", ".tmp");
        try {
            try (var output = Files.newOutputStream(temporary)) {
                values.store(output, "FarField settings. Use the in-game settings screen to apply changes immediately.");
            }
            try { Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally { Files.deleteIfExists(temporary); }
    }

    private static Properties properties(Path path) throws IOException {
        var values = new Properties();
        if (Files.isRegularFile(path)) {
            try (var input = Files.newInputStream(path)) { values.load(input); }
        }
        return values;
    }

    private static boolean bool(Properties values, String key, boolean fallback) {
        return switch (values.getProperty(key, "").toLowerCase(java.util.Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> fallback;
        };
    }

    private static int integer(Properties values, String key, int fallback, int min, int max) {
        try { return Math.clamp(Integer.parseInt(values.getProperty(key, "")), min, max); }
        catch (NumberFormatException ignored) { return fallback; }
    }
}
