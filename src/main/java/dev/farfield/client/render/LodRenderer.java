package dev.farfield.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.api.textures.FilterMode;
import dev.farfield.FarField;
import dev.farfield.client.SodiumBridge;
import dev.farfield.client.material.MaterialResolver;
import dev.farfield.client.TerrainWorkExecutor;
import dev.farfield.lod.QuadMesh;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Comparator;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.Minecraft;
import net.minecraft.data.AtlasIds;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.fog.environment.AtmosphericFogEnvironment;
import net.minecraft.resources.Identifier;
import net.minecraft.util.context.ContextKey;
import net.minecraft.world.phys.AABB;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ExtractLevelRenderStateEvent;
import net.neoforged.neoforge.client.event.PrepareRenderBuffersEvent;
import net.neoforged.neoforge.client.event.RegisterRenderPipelinesEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.ViewportEvent;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryUtil;

/**
 * Backend-neutral terrain renderer. Shared GPU geometry arenas, instanced tile
 * offsets and indirect commands use the game's own device and terrain passes.
 * Geometry uploads use RenderPearl. On Vulkan a narrow native adapter records
 * compute visibility and indirect generation on the same device/graphics queue.
 * Other backends and a runtime switch retain the CPU visibility path.
 */
public final class LodRenderer implements AutoCloseable {
    private static final int COMMAND_BYTES = 16;
    private static final int INSTANCE_BYTES = 20;
    private static final GeometryMode GEOMETRY_MODE = GeometryMode.parse(System.getProperty("farfield.geometry", "compact"));
    private static final int MAX_DRAW_TILES = 32768;
    private volatile long maxArenaBytes = GeometryMode.budgetBytes(System.getProperty("farfield.gpuBudgetMiB", "128"));
    private volatile long residentBudgetBytes = maxArenaBytes * 3 / 4;
    private volatile int lodPixels = Integer.getInteger("farfield.lodPixels", 64);
    private static final int MAX_MASK_TEXELS = 65536;
    private static final long UPLOAD_BYTES_PER_FRAME = 8L * 1024 * 1024;
    private static final long UPLOAD_NANOS_PER_FRAME = 2_000_000L;
    private static final long HOT_UPLOAD_BYTES_PER_FRAME = 64L * 1024 * 1024;
    private static final long HOT_UPLOAD_NANOS_PER_FRAME = 100_000_000L;
    private static final boolean PROFILE_HOT_LOAD = Boolean.getBoolean("farfield.profileHotLoad");
    private static final float MINIMUM_FAR_PLANE = 2048.0f;
    private static final ContextKey<Snapshot> SNAPSHOT = new ContextKey<>(id("lod_snapshot"));
    private static final ContextKey<PreparedFrame> PREPARED = new ContextKey<>(id("lod_prepared"));
    private static final VertexFormat INSTANCE_FORMAT = VertexFormat.builder(1)
            .addAttribute("TileOffset", GpuFormat.RGB32_FLOAT)
            .addAttribute("MaskInfo", GpuFormat.RG32_UINT).build();
    private static final VertexFormat TRANSITION_FORMAT = VertexFormat.builder(1)
            .addAttribute("TransitionInfo", GpuFormat.R32_UINT).build();
    private static final BindGroupLayout AO_LAYOUT = BindGroupLayout.builder()
            .withUniform("LodAo", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT).build();
    private static final BindGroupLayout READINESS_LAYOUT = BindGroupLayout.builder()
            .withUniform("SectionReadiness", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT).build();
    private static final BindGroupLayout QUAD_LAYOUT = BindGroupLayout.builder()
            .withUniform("QuadRecords", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT).build();
    private static final BindGroupLayout MATERIAL_LAYOUT = BindGroupLayout.builder()
            .withUniform("MaterialFaces", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT)
            .withUniform("ExtraLayers", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT)
            .withUniform("BlockAtlas", UniformType.COMBINED_IMAGE_SAMPLER)
            .withUniform("ModelBakeAtlas", UniformType.COMBINED_IMAGE_SAMPLER)
            .withUniform("Lightmap", UniformType.COMBINED_IMAGE_SAMPLER).build();
    private static final VertexFormat EXPANDED_FORMAT = VertexFormat.builder(0)
            .addAttribute("Position", GpuFormat.RGB32_FLOAT).addAttribute("Color", GpuFormat.RGBA8_UNORM)
            .addAttribute("QuadData", GpuFormat.RGBA32_UINT).build();
    private enum SurfacePass { OPAQUE, PRE_DEPTH, CLASSIC, DEPTH_BOUNDS, TRANSMITTANCE, ACCUMULATE }
    private static final RenderPipeline[] COMPACT_PIPELINES = pipelines(GeometryMode.COMPACT);
    private static final RenderPipeline[] EXPANDED_PIPELINES = pipelines(GeometryMode.EXPANDED);

    private static RenderPipeline[] pipelines(GeometryMode mode) {
        RenderPipeline[] pipelines = new RenderPipeline[SurfacePass.values().length];
        for (SurfacePass pass : SurfacePass.values()) pipelines[pass.ordinal()] = pipeline(mode, pass);
        return pipelines;
    }

