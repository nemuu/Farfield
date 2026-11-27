package dev.farfield;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.AtomicMoveNotSupportedException;
import java.util.*;

/**
 * Optional pipeline switches (formerly JVM -D flags only), persisted as {@code pipeline.<property>} in
 * config/farfield.properties. They are read into static finals at class load, so they are applied as system
 * properties when the mod is constructed and a change takes effect after a restart. An explicit JVM -D flag
 * always wins over the saved value.
 */
public final class PipelineOptions {
    private PipelineOptions() {}
    public static final String PREFIX = "pipeline.";

    /** {@code defaultValue} is the code default used when neither the JVM nor the file sets the property. */
    public record Option(String property, boolean defaultValue, boolean recommended, String group) {
        public String shortKey() { return property.substring("farfield.".length()).replace('.', '_'); }
        public String sodiumKey() { return "pipeline_" + shortKey().toLowerCase(Locale.ROOT); }
        public String langKey() { return "farfield.pipeline." + shortKey(); }
        public String tooltipKey() { return langKey() + ".tooltip"; }
    }

    public static final List<Option> OPTIONS = List.of(
            // Client data pipeline defaults.
            new Option("farfield.idDirectL0", true, true, "client"),
            new Option("farfield.idDirectMesh", true, true, "client"),
            new Option("farfield.meshGroups", true, true, "client"),
            new Option("farfield.gpuDriven", true, true, "client"),
            new Option("farfield.idCoarseOnDemand", true, true, "client"),
            new Option("farfield.idFactsLite", true, true, "client"),
            new Option("farfield.idOnlyStorage", true, true, "client"),
            new Option("farfield.dbFastMeta", true, true, "client"),
            new Option("farfield.idCoarseFast", true, true, "client"),
            new Option("farfield.sodiumBorrow", true, true, "client"),
            // Appearance and meshing.
            new Option("farfield.fastAppearance", true, true, "appearance"),
            new Option("farfield.idFastSingleTint", false, false, "appearance"),
            new Option("farfield.fluidSeams", true, true, "appearance"),
            new Option("farfield.emptyFaceCulling", true, true, "appearance"),
            new Option("farfield.gpuIdMesh", true, true, "appearance"),
            new Option("farfield.gpuIdCoarseMesh", true, true, "appearance"),
            new Option("farfield.packMeshShader", true, true, "appearance"),
            new Option("farfield.packMeshletTable", true, true, "appearance"),
            new Option("farfield.packMeshSubpixelCull", true, true, "appearance"),
            new Option("farfield.packMeshQuadCull", true, true, "appearance"),
            new Option("farfield.packVisibilityBuffer", true, true, "appearance"),
            new Option("farfield.packComputeRaster", true, true, "appearance"),
            new Option("farfield.nativeSoftRaster", true, true, "appearance"),
            // Integrated server streaming.
            new Option("farfield.server.localDirect", true, true, "server"),
            new Option("farfield.server.localFastStream", true, true, "server"),
            new Option("farfield.server.disableCoarse", true, true, "server"),
            new Option("farfield.server.viewGate", true, true, "server"),
            new Option("farfield.server.viewGateOverlap", true, true, "server"),
            new Option("farfield.server.fastPreview", true, true, "server"));

    private static final Set<String> LEGACY_OFF = Set.of(
            "farfield.idDirectL0", "farfield.meshGroups", "farfield.gpuDriven",
            "farfield.idCoarseOnDemand", "farfield.idFactsLite", "farfield.idOnlyStorage",
            "farfield.dbFastMeta", "farfield.sodiumBorrow",
            "farfield.gpuIdMesh", "farfield.gpuIdCoarseMesh",
            "farfield.packMeshShader", "farfield.packMeshletTable",
            "farfield.packMeshSubpixelCull", "farfield.packMeshQuadCull",
            "farfield.packVisibilityBuffer", "farfield.packComputeRaster",
            "farfield.nativeSoftRaster",
            "farfield.server.localDirect", "farfield.server.localFastStream",
            "farfield.server.disableCoarse", "farfield.server.viewGateOverlap");

