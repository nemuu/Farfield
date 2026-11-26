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
                             boolean ssaoEnabled, int ssaoStrength, int gpuBudgetMiB, int lodPixels, boolean preferOit,
                             int visibleDistanceChunks,boolean seedPreview) {
    public static final int MIN_DISTANCE_CHUNKS = 8, MAX_DISTANCE_CHUNKS = 2048;
    // Optional user quota, independent of discovery caches and renderer ID capacity.
    public static final int MAX_RESIDENT_TILES=262144, MAX_CPU_MEMORY_MIB=4096, MAX_GPU_MEMORY_MIB=4096;
    public FarFieldConfig {
        distanceChunks = Math.clamp(distanceChunks, MIN_DISTANCE_CHUNKS, MAX_DISTANCE_CHUNKS);
        visibleDistanceChunks = Math.clamp(visibleDistanceChunks, MIN_DISTANCE_CHUNKS, MAX_DISTANCE_CHUNKS);
        maxResidentTiles = maxResidentTiles==0?0:Math.clamp(maxResidentTiles, 64, MAX_RESIDENT_TILES);
        maxCpuMemoryMiB = Math.clamp(maxCpuMemoryMiB, 32, MAX_CPU_MEMORY_MIB);
        sectionsPerTick = Math.clamp(sectionsPerTick, 4, 16);
        refreshSeconds = Math.clamp(refreshSeconds, 5, 600);
        ssaoStrength = Math.clamp(ssaoStrength, 0, 100);
        gpuBudgetMiB = Math.clamp(gpuBudgetMiB, 8, MAX_GPU_MEMORY_MIB);
        lodPixels = Math.clamp(lodPixels, 8, 512);
    }

    public FarFieldConfig(int distanceChunks,int maxResidentTiles,int maxCpuMemoryMiB,int sectionsPerTick,
                          int refreshSeconds,boolean enabled,boolean captureEnabled,boolean ssaoEnabled,int ssaoStrength,
                          int gpuBudgetMiB,int lodPixels,boolean preferOit,int visibleDistanceChunks){
        this(distanceChunks,maxResidentTiles,maxCpuMemoryMiB,sectionsPerTick,refreshSeconds,enabled,captureEnabled,ssaoEnabled,
                ssaoStrength,gpuBudgetMiB,lodPixels,preferOit,visibleDistanceChunks,false);
    }
    /** Legacy callers retain their original drawing range. */
    public FarFieldConfig(int distanceChunks, int maxResidentTiles, int maxCpuMemoryMiB, int sectionsPerTick,
                          int refreshSeconds, boolean enabled, boolean captureEnabled,
                          boolean ssaoEnabled, int ssaoStrength, int gpuBudgetMiB, int lodPixels, boolean preferOit) {
        this(distanceChunks,maxResidentTiles,maxCpuMemoryMiB,sectionsPerTick,refreshSeconds,enabled,captureEnabled,
                ssaoEnabled,ssaoStrength,gpuBudgetMiB,lodPixels,preferOit,distanceChunks);
    }

    public FarFieldConfig(int distanceChunks, int maxResidentTiles, int maxCpuMemoryMiB, int sectionsPerTick,
                          int refreshSeconds, boolean enabled, boolean captureEnabled,
                          boolean ssaoEnabled, int ssaoStrength, int gpuBudgetMiB, int lodPixels) {
        this(distanceChunks,maxResidentTiles,maxCpuMemoryMiB,sectionsPerTick,refreshSeconds,
                enabled,captureEnabled,ssaoEnabled,ssaoStrength,gpuBudgetMiB,lodPixels,false);
    }

    public FarFieldConfig(int distanceChunks, int maxResidentTiles, int maxCpuMemoryMiB, int sectionsPerTick,
                          int refreshSeconds, boolean enabled, boolean captureEnabled,
                          boolean ssaoEnabled, int ssaoStrength) {
        this(distanceChunks, maxResidentTiles, maxCpuMemoryMiB, sectionsPerTick, refreshSeconds,
                enabled, captureEnabled, ssaoEnabled, ssaoStrength, 128, 32);
    }

    public FarFieldConfig(int distanceChunks, int maxResidentTiles, int maxCpuMemoryMiB, int sectionsPerTick,
                          int refreshSeconds, boolean enabled, boolean captureEnabled) {
        this(distanceChunks, maxResidentTiles, maxCpuMemoryMiB, sectionsPerTick, refreshSeconds, enabled, captureEnabled, true, 50);
    }

    public FarFieldConfig(int distanceChunks, int maxResidentTiles, int maxCpuMemoryMiB, int sectionsPerTick,
                          int refreshSeconds, boolean enabled) {
        this(distanceChunks, maxResidentTiles, maxCpuMemoryMiB, sectionsPerTick, refreshSeconds, enabled, enabled);
    }

    public static FarFieldConfig defaults() { return new FarFieldConfig(64, 0, 128, 4, 30, true, true); }
    /** Automatic mode uses charged bytes, including node state; no implicit node-count quota. */
    public int residentNodeLimit(){return maxResidentTiles==0?Integer.MAX_VALUE:maxResidentTiles;}
    private static int nodeLimit(Properties values){
        int saved=integer(values,"maxResidentTiles",0,0,MAX_RESIDENT_TILES);
        String policy=values.getProperty("residentNodePolicy","");
        if(policy.equals("memory"))return 0;
        // The former slider ceiling was commonly selected just to permit larger views.
        // A newly saved explicit count policy can still request exactly 65,536.
        return policy.isEmpty()&&saved==65536?0:saved;
    }

    /** The far limit is an outer bound; always leave at least one LOD chunk beyond native view distance. */
    public int effectiveDistanceChunks(int nativeRenderDistance) {
        return Math.max(distanceChunks, Math.min(MAX_DISTANCE_CHUNKS - 1, Math.max(0, nativeRenderDistance)) + 1);
    }

    /** Drawing never exceeds the loading window or cuts into the native view boundary. */
    public int effectiveVisibleDistanceChunks(int nativeRenderDistance) {
        return Math.max(Math.min(visibleDistanceChunks,distanceChunks),
                Math.min(MAX_DISTANCE_CHUNKS - 1,Math.max(0,nativeRenderDistance)) + 1);
    }

    public FarFieldConfig withVisibleDistanceChunks(int distance) {
        return new FarFieldConfig(distanceChunks,maxResidentTiles,maxCpuMemoryMiB,sectionsPerTick,refreshSeconds,
                enabled,captureEnabled,ssaoEnabled,ssaoStrength,gpuBudgetMiB,lodPixels,preferOit,distance,seedPreview);
    }
    public FarFieldConfig withSeedPreview(boolean value){return new FarFieldConfig(distanceChunks,maxResidentTiles,maxCpuMemoryMiB,
            sectionsPerTick,refreshSeconds,enabled,captureEnabled,ssaoEnabled,ssaoStrength,gpuBudgetMiB,lodPixels,preferOit,visibleDistanceChunks,value);}

    public static Path path() { return FMLPaths.CONFIGDIR.get().resolve("farfield.properties"); }

    public static FarFieldConfig load() {
        try {
            var result = read(path());
            if (!Boolean.getBoolean("farfield.autoSeedPreview") && result.seedPreview()) {
                result = result.withSeedPreview(false);
            }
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
        int distance = integer(values, "distanceChunks", 64, MIN_DISTANCE_CHUNKS, MAX_DISTANCE_CHUNKS);
        return new FarFieldConfig(distance,
                nodeLimit(values),
                integer(values, "maxCpuMemoryMiB", 128, 32, MAX_CPU_MEMORY_MIB),
                integer(values, "sectionsPerTick", 4, 4, 16),
                integer(values, "refreshSeconds", 30, 5, 600), enabled,
                bool(values, "captureEnabled", enabled), bool(values, "ssaoEnabled", true),
                integer(values, "ssaoStrength", 50, 0, 100),
                integer(values, "gpuBudgetMiB", 128, 8, MAX_GPU_MEMORY_MIB), integer(values, "lodPixels", 32, 8, 512),
                bool(values,"preferOit",false),
                integer(values,"visibleDistanceChunks",distance,MIN_DISTANCE_CHUNKS,MAX_DISTANCE_CHUNKS),bool(values,"seedPreview",false));
    }

    /** Replace atomically where supported; preserve unknown keys from later versions. */
    public void save(Path path) throws IOException {
        path = path.toAbsolutePath();
        var values = properties(path);
        values.setProperty("distanceChunks", Integer.toString(distanceChunks));
        values.setProperty("visibleDistanceChunks", Integer.toString(visibleDistanceChunks));
        values.setProperty("seedPreview",Boolean.toString(seedPreview));
        values.setProperty("maxResidentTiles", Integer.toString(maxResidentTiles));
        values.setProperty("residentNodePolicy",maxResidentTiles==0?"memory":"count");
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
