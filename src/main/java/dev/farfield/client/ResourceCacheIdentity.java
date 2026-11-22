package dev.farfield.client;

import dev.farfield.FarField;
import java.io.IOException;
import java.util.HashMap;
import java.util.UUID;
import java.util.Map;
import java.util.stream.Collectors;
import net.minecraft.client.Minecraft;
import net.neoforged.fml.ModList;

/** Separates persisted captured geometry/tint when its resource inputs change. */
public final class ResourceCacheIdentity {
    // Renderer-only FarField releases must reuse the same baked geometry. The
    // fingerprint still hashes actual model/texture bytes, and BAKER_SCHEMA in
    // current() changes when the baking interpretation changes. Keep this seed
    // at the last released value so existing 0.15.9 caches remain addressable.
    // 0.15.10-0.15.17 change hot-window packing, rendering, scheduling and telemetry; baked model inputs stay compatible.
    private static final String BAKED_MODEL_COMPATIBILITY_VERSION = "0.15.9-alpha";
    // Remote API v1 transports facts, not client model inputs. Its streaming-only
    // releases must keep the established 0.2.1 resource namespace. Actual assets
    // are still hashed below; baking interpretation remains gated by BAKER_SCHEMA.
    private static final String REMOTE_MODEL_COMPATIBILITY_VERSION = "0.2.1-alpha";
    private static final String[] RESOURCE_DIRECTORIES = {
            "models", "blockstates", "textures", "atlases", "fluids", "fluidstates", "colormaps", "tint_sources"
    };
    private record SignatureCache(String base, int blend, boolean el, boolean pa, boolean ao, String suffix, String result) {}
    private static volatile String current = "unloaded-" + UUID.randomUUID();
    private static volatile SignatureCache cachedSignature;
    private static volatile long reloads;
    private ResourceCacheIdentity() {}

    public static String current() {
        var options = Minecraft.getInstance().options;
        int blend = options == null ? 0 : Math.clamp(options.biomeBlendRadius().get(), 0, 7);
        var lighting = net.neoforged.neoforge.client.config.NeoForgeClientConfig.INSTANCE;
        return resolveSignature(current, blend,
                lighting.enhancedLighting.getAsBoolean(),
                lighting.handleAmbientOcclusionPerPart.getAsBoolean(),
                options != null && options.ambientOcclusion().get(),
                ModelBakeMode.cacheSuffix());
    }

    static String resolveSignature(String base, int blend, boolean el, boolean pa, boolean ao, String suffix) {
        var cached = cachedSignature;
        if (cached != null && java.util.Objects.equals(cached.base(), base) && cached.blend() == blend
                && cached.el() == el && cached.pa() == pa && cached.ao() == ao
                && java.util.Objects.equals(cached.suffix(), suffix)) {
            return cached.result();
        }
        String formatted = base + "-blend" + blend + "-el" + (el ? 1 : 0)
                + "-pa" + (pa ? 1 : 0)
                + "-ao" + (ao ? 1 : 0)
                + "-baker" + dev.farfield.lod.hierarchy.RocksDerivedStorage.BAKER_SCHEMA + suffix
                // Fast appearance changes colours: its tiles never mix with exact ones.
                + (dev.farfield.lod.facts.FastAppearance.ENABLED ? "-fa" : "")
                // ID-source facts carry no payloads: their derived records never mix with the facts mode's.
                + (dev.farfield.lod.ids.IdSource.ENABLED ? "-ids" : "")
                // Direct-L0 omits RocksDerivedStorage L0 entries; keep its GeometryPageStore stamps isolated.
                + (dev.farfield.lod.ids.IdSource.DIRECT_L0 ? "-dl0" : "");
        cachedSignature = new SignatureCache(base, blend, el, pa, ao, suffix, formatted);
        return formatted;
    }
    public static long reloads() { return reloads; }