    public static final List<String> PACK_MESH_SUB_OPTIONS = List.of(
            "farfield.packMeshletTable",
            "farfield.packMeshSubpixelCull",
            "farfield.packMeshQuadCull",
            "farfield.packVisibilityBuffer",
            "farfield.packComputeRaster");

    /**
     * When {@code farfield.packMeshShader} transitions from off to on, automatically enables
     * the companion Task/Mesh culling & meshlet table sub-options unless fixed by JVM or
     * explicitly overridden in {@code explicitKeys}.
     */
    public static boolean syncPackMeshEnable(Map<String, Boolean> previous,
                                             Map<String, Boolean> target,
                                             Set<String> explicitKeys) {
        if (Boolean.TRUE.equals(previous.get("farfield.packMeshShader"))
                || !Boolean.TRUE.equals(target.get("farfield.packMeshShader"))) {
            return false;
        }
        boolean changed = false;
        for (var option : OPTIONS) {
            String prop = option.property();
            if (!PACK_MESH_SUB_OPTIONS.contains(prop) || fixedByJvm(option)) continue;
            if (explicitKeys != null && explicitKeys.contains(prop)) continue;
            if (!Boolean.TRUE.equals(target.get(prop))) {
                target.put(prop, true);
                changed = true;
            }
        }
        return changed;
    }

    private static final Set<String> JVM_SET = new HashSet<>();
    private static final Map<String, Boolean> APPLIED = new HashMap<>();
    private static final Map<String, Boolean> SAVED = new LinkedHashMap<>();
    private static boolean applied;

    public static Path path() {
        try {
            var dir = net.neoforged.fml.loading.FMLPaths.CONFIGDIR.get();
            if (dir != null) return dir.resolve("farfield.properties");
        } catch (RuntimeException | LinkageError ignored) {}
        return Path.of("config", "farfield.properties");
    }

    /** Idempotent; called from every FarField mod/config entrypoint before pipeline classes initialize. */
    public static synchronized void apply() {
        if (applied) return;
        applied = true;
        Properties values;
        try { values = read(path()); }
        catch (IOException | RuntimeException error) {
            try { FarField.LOGGER.warn("Cannot read FarField pipeline options", error); } catch (LinkageError ignored) {}
            values = new Properties();
        }
        for (var option : OPTIONS) {
            String saved = values.getProperty(PREFIX + option.property());
            String jvm = System.getProperty(option.property());
            if (jvm != null) {
                if (saved == null || !Boolean.toString(Boolean.parseBoolean(saved.trim())).equalsIgnoreCase(jvm.trim())) {
                    JVM_SET.add(option.property());
                }
                boolean activeValue = Boolean.parseBoolean(jvm.trim());
                APPLIED.put(option.property(), activeValue);
                SAVED.put(option.property(), activeValue);
                continue;
            }
            if (saved == null) {
                APPLIED.put(option.property(), option.defaultValue());
                SAVED.put(option.property(), option.defaultValue());
                continue;
            }
            boolean value = Boolean.parseBoolean(saved.trim());
            System.setProperty(option.property(), Boolean.toString(value));
            APPLIED.put(option.property(), value);
            SAVED.put(option.property(), value);
        }
        try { FarField.LOGGER.info("FarField pipeline options: {}", APPLIED); } catch (LinkageError ignored) {}
    }

    /** Value active in this session. */
    public static boolean active(Option option) {
        apply();
        return APPLIED.getOrDefault(option.property(), option.defaultValue());
    }
    /** True when a JVM -D flag fixes this option; the saved value is ignored. */
    public static boolean fixedByJvm(Option option) { apply(); return JVM_SET.contains(option.property()); }

    /** Saved values (or the active session value) for the settings screen draft. */
    public static synchronized Map<String, Boolean> saved() {
        apply();
        return new LinkedHashMap<>(SAVED);
    }