    private static RenderPipeline pipeline(GeometryMode mode, SurfacePass pass) {
        var builder = switch (pass) {
            case DEPTH_BOUNDS -> RenderPipeline.builder(RenderPipelines.OIT_DEPTH_BOUNDS_SNIPPET);
            case TRANSMITTANCE -> RenderPipeline.builder(RenderPipelines.OIT_TRANSMITTANCE_SNIPPET);
            case ACCUMULATE -> RenderPipeline.builder(RenderPipelines.OIT_ACCUMULATE_SNIPPET);
            default -> RenderPipeline.builder();
        };
        builder.withLocation(id("pipeline/lod_" + mode.property + "_" + pass.name().toLowerCase(java.util.Locale.ROOT)))
            .withVertexShader(id(mode == GeometryMode.COMPACT ? "core/lod_compact" : "core/lod"))
            .withFragmentShader(id("core/lod"))
            .withBindGroupLayout(BindGroupLayouts.PROJECTION)
            .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
            .withBindGroupLayout(BindGroupLayouts.FOG)
            .withBindGroupLayout(READINESS_LAYOUT)
            .withBindGroupLayout(MATERIAL_LAYOUT)
            .withBindGroupLayout(AO_LAYOUT)
            .withVertexBinding(1, INSTANCE_FORMAT)
            .withVertexBinding(2, TRANSITION_FORMAT)
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withCull(true);
        if (pass != SurfacePass.OPAQUE && pass != SurfacePass.PRE_DEPTH) builder.withShaderDefine("LOD_TRANSLUCENT");
        if (pass == SurfacePass.OPAQUE) builder.withColorTargetState(ColorTargetState.DEFAULT)
                .withDepthStencilState(DepthStencilState.DEFAULT);
        if (pass == SurfacePass.PRE_DEPTH) builder.withShaderDefine("LOD_DEPTH_ONLY")
                .withColorTargetState(new ColorTargetState(java.util.Optional.empty(),
                        GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_NONE))
                .withDepthStencilState(DepthStencilState.DEFAULT);
        if (pass == SurfacePass.CLASSIC) builder.withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false));
        if (mode == GeometryMode.COMPACT) builder.withBindGroupLayout(QUAD_LAYOUT);
        else builder.withVertexBinding(0, EXPANDED_FORMAT);
        return builder.build();
    }

    private final Map<LodNodeKey, ResidentMesh> residents = new HashMap<>();
    private final CoverageResolver.Cache coverageCache = new CoverageResolver.Cache();
    private Set<LodNodeKey> activeCut = Set.of();
    private final List<GeometryArena> arenas = new ArrayList<>();
    private final MaterialTable materials = new MaterialTable();
    private final GeometryPlanCache geometryPlans = new GeometryPlanCache(GEOMETRY_MODE);
    private final IdentityHashMap<QuadMesh, PackedGeometry> prepackedGeometry = new IdentityHashMap<>();
    private long hotPackedBytes;
    private BulkUpload bulkUpload;
    private HotGpuTopology pendingHotTopology;
    private long bulkFlushNanosLastFrame;
    private long packedUsedTiles, packedLayerRemapTiles, packedLayerRemapQuads;
    private int geometryPageBytes = GEOMETRY_MODE.pageBytes;
    private boolean geometryPageLimitChecked;
    private long geometryPlanRevision = -1;
    private long materialGeneration = -1;
    private volatile int translucentDrawCalls;
    private volatile int classicTranslucentDrawCalls;
    private volatile int oitStageMask;
    private volatile long renderedTexturedQuads;
    private volatile long renderedDetailQuads;
    private volatile long renderedCutoutQuads;
    private volatile long renderedTranslucentQuads;
    private final AtomicLong generation = new AtomicLong();
    private volatile TileInput input = new TileInput(0, List.of(), Set.of(), Set.of());
    private final ConcurrentLinkedQueue<Set<LodNodeKey>> invalidations = new ConcurrentLinkedQueue<>();
    private volatile int renderDistanceBlocks = 1024;
    private volatile boolean closed;
    private long residentGeneration;
    private boolean registered;
    private VulkanVisibility gpuVisibility;
    private boolean gpuVisibilityAttempted;
    private VulkanSsao ssao;
    private GpuBuffer disabledAo;
    private boolean ssaoAttempted;
    private volatile boolean ssaoEnabled = true;
    private volatile int ssaoStrength = 50;
    private String ssaoFailure = "";
    private boolean gpuCullingEnabled = !Boolean.getBoolean("farfield.disableGpuCulling");
    private boolean secondPassOcclusionEnabled = !Boolean.getBoolean("farfield.disableSecondPassOcclusion");
    private boolean staticReuseEnabled = true;
    private boolean framePayloadCacheEnabled = !Boolean.getBoolean("farfield.disableFramePayloadCache");
    private String gpuFallbackReason = "not initialized";
    private List<LodNodeKey> gpuOrder = List.of();
    private List<ResidentMesh> gpuResidentOrder = List.of();
    private List<LayoutBatch> gpuLayout = List.of();
    private List<Batch> gpuBatches = List.of();
    private List<VulkanVisibility.Candidate> gpuCandidates = List.of();
    private int gpuPartCount;
    private int gpuCoveredChunks;
    private long residentRevision;
    private long geometryRevision;
    private long gpuOrderRevision = -1;
    private long coverageInputRevision = -1, coverageResidentRevision = -1;
    private long preparedInputRevision = -1;
    private Set<LodNodeKey> candidateKeys = Set.of(), desiredRoots = Set.of();
    private boolean pendingUploads = true;
    private boolean hotRestoreUploads;
    private final Set<LodNodeKey> debugEvicted = new HashSet<>();
    private final ConcurrentLinkedQueue<LodNodeKey> streamingFeedback = new ConcurrentLinkedQueue<>();
    private MappableRingBuffer frameStream;
    private MappableRingBuffer readinessStream;
    private final IdentityHashMap<GpuBuffer, GpuFramePayload> gpuFramePayloads = new IdentityHashMap<>();
    private long framePayloadCacheHits, framePayloadWrites;
    private SodiumBridge.ReadinessSnapshot cachedSodiumReadiness;
    private FrameReadinessCache cachedReadinessPages;
    private FrameReadinessCache clippedReadinessPages;
    private final IdentityHashMap<RenderTile, int[]> tileReadinessMasks = new IdentityHashMap<>();
    private long tileReadinessHits, tileReadinessMisses;
    private CachedFramePreparation cachedGpuFramePreparation;
    private long staticSceneEpoch;
    private long framePreparationCacheHits;
    private boolean frameStreamUsed;
    private volatile int residentTileCount;
    private volatile int renderedTileCount;
    private volatile int renderedCoarseTileCount;
    private volatile int renderedCoveredChunks;
    private volatile int drawCalls;
    private volatile int deferredTiles;
    private volatile long residentBytes;
    private volatile long allocatedArenaBytes;
    private volatile long uploadedBytesLastFrame;
    private volatile long uploadedBytesTotal;
    private volatile long uploadCallsTotal;
    private volatile long budgetDeferrals;
    private volatile long budgetReclaims;
    private volatile long residentQuads;
    private volatile long prepareNanosLastFrame;
    private volatile long drawNanosLastFrame;
    private volatile String activeFingerprint = fingerprint(List.of());
    private volatile String frameFingerprint = "nodes=0;quads=0;fnv64=0";
    private volatile PreparedFrame fingerprintFrame;
    private boolean activeFingerprintDirty;
    private volatile boolean indirectActive;

    /** Register this static listener on the mod event bus. */
    public static void registerPipelines(RegisterRenderPipelinesEvent event) {
        for (RenderPipeline pipeline : COMPACT_PIPELINES) event.registerPipeline(pipeline);
        for (RenderPipeline pipeline : EXPANDED_PIPELINES) event.registerPipeline(pipeline);
    }

    /** Register once on NeoForge.EVENT_BUS. */
    public void register(IEventBus gameBus) {
        if (registered) {
            throw new IllegalStateException("LOD renderer is already registered");
        }
        registered = true;
        gameBus.addListener(this::extract);
        gameBus.addListener(this::prepare);
        gameBus.addListener(this::draw);
        gameBus.addListener(this::drawOit);
        gameBus.addListener(this::drawClassic);
        gameBus.addListener(this::beginFrame);
        gameBus.addListener(this::endFrame);
        gameBus.addListener(this::extendDistanceFog);
    }

    public synchronized void setTiles(List<RenderTile> tiles) {
        setTiles(tiles, tiles.stream().map(RenderTile::key).collect(java.util.stream.Collectors.toSet()));
    }

    /** Candidate streaming and CPU fallback cut are distinct from GPU hierarchy decisions. */
    public synchronized void setTiles(List<RenderTile> tiles, Set<LodNodeKey> desiredKeys) {
        setTiles(tiles, desiredKeys, tiles.stream().map(RenderTile::key).collect(java.util.stream.Collectors.toSet()));
    }

    public synchronized void setTiles(List<RenderTile> tiles, Set<LodNodeKey> desiredKeys, Set<LodNodeKey> knownDiskKeys) {
        if (!closed) {
            List<RenderTile> immutable = List.copyOf(tiles);
            Set<LodNodeKey> desired = Set.copyOf(desiredKeys);
            Set<LodNodeKey> known = Set.copyOf(knownDiskKeys);
            if (sameTiles(input.tiles(), immutable) && input.desiredKeys().equals(desired) && input.knownDiskKeys().equals(known)) return;
            input = new TileInput(input.revision() + 1, immutable, desired, known);
        }
    }

    /** Invalidate stale geometry without flushing unrelated coverage or GPU pages. */
    public synchronized void invalidateNodes(Set<LodNodeKey> keys) {
        if (keys.isEmpty()) return;
        Set<LodNodeKey> removed = Set.copyOf(keys);
        invalidations.add(removed);
        List<RenderTile> retained = input.tiles().stream().filter(tile -> !removed.contains(tile.key())).toList();
        Set<LodNodeKey> desired = input.desiredKeys().stream().filter(key -> !removed.contains(key))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        input = new TileInput(input.revision() + 1, retained, desired, input.knownDiskKeys());
    }

    public void setRenderDistanceBlocks(int distance) {
        renderDistanceBlocks = Math.max(16, distance);
    }

    public void setSsao(boolean enabled, int strength) {
        if(ssaoEnabled!=enabled||ssaoStrength!=Math.clamp(strength,0,100)){
            cachedGpuFramePreparation=null;staticSceneEpoch++;
        }
        ssaoEnabled = enabled;
        ssaoStrength = Math.clamp(strength, 0, 100);
    }
    public void setGpuBudgetMiB(int budget) {
        if (System.getProperty("farfield.gpuBudgetMiB") != null) return; // diagnostic override
        long next = GeometryMode.budgetBytes(Integer.toString(Math.clamp(budget, 8, 128)));
        if (next == maxArenaBytes) return;
        maxArenaBytes = next;
        residentBudgetBytes = next * 3 / 4;
        if (allocatedArenaBytes > next || geometryPageBytes > next / 2) clear();
    }
    public void setLodPixels(int pixels) {
        if (System.getProperty("farfield.lodPixels") != null) return; // diagnostic override
        int next=Math.clamp(pixels,8,512);
        if(lodPixels!=next){cachedGpuFramePreparation=null;staticSceneEpoch++;}
        lodPixels = next;
        if (gpuVisibility != null) gpuVisibility.setScreenPixels(lodPixels);
    }

    public Map<String, Object> debugSsao() {
        RenderSystem.assertOnRenderThread();
        var result = new LinkedHashMap<String, Object>();
        result.put("enabled", ssaoEnabled); result.put("strength", ssaoStrength);
        result.put("initializationFailure", ssaoFailure);
        if (ssao != null) result.putAll(ssao.diagnostics());
        return Map.copyOf(result);
    }

    private void extendDistanceFog(ViewportEvent.RenderFog event) {
        if (closed || input.tiles().isEmpty()) {
            return;
        }
        // This event runs before Sodium captures FogParameters at setupFog's
        // return. Both renderers therefore see the same ordinary distance fog.
        // 26.3 also has default atmospheric environmental fog ending at 1024
        // blocks. The shader takes max(environmental, distance) fog, so extending
        // only renderDistanceEnd would still hide every more distant LOD pixel.
        var fog = event.getFogData();
        float end = Math.max(fog.renderDistanceEnd, renderDistanceBlocks);
        fog.renderDistanceStart = Math.max(fog.renderDistanceStart, end * 0.9f);
        fog.renderDistanceEnd = end;
        var mc = Minecraft.getInstance();
        boolean weatherOrBoss = mc.level == null || mc.level.getRainLevel(event.getPartialTick()) > 0.0f
                || mc.level.getThunderLevel(event.getPartialTick()) > 0.0f || mc.gui.hud.getBossOverlay().shouldCreateWorldFog();
        fog.environmentalEnd = DistanceFog.environmentalEnd(event.getEnvironment() instanceof AtmosphericFogEnvironment,
                weatherOrBoss, fog.environmentalStart, fog.environmentalEnd, end);
    }

    /** Invalidates old-world snapshots immediately; GPU disposal stays on the render thread. */
    public synchronized void clear() {
        input = new TileInput(input.revision() + 1, List.of(), Set.of(), Set.of());
        invalidations.clear();
        generation.incrementAndGet();
        renderedTileCount = 0;
        if (RenderSystem.isOnRenderThread()) {
            releaseResources();
            residentGeneration = generation.get();
        }
    }

    /** Spend a bounded startup burst on already validated, premeshed terrain. */
    public void prioritizeInitialUpload(Map<LodNodeKey,RenderTile> tiles,
                                        Map<LodNodeKey,PackedGeometry> packed,HotGpuTopology topology) {
        prepackedGeometry.clear();
        hotPackedBytes=0;
        pendingHotTopology=topology;
        if (GEOMETRY_MODE == GeometryMode.COMPACT) for (var entry : packed.entrySet()) {
            RenderTile tile = tiles.get(entry.getKey());
            if (tile != null && entry.getValue().quads() == tile.mesh().quadCount()) {
                prepackedGeometry.put(tile.mesh(), entry.getValue());
                hotPackedBytes+=entry.getValue().bytes();
            }
        }
        hotRestoreUploads=true; pendingUploads=true;
    }
    public boolean initialUploadComplete() { return !hotRestoreUploads; }
    public boolean allUploadsCompleteForTelemetry() { return !pendingUploads; }

    private int selectGeometryPageBytes() {
        int supported=Math.min(VulkanGeometryLimits.pageBytes(GEOMETRY_MODE),
                (int)Long.highestOneBit(maxArenaBytes/2));
        // Larger Vulkan pages remove an entire set of draw submissions for a
        // large hot window. Small and cold worlds keep the old 32 MiB ceiling.
        return hotPackedBytes>32L*1024*1024?supported:Math.min(supported,32*1024*1024);
    }

    /** Populate immutable world geometry while the loading transition is still active. */
    public void preloadHotGeometry() {
        RenderSystem.assertOnRenderThread();
        if(closed||!hotRestoreUploads||GEOMETRY_MODE!=GeometryMode.COMPACT)return;
        var tiles=input.tiles();
        for(RenderTile tile:tiles) {
            if(tile.mesh().quadCount()>0&&!prepackedGeometry.containsKey(tile.mesh()))return;
            for(String key:tile.mesh().materialKeys())if(!key.isEmpty()&&!MaterialResolver.prepare(key))return;
        }
        if(!geometryPageLimitChecked) {
            geometryPageLimitChecked=true;
            geometryPageBytes=selectGeometryPageBytes();
            geometryPlans.setPageBytes(geometryPageBytes);
        }
        materialGeneration=MaterialResolver.generation();
        residentGeneration=generation.get();
        long started=System.nanoTime();
        bulkUpload=new BulkUpload();
        try {
            for(RenderTile tile:tiles) {
                QuadMesh mesh=tile.mesh();
                if(residents.containsKey(tile.key()))continue;
                if(mesh.quadCount()==0) {
                    residents.put(tile.key(),new ResidentMesh(tile,List.of(),null,0,0,0,0,0));
                    residentRevision++;
                    continue;
                }
                PackedGeometry packed=prepackedGeometry.get(mesh);
                if(packed==null||residentBytes+packed.bytes()>residentBudgetBytes)break;
                UploadResult uploaded=uploadPacked(tile,packed,null);
                if(uploaded==null)break;
                residents.put(tile.key(),uploaded.resident());
                residentBytes+=uploaded.resident().bytes();
                residentQuads+=mesh.quadCount();
                residentRevision++;geometryRevision++;
            }
            bulkUpload.flush();
        } finally {bulkUpload=null;}
        pendingUploads=residents.size()!=tiles.size();
        if(!pendingUploads)hotRestoreUploads=false;
        activeFingerprintDirty=true;
        materials.uploadPending();
        FarField.LOGGER.info("FarField loading-transition GPU preupload: {} / {} tiles, {} quads, {} ms",
                residents.size(),tiles.size(),residentQuads,(System.nanoTime()-started)/1e6);
    }

    @Override
    public void close() {
        closed = true;
        clear();
    }

    public int residentTileCount() { return residentTileCount; }
    public int renderedTileCount() { return renderedTileCount; }
    public int renderedCoarseTileCount() { return renderedCoarseTileCount; }
    public int renderedCoveredChunks() { return renderedCoveredChunks; }
    /** Read-only coverage diagnostics; includes known empty nodes omitted from draw counts. */
    public Set<LodNodeKey> debugActiveCut() {
        RenderSystem.assertOnRenderThread();
        return Set.copyOf(activeCut);
    }
    public long residentBytes() { return residentBytes; }
    public int drawCalls() { return drawCalls; }
    public int deferredTiles() { return deferredTiles; }
    public long allocatedArenaBytes() { return allocatedArenaBytes; }
    public long uploadedBytesLastFrame() { return uploadedBytesLastFrame; }
    public long uploadedBytesTotal() { return uploadedBytesTotal; }
    public long uploadCallsTotal() { return uploadCallsTotal; }
    /** Budget-refused upload/allocation attempts, including attempts later satisfied by reclamation. */
    public long budgetDeferrals() { return budgetDeferrals; }
    /** Entire hierarchy roots reclaimed specifically to make room for nearer geometry. */
    public long budgetReclaims() { return budgetReclaims; }
    public long residentQuads() { return residentQuads; }
    public long expandedEquivalentBytes() { return residentQuads * GeometryMode.EXPANDED.bytesPerQuad; }
    public int materialDescriptorCount() { return materials.size(); }
    public long materialOverflowCount() { return materials.overflowFaces(); }
    public long materialMissingCount() { return materials.missingFaces(); }
    public long materialTableBytes() { return materials.allocatedBytes(); }
    public int translucentDrawCalls() { return translucentDrawCalls; }
    public int classicTranslucentDrawCalls() { return classicTranslucentDrawCalls; }
    /** Actual draw submissions this frame: depth bounds=1, transmittance=2, accumulation=4. */
    public int oitStageMask() { return oitStageMask; }
    /** Visible submitted quads, before per-fragment Sodium masks and alpha rejection. */
    public long renderedTexturedQuads() { return renderedTexturedQuads; }
    /** Visible submitted native-detail quads, before per-fragment native coverage/alpha rejection. */
    public long renderedDetailQuads() { return renderedDetailQuads; }
    public long renderedCutoutQuads() { return renderedCutoutQuads; }
    public long renderedTranslucentQuads() { return renderedTranslucentQuads; }
    public String geometryMode() { return GEOMETRY_MODE.property; }
    public long gpuBudgetBytes() { return maxArenaBytes; }
    public long debugGeneration() { return generation.get(); }
    public long prepareNanosLastFrame() { return prepareNanosLastFrame; }
    public long drawNanosLastFrame() { return drawNanosLastFrame; }
    public String debugInputFingerprint() { return fingerprint(input.tiles()); }
    public String debugActiveFingerprint() { updateActiveFingerprint(); return activeFingerprint; }
    public String debugFrameFingerprint() {
        PreparedFrame frame = fingerprintFrame;
        if (frame == null) return "nodes=0;quads=0;fnv64=0";
        String cached = frameFingerprint;
        if (cached != null) return cached;
        String computed = fingerprintFrame(frame);
        if (fingerprintFrame == frame) frameFingerprint = computed;
        return computed;
    }
    public void resetUploadStats() {
        RenderSystem.assertOnRenderThread();
        uploadedBytesTotal = 0;
        uploadCallsTotal = 0;
        budgetDeferrals = 0;
        budgetReclaims = 0;
        framePayloadCacheHits = framePayloadWrites = 0;
        tileReadinessHits = tileReadinessMisses = 0;
    }
    public void resetGpuTimings() {
        RenderSystem.assertOnRenderThread();
        if (gpuVisibility != null) gpuVisibility.resetTimings();
    }
    public boolean indirectActive() { return indirectActive; }

    public void setGpuCullingEnabled(boolean enabled) {
        RenderSystem.assertOnRenderThread();
        if(gpuCullingEnabled!=enabled){cachedGpuFramePreparation=null;staticSceneEpoch++;}
        gpuCullingEnabled = enabled;
    }
    /** Fixed-scene probe: the final pass only prunes members of the original cut. */
    public void setSecondPassOcclusionEnabled(boolean enabled) {
        RenderSystem.assertOnRenderThread();
        if(secondPassOcclusionEnabled!=enabled){cachedGpuFramePreparation=null;staticSceneEpoch++;}
        secondPassOcclusionEnabled = enabled;
    }
    /** Isolated same-scene comparison switch; the production path defaults to reuse. */
    public void setStaticReuseEnabled(boolean enabled) {
        RenderSystem.assertOnRenderThread();
        staticReuseEnabled=enabled;
    }

    /** Fixed-scene probe: compare ring-slot reuse with the full host upload. */
    public void setFramePayloadCacheEnabled(boolean enabled) {
        RenderSystem.assertOnRenderThread();
        framePayloadCacheEnabled = enabled;
        if (!enabled) gpuFramePayloads.clear();
    }

    /** Completed GPU requests only. Client streaming validates them against the current disk index. */
    public List<LodNodeKey> drainStreamingRequests() {
        Set<LodNodeKey> result = new java.util.LinkedHashSet<>();
        LodNodeKey key;
        while ((key = streamingFeedback.poll()) != null) result.add(key);
        return List.copyOf(result);
    }

    /** Probe: force a real missing GPU node until its GPU request is read back. */
    public boolean debugEvictGpuNode(LodNodeKey key) {
        RenderSystem.assertOnRenderThread();
        if (!input.knownDiskKeys().contains(key)) return false;
        ResidentMesh resident = residents.remove(key);
        if (resident == null) return false;
        retire(resident); debugEvicted.add(key); activeFingerprintDirty = true;
        return true;
    }

    /** Completed GPU counters, read without waiting from fenced frame slots. */
    public Map<String, Object> debugGpuCulling() {
        RenderSystem.assertOnRenderThread();
        var result = new LinkedHashMap<String, Object>();
        var counts = gpuVisibility == null ? new VulkanVisibility.Counts(0, 0, 0, 0, 0, 0, 0, 0) : gpuVisibility.counts();
        result.put("active", gpuCullingEnabled && gpuVisibility != null && gpuVisibility.frames() > 0
                && gpuVisibility.preparationFailure().isEmpty());
        result.put("dispatches", gpuVisibility == null ? 0L : gpuVisibility.dispatches());
        result.put("candidates", (int) counts.tested());
        result.put("visible", (int) counts.visible());
        result.put("frustumRejected", (int) counts.frustumRejected());
        result.put("hizRejected", (int) counts.occlusionRejected());
        result.put("hizBytes", gpuVisibility == null ? 0L : gpuVisibility.pyramidBytes());
        result.put("hierarchy", gpuCullingEnabled && gpuVisibility != null && gpuVisibility.frames() > 0);
        result.put("secondPassOcclusion", secondPassOcclusionEnabled);
        result.put("framePayloadCache", framePayloadCacheEnabled);
        result.put("framePayloadCacheHits", framePayloadCacheHits);
        result.put("framePayloadWrites", framePayloadWrites);
        result.put("framePreparationCacheHits", framePreparationCacheHits);
        result.put("tileReadinessHits", tileReadinessHits);
        result.put("tileReadinessMisses", tileReadinessMisses);
        result.put("gpuPartCount", gpuPartCount);
        result.put("geometryPageBytes", geometryPageBytes);
        result.put("geometryArenaCount", arenas.size());
        result.put("selectedNodes", (int) counts.selectedNodes());
        result.put("selectedCoarse", (int) counts.selectedCoarse());
        result.put("hierarchyRejected", (int) counts.hierarchyRejected());
        result.put("completeParents", (int) counts.completeParents());
        result.put("fallbackReason", gpuFallbackReason);
        if (gpuVisibility != null) result.putAll(gpuVisibility.diagnostics());
        return Map.copyOf(result);
    }

    private void beginFrame(RenderFrameEvent.Pre event) {
        long newMaterialGeneration = MaterialResolver.generation();
        if (newMaterialGeneration != materialGeneration) {
            // Preserve CPU input, but never interpret old atlas UVs or material IDs
            // against resources installed by a later reload.
            generation.incrementAndGet();
            materialGeneration = newMaterialGeneration;
        }
        long current = generation.get();
        if (residentGeneration != current) {
            releaseResources();
            residentGeneration = current;
        }
        applyInvalidations();
        if (!closed) {
            if (disabledAo == null) disabledAo = VulkanSsao.createDisabledData();
            if (ssaoEnabled && !ssaoAttempted) {
                ssaoAttempted = true;
                try { ssao = VulkanSsao.create(); }
                catch (RuntimeException | LinkageError failure) {
                    ssaoFailure = failure.toString();
                    FarField.LOGGER.warn("FarField SSAO unavailable; retaining terrain rendering", failure);
                }
            }
            if (ssao != null) ssao.beginFrame();
        }
        if (gpuVisibility != null) for (LodNodeKey key : gpuVisibility.drainStreamingRequests()) {
            if (debugEvicted.remove(key)) pendingUploads = true;
            if (input.knownDiskKeys().contains(key) && streamingFeedback.size() < 1024) streamingFeedback.add(key);
        }
        if (gpuCullingEnabled && !gpuVisibilityAttempted && !closed) {
            gpuVisibilityAttempted = true;
            try {
                gpuVisibility = VulkanVisibility.create();
                if (gpuVisibility != null) gpuVisibility.setScreenPixels(lodPixels);
                gpuFallbackReason = gpuVisibility == null ? "native Vulkan compute/indirect unavailable" : "";
            } catch (RuntimeException | LinkageError failure) {
                gpuFallbackReason = failure.toString();
                FarField.LOGGER.error("FarField native GPU visibility unavailable; keeping CPU rendering", failure);
            }
        }
        renderedTileCount = 0;
        renderedCoarseTileCount = 0;
        renderedCoveredChunks = 0;
        drawCalls = 0;
        translucentDrawCalls = 0;
        classicTranslucentDrawCalls = 0;
        oitStageMask = 0;
        renderedTexturedQuads = renderedDetailQuads = renderedCutoutQuads = renderedTranslucentQuads = 0;
        uploadedBytesLastFrame = 0;
        prepareNanosLastFrame = 0;
        drawNanosLastFrame = 0;
        fingerprintFrame = null;
        frameFingerprint = "nodes=0;quads=0;fnv64=0";
        deferredTiles = 0;
    }

    private void endFrame(RenderFrameEvent.Post event) {
        if (gpuVisibility != null) gpuVisibility.endFrame();
        if (frameStreamUsed && frameStream != null) {
            // Vanilla's three-buffer ring supplies fences before CPU reuse.
            // Creating a fence here is safe: the opaque pass has been closed.
            frameStream.rotate();
            readinessStream.rotate();
            frameStreamUsed = false;
        }
    }

    private void extract(ExtractLevelRenderStateEvent event) {
        // Read the generation first: a concurrent clear must never label an old
        // tile list with the new world's generation.
        long snapshotGeneration = generation.get();
        TileInput published = input;
        List<RenderTile> currentTiles = closed ? List.of() : published.tiles();
        event.getRenderState().setRenderData(SNAPSHOT,
                new Snapshot(snapshotGeneration, published.revision(), event.getLevel(), currentTiles, published.desiredKeys(), published.knownDiskKeys()));
        if (currentTiles.isEmpty()) {
            return;
        }
        // The streaming window admits roots whose nearest face is within the
        // configured radius. Two root spans cover the farthest corner in 3D;
        // the final margin matches the former dynamic far-plane padding.
        float farPlane = Math.max(MINIMUM_FAR_PLANE,
                renderDistanceBlocks + 2.0f * (16 << GpuHierarchy.ROOT_LEVEL) + 512.0f);
        extendFarPlane(event.getRenderState().cameraRenderState, farPlane,
                RenderSystem.getDevice().getDeviceInfo().isZZeroToOne());
    }

    /** Extend the shared depth projection, preserving FOV, near plane and camera bob. */
    static void extendFarPlane(CameraRenderState camera, float farPlane, boolean zeroToOne) {
        Matrix4f projection = camera.projectionMatrix;
        if (camera.isPanoramicMode || farPlane <= camera.depthFar
                || projection.m23() != -1.0f || projection.m33() != 0.0f) {
            return;
        }
        var depth = ReverseZProjection.extend(projection.m22(), projection.m32(), camera.depthFar, farPlane, zeroToOne);
        if (depth == null) {
            return;
        }
        projection.m22(depth.m22());
        projection.m32(depth.m32());
        camera.depthFar = farPlane;
    }

    private void prepare(PrepareRenderBuffersEvent event) {
        long start = System.nanoTime();
        try {
            prepareFrame(event);
        } finally {
            prepareNanosLastFrame = System.nanoTime() - start;
        }
    }

    /** Geometry-to-batch order and GPU candidate commands change only with resident geometry. */
    private void rebuildGpuLayout() {
        Map<BatchKey, List<LayoutPart>> grouped = new LinkedHashMap<>();
        int limit = Math.min(gpuOrder.size(), MAX_DRAW_TILES);
        Set<Long> columns = new HashSet<>();
        for (int nodeIndex = 0; nodeIndex < limit; nodeIndex++) {
            ResidentMesh resident = gpuResidentOrder.get(nodeIndex);
            if (resident == null || resident.bytes() == 0) continue;
            LodNodeKey key = gpuOrder.get(nodeIndex);
            for (int dz = 0; dz < key.spanChunks(); dz++) for (int dx = 0; dx < key.spanChunks(); dx++)
                columns.add(((long) (key.originChunkX() + dx) << 32) | Integer.toUnsignedLong(key.originChunkZ() + dz));
            for (MeshPart part : resident.parts()) {
                grouped.computeIfAbsent(part.batchKey(), ignored -> new ArrayList<>())
                        .add(new LayoutPart(nodeIndex, part,
                                GEOMETRY_MODE.firstVertex(part.offset(), part.rectangle(), part.detailAttributes()),
                                part.quadCount() * 6, instanceFlags(resident.tile().key(), part)));
            }
        }
        List<LayoutBatch> layout = new ArrayList<>(grouped.size());
        List<Batch> batches = new ArrayList<>(grouped.size());
        List<VulkanVisibility.Candidate> candidates = new ArrayList<>();
        int maxDrawsPerBatch = VulkanVisibility.maxDrawsPerBatch(
                RenderSystem.getDevice().getDeviceInfo().limits().maxDrawIndirectDrawCount());
        int instance = 0;
        for (var entry : grouped.entrySet()) {
            List<LayoutPart> parts = entry.getValue();
            for (int start = 0; start < parts.size();) {
                int batchFirst = instance;
                int batchId = layout.size();
                int batchCapacity = Math.min(maxDrawsPerBatch, parts.size() - start);
                List<LayoutPart> batchParts = List.copyOf(parts.subList(start, start + batchCapacity));
                for (LayoutPart part : batchParts) {
                    candidates.add(new VulkanVisibility.Candidate(gpuOrder.get(part.nodeIndex()), part.vertexCount(),
                            part.firstVertex(), instance++, batchId, batchFirst, batchCapacity));
                }
                layout.add(new LayoutBatch(entry.getKey(), batchParts));
                batches.add(new Batch(entry.getKey().arena().buffer, batchFirst, batchCapacity,
                        entry.getKey().layerMask()));
                start += batchCapacity;
            }
        }
        gpuLayout = List.copyOf(layout);
        gpuBatches = List.copyOf(batches);
        gpuCandidates = List.copyOf(candidates);
        gpuPartCount = instance;
        gpuCoveredChunks = columns.size();
    }

    private void prepareFrame(PrepareRenderBuffersEvent event) {
        boolean profileHot = PROFILE_HOT_LOAD && hotRestoreUploads;
        long profileStarted = profileHot ? System.nanoTime() : 0;
        Snapshot snapshot = event.getLevelRenderState().getRenderData(SNAPSHOT);
        event.getLevelRenderState().setRenderData(PREPARED, null);
        applyInvalidations();
        if (closed || snapshot == null || snapshot.generation() != generation.get()
                || snapshot.revision() != input.revision()) {
            return;
        }
        RenderSystem.assertOnRenderThread();
        if (!geometryPageLimitChecked) {
            geometryPageLimitChecked = true;
            geometryPageBytes = selectGeometryPageBytes();
            geometryPlans.setPageBytes(geometryPageBytes);
            FarField.LOGGER.info("FarField geometry page: {} KiB (mode={})", geometryPageBytes / 1024, GEOMETRY_MODE.property);
        }
        if (geometryPlanRevision != snapshot.revision()) {
            Set<QuadMesh> currentMeshes = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
            for (RenderTile tile : snapshot.tiles()) currentMeshes.add(tile.mesh());
            geometryPlans.retain(currentMeshes);
            prepackedGeometry.keySet().retainAll(currentMeshes);
            geometryPlanRevision = snapshot.revision();
        }
        boolean inputChanged = preparedInputRevision != snapshot.revision();
        if (inputChanged) {
            tileReadinessMasks.clear();
            Set<LodNodeKey> nextCandidates = new HashSet<>(), nextRoots = new HashSet<>();
            for (RenderTile tile : snapshot.tiles()) {
                nextCandidates.add(tile.key());
                nextRoots.add(rootOf(tile.key()));
            }
            candidateKeys = nextCandidates;
            desiredRoots = nextRoots;
            preparedInputRevision = snapshot.revision();
            if (residents.entrySet().removeIf(entry -> {
                if (desiredRoots.contains(rootOf(entry.getKey()))) return false;
                retire(entry.getValue());
                return true;
            })) {
                activeCut = activeCut.stream().filter(residents::containsKey)
                        .collect(java.util.stream.Collectors.toSet());
                discardEmptyArenas();
            }
        }

        CameraRenderState camera = event.getLevelRenderState().cameraRenderState;
        long uploadedBytes = 0;
        long uploadStart = System.nanoTime();
        long uploadByteBudget=hotRestoreUploads?HOT_UPLOAD_BYTES_PER_FRAME:UPLOAD_BYTES_PER_FRAME;
        long uploadTimeBudget=hotRestoreUploads?HOT_UPLOAD_NANOS_PER_FRAME:UPLOAD_NANOS_PER_FRAME;
        int materialDeferrals=0;
        // An octree overlap is an ancestor/descendant relation. Index the
        // current cut once; scanning every active node for each upload made a
        // hot snapshot's first frames quadratic in the resident count.
        // The client orders the desired cut near-to-far. Keep previous coverage
        // until every replacement needed by CoverageResolver is GPU-resident.
        bulkUpload = hotRestoreUploads && GEOMETRY_MODE == GeometryMode.COMPACT ? new BulkUpload() : null;
        try {
        if (inputChanged || pendingUploads) {
            Set<LodNodeKey> activeAncestors = new HashSet<>();
            for (var active : activeCut) {
                for (var ancestor = active;; ancestor = ancestor.parent()) {
                    activeAncestors.add(ancestor);
                    if (ancestor.level() == GpuHierarchy.ROOT_LEVEL) break;
                }
            }
            pendingUploads = false;
            for (RenderTile tile : snapshot.tiles()) {
                if (debugEvicted.contains(tile.key())) continue;
                ResidentMesh resident = residents.get(tile.key());
                if (tile.mesh().vertexCount() == 0) {
                    if (resident == null || resident.source() != tile.mesh()) {
                        if (resident != null) retire(resident);
                        residents.put(tile.key(), new ResidentMesh(tile, List.of(), null, 0, 0, 0, 0, 0));
                        residentRevision++;
                        activeFingerprintDirty = true;
                    }
                    // An empty mesh proves coverage and must participate in cut swaps.
                    continue;
                }
                if (resident == null || resident.source() != tile.mesh()) {
                    // Encoding and material remapping consume render-thread CPU as well as transfer bytes.
                    // Allow one successful tile even if it exceeds the soft time budget, so progress continues.
                    if (uploadedBytes > 0 && (uploadedBytes >= uploadByteBudget
                            || System.nanoTime() - uploadStart >= uploadTimeBudget)) {
                        deferredTiles++;
                        pendingUploads = true;
                        continue;
                    }
                    boolean materialsReady = true;
                    for (String key : tile.mesh().materialKeys()) {
                        if (!key.isEmpty() && !MaterialResolver.prepare(key)) { materialsReady = false; break; }
                    }
                    if (!materialsReady) { materialDeferrals++;deferredTiles++; pendingUploads = true; continue; }
                    PackedGeometry packed = prepackedGeometry.get(tile.mesh());
                    var geometryPlan = packed == null ? geometryPlans.get(tile.mesh()) : null;
                    long bytes = packed == null ? geometryPlan.bytes() : packed.bytes();
                    // Admit one oversize tile so it cannot starve, still within the arena cap.
                    if (uploadedBytes == 0 || uploadedBytes + bytes <= uploadByteBudget) {
                        boolean transition = activeAncestors.contains(tile.key()) && !activeCut.contains(tile.key());
                        for (var ancestor=tile.key();!transition&&ancestor.level()<GpuHierarchy.ROOT_LEVEL;){
                            ancestor=ancestor.parent();transition=activeCut.contains(ancestor);
                        }
                        long oldBytes = resident == null ? 0 : resident.bytes();
                        boolean withinBudget = transition || residentBytes + bytes - oldBytes <= residentBudgetBytes;
                        while (!withinBudget && reclaimDistantRoot(tile.key(), camera)) {
                            withinBudget = residentBytes + bytes - oldBytes <= residentBudgetBytes;
                        }
                        if (!withinBudget) budgetDeferrals++;
                        UploadResult uploaded = withinBudget ? packed == null
                                ? upload(tile, geometryPlan, resident) : uploadPacked(tile, packed, resident) : null;
                        while (withinBudget && uploaded == null && bytes <= maxArenaBytes
                                && reclaimDistantRoot(tile.key(), camera)) {
                            uploaded = packed == null ? upload(tile, geometryPlan, resident)
                                    : uploadPacked(tile, packed, resident);
                        }
                        if (uploaded != null) {
                            if (resident != null) {
                                if (uploaded.reused()) {
                                    residentBytes -= resident.bytes();
                                    residentQuads -= resident.source().quadCount();
                                } else {
                                    retire(resident);
                                }
                            }
                            resident = uploaded.resident();
                            residents.put(tile.key(), resident);
                            residentRevision++;
                            geometryRevision++;
                            activeFingerprintDirty = true;
                            residentBytes += bytes;
                            residentQuads += resident.source().quadCount();
                            uploadedBytes += bytes;
                        }
                    }
                    if (resident == null || resident.source() != tile.mesh()) {
                        deferredTiles++;
                        pendingUploads = true;
                    }
                }
            }
            if(!pendingUploads)hotRestoreUploads=false;
        }
        if (bulkUpload != null) {
            long flushStarted=profileHot?System.nanoTime():0;
            bulkUpload.flush();
            if(profileHot)bulkFlushNanosLastFrame=System.nanoTime()-flushStarted;
        }
        } finally { bulkUpload = null; }
        long profileUploadEnd=profileHot?System.nanoTime():0;
        if (coverageInputRevision != snapshot.revision() || coverageResidentRevision != residentRevision) {
            Set<LodNodeKey> resolved = coverageCache.resolve(snapshot.desiredKeys(), residents.keySet(), activeCut);
            if (!resolved.equals(activeCut)) activeFingerprintDirty = true;
            activeCut = resolved;
            coverageInputRevision = snapshot.revision();
            coverageResidentRevision = residentRevision;
            if (residents.entrySet().removeIf(entry -> {
                if (candidateKeys.contains(entry.getKey()) || activeCut.contains(entry.getKey())) return false;
                retire(entry.getValue());
                return true;
            })) discardEmptyArenas();
        }
        long profileCoverageEnd=profileHot?System.nanoTime():0;

        boolean useGpuCulling = gpuCullingEnabled && gpuVisibility != null;
        Map<BatchKey, List<LayoutPart>> dynamicGroups = useGpuCulling ? null : new LinkedHashMap<>();
        int visibleCount = 0, coarseCount = 0, coveredChunks = 0, maskTexels = 1;
        Set<Long> coveredColumns = useGpuCulling ? null : new HashSet<>();
        Set<LodNodeKey> preparedNodes = Set.of();
        long texturedQuads = 0, detailQuads = 0, cutoutQuads = 0, translucentQuads = 0;
        double readinessRadius = (event.getOptionsRenderState().renderDistance + 2) * 16.0;
        var sodiumReadiness = SodiumBridge.readinessSnapshot(snapshot.level());
        boolean readinessSourceChanged=!sodiumReadiness.sameSourceAs(cachedSodiumReadiness);
        boolean readinessChanged=!sodiumReadiness.sameReadinessAs(cachedSodiumReadiness);
        if(readinessSourceChanged) {
            SodiumBridge.drainReadinessChanges();
            var rawSource=sodiumReadiness;
            cachedReadinessPages = new FrameReadinessCache(snapshot.level().getMinSectionY(),
                    snapshot.level().getMaxSectionY(), rawSource::rawSectionMasks);
        } else if(cachedSodiumReadiness.revision()!=sodiumReadiness.revision()) {
            var changes=SodiumBridge.drainReadinessChanges();
            if(changes.all()||changes.columns().isEmpty())cachedReadinessPages.clear();
            else cachedReadinessPages.invalidateColumns(changes.columns());
        }
        if (readinessChanged) {
            tileReadinessMasks.clear();
            cachedSodiumReadiness = sodiumReadiness;
            var rawPages=cachedReadinessPages;
            var viewSnapshot=sodiumReadiness;
            clippedReadinessPages=new FrameReadinessCache(snapshot.level().getMinSectionY(),
                    snapshot.level().getMaxSectionY(),(chunkX,chunkZ,start)->{
                        int[] masks=rawPages.masks(chunkX,chunkZ,start);
                        viewSnapshot.clipToCamera(chunkX,chunkZ,start,masks,0);
                        return masks;
                    });
        } else sodiumReadiness=cachedSodiumReadiness;
        var readinessCache = clippedReadinessPages;
        if (useGpuCulling && gpuOrderRevision != geometryRevision) {
            gpuOrder = residents.entrySet().stream().filter(entry -> entry.getValue().bytes() != 0)
                    .map(Map.Entry::getKey).sorted(Comparator.comparingInt(LodNodeKey::level)
                    .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z)).toList();
            gpuResidentOrder = gpuOrder.stream().map(residents::get).toList();
            rebuildGpuLayout();
            gpuOrderRevision = geometryRevision;
        }
        List<FrameNode> frameNodes;
        CachedFramePreparation cached = cachedGpuFramePreparation;
        boolean stablePreparation=useGpuCulling && gpuPartCount != 0 && !pendingUploads && cached != null
                && cached.matches(snapshot, residentRevision, geometryRevision, gpuVisibility,
                        cachedSodiumReadiness, activeCut, event.getOptionsRenderState().renderDistance, camera);
        if (stablePreparation) {
            frameNodes = cached.nodes();
            preparedNodes = cached.preparedNodes();
            visibleCount = cached.visibleCount();
            coarseCount = cached.coarseCount();
            coveredChunks = gpuCoveredChunks;
            maskTexels = cached.maskTexels();
            deferredTiles = cached.deferredTiles();
            texturedQuads = cached.texturedQuads();
            detailQuads = cached.detailQuads();
            cutoutQuads = cached.cutoutQuads();
            translucentQuads = cached.translucentQuads();
            framePreparationCacheHits++;
        } else {
            staticSceneEpoch++;
            // The margin covers bob/hurt effects added later to the projection UBO.
            Matrix4f cullProjection = new Matrix4f(camera.projectionMatrix);
            cullProjection.m00(cullProjection.m00() / 1.1f);
            cullProjection.m11(cullProjection.m11() / 1.1f);
            Frustum frustum = new Frustum(camera.viewRotationMatrix, cullProjection);
            frustum.prepare(camera.pos.x, camera.pos.y, camera.pos.z);
            // Empty nodes still prove coverage to the GPU tree, but need no per-frame draw preparation.
            if (useGpuCulling) {
                if (gpuOrder.size() <= MAX_DRAW_TILES) preparedNodes = residents.keySet();
                else {
                    preparedNodes = new HashSet<>();
                    for (var entry : residents.entrySet()) if (entry.getValue().bytes() == 0) preparedNodes.add(entry.getKey());
                }
            }
            List<LodNodeKey> visibleKeys = useGpuCulling ? gpuOrder : activeCut.stream()
                    .sorted(Comparator.comparingDouble((LodNodeKey key) -> key.distanceSquaredTo(camera.pos.x, camera.pos.y, camera.pos.z))
                            .thenComparingInt(LodNodeKey::level).thenComparingInt(LodNodeKey::x)
                            .thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z)).toList();
            frameNodes = useGpuCulling
                    ? new ArrayList<>(java.util.Collections.nCopies(Math.min(gpuOrder.size(), MAX_DRAW_TILES), null))
                    : new ArrayList<>();
            for (int keyIndex = 0; keyIndex < visibleKeys.size(); keyIndex++) {
                LodNodeKey key = visibleKeys.get(keyIndex);
                ResidentMesh resident = useGpuCulling ? gpuResidentOrder.get(keyIndex) : residents.get(key);
                if (resident == null) {
                    continue;
                }
                RenderTile tile = resident.tile();
                if (resident.bytes() == 0) continue;
                double x = tile.chunkX() * 16.0, y = tile.minY(), z = tile.chunkZ() * 16.0;
                if (!useGpuCulling && !frustum.isVisible(resident.bounds().move(x, y, z))) {
                    continue;
                }
                if ((useGpuCulling ? keyIndex : visibleCount) >= MAX_DRAW_TILES) {
                    deferredTiles++;
                    continue;
                }
                if (useGpuCulling && gpuOrder.size() > MAX_DRAW_TILES) preparedNodes.add(key);
                // Query after Sodium has processed mesh builds/uploads. A loaded chunk
                // alone is insufficient, and underground sections need not be built.
                int[] sectionMasks = new int[0];
                int maskBase = 0;
                int area = key.spanChunks() * key.spanChunks();
                // Sodium uses a horizontal cylinder plus an independent Y bound;
                // the bridge checks each section's actual vertical readiness.
                if (key.distanceSquaredTo(camera.pos.x, camera.pos.z) <= readinessRadius * readinessRadius
                        && maskTexels + area <= MAX_MASK_TEXELS) {
                    sectionMasks = tileReadinessMasks.get(tile);
                    if (sectionMasks == null) {
                        sectionMasks = readinessForTile(readinessCache,tile);
                        tileReadinessMasks.put(tile, sectionMasks);
                        tileReadinessMisses++;
                    } else tileReadinessHits++;
                    if (sectionMasks.length > 0) {
                        maskBase = maskTexels;
                        maskTexels += area;
                    }
                }
                texturedQuads += resident.texturedQuads();
                detailQuads += resident.detailQuads();
                cutoutQuads += resident.cutoutQuads();
                translucentQuads += resident.translucentQuads();
                // Subtract in double precision before converting to GPU floats.
                boolean cpuSelected = !useGpuCulling || activeCut.contains(key)
                        && frustum.isVisible(resident.bounds().move(x, y, z));
                float relativeX = (float) (x - camera.pos.x);
                float relativeY = (float) (y - camera.pos.y);
                float relativeZ = (float) (z - camera.pos.z);
                FrameNode node = new FrameNode(resident, relativeX, relativeY, relativeZ,
                        sectionMasks, maskBase, cpuSelected);
                if (useGpuCulling) frameNodes.set(keyIndex, node);
                else {
                    int nodeIndex = frameNodes.size();
                    frameNodes.add(node);
                    for (MeshPart part : resident.parts()) {
                        dynamicGroups.computeIfAbsent(part.batchKey(), ignored -> new ArrayList<>())
                                .add(new LayoutPart(nodeIndex, part,
                                        GEOMETRY_MODE.firstVertex(part.offset(), part.rectangle(), part.detailAttributes()),
                                        part.quadCount() * 6, instanceFlags(key, part)));
                    }
                }
                visibleCount++;
                if (key.level() > 0) coarseCount++;
                if (!useGpuCulling) for (int dz = 0; dz < key.spanChunks(); dz++) for (int dx = 0; dx < key.spanChunks(); dx++)
                    coveredColumns.add(((long) (key.originChunkX() + dx) << 32) | Integer.toUnsignedLong(key.originChunkZ() + dz));
            }
            coveredChunks = useGpuCulling ? gpuCoveredChunks : coveredColumns.size();
            if (useGpuCulling && gpuPartCount != 0 && !pendingUploads)
                cachedGpuFramePreparation = new CachedFramePreparation(snapshot.revision(), residentRevision,
                        geometryRevision, snapshot.level(), gpuVisibility, cachedSodiumReadiness, activeCut,
                        event.getOptionsRenderState().renderDistance, camera.pos.x, camera.pos.y, camera.pos.z,
                        new Matrix4f(camera.viewRotationMatrix), new Matrix4f(camera.projectionMatrix),
                        frameNodes, preparedNodes, visibleCount, coarseCount, maskTexels, deferredTiles,
                        texturedQuads, detailQuads, cutoutQuads, translucentQuads);
        }
        residentTileCount = residents.size();
        uploadedBytesLastFrame = uploadedBytes;
        List<LayoutBatch> layout;
        if (useGpuCulling) layout = gpuLayout;
        else {
            layout = new ArrayList<>(dynamicGroups.size());
            for (var group : dynamicGroups.entrySet()) layout.add(new LayoutBatch(group.getKey(), group.getValue()));
        }
        if (layout.isEmpty()) {
            return;
        }
        GpuBuffer materialBuffer = materials.uploadPending();

        int count = useGpuCulling ? gpuPartCount : layout.stream().mapToInt(batch -> batch.parts().size()).sum();
        // Native visibility writes its own indirect commands. Keep CPU commands
        // only for the explicit CPU path; a failed native dispatch can draw the
        // retained layout directly without an otherwise redundant host upload.
        int commandBytes = useGpuCulling ? 0 : Math.multiplyExact(count, COMMAND_BYTES);
        int instanceBytes = Math.multiplyExact(count, INSTANCE_BYTES);
        int transitionBytes = Math.multiplyExact(count, 4);
        ensureFrameStream(Math.addExact(commandBytes + instanceBytes, transitionBytes));
        ensureReadinessStream(maskTexels * 16);
        GpuBuffer stream = frameStream.currentBuffer();
        GpuBuffer readiness = readinessStream.currentBuffer();
        List<Batch> batches = useGpuCulling ? gpuBatches : new ArrayList<>();
        if (!useGpuCulling) gpuFramePayloads.clear();
        GpuFramePayload previousPayload = useGpuCulling && framePayloadCacheEnabled ? gpuFramePayloads.get(stream) : null;
        boolean reusePayload = previousPayload != null
                && sameGpuFramePayload(previousPayload, readiness, layout, frameNodes, maskTexels, instanceBytes);
        if (reusePayload) framePayloadCacheHits++;
        else {
            try (GpuBufferSlice.MappedView mapped = stream.slice(0, commandBytes + instanceBytes + transitionBytes).map(false, true);
                 GpuBufferSlice.MappedView maskMapped = readiness.slice(0, maskTexels * 16L).map(false, true)) {
                long commandAddress = MemoryUtil.memAddress(mapped.data());
                long instanceAddress = commandAddress + commandBytes;
                MemoryUtil.memSet(instanceAddress + instanceBytes, 0, transitionBytes);
                ByteBuffer masks = maskMapped.data().order(ByteOrder.nativeOrder());
                masks.putLong(0).putLong(0); // Texel zero represents no native coverage.
                for (FrameNode node : frameNodes) {
                    if (node == null || node.sectionMasks().length == 0) continue;
                    int byteOffset = node.maskBase() * 16;
                    for (int word : node.sectionMasks()) {
                        masks.putInt(byteOffset, word);
                        byteOffset += 4;
                    }
                }
                int instance = 0;
                for (LayoutBatch group : layout) {
                    int batchFirst = instance;
                    for (LayoutPart geometry : group.parts()) {
                        FrameNode node = frameNodes.get(geometry.nodeIndex());
                        long data = instanceAddress + (long) instance * INSTANCE_BYTES;
                        if (commandBytes != 0) {
                            long command = commandAddress + (long) instance * COMMAND_BYTES;
                            MemoryUtil.memPutInt(command, node.cpuSelected() ? geometry.vertexCount() : 0);
                            MemoryUtil.memPutInt(command + 4, 1);
                            MemoryUtil.memPutInt(command + 8, geometry.firstVertex());
                            MemoryUtil.memPutInt(command + 12, instance);
                        }
                        MemoryUtil.memPutFloat(data, node.x());
                        MemoryUtil.memPutFloat(data + 4, node.y());
                        MemoryUtil.memPutFloat(data + 8, node.z());
                        MemoryUtil.memPutInt(data + 12, node.maskBase());
                        MemoryUtil.memPutInt(data + 16, geometry.instanceFlags());
                        instance++;
                    }
                    if (!useGpuCulling) batches.add(new Batch(group.key().arena().buffer, batchFirst, instance - batchFirst,
                            group.key().layerMask()));
                }
            }
            framePayloadWrites++;
            if (useGpuCulling && framePayloadCacheEnabled)
                gpuFramePayloads.put(stream, new GpuFramePayload(readiness, layout, frameNodes, maskTexels, instanceBytes));
        }
        frameStreamUsed = true;
        if(useGpuCulling&&pendingHotTopology!=null&&!pendingUploads) {
            gpuVisibility.primeTopology(pendingHotTopology,residents.keySet(),snapshot.knownDiskKeys(),residentRevision);
            pendingHotTopology=null;
        }
        Matrix4f view = new Matrix4f(camera.viewRotationMatrix);
        GpuBufferSlice transform = RenderSystem.getDynamicUniforms()
                .writeTransform(view);
        event.getLevelRenderState().setRenderData(PREPARED, new PreparedFrame(snapshot.generation(), snapshot.revision(), stream,
                commandBytes, instanceBytes, transform, readiness, materialBuffer, visibleCount, coarseCount, coveredChunks,
                texturedQuads, detailQuads, cutoutQuads, translucentQuads,
                List.copyOf(batches), layout, frameNodes, view,
                useGpuCulling ? gpuVisibility.prepare(gpuCandidates, preparedNodes, snapshot.knownDiskKeys(), batches.size(),
                        snapshot.revision(), residentRevision, camera.pos.x, camera.pos.y, camera.pos.z,
                        !Minecraft.getInstance().gameRenderer.useImprovedTransparency(),staticSceneEpoch,
                        Minecraft.getInstance().gameRenderer.mainRenderTarget().width,
                        Minecraft.getInstance().gameRenderer.mainRenderTarget().height,
                        staticReuseEnabled&&secondPassOcclusionEnabled) : null));
        if(profileHot)FarField.LOGGER.info("FARFIELD_HOT_FRAME scanUpload={} ms bulkFlush={} ms coverage={} ms frameTail={} ms residentQuads={} residentTiles={} transferCalls={} packedTiles={} layerRemapTiles={} layerRemapQuads={} materialDeferrals={} pendingModels={} projectionActive={} projectionQueue={} pending={}",
                (profileUploadEnd-profileStarted)/1e6,bulkFlushNanosLastFrame/1e6,
                (profileCoverageEnd-profileUploadEnd)/1e6,(System.nanoTime()-profileCoverageEnd)/1e6,
                residentQuads,residents.size(),uploadCallsTotal,packedUsedTiles,packedLayerRemapTiles,packedLayerRemapQuads,
                materialDeferrals,MaterialResolver.pendingCount(),TerrainWorkExecutor.projectionActive(),
                TerrainWorkExecutor.projectionQueued(),pendingUploads);
    }

    private void draw(RenderLevelStageEvent.AfterOpaqueBlocks event) {
        PreparedFrame frame = event.getLevelRenderState().getRenderData(PREPARED);
        GpuBufferSlice projection = RenderSystem.getProjectionMatrixBuffer();
        boolean computeAo = ssaoEnabled && ssaoStrength > 0 && ssao != null;
        if(frame!=null && projection!=null && staticReuseEnabled && secondPassOcclusionEnabled && frame.gpuFrame()!=null
                && gpuVisibility!=null) {
            var depth=VulkanPassHooks.depth(event.getRenderPass());
            if(depth!=null && (!computeAo||ssao.reuse(depth)) && gpuVisibility.canReuse(frame.gpuFrame(),depth)) {
                long start=System.nanoTime();
                try {drawFrame(event.getLevelRenderState(),event.getRenderPass(),SurfacePass.OPAQUE);}
                finally {drawNanosLastFrame+=System.nanoTime()-start;}
                return;
            }
        }
        if (frame != null && projection != null && (computeAo || frame.gpuFrame() != null && gpuVisibility != null)
                && VulkanPassHooks.afterClose(event.getRenderPass(), descriptor -> {
                    if (closed || frame.generation() != generation.get() || frame.revision() != input.revision()) return;
                    long start = System.nanoTime();
                    boolean dispatched = frame.gpuFrame() != null && gpuVisibility != null
                            && gpuVisibility.dispatch(frame.gpuFrame(), descriptor.depthAttachment().textureView(), projection, frame.transform());
                    if (computeAo || dispatched && secondPassOcclusionEnabled) {
                        // The exact GPU-selected cut writes current-frame opaque/cutout depth.
                        // Final compute may only cull that same cut, never switch parent/child geometry.
                        try (RenderPass depthPass = RenderSystem.getDevice().createCommandEncoder()
                                .createRenderPass(VulkanPassHooks.continuation(descriptor))) {
                            drawFrame(event.getLevelRenderState(), depthPass, SurfacePass.PRE_DEPTH);
                        }
                        if (dispatched && secondPassOcclusionEnabled)
                            gpuVisibility.dispatchFinal(frame.gpuFrame(), descriptor.depthAttachment().textureView(), projection, frame.transform());
                        if (computeAo) ssao.dispatch(descriptor.depthAttachment().textureView(), projection, ssaoStrength / 100.0f,
                                frame.gpuFrame() == null ? null : frame.gpuFrame().timing());
                    }
                    try (RenderPass resumed = RenderSystem.getDevice().createCommandEncoder()
                            .createRenderPass(VulkanPassHooks.continuation(descriptor))) {
                        drawFrame(event.getLevelRenderState(), resumed, SurfacePass.OPAQUE);
                    } finally { drawNanosLastFrame += System.nanoTime() - start; }
                })) return;
        long start = System.nanoTime();
        try {
            drawFrame(event.getLevelRenderState(), event.getRenderPass(), SurfacePass.OPAQUE);
        } finally {
            drawNanosLastFrame += System.nanoTime() - start;
        }
    }

    private void drawClassic(RenderLevelStageEvent.AfterTranslucentBlocks event) {
        drawTransparent(event.getLevelRenderState(), event.getRenderPass(), SurfacePass.CLASSIC);
    }

    private void drawOit(RenderLevelStageEvent.OitTranslucent event) {
        SurfacePass pass = switch (event.getOitStage()) {
            case DEPTH_BOUNDS -> SurfacePass.DEPTH_BOUNDS;
            case TRANSMITTANCE -> SurfacePass.TRANSMITTANCE;
            case ACCUMULATE -> SurfacePass.ACCUMULATE;
        };
        drawTransparent(event.getLevelRenderState(), event.getRenderPass(), pass);
    }

    private void drawTransparent(LevelRenderState state, RenderPass pass, SurfacePass surface) {
        long start = System.nanoTime();
        int before = drawCalls;
        try { drawFrame(state, pass, surface); }
        finally {
            int submitted = drawCalls - before;
            translucentDrawCalls += submitted;
            if (submitted > 0) {
                if (surface == SurfacePass.CLASSIC) classicTranslucentDrawCalls += submitted;
                else oitStageMask |= switch (surface) {
                    case DEPTH_BOUNDS -> 1;
                    case TRANSMITTANCE -> 2;
                    case ACCUMULATE -> 4;
                    default -> 0;
                };
            }
            drawNanosLastFrame += System.nanoTime() - start;
        }
    }

    private void drawFrame(LevelRenderState state, RenderPass pass, SurfacePass surface) {
        PreparedFrame frame = state.getRenderData(PREPARED);
        if (closed || frame == null || frame.generation() != generation.get() || frame.revision() != input.revision()) {
            return;
        }
        if (surface != SurfacePass.OPAQUE && surface != SurfacePass.PRE_DEPTH && frame.translucentQuads() == 0) return;
        VulkanGpuTimings.Ticket timing = frame.gpuFrame() == null ? null : frame.gpuFrame().timing();
        VulkanGpuTimings.Stage timingStage = switch (surface) {
            case OPAQUE -> VulkanGpuTimings.Stage.OPAQUE;
            case PRE_DEPTH -> VulkanGpuTimings.Stage.PRE_DEPTH;
            case CLASSIC -> VulkanGpuTimings.Stage.CLASSIC_TRANSLUCENCY;
            case DEPTH_BOUNDS -> VulkanGpuTimings.Stage.OIT_DEPTH_BOUNDS;
            case TRANSMITTANCE -> VulkanGpuTimings.Stage.OIT_TRANSMITTANCE;
            case ACCUMULATE -> VulkanGpuTimings.Stage.OIT_ACCUMULATION;
        };
        if (timing != null) timing.beginGraphics(pass, timingStage);
        var features = RenderSystem.getDevice().getDeviceInfo().features();
        int maxIndirectDraws = Math.max(1, RenderSystem.getDevice().getDeviceInfo().limits().maxDrawIndirectDrawCount());
        indirectActive = features.drawIndirect() && features.nonZeroFirstInstance();
        boolean gpuCommands = frame.gpuFrame() != null && frame.gpuFrame().dispatched;
        boolean canIndirect = gpuCommands || indirectActive && frame.commandBytes() != 0;
        GpuBuffer commandSource = gpuCommands ? frame.gpuFrame().commands() : frame.stream();
        pass.pushDebugGroup(() -> "FarField distant terrain " + surface);
        try {
            pass.setPipeline(RenderSystem.getCompiledPipeline(
                    (GEOMETRY_MODE == GeometryMode.COMPACT ? COMPACT_PIPELINES : EXPANDED_PIPELINES)[surface.ordinal()]));
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("DynamicTransforms", frame.transform());
            // RenderPearl texel-buffer bindings require the entire buffer, not a slice.
            pass.setUniform("SectionReadiness", frame.readiness());
            pass.setUniform("MaterialFaces", frame.materials());
            pass.setUniform("ExtraLayers", materials.extraBuffer());
            pass.setUniform("LodAo", ssao == null ? disabledAo : ssao.data(surface == SurfacePass.OPAQUE && ssaoEnabled));
            var mc = Minecraft.getInstance();
            var atlas = mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
            pass.setUniform("BlockAtlas", atlas.getTextureView(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR, true));
            pass.setUniform("ModelBakeAtlas", materials.bakedTexture(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR, false));
            pass.setUniform("Lightmap", mc.gameRenderer.levelLightmap(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            // OIT passes already carry DepthBoundsSampler/Coeff bindings from
            // OitRenderPassProvider; retain those game-owned targets and passes.
            pass.setVertexBuffer(1, frame.stream().slice(frame.commandBytes(), frame.instanceBytes()));
            GpuBufferSlice transitions = gpuCommands ? frame.gpuFrame().transitions().slice()
                    : frame.stream().slice(frame.commandBytes() + frame.instanceBytes(), frame.instanceBytes() / INSTANCE_BYTES * 4L);
            pass.setVertexBuffer(2, transitions);
            if (surface == SurfacePass.CLASSIC) {
                // Classic alpha sorts bounded transparent parts by view depth.
                // OIT handles intersecting faces without this ordering limit.
                for (ClassicDraw entry : classicDraws(frame)) {
                    if (!gpuCommands && !entry.cpuSelected()) continue;
                    bindGeometry(pass, entry.vertices());
                    if (gpuCommands) pass.drawIndirect(frame.gpuFrame().orderedCommands().slice((long) entry.instance() * COMMAND_BYTES, COMMAND_BYTES), 1);
                    else {
                        pass.setVertexBuffer(1, frame.stream().slice(
                                frame.commandBytes() + (long) entry.instance() * INSTANCE_BYTES, INSTANCE_BYTES));
                        pass.setVertexBuffer(2, transitions.buffer().slice(transitions.offset() + entry.instance() * 4L, 4));
                        pass.draw(entry.vertexCount(), 1, entry.firstVertex(), 0);
                    }
                    drawCalls++;
                }
            } else for (int batchIndex = 0; batchIndex < frame.batches().size(); batchIndex++) {
                Batch batch = frame.batches().get(batchIndex);
                int passMask = surface == SurfacePass.OPAQUE || surface == SurfacePass.PRE_DEPTH ? 1 : 2;
                if ((batch.layerMask() & passMask) == 0) continue;
                bindGeometry(pass, batch.vertices());
                if (gpuCommands && gpuVisibility.drawCount(frame.gpuFrame(), pass, batchIndex, batch.first(), batch.count())) {
                    drawCalls++;
                    continue;
                }
                if (canIndirect && features.multiDrawIndirect()) {
                    int end = batch.first() + batch.count();
                    for (int first = batch.first(); first < end;) {
                        int count = Math.min(maxIndirectDraws, end - first);
                        pass.drawIndirect(commandSource.slice((long) first * COMMAND_BYTES,
                                (long) count * COMMAND_BYTES), count);
                        first += count;
                        drawCalls++;
                    }
                } else {
                    for (int i = batch.first(); i < batch.first() + batch.count(); i++) {
                        LayoutPart geometry = frame.layout().get(batchIndex).parts().get(i - batch.first());
                        if (!gpuCommands && !frame.frameNodes().get(geometry.nodeIndex()).cpuSelected()) continue;
                        if (canIndirect) {
                            pass.drawIndirect(commandSource.slice((long) i * COMMAND_BYTES, COMMAND_BYTES), 1);
                        } else {
                            pass.setVertexBuffer(1, frame.stream().slice(
                                    frame.commandBytes() + (long) i * INSTANCE_BYTES, INSTANCE_BYTES));
                            pass.setVertexBuffer(2, transitions.buffer().slice(transitions.offset() + i * 4L, 4));
                            pass.draw(geometry.vertexCount(), 1, geometry.firstVertex(), 0);
                        }
                        drawCalls++;
                    }
                }
            }
            renderedTileCount = frame.tileCount();
            renderedCoarseTileCount = frame.coarseCount();
            renderedCoveredChunks = frame.coveredChunks();
            renderedTexturedQuads = frame.texturedQuads();
            renderedDetailQuads = frame.detailQuads();
            renderedCutoutQuads = frame.cutoutQuads();
            // Count actual transparency submission, not only opaque-pass filtering.
            if (surface != SurfacePass.OPAQUE && surface != SurfacePass.PRE_DEPTH) renderedTranslucentQuads = frame.translucentQuads();
            frameFingerprint = null;
            fingerprintFrame = frame;
        } finally {
            pass.popDebugGroup();
            if (timing != null) timing.endGraphics(pass, timingStage);
        }
        // Supplied game passes remain owned by Minecraft. Only the post-compute
        // LOAD continuation created by draw() is closed by FarField.
    }

    private static void bindGeometry(RenderPass pass, GpuBuffer vertices) {
        if (GEOMETRY_MODE == GeometryMode.COMPACT) {
            pass.setVertexBuffer(0, null);
            pass.setUniform("QuadRecords", vertices);
        } else pass.setVertexBuffer(0, vertices.slice());
    }

    private static List<ClassicDraw> classicDraws(PreparedFrame frame) {
        List<ClassicDraw> draws = new ArrayList<>();
        Matrix4f view = frame.view();
        for (int batchIndex = 0; batchIndex < frame.layout().size(); batchIndex++) {
            LayoutBatch group = frame.layout().get(batchIndex);
            int instance = frame.batches().get(batchIndex).first();
            for (LayoutPart geometry : group.parts()) {
                MeshPart part = geometry.part();
                if ((part.layerMask() & 2) != 0) {
                    FrameNode node = frame.frameNodes().get(geometry.nodeIndex());
                    double centerX = node.x() + part.centerX(), centerY = node.y() + part.centerY(), centerZ = node.z() + part.centerZ();
                    double depth = -(view.m02() * centerX + view.m12() * centerY + view.m22() * centerZ + view.m32());
                    draws.add(new ClassicDraw(group.key().arena().buffer, geometry.vertexCount(), geometry.firstVertex(),
                            instance, node.cpuSelected(), depth));
                }
                instance++;
            }
        }
        draws.sort(Comparator.comparingDouble(ClassicDraw::depth).reversed());
        return draws;
    }

    private static int instanceFlags(LodNodeKey key, MeshPart part) {
        return key.spanChunks()
                | (part.rectangle() ? GeometryEncoder.RECTANGLE_FLAG : 0)
                | (part.detailAttributes() ? GeometryEncoder.DETAIL_ATTRIBUTES_FLAG : 0);
    }

    private UploadResult upload(RenderTile tile, GeometryPlanCache.Plan geometryPlan, ResidentMesh previous) {
        QuadMesh mesh = tile.mesh();
        int[] words = remapMaterials(mesh);
        // A resource reload can change a state's render layer before its facts
        // finish rebaking. The immutable size plan is reusable only if the
        // remapped layers preserve its translucent partition boundaries.
        var packed = geometryPlan;
        int[] original = mesh.words();
        for (int i = 6; i < words.length; i += QuadMesh.WORDS_PER_QUAD) {
            if ((words[i] & (3 << 27)) != (original[i] & (3 << 27))) {
                packed = GeometryPlanCache.plan(words, GEOMETRY_MODE, geometryPageBytes);
                break;
            }
        }
        var plan = packed.parts();
        int[] quadOrder = packed.order();
        long requestedBytes = packed.bytes();
        if (requestedBytes > maxArenaBytes || requestedBytes > Integer.MAX_VALUE) {
            budgetDeferrals++;
            return null;
        }
        int partCount = plan.size();
        boolean reuse = previous != null && previous.parts().size() >= partCount && previous.bytes() >= requestedBytes;
        if (reuse) {
            for (int i = 0; i < partCount; i++) {
                if (previous.parts().get(i).bytes() < plan.get(i).bytes()) reuse = false;
            }
        }
        List<MeshPart> parts = new ArrayList<>(partCount);
        boolean success = false;
        boolean oldGeometryOverwritten = false;
        try {
            // Reserve every part before any write. Both budget exhaustion and an
            // allocation exception roll back every already-reserved new range.
            for (int i = 0; i < partCount; i++) {
                var planned = plan.get(i);
                int quads = planned.quadCount();
                int bytes = planned.bytes();
                Allocation allocation = reuse
                        ? new Allocation(previous.parts().get(i).arena(), previous.parts().get(i).offset()) : allocate(bytes);
                if (allocation == null) return null;
                int layerMask = GeometryEncoder.layerMask(words, quadOrder, planned.sourceQuad(), quads);
                float[] center=GeometryEncoder.partCenter(mesh,planned,quadOrder);
                parts.add(new MeshPart(allocation.arena(), allocation.offset(), quads, bytes,
                        planned.rectangle(), planned.detailAttributes(), layerMask,
                        new BatchKey(allocation.arena(), layerMask), center[0], center[1], center[2]));
            }
            int texturedQuads = 0, detailQuads = 0, cutoutQuads = 0, translucentQuads = 0;
            for (int i = 6; i < words.length; i += 8) {
                if ((words[i] & 65535) != 0) texturedQuads++;
                if ((words[i] & QuadMesh.DETAIL_FLAG) != 0) detailQuads++;
                int layer = (words[i] >>> 27) & 3;
                if (layer == 1) cutoutQuads++;
                if (layer == 2) translucentQuads++;
            }
            int sourceQuad = 0;
            for (MeshPart part : parts) {
                ByteBuffer data = MemoryUtil.memAlloc(part.bytes()).order(ByteOrder.nativeOrder());
                try {
                    if (GEOMETRY_MODE == GeometryMode.COMPACT) {
                        int end = sourceQuad + part.quadCount();
                        for (int quad = sourceQuad; quad < end; quad++)
                            GeometryEncoder.putCompact(data, words, quadOrder[quad], part.rectangle(), mesh);
                    } else {
                        int end = sourceQuad + part.quadCount();
                        for (int quad = sourceQuad; quad < end; quad++) GeometryEncoder.putExpanded(data, words, quad, mesh);
                    }
                    while (data.hasRemaining()) data.put((byte) 0); // Aligned tail of an odd rectangle run.
                    data.flip();
                    // Queued GPU copies obey RenderPearl's pass/copy barriers;
                    // equal/smaller rebuilds safely reuse old ranges without host overwrites.
                    if (reuse) oldGeometryOverwritten = true;
                    RenderSystem.getDevice().createCommandEncoder().writeToBuffer(
                            part.arena().buffer.slice(part.offset(), part.bytes()), data);
                    uploadedBytesTotal += part.bytes();
                    uploadCallsTotal++;
                } finally {
                    MemoryUtil.memFree(data);
                }
                sourceQuad += part.quadCount();
            }
            var bounds = mesh.bounds();
            UploadResult result = new UploadResult(new ResidentMesh(tile, List.copyOf(parts),
                    new AABB(bounds.minX(), bounds.minY(), bounds.minZ(), bounds.maxX(), bounds.maxY(), bounds.maxZ()),
                    requestedBytes, texturedQuads, detailQuads, cutoutQuads, translucentQuads), reuse);
            if (reuse) {
                for (int i = 0; i < previous.parts().size(); i++) {
                    MeshPart old = previous.parts().get(i);
                    int kept = i < parts.size() ? parts.get(i).bytes() : 0;
                    if (kept < old.bytes()) old.arena().free(old.offset() + kept, old.bytes() - kept);
                }
            }
            success = true;
            return result;
        } catch (RuntimeException | Error failure) {
            if (oldGeometryOverwritten && residents.remove(tile.key(), previous)) {
                // A failed queued copy cannot be advertised as intact old geometry.
                // Propagate the GPU failure; do not silently switch encoding modes.
                retire(previous);
                pendingUploads = true;
                activeCut = activeCut.stream().filter(key -> !key.equals(tile.key()))
                        .collect(java.util.stream.Collectors.toSet());
                updateActiveFingerprint();
            }
            throw failure;
        } finally {
            if (!success && !reuse) {
                for (MeshPart part : parts) part.arena().free(part.offset(), part.bytes());
                discardEmptyArenas();
            }
        }
    }

    /** Restore pre-encoded compact bytes, changing only local face IDs to this session's material table. */
    private UploadResult uploadPacked(RenderTile tile, PackedGeometry packed, ResidentMesh previous) {
        if (previous != null || ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN)
            return upload(tile, geometryPlans.get(tile.mesh()), previous);
        QuadMesh mesh = tile.mesh();
        String[] keys = mesh.materialKeys();
        int[] materialIds = new int[keys.length * 8];
        int[] materialLayers = new int[keys.length * 8];
        boolean changedLayer=false;
        for (var used : packed.usedMaterials()) {
            int local = used.token() >>> 3, face = used.token() & 7;
            if (local == 0 || local >= keys.length || face > 5) throw new IllegalArgumentException("Invalid hot material token");
            int id = materials.resolve(keys[local], face);
            materialIds[used.token()] = id;
            materialLayers[used.token()] = materials.layer(id);
            changedLayer |= materialLayers[used.token()] != used.layer();
        }
        int[] partMasks = new int[packed.parts().size()];
        int cutout=packed.cutoutQuads(),translucent=packed.translucentQuads();
        if (changedLayer) {
            packedLayerRemapTiles++;packedLayerRemapQuads+=mesh.quadCount();
            cutout=translucent=0;
            for(int index=0;index<packed.parts().size();index++) {
                PackedGeometry.Part part=packed.parts().get(index);
                ByteBuffer source=ByteBuffer.wrap(part.data()).order(ByteOrder.LITTLE_ENDIAN);
                int mask=0;
                for(int quad=0;quad<part.quadCount();quad++) {
                    int metadata=source.getInt(quad*part.stride()+part.metadataOffset());
                    int local=metadata&65535;
                    int layer=local==0?(metadata>>>27)&3
                            :materialLayers[(local<<3)|((metadata>>>24)&7)];
                    mask|=layer==2?2:1;
                    if(layer==1)cutout++;
                    if(layer==2)translucent++;
                }
                partMasks[index]=mask;
            }
        } else for(int index=0;index<partMasks.length;index++)partMasks[index]=packed.parts().get(index).layerMask();
        if (packed.bytes() > maxArenaBytes || packed.bytes() > Integer.MAX_VALUE) {
            budgetDeferrals++;
            return null;
        }
        List<MeshPart> parts = new ArrayList<>(packed.parts().size());
        boolean success = false;
        try {
            for (int index=0;index<packed.parts().size();index++) {
                var source=packed.parts().get(index);
                Allocation allocation = allocate(source.bytes());
                if (allocation == null) return null;
                parts.add(new MeshPart(allocation.arena(), allocation.offset(), source.quadCount(), source.bytes(),
                        source.rectangle(), source.detailAttributes(), partMasks[index],
                        new BatchKey(allocation.arena(), partMasks[index]),
                        source.centerX(), source.centerY(), source.centerZ()));
            }
            for (int index = 0; index < parts.size(); index++) {
                MeshPart target = parts.get(index);
                PackedGeometry.Part source = packed.parts().get(index);
                if (bulkUpload != null) {
                    bulkUpload.add(target,source,materialIds,materialLayers);
                    continue;
                }
                ByteBuffer data = MemoryUtil.memAlloc(source.bytes()).order(ByteOrder.nativeOrder());
                try {
                    data.put(source.data());
                    int stride = source.stride(), metaOffset = source.metadataOffset();
                    for (int quad = 0; quad < source.quadCount(); quad++) {
                        int at = quad * stride + metaOffset;
                        int metadata = data.getInt(at), local = metadata & 65535;
                        if (local == 0) continue;
                        int id = materialIds[(local << 3) | ((metadata >>> 24) & 7)];
                        data.putInt(at, MaterialTable.remapMetadata(metadata, id,
                                materialLayers[(local << 3) | ((metadata >>> 24) & 7)]));
                    }
                    data.flip();
                    RenderSystem.getDevice().createCommandEncoder().writeToBuffer(
                            target.arena().buffer.slice(target.offset(), target.bytes()), data);
                    uploadedBytesTotal += target.bytes();
                    uploadCallsTotal++;
                } finally { MemoryUtil.memFree(data); }
            }
            var bounds = mesh.bounds();
            var resident = new ResidentMesh(tile, List.copyOf(parts),
                    new AABB(bounds.minX(),bounds.minY(),bounds.minZ(),bounds.maxX(),bounds.maxY(),bounds.maxZ()),
                    packed.bytes(),packed.texturedQuads(),packed.detailQuads(),cutout,translucent);
            prepackedGeometry.remove(mesh);
            packedUsedTiles++;
            success = true;
            return new UploadResult(resident, false);
        } finally {
            if (!success) {
                for (MeshPart part : parts) part.arena().free(part.offset(),part.bytes());
                discardEmptyArenas();
            }
        }
    }

    /** Coalesce adjacent hot-cache parts into a single Vulkan transfer per arena range. */
    private final class BulkUpload {
        private record Write(MeshPart target, PackedGeometry.Part source, int[] materialIds, int[] materialLayers) {}
        private final IdentityHashMap<GeometryArena,List<Write>> pages = new IdentityHashMap<>();

        void add(MeshPart target,PackedGeometry.Part source,int[] materialIds,int[] materialLayers) {
            pages.computeIfAbsent(target.arena(),ignored -> new ArrayList<>()).add(new Write(target,source,materialIds,materialLayers));
        }

        void flush() {
            for (var entry : pages.entrySet()) {
                var writes = entry.getValue();
                writes.sort(Comparator.comparingInt(write -> write.target().offset()));
                for (int first = 0; first < writes.size();) {
                    int end = writes.get(first).target().offset() + writes.get(first).target().bytes();
                    int last = first + 1;
                    while (last < writes.size() && writes.get(last).target().offset() == end) {
                        end += writes.get(last++).target().bytes();
                    }
                    int start = writes.get(first).target().offset();
                    ByteBuffer data = MemoryUtil.memAlloc(end-start).order(ByteOrder.nativeOrder());
                    try {
                        for (int index = first; index < last; index++) {
                            Write write = writes.get(index);
                            int base = write.target().offset() - start;
                            PackedGeometry.Part source = write.source();
                            data.position(base);
                            data.put(source.data());
                            int stride=source.stride(),metaOffset=source.metadataOffset();
                            for (int quad=0;quad<source.quadCount();quad++) {
                                int at=base+quad*stride+metaOffset;
                                int metadata=data.getInt(at),local=metadata&65535;
                                if(local==0)continue;
                                int id=write.materialIds()[(local<<3)|((metadata>>>24)&7)];
                                data.putInt(at,MaterialTable.remapMetadata(metadata,id,
                                        write.materialLayers()[(local<<3)|((metadata>>>24)&7)]));
                            }
                        }
                        data.position(0);data.limit(end-start);
                        RenderSystem.getDevice().createCommandEncoder().writeToBuffer(
                                entry.getKey().buffer.slice(start,end-start),data);
                        uploadedBytesTotal += end-start;
                        uploadCallsTotal++;
                    } finally { MemoryUtil.memFree(data); }
                    first=last;
                }
            }
            pages.clear();
        }
    }

    private int[] remapMaterials(QuadMesh mesh) {
        int[] words = mesh.words();
        String[] keys = mesh.materialKeys();
        Map<Integer, Integer> mapping = new HashMap<>();
        for (int i = 0; i < words.length; i += QuadMesh.WORDS_PER_QUAD) {
            int local = words[i + 6] & 65535;
            if (local == 0) continue;
            int face = (words[i + 6] >>> 24) & 7;
            int id = mapping.computeIfAbsent((local << 3) | face, ignored -> materials.resolve(keys[local], face));
            words[i + 6] = MaterialTable.remapMetadata(words[i + 6], id, materials.layer(id));
        }
        return words;
    }

    private Allocation allocate(int bytes) {
        if (bytes > geometryPageBytes) throw new IllegalArgumentException("Geometry part exceeds device page limit");
        for (GeometryArena arena : arenas) {
            int offset = arena.allocate(bytes);
            if (offset >= 0) {
                return new Allocation(arena, offset);
            }
        }
        int capacity = geometryPageBytes;
        if (allocatedArenaBytes + capacity > maxArenaBytes) {
            budgetDeferrals++;
            return null;
        }
        GeometryArena arena = new GeometryArena(capacity, GEOMETRY_MODE == GeometryMode.COMPACT);
        arenas.add(arena);
        allocatedArenaBytes += capacity;
        return new Allocation(arena, arena.allocate(bytes));
    }

    private void ensureFrameStream(int requiredBytes) {
        if (frameStream != null && frameStream.size() >= requiredBytes) {
            return;
        }
        int capacity = 4096;
        while (capacity < requiredBytes) {
            capacity *= 2;
        }
        if (frameStream != null) {
            frameStream.close();
        }
        gpuFramePayloads.clear();
        frameStream = new MappableRingBuffer(() -> "FarField indirect commands and tile instances",
                GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_MAP_WRITE, capacity);
    }

    private void ensureReadinessStream(int requiredBytes) {
        if (readinessStream != null && readinessStream.size() >= requiredBytes) return;
        int capacity = 4096;
        while (capacity < requiredBytes) capacity *= 2;
        if (readinessStream != null) readinessStream.close();
        gpuFramePayloads.clear();
        readinessStream = new MappableRingBuffer(() -> "FarField native section readiness",
                GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_MAP_WRITE, capacity);
    }

    private static boolean sameGpuFramePayload(GpuFramePayload old, GpuBuffer readiness,
            List<LayoutBatch> layout, List<FrameNode> nodes, int maskTexels, int instanceBytes) {
        if (old.readiness() != readiness || old.layout() != layout || old.maskTexels() != maskTexels
                || old.instanceBytes() != instanceBytes || old.nodes().size() != nodes.size()) return false;
        if (old.nodes() == nodes) return true;
        for (int i = 0; i < nodes.size(); i++) {
            FrameNode before = old.nodes().get(i), now = nodes.get(i);
            if (before == now) continue;
            if (before == null || now == null || before.resident() != now.resident()
                    || Float.floatToRawIntBits(before.x()) != Float.floatToRawIntBits(now.x())
                    || Float.floatToRawIntBits(before.y()) != Float.floatToRawIntBits(now.y())
                    || Float.floatToRawIntBits(before.z()) != Float.floatToRawIntBits(now.z())
                    || before.maskBase() != now.maskBase()
                    || !Arrays.equals(before.sectionMasks(), now.sectionMasks())) return false;
        }
        return true;
    }

    private static int[] readinessForTile(FrameReadinessCache readiness,RenderTile tile) {
        int span = tile.key().spanChunks();
        int[] masks = new int[span * span * 4];
        boolean anyReady = false;
        int chunkX = tile.chunkX(), chunkZ = tile.chunkZ();
        int firstSectionY = Math.floorDiv(tile.minY(), 16) - 1;
        for (int z = 0; z < span; z++) {
            for (int x = 0; x < span; x++) {
                int base = (z * span + x) * 4;
                readiness.masksInto(chunkX + x, chunkZ + z, firstSectionY, masks, base);
                for (int i = 0; i < 4; i++) {
                    anyReady |= masks[base + i] != 0;
                }
            }
        }
        return anyReady ? masks : new int[0];
    }

    private static LodNodeKey rootOf(LodNodeKey key) {
        return LodNodeKey.fromSection(dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL,
                key.originChunkX(), key.originSectionY(), key.originChunkZ());
    }

    private synchronized void applyInvalidations() {
        Set<LodNodeKey> keys;
        boolean removed = false;
        while ((keys = invalidations.poll()) != null) {
            for (LodNodeKey key : keys) {
                ResidentMesh stale = residents.remove(key);
                if (stale != null) { retire(stale); removed = true; }
            }
        }
        if (removed) {
            activeCut = activeCut.stream().filter(residents::containsKey)
                    .collect(java.util.stream.Collectors.toSet());
            discardEmptyArenas();
        }
    }

    /** Make room for a nearer transition without tearing down that transition's fallback. */
    private boolean reclaimDistantRoot(LodNodeKey requested, CameraRenderState camera) {
        LodNodeKey protectedRoot = rootOf(requested);
        double requestedDistance = protectedRoot.distanceSquaredTo(camera.pos.x, camera.pos.y, camera.pos.z);
        LodNodeKey victim = null;
        double farthest = requestedDistance;
        for (LodNodeKey key : residents.keySet()) {
            LodNodeKey root = rootOf(key);
            double distance = root.distanceSquaredTo(camera.pos.x, camera.pos.y, camera.pos.z);
            if (!root.equals(protectedRoot) && distance > farthest) {
                victim = root;
                farthest = distance;
            }
        }
        if (victim == null) return false;
        LodNodeKey removedRoot = victim;
        residents.entrySet().removeIf(entry -> {
            if (!removedRoot.contains(entry.getKey())) return false;
            retire(entry.getValue());
            return true;
        });
        activeCut = activeCut.stream().filter(key -> !removedRoot.contains(key))
                .collect(java.util.stream.Collectors.toSet());
        pendingUploads = true;
        discardEmptyArenas();
        budgetReclaims++;
        return true;
    }

    private void retire(ResidentMesh resident) {
        for (MeshPart part : resident.parts()) part.arena().free(part.offset(), part.bytes());
        residentBytes -= resident.bytes();
        residentQuads -= resident.source().quadCount();
        residentRevision++;
        if (resident.bytes() != 0) geometryRevision++;
        activeFingerprintDirty = true;
    }

    private void discardEmptyArenas() {
        arenas.removeIf(arena -> {
            if (!arena.isEmpty()) {
                return false;
            }
            arena.close();
            allocatedArenaBytes -= arena.capacity;
            return true;
        });
    }

    private void releaseResources() {
        RenderSystem.assertOnRenderThread();
        if (gpuVisibility != null) { gpuVisibility.close(); gpuVisibility = null; }
        gpuVisibilityAttempted = false;
        if (ssao != null) { ssao.close(); ssao = null; }
        if (disabledAo != null) { disabledAo.close(); disabledAo = null; }
        ssaoAttempted = false; ssaoFailure = "";
        for (GeometryArena arena : arenas) {
            arena.close();
        }
        arenas.clear();
        materials.close();
        geometryPlans.clear(); geometryPlanRevision = -1;
        prepackedGeometry.clear();
        hotPackedBytes=0;
        pendingHotTopology=null;
        bulkUpload = null;
        packedUsedTiles=packedLayerRemapTiles=packedLayerRemapQuads=0;
        geometryPageLimitChecked = false;
        geometryPageBytes = GEOMETRY_MODE.pageBytes;
        geometryPlans.setPageBytes(geometryPageBytes);
        residents.clear();
        coverageCache.clear();
        gpuOrder = List.of(); gpuResidentOrder = List.of(); gpuLayout = List.of();
        gpuBatches = List.of(); gpuCandidates = List.of();
        gpuPartCount = gpuCoveredChunks = 0;
        gpuOrderRevision = -1; residentRevision = geometryRevision = 0;
        coverageInputRevision = coverageResidentRevision = preparedInputRevision = -1;
        candidateKeys = desiredRoots = Set.of(); pendingUploads = true; hotRestoreUploads=false;
        debugEvicted.clear(); streamingFeedback.clear();
        activeCut = Set.of();
        if (frameStream != null) {
            frameStream.close();
            frameStream = null;
        }
        if (readinessStream != null) {
            readinessStream.close();
            readinessStream = null;
        }
        gpuFramePayloads.clear();
        cachedSodiumReadiness = null;
        cachedReadinessPages = null;
        clippedReadinessPages = null;
        tileReadinessMasks.clear();
        cachedGpuFramePreparation = null;
        frameStreamUsed = false;
        residentTileCount = 0;
        residentQuads = 0;
        renderedCoarseTileCount = 0;
        renderedCoveredChunks = 0;
        residentBytes = 0;
        allocatedArenaBytes = 0;
        drawCalls = 0;
        translucentDrawCalls = 0;
        classicTranslucentDrawCalls = 0;
        oitStageMask = 0;
        renderedTexturedQuads = renderedDetailQuads = renderedCutoutQuads = renderedTranslucentQuads = 0;
        deferredTiles = 0;
        indirectActive = false;
        activeFingerprint = fingerprint(List.of());
        activeFingerprintDirty = false;
        fingerprintFrame = null;
        frameFingerprint = "nodes=0;quads=0;fnv64=0";
    }

    private static long fold(long hash, long value) {
        return (hash ^ value) * 0x100000001b3L;
    }

    private static String fingerprintFrame(PreparedFrame frame) {
        long hash = 0xcbf29ce484222325L, quads = 0;
        for (FrameNode node : frame.frameNodes()) {
            if (node == null) continue;
            RenderTile tile = node.resident().tile();
            LodNodeKey key = tile.key();
            hash = fold(hash, key.level());
            hash = fold(hash, key.x());
            hash = fold(hash, key.y());
            hash = fold(hash, key.z());
            hash = fold(hash, tile.minY());
            hash = fold(hash, node.resident().source().quadCount());
            hash = fold(hash, node.resident().source().contentHash());
            hash = fold(hash, node.sectionMasks().length);
            for (int word : node.sectionMasks()) hash = fold(hash, Integer.toUnsignedLong(word));
            quads += node.resident().source().quadCount();
        }
        return "nodes=" + frame.tileCount() + ";quads=" + quads + ";fnv64=" + Long.toUnsignedString(hash, 16);
    }

    private void updateActiveFingerprint() {
        if (!activeFingerprintDirty) return;
        activeFingerprint = fingerprint(activeCut.stream().map(residents::get).filter(java.util.Objects::nonNull)
                .map(ResidentMesh::tile).toList());
        activeFingerprintDirty = false;
    }

    private static String fingerprint(List<RenderTile> tiles) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            ByteBuffer record = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN);
            List<RenderTile> ordered = tiles.stream().sorted(Comparator
                    .comparingInt((RenderTile tile) -> tile.key().level())
                    .thenComparingInt(tile -> tile.key().x()).thenComparingInt(tile -> tile.key().y())
                    .thenComparingInt(tile -> tile.key().z())).toList();
            long quads = 0;
            for (RenderTile tile : ordered) {
                record.clear();
                record.putInt(tile.key().level()).putInt(tile.key().x()).putInt(tile.key().z())
                        .putInt(tile.minY()).putInt(tile.mesh().quadCount()).putInt(tile.key().y()).putLong(tile.mesh().contentHash());
                digest.update(record.array());
                quads += tile.mesh().quadCount();
            }
            return "quads=" + quads + ";sha256=" + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static Identifier id(String path) {
        return Identifier.fromNamespaceAndPath("farfield", path);
    }

    private static boolean sameTiles(List<RenderTile> left, List<RenderTile> right) {
        if (left == right) return true;
        if (left.size() != right.size()) return false;
        for (int i = 0; i < left.size(); i++) if (left.get(i) != right.get(i)) return false;
        return true;
    }
    private record TileInput(long revision, List<RenderTile> tiles, Set<LodNodeKey> desiredKeys, Set<LodNodeKey> knownDiskKeys) {}
    private record Snapshot(long generation, long revision, ClientLevel level, List<RenderTile> tiles, Set<LodNodeKey> desiredKeys, Set<LodNodeKey> knownDiskKeys) {}
    private record PreparedFrame(long generation, long revision, GpuBuffer stream, int commandBytes, int instanceBytes,
                                 GpuBufferSlice transform, GpuBuffer readiness, GpuBuffer materials, int tileCount, int coarseCount, int coveredChunks,
                                 long texturedQuads, long detailQuads, long cutoutQuads, long translucentQuads,
                                 List<Batch> batches, List<LayoutBatch> layout, List<FrameNode> frameNodes, Matrix4f view,
                                 VulkanVisibility.Frame gpuFrame) {}
    private record BatchKey(GeometryArena arena, int layerMask) {}
    private record Batch(GpuBuffer vertices, int first, int count, int layerMask) {}
    private record ClassicDraw(GpuBuffer vertices, int vertexCount, int firstVertex,
                               int instance, boolean cpuSelected, double depth) {}
    private record FrameNode(ResidentMesh resident, float x, float y, float z,
                             int[] sectionMasks, int maskBase, boolean cpuSelected) {}
    private record GpuFramePayload(GpuBuffer readiness, List<LayoutBatch> layout,
                                   List<FrameNode> nodes, int maskTexels, int instanceBytes) {}
    private record CachedFramePreparation(long inputRevision, long residentRevision, long geometryRevision,
                                          ClientLevel level, VulkanVisibility visibility,
                                          SodiumBridge.ReadinessSnapshot sodium, Set<LodNodeKey> activeCut,
                                          int renderDistance, double cameraX, double cameraY, double cameraZ,
                                          Matrix4f view, Matrix4f projection, List<FrameNode> nodes,
                                          Set<LodNodeKey> preparedNodes, int visibleCount, int coarseCount,
                                          int maskTexels, int deferredTiles, long texturedQuads,
                                          long detailQuads, long cutoutQuads, long translucentQuads) {
        boolean matches(Snapshot snapshot, long residentRevision, long geometryRevision,
                        VulkanVisibility visibility, SodiumBridge.ReadinessSnapshot sodium,
                        Set<LodNodeKey> activeCut, int renderDistance, CameraRenderState camera) {
            return inputRevision == snapshot.revision() && this.residentRevision == residentRevision
                    && this.geometryRevision == geometryRevision && level == snapshot.level()
                    && this.visibility == visibility && this.sodium == sodium && this.activeCut == activeCut
                    && this.renderDistance == renderDistance
                    && Double.doubleToRawLongBits(cameraX) == Double.doubleToRawLongBits(camera.pos.x)
                    && Double.doubleToRawLongBits(cameraY) == Double.doubleToRawLongBits(camera.pos.y)
                    && Double.doubleToRawLongBits(cameraZ) == Double.doubleToRawLongBits(camera.pos.z)
                    && view.equals(camera.viewRotationMatrix) && projection.equals(camera.projectionMatrix);
        }
    }
    private record LayoutPart(int nodeIndex, MeshPart part, int firstVertex, int vertexCount, int instanceFlags) {}
    private record LayoutBatch(BatchKey key, List<LayoutPart> parts) {}
    private record Allocation(GeometryArena arena, int offset) {}
    private record MeshPart(GeometryArena arena, int offset, int quadCount, int bytes,
                            boolean rectangle, boolean detailAttributes, int layerMask, BatchKey batchKey,
                            float centerX,float centerY,float centerZ) {}
    private record UploadResult(ResidentMesh resident, boolean reused) {}
    private record ResidentMesh(RenderTile tile, List<MeshPart> parts, AABB bounds, long bytes,
                                int texturedQuads, int detailQuads, int cutoutQuads, int translucentQuads) {
        QuadMesh source() { return tile.mesh(); }
    }
}