    static String modelVersion(String id,String reportedVersion) {
        return switch(id) {
            case "farfield" -> BAKED_MODEL_COMPATIBILITY_VERSION;
            case "farfield_server" -> REMOTE_MODEL_COMPATIBILITY_VERSION;
            default -> reportedVersion;
        };
    }
    /** Transport and diagnostics contribute no model interpretation; actual assets are always hashed separately. */
    static String modelMods(Map<String,String> mods){
        return modelMods(mods,null);
    }
    /**
     * Versions of the mods whose packs supply model inputs ({@code contributors}; null = all mods). A mod that ships
     * no models, blockstates or textures (a renderer such as a shader loader) cannot change baked geometry through
     * resources, so a new build of it keeps the cache; the assets themselves are hashed separately in any case.
     */
    static String modelMods(Map<String,String> mods,java.util.Set<String> contributors){
        return mods.entrySet().stream().filter(mod->!mod.getKey().equals("farfield_smoke")&&!mod.getKey().equals("farfield_server"))
                .filter(mod->contributors==null||contributors.contains(mod.getKey()))
                .map(mod->mod.getKey()+"="+modelVersion(mod.getKey(),mod.getValue())).sorted().collect(Collectors.joining("\n"));
    }
    /** Mod ids of {@code mod/<id>} packs; null when any input comes from a pack that cannot be attributed to one mod. */
    static java.util.Set<String> contributors(java.util.Collection<String> packIds,java.util.Set<String> modIds){
        var result=new java.util.TreeSet<String>();
        for(String pack:packIds){
            if(pack.startsWith("mod/")&&modIds.contains(pack.substring(4)))result.add(pack.substring(4));
            else if(pack.startsWith("mod")||modIds.contains(pack))return null;
        }
        return result;
    }

    /** Called once after each model bake, before the next world tick can publish cached geometry. */
    public static void resourcesReloaded() {
        try {
            var resources = Minecraft.getInstance().getResourceManager();
            var inputs = new HashMap<String, ResourceFingerprint.Source>();
            var packs = new java.util.HashSet<String>();
            // Directory-backed packs reject an empty directory. Enumerate the
            // actual input roots so folder packs and vanilla are both included.
            for (String directory : RESOURCE_DIRECTORIES) {
                resources.listResources(directory, id -> id.getPath().startsWith(directory + "/"))
                        .forEach((id, resource) -> {
                            inputs.put(id.toString(), resource::open);
                            packs.add(resource.sourcePackId());
                            // Resource enumeration can hide sidecar metadata, which may change
                            // animation, tint or geometry handling even if the main bytes match.
                            if (!id.getPath().endsWith(".mcmeta")) resources.getResource(id.withSuffix(".mcmeta"))
                                    .ifPresent(metadata -> inputs.put(id + ".mcmeta", metadata::open));
                        });
            }
            // These loaders merge resource stacks, so a hidden lower-priority
            // definition can change the baked model without changing the winner.
            // Preserve stack order as well as contents, but not pack filenames.
            for (String directory : new String[]{"atlases", "blockstates"}) {
                resources.listResourceStacks(directory, id -> id.getPath().endsWith(".json"))
                        .forEach((id, stack) -> {
                            for (int index = 0; index < stack.size(); index++) {
                                var resource = stack.get(index);
                                inputs.put("stack/" + id + "/" + index, resource::open);
                                packs.add(resource.sourcePackId());
                            }
                        });
            }
            var versions = ModList.get().getMods().stream().collect(Collectors.toMap(mod->mod.getModId(),mod->mod.getVersion().toString()));
            String mods = modelMods(versions, contributors(packs, versions.keySet()));
            FarField.LOGGER.info("FarField model cache keyed by mods: {}", mods.replace('\n', ' '));
            current = ResourceFingerprint.compute("farfield-model-cache-0.7\n" + mods, inputs, 512L * 1024 * 1024);
        } catch (IOException | RuntimeException error) {
            // Never reuse an unverified geometry cache after an incomplete read.
            current = "uncached-" + UUID.randomUUID();
            FarField.LOGGER.warn("Cannot identify model resources; using a fresh cache namespace", error);
        }
        reloads++;
    }
}