    /** Saved values read directly from the given path (used by tests and explicit path inspection). */
    public static Map<String, Boolean> saved(Path path) {
        apply();
        Properties values;
        try { values = read(path); } catch (IOException error) { values = new Properties(); }
        var result = new LinkedHashMap<String, Boolean>();
        for (var option : OPTIONS) {
            if (fixedByJvm(option)) {
                result.put(option.property(), active(option));
                continue;
            }
            String saved = values.getProperty(PREFIX + option.property());
            result.put(option.property(), saved == null ? option.defaultValue() : Boolean.parseBoolean(saved.trim()));
        }
        return result;
    }

    public static Map<String, Boolean> defaultsMap() {
        var result = new LinkedHashMap<String, Boolean>();
        for (var option : OPTIONS) result.put(option.property(), fixedByJvm(option) ? active(option) : option.defaultValue());
        return result;
    }

    /** True unless explicitly set to "false" via JVM -D flag or saved config (for default-on pipeline switches). */
    public static boolean enabledByDefault(String property) {
        apply();
        String value = System.getProperty(property);
        return value == null || !"false".equalsIgnoreCase(value.trim());
    }

    /** Current effective value: respects JVM -D override first, then latest saved config value, then default. */
    public static synchronized boolean liveEnabled(String property, boolean fallback) {
        apply();
        if (JVM_SET.contains(property)) {
            return APPLIED.getOrDefault(property, fallback);
        }
        Boolean saved = SAVED.get(property);
        if (saved != null) return saved;
        String sys = System.getProperty(property);
        if (sys != null) return !"false".equalsIgnoreCase(sys.trim());
        return fallback;
    }

    public static Map<String, Boolean> recommendedMap() {
        var result = new LinkedHashMap<String, Boolean>();
        for (var option : OPTIONS) result.put(option.property(), fixedByJvm(option) ? active(option) : option.recommended());
        return result;
    }

    /** Conservative legacy compatibility preset (world-db-v2 / CPU refinement / non-grouped L0). */
    public static Map<String, Boolean> legacyMap() {
        var result = new LinkedHashMap<String, Boolean>();
        for (var option : OPTIONS) {
            boolean legacyDefault = option.defaultValue() && !LEGACY_OFF.contains(option.property());
            result.put(option.property(), fixedByJvm(option) ? active(option) : legacyDefault);
        }
        return result;
    }

    /** Writes only pipeline.* keys; other settings are preserved. Persists changes for next restart without mutating live session system properties. */
    public static void save(Map<String, Boolean> draft) throws IOException {
        saveInternal(path(), draft, false, true);
    }

    public static void save(Path path, Map<String, Boolean> draft, boolean updateSystemProperties) throws IOException {
        saveInternal(path, draft, updateSystemProperties, updateSystemProperties);
    }

    private static synchronized void saveInternal(Path path, Map<String, Boolean> draft, boolean updateSystemProperties, boolean updateSaved) throws IOException {
        apply();
        path = path.toAbsolutePath();
        var values = read(path);
        for (var option : OPTIONS) {
            Boolean value = draft.get(option.property());
            if (value == null) continue;
            values.setProperty(PREFIX + option.property(), Boolean.toString(value));
            if (!fixedByJvm(option)) {
                if (updateSystemProperties) System.setProperty(option.property(), Boolean.toString(value));
                if (updateSaved) SAVED.put(option.property(), value);
            }
        }
        Files.createDirectories(path.getParent());
        var temporary = Files.createTempFile(path.getParent(), ".farfield-", ".tmp");
        try {
            try (var output = Files.newOutputStream(temporary)) {
                values.store(output, "FarField settings. Use the in-game settings screen to apply changes immediately.");
            }
            try { Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException ignored) { Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temporary); }
    }

    /** Whether the saved draft differs from what this session's static-final pipeline initialized with. */
    public static boolean restartNeeded(Map<String, Boolean> draft) {
        for (var option : OPTIONS) {
            if (fixedByJvm(option)) continue;
            Boolean value = draft.get(option.property());
            if (value != null && value != active(option)) return true;
        }
        return false;
    }

    private static Properties read(Path path) throws IOException {
        var values = new Properties();
        if (Files.isRegularFile(path)) try (var input = Files.newInputStream(path)) { values.load(input); }
        return values;
    }
}
