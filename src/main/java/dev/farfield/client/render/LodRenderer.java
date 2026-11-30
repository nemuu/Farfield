package dev.farfield.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import org.lwjgl.vulkan.VK10;
import dev.farfield.FarField;
import dev.farfield.client.SodiumBridge;
import dev.farfield.client.material.MaterialResolver;
import dev.farfield.client.TerrainWorkExecutor;
import dev.farfield.lod.QuadMesh;
import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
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
import java.util.Collection;
import java.util.BitSet;
import java.util.TreeMap;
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
import org.lwjgl.system.MemoryStack;

/**
 * Backend-neutral terrain renderer. Shared GPU geometry arenas, instanced tile
 * offsets and indirect commands use the game's own device and terrain passes.
 * Geometry uploads use RenderPearl. On Vulkan a narrow native adapter records
 * compute visibility and indirect generation on the same device/graphics queue.
 * Other backends and a runtime switch retain the CPU visibility path.
 */
public final class LodRenderer implements AutoCloseable {
    private static final int COMMAND_BYTES = 16;
    private static final int INSTANCE_BYTES = 28;
    private static final int READINESS_HEADER_TEXELS = 2;
    private static final GeometryMode GEOMETRY_MODE = GeometryMode.parse(System.getProperty("farfield.geometry", "compact"));
    private static final boolean PAGED = GEOMETRY_MODE == GeometryMode.COMPACT && PagedGeometryCodec.ENABLED;
    private PagedGeometryStore pagedGeometry;
    private final java.util.ArrayDeque<LodNodeKey> geometryMigrations=new java.util.ArrayDeque<>();
    private long uploadDebtNanos,uploadOverruns,migratedGeometryBytes;
    // A previous CPU cut may still be protecting GPU coverage while its replacement arrives.
    private static final int MAX_DRAW_TILES = Math.max(dev.farfield.client.FarFieldConfig.MAX_RESIDENT_TILES * 4, 1_048_576);
    private volatile long maxArenaBytes = GeometryMode.budgetBytes(System.getProperty("farfield.gpuBudgetMiB", "128"));
    private volatile long residentBudgetBytes = GeometryCapacity.residentLimit(maxArenaBytes,PAGED);
    private volatile int lodPixels = Integer.getInteger("farfield.lodPixels", 32);
    private static com.mojang.renderpearl.api.textures.GpuSampler terrainSampler() {
        var sampler=((dev.farfield.mixin.LevelRendererSamplerAccessor)Minecraft.getInstance().levelRenderer).farfield$terrainSampler();
        return sampler==null || sampler.isClosed() ? RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR,true) : sampler;
    }
    private static final long UPLOAD_BYTES_PER_FRAME = 8L * 1024 * 1024;
    private static final long UPLOAD_NANOS_PER_FRAME = 2_000_000L;
    private static final long HOT_UPLOAD_BYTES_PER_FRAME = 32L * 1024 * 1024;
    private static final long HOT_UPLOAD_NANOS_PER_FRAME = 4_000_000L;
    private static final boolean PROFILE_HOT_LOAD = Boolean.getBoolean("farfield.profileHotLoad");
    private static final boolean TRACE_FRAME_EVENTS = Boolean.getBoolean("farfield.traceFrameEvents");
    private static final float MINIMUM_FAR_PLANE = 2048.0f;
    private static final ContextKey<Snapshot> SNAPSHOT = new ContextKey<>(id("lod_snapshot"));
    private static final ContextKey<PreparedFrame> PREPARED = new ContextKey<>(id("lod_prepared"));
    private static final VertexFormat INSTANCE_FORMAT = VertexFormat.builder(1)
            .addAttribute("TileOrigin", GpuFormat.RGB32_SINT)
            .addAttribute("MaskInfo", GpuFormat.RG32_UINT)
            .addAttribute("GeometryInfo", GpuFormat.RG32_UINT).build();
    // FaceCounts repeats a part's packed per-face quad counts next to its transition word, so the vertex
    // shader maps visible face groups without a dependent geometry-page read (~1% at full clock, ~14% throttled).
    private static final VertexFormat TRANSITION_FORMAT = VertexFormat.builder(1)
            .addAttribute("TransitionInfo", GpuFormat.R32_UINT)
            .addAttribute("FaceCounts", GpuFormat.RGB32_UINT).build();
    static final int TRANSITION_BYTES = 16;
    private static final boolean LEGACY_INLINE_SSAO = Boolean.getBoolean("farfield.legacyInlineSsao");
    private static final boolean SOLID_COMPACT_IO = !Boolean.getBoolean("farfield.disableSolidCompactIo");
    private static final boolean COARSE_EARLY_Z_SOLID = !Boolean.getBoolean("farfield.disableCoarseEarlyZSolid");
    private static final BindGroupLayout AO_LAYOUT = BindGroupLayout.builder()
            .withUniform("LodAo", UniformType.TEXEL_BUFFER, GpuFormat.RG32_UINT).build();
    private static final BindGroupLayout SSAO_COMPOSITE_LAYOUT = BindGroupLayout.builder()
            .withUniform("LodAo", UniformType.TEXEL_BUFFER, GpuFormat.RG32_UINT)
            .withUniform("SsaoActiveTiles", UniformType.TEXEL_BUFFER, GpuFormat.R32_UINT)
            .withUniform("SceneDepth", UniformType.COMBINED_IMAGE_SAMPLER)
            .withUniform("NativeDepth", UniformType.COMBINED_IMAGE_SAMPLER).build();
    private static final BindGroupLayout DISTANT_FRAME_LAYOUT = BindGroupLayout.builder()
            .withUniform("DistantFrame", UniformType.UNIFORM_BUFFER).build();
    private static final boolean UNIFORM_CAMERA=!"false".equalsIgnoreCase(System.getProperty("farfield.uniformCamera"));
    static boolean uniformCameraEnabled(){return UNIFORM_CAMERA;}
    private static final BindGroupLayout READINESS_LAYOUT = readinessLayout();
    private static BindGroupLayout readinessLayout(){
        var layout=BindGroupLayout.builder().withUniform("SectionReadiness",UniformType.TEXEL_BUFFER,GpuFormat.RGBA32_UINT);
        if(UNIFORM_CAMERA)layout.withUniform("LodCamera",UniformType.UNIFORM_BUFFER);
        return layout.build();
    }
    private static final BindGroupLayout QUAD_LAYOUT = geometryLayout();
    private static BindGroupLayout geometryLayout() {
        var layout=BindGroupLayout.builder();
        if(PAGED){
            layout.withUniform("GeometryPages",UniformType.TEXEL_BUFFER,GpuFormat.RGBA32_UINT);
            for(int i=0;i<PagedGeometryStore.SLABS;i++)layout.withUniform("QuadRecords"+i,UniformType.TEXEL_BUFFER,GpuFormat.RGBA32_UINT);
        }else layout.withUniform("QuadRecords",UniformType.TEXEL_BUFFER,GpuFormat.RGBA32_UINT);
        return layout.build();
    }
    private static final BindGroupLayout MATERIAL_LAYOUT = BindGroupLayout.builder()
            .withUniform("MaterialFaces", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT)
            .withUniform("ExtraLayers", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT)
            .withUniform("BlockAtlas", UniformType.COMBINED_IMAGE_SAMPLER)
            .withUniform("ModelBakeAtlas", UniformType.COMBINED_IMAGE_SAMPLER)
            .withUniform("Lightmap", UniformType.COMBINED_IMAGE_SAMPLER).build();
    private static final VertexFormat EXPANDED_FORMAT = VertexFormat.builder(0)
            .addAttribute("Position", GpuFormat.RGB32_FLOAT).addAttribute("Color", GpuFormat.RGBA8_UNORM)
            .addAttribute("QuadData", GpuFormat.RGBA32_UINT).build();
    private enum SurfacePass { OPAQUE, PRE_DEPTH, OPAQUE_HDR, PRE_DEPTH_HDR, CLASSIC, DEPTH_BOUNDS, TRANSMITTANCE, ACCUMULATE, TRANSLUCENT_HDR }
    private static final RenderPipeline[] COMPACT_PIPELINES = pipelines(GeometryMode.COMPACT);
    private static final RenderPipeline[] EXPANDED_PIPELINES = pipelines(GeometryMode.EXPANDED);
    private static final RenderPipeline[] INDEXED_PIPELINES = pipelines(GeometryMode.COMPACT,true);
    private static final RenderPipeline COMPACT_OPAQUE_NO_SSAO = pipeline(GeometryMode.COMPACT, SurfacePass.OPAQUE, false, true);
    private static final RenderPipeline EXPANDED_OPAQUE_NO_SSAO = pipeline(GeometryMode.EXPANDED, SurfacePass.OPAQUE, false, true);
    private static final RenderPipeline INDEXED_OPAQUE_NO_SSAO = pipeline(GeometryMode.COMPACT, SurfacePass.OPAQUE, true, true);
    private static final RenderPipeline INDEXED_SOLID_OPAQUE = pipeline(GeometryMode.COMPACT, SurfacePass.OPAQUE, true, false, true);
    private static final RenderPipeline INDEXED_SOLID_OPAQUE_NO_SSAO = pipeline(GeometryMode.COMPACT, SurfacePass.OPAQUE, true, true, true);
    private static final RenderPipeline INDEXED_SOLID_PRE_DEPTH = pipeline(GeometryMode.COMPACT, SurfacePass.PRE_DEPTH, true, true, true);
    private static final RenderPipeline INDEXED_CUTOUT_COMPACT_OPAQUE = pipeline(GeometryMode.COMPACT, SurfacePass.OPAQUE, true, false, false, true);
    private static final RenderPipeline INDEXED_CUTOUT_COMPACT_OPAQUE_NO_SSAO = pipeline(GeometryMode.COMPACT, SurfacePass.OPAQUE, true, true, false, true);
    private static final RenderPipeline INDEXED_CLASSIC_COMPACT = pipeline(GeometryMode.COMPACT, SurfacePass.CLASSIC, true, true, false, false, true);
    private static final RenderPipeline SSAO_COMPOSITE_PIPELINE = RenderPipeline.builder()
            .withLocation(id("pipeline/lod_ssao_composite"))
            .withVertexShader(id("core/lod_ssao_composite"))
            .withFragmentShader(id("core/lod_ssao_composite"))
            .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
            .withBindGroupLayout(BindGroupLayouts.FOG)
            .withBindGroupLayout(SSAO_COMPOSITE_LAYOUT)
            .withColorTargetState(new ColorTargetState(java.util.Optional.of(BlendFunction.ENTITY_OUTLINE_BLIT),
                    GpuFormat.RGBA8_UNORM, ColorTargetState.WRITE_COLOR))
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .withCull(false)
            .build();

    private static RenderPipeline[] pipelines(GeometryMode mode) {
        return pipelines(mode,false);
    }
    private static RenderPipeline[] pipelines(GeometryMode mode,boolean indexed) {
        RenderPipeline[] pipelines = new RenderPipeline[SurfacePass.values().length];
        for (SurfacePass pass : SurfacePass.values()) pipelines[pass.ordinal()] = pipeline(mode, pass,indexed);
        return pipelines;
    }

    private static RenderPipeline pipeline(GeometryMode mode, SurfacePass pass,boolean indexed) {
        return pipeline(mode, pass, indexed,
                pass == SurfacePass.OPAQUE_HDR || pass == SurfacePass.PRE_DEPTH || pass == SurfacePass.PRE_DEPTH_HDR);
    }

    private static RenderPipeline pipeline(GeometryMode mode, SurfacePass pass, boolean indexed, boolean noSsao) {
        return pipeline(mode, pass, indexed, noSsao, false);
    }

    private static RenderPipeline pipeline(GeometryMode mode, SurfacePass pass, boolean indexed, boolean noSsao, boolean earlyZSolid) {
        return pipeline(mode, pass, indexed, noSsao, earlyZSolid, false);
    }

    private static RenderPipeline pipeline(GeometryMode mode, SurfacePass pass, boolean indexed, boolean noSsao, boolean earlyZSolid, boolean compactCutout) {
        return pipeline(mode, pass, indexed, noSsao, earlyZSolid, compactCutout, false);
    }

    private static RenderPipeline pipeline(GeometryMode mode, SurfacePass pass, boolean indexed, boolean noSsao, boolean earlyZSolid, boolean compactCutout, boolean compactClassic) {
        var builder = switch (pass) {
            case DEPTH_BOUNDS -> RenderPipeline.builder(RenderPipelines.OIT_DEPTH_BOUNDS_SNIPPET);
            case TRANSMITTANCE -> RenderPipeline.builder(RenderPipelines.OIT_TRANSMITTANCE_SNIPPET);
            case ACCUMULATE -> RenderPipeline.builder(RenderPipelines.OIT_ACCUMULATE_SNIPPET);
            default -> RenderPipeline.builder();
        };
        builder.withLocation(id("pipeline/lod_" + mode.property + "_" + pass.name().toLowerCase(java.util.Locale.ROOT)
                + (indexed ? "_indexed" : "") + (pass == SurfacePass.OPAQUE && noSsao ? "_nossao" : "")
                + (earlyZSolid ? "_solid" : "") + (compactCutout ? "_cutout" : "")
                + (compactClassic ? "_classic_compact" : "")))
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
        if(UNIFORM_CAMERA)builder.withShaderDefine("LOD_CAMERA_UNIFORM");
        if(indexed)builder.withShaderDefine("LOD_INDEXED_QUADS");
        if(noSsao)builder.withShaderDefine("LOD_NO_SSAO");
        if(earlyZSolid)builder.withShaderDefine("LOD_EARLY_Z_SOLID");
        if(earlyZSolid && mode == GeometryMode.COMPACT && SOLID_COMPACT_IO)
            builder.withShaderDefine("LOD_SOLID_COMPACT_IO");
        if(compactCutout && mode == GeometryMode.COMPACT)
            builder.withShaderDefine("LOD_CUTOUT_COMPACT_IO");
        if(compactClassic && mode == GeometryMode.COMPACT)
            builder.withShaderDefine("LOD_CLASSIC_COMPACT_IO");
        if (pass != SurfacePass.OPAQUE && pass != SurfacePass.PRE_DEPTH
                && pass != SurfacePass.OPAQUE_HDR && pass != SurfacePass.PRE_DEPTH_HDR) builder.withShaderDefine("LOD_TRANSLUCENT");
        if (pass == SurfacePass.OPAQUE || pass == SurfacePass.OPAQUE_HDR) builder.withColorTargetState(
                pass == SurfacePass.OPAQUE ? ColorTargetState.DEFAULT
                        : new ColorTargetState(java.util.Optional.empty(), GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_ALL))
                .withDepthStencilState(DepthStencilState.DEFAULT);
        if (pass == SurfacePass.PRE_DEPTH || pass == SurfacePass.PRE_DEPTH_HDR) builder.withShaderDefine("LOD_DEPTH_ONLY")
                .withColorTargetState(new ColorTargetState(java.util.Optional.empty(),
                        pass == SurfacePass.PRE_DEPTH ? GpuFormat.RGBA8_UNORM : GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_NONE))
                .withDepthStencilState(DepthStencilState.DEFAULT);
        if (pass == SurfacePass.CLASSIC) builder.withShaderDefine("LOD_EARLY_Z_CLASSIC")
                .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false));
        if (pass == SurfacePass.TRANSLUCENT_HDR) builder.withColorTargetState(
                new ColorTargetState(java.util.Optional.of(BlendFunction.TRANSLUCENT),
                        GpuFormat.RGBA16_FLOAT, ColorTargetState.WRITE_COLOR))
                .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false));
        if (pass == SurfacePass.OPAQUE_HDR || pass == SurfacePass.PRE_DEPTH_HDR || pass == SurfacePass.TRANSLUCENT_HDR)
            builder.withShaderDefine("LOD_SHADER_PACK").withBindGroupLayout(DISTANT_FRAME_LAYOUT);
        if (mode == GeometryMode.COMPACT) {builder.withBindGroupLayout(QUAD_LAYOUT);if(PAGED)builder.withShaderDefine("LOD_PAGED_GEOMETRY");}
        else builder.withVertexBinding(0, EXPANDED_FORMAT);
        return builder.build();
    }

    static boolean compactGeometry() { return GEOMETRY_MODE == GeometryMode.COMPACT; }
    static boolean indexedQuadsAvailable() { return PAGED; }

    /** Shared bindings and vertex streams for package-authored surface programs. */
    static RenderPipeline.Builder distantPipelineBuilder(Identifier location) {
        var builder = RenderPipeline.builder().withLocation(location)
                .withVertexShader(id("core/lod_external_vertex"))
                .withFragmentShader(id("core/lod_external_fragment"))
                .withBindGroupLayout(BindGroupLayouts.PROJECTION)
                .withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS)
                .withBindGroupLayout(BindGroupLayouts.FOG)
                .withBindGroupLayout(READINESS_LAYOUT)
                .withBindGroupLayout(MATERIAL_LAYOUT)
                .withBindGroupLayout(AO_LAYOUT)
                .withBindGroupLayout(DISTANT_FRAME_LAYOUT)
                .withVertexBinding(1, INSTANCE_FORMAT)
                .withVertexBinding(2, TRANSITION_FORMAT)
                .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                .withShaderDefine("LOD_SHADER_PACK")
                .withShaderDefine("LOD_PACK_MATERIAL")
                .withCull(true);
        if(UNIFORM_CAMERA)builder.withShaderDefine("LOD_CAMERA_UNIFORM");
        if (compactGeometry()) {builder.withBindGroupLayout(QUAD_LAYOUT);if(PAGED)builder.withShaderDefine("LOD_PAGED_GEOMETRY");}
        else builder.withVertexBinding(0, EXPANDED_FORMAT);
        return builder;
    }

    // Node-keyed tables sized once for the known-node bound: growth rehashed 100k+ keys mid-frame while loading.
    private final Map<LodNodeKey, ResidentMesh> residents = new dev.farfield.lod.hierarchy.PackedKeyMap<>(32768);
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet residentPacked = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(16384);
    private final SceneNodeIndex<ResidentMesh> residentIndex = new SceneNodeIndex<>(dev.farfield.lod.selection.StreamingWindow.MAX_KNOWN_NODES * 2);
    private SceneSet<LodNodeKey> residentKeys = SceneSet.empty();
    private SceneSet<LodNodeKey> uploadReadyKeys = SceneSet.empty();
    private int gpuInstallBatchDepth;
    private SceneSet.Editor<LodNodeKey> activeResidentKeysEd;
    private SceneSet.Editor<LodNodeKey> activeUnderlayKeysEd;
    private SceneSet.Editor<LodNodeKey> activeUploadReadyKeysEd;
    private final SceneInputService sceneInputs = new SceneInputService();
    public static boolean ownerOnlyL0() { return GpuHierarchy.OWNER_ONLY_L0; }

    private final RefinementService refinementService = new RefinementService(GpuHierarchy.OWNER_ONLY_L0);
    /**
     * Last recorded geometry cost and the cost/code submitted to refinement, per node. One table instead of
     * three keyed alike: one lookup per update, and one resize instead of three in the same frame.
     */
    private record RefinementState(GeometryCost recorded,long submittedCost,int submittedCode) {}
    private final Map<LodNodeKey,RefinementState> refinementStates=new it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap<>(dev.farfield.client.ExecutionDefaults.GPU_DRIVEN ? 16 : dev.farfield.lod.selection.StreamingWindow.MAX_KNOWN_NODES);
    private Set<LodNodeKey> geometryTargets=Set.of();
    private Set<LodNodeKey> geometryDemandTargets=Set.of();
    private int geometryCachedNodes;
    private long geometryCachedBytes,geometryUnselectedRetiredBytes,geometryDetachedRetiredBytes;
    private long geometryRetainedActualBytes,geometryPressureRetiredBytes;
    private boolean geometryRetirementNeeded;
    private List<LodNodeKey> geometryColdOrder=List.of();
    private Set<LodNodeKey> directlyDrawnGeometry=Set.of();
    private Set<LodNodeKey> refinementSourceRequests=Set.of(),refinementSourceGaps=Set.of();
    private volatile dev.farfield.lod.selection.ScreenSpaceView residencyView;
    private volatile long residencyViewEpoch;
    private double lastCameraX,lastCameraY,lastCameraZ;
    public boolean gpuDrivenMode(){return dev.farfield.client.ExecutionDefaults.GPU_DRIVEN&&gpuCullingEnabled&&(!gpuVisibilityAttempted||gpuVisibility!=null);}
    private static final long ZOOM_RETENTION_MILLIS=12_000L;
    private static final long ZOOM_RETENTION_NANOS=ZOOM_RETENTION_MILLIS*1_000_000L;
    private final dev.farfield.lod.selection.RecentDraws recentDraws=new dev.farfield.lod.selection.RecentDraws(GpuHierarchy.ROOT_LEVEL,65536,5000);
    private volatile Set<LodNodeKey> recentGeometry=Set.of();
    private long lastZoomNanos;
    private long recentRetentionMillis(long nowNanos){return lastZoomNanos!=0L&&nowNanos-lastZoomNanos<ZOOM_RETENTION_NANOS?ZOOM_RETENTION_MILLIS:5_000L;}
    private final Set<LodNodeKey> shadowUseSample=new HashSet<>();
    private long lastShadowUseSample;
    private boolean shadowUseChecked,sampleShadowUse;
    private long lastUseSample;
    private boolean refinementDirty=true;
    private boolean pendingGroupRetirement;
    private final GeometryRetirement geometryRetirement=new GeometryRetirement();
    private final GeometryUploadCursor geometryUploadCursor=new GeometryUploadCursor();
    private dev.farfield.lod.selection.ScreenSpaceView uploadPlanView;
    private long lastRefinementPlan,refinementPlanNanos,refinementPlannedBytes,refinementCoverageBytes,refinementAppliedRevision=-1,refinementApplyNanos;
    private int refinementGroups,refinementDeferredGroups,geometryBudgetWaiting;
    private dev.farfield.lod.selection.RefinementPlanner.Status refinementStatus=dev.farfield.lod.selection.RefinementPlanner.Status.EMPTY;
    private Set<LodNodeKey> refinementSubmittedReady=Set.of();
    private record GeometryCost(Object identity,long bytes) {}
    private final CoverageResolver.ReadyFallbackCache cpuReadyCoverage = new CoverageResolver.ReadyFallbackCache(GpuHierarchy.OWNER_ONLY_L0);
    private SceneInputService.State preparedScene = SceneInputService.State.empty(-1);
    private LinkedHashMap<LodNodeKey,RenderTile> pendingSceneUploads = new LinkedHashMap<>();
    private final Set<LodNodeKey> materialDeferredUploads = new HashSet<>();
    private final Set<LodNodeKey> orphanCandidates = new HashSet<>();
    private SceneSet<LodNodeKey> activeCut = SceneSet.empty(), adoptedCut = SceneSet.empty();
    private SceneSet<LodNodeKey> gpuReadyKeys = SceneSet.empty();
    private final PersistentEmptyMap.Mutable emptyResidents = new PersistentEmptyMap.Mutable();
    private final Map<LodNodeKey, it.unimi.dsi.fastutil.longs.LongOpenHashSet> emptyRootKeys = new HashMap<>();
    private long lastEmptyRootPacked = LodNodeKey.UNPACKED;
    private it.unimi.dsi.fastutil.longs.LongOpenHashSet lastEmptyRootSet;
    private Map<LodNodeKey, Set<LodNodeKey>> emptyOverflowRootKeys;
    private final Set<LodNodeKey> emptyOrphanCandidates = new HashSet<>();
    private SceneSet<LodNodeKey> gpuUnderlayKeys = SceneSet.empty();
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet gpuUnderlayPacked = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(256);
    private SceneSet<LodNodeKey> maskedUnderlayKeys=SceneSet.empty();
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet maskedUnderlayPacked = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(256);
    private static final boolean NATIVE_LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
    private boolean isGpuUnderlay(LodNodeKey key, long pk) {
        return !gpuUnderlayKeys.isEmpty() && (pk != LodNodeKey.UNPACKED ? gpuUnderlayPacked.contains(pk) : gpuUnderlayKeys.contains(key));
    }
    private boolean isMaskedUnderlay(LodNodeKey key, long pk) {
        return !maskedUnderlayKeys.isEmpty() && (pk != LodNodeKey.UNPACKED ? maskedUnderlayPacked.contains(pk) : maskedUnderlayKeys.contains(key));
    }
    private final DescendantMasks descendantMasks=new DescendantMasks();
    private final it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<LodNodeKey> activeAncestorReferences = new it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<>();
    { activeAncestorReferences.defaultReturnValue(0); }
    private final it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<LodNodeKey> residentRootReferences = new it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<>(256);
    { residentRootReferences.defaultReturnValue(0); }
    private boolean allReadinessDirty;
    private final List<GeometryArena> arenas = new ArrayList<>();
    private final MaterialTable materials = new MaterialTable();
    private final GeometryPlanCache geometryPlans = new GeometryPlanCache(GEOMETRY_MODE);
    private final IdentityHashMap<QuadMesh, PackedGeometry> prepackedGeometry = new IdentityHashMap<>();
    private final IdentityHashMap<QuadMesh, Long> encodingRequests = new IdentityHashMap<>();
    private final IdentityHashMap<QuadMesh, dev.farfield.lod.selection.SnapshotLease> encodedLeases = new IdentityHashMap<>();
    private final IdentityHashMap<QuadMesh,LodNodeKey> encodedOwners=new IdentityHashMap<>();
    private final dev.farfield.lod.selection.SnapshotBudget encodingBytes = new dev.farfield.lod.selection.SnapshotBudget(
            PackedGeometry.MAX_UPLOAD_WORK_BYTES,dev.farfield.client.TerrainWorkExecutor.memoryBudget());
    private long encodingSequence;
    private long encodedEvictions,encodedDiscards,encodeRequestsFull,encodeRequestsNoLease,encodeRequestsRejected;
    private record EncodedResult(RenderTile tile,PackedGeometry packed,long generation,long materials,long request,
                                 dev.farfield.lod.selection.SnapshotLease lease,Throwable failure) {}
    private final Object encodingLock=new Object();
    private final java.util.ArrayDeque<EncodedResult> encodedResults=new java.util.ArrayDeque<>();
    private long backgroundEncodedTiles,backgroundEncodingFailures;
    private boolean geometryEncodingDeferred;
    private long hotPackedBytes;
    private BulkUpload bulkUpload;
    private HotGpuTopology pendingHotTopology;
    private long bulkFlushNanosLastFrame;
    private long packedUsedTiles, packedLayerRemapTiles, packedLayerRemapQuads;
    private java.util.function.BiFunction<RenderTile,PackedGeometry,RenderTile> resolvedGeometrySink=(tile,packed)->tile;
    private java.util.function.Consumer<RenderTile> uploadedGeometrySink=tile->{};
    private java.util.function.Consumer<RenderTile> missingCpuGeometrySink=tile->{};
    private java.util.function.Consumer<LodNodeKey> evictedGeometrySink=key->{};
    private int geometryPageBytes = GEOMETRY_MODE.pageBytes;
    private boolean geometryPageLimitChecked;
    private long materialGeneration = -1;
    private volatile int translucentDrawCalls;
    private volatile int classicTranslucentDrawCalls;
    private volatile int oitStageMask;
    private volatile long renderedTexturedQuads;
    private volatile long renderedDetailQuads;
    private volatile long renderedCutoutQuads;
    private volatile long renderedTranslucentQuads;
    private final AtomicLong generation = new AtomicLong();
    private volatile SceneInputService.State input = SceneInputService.State.empty(0);
    private final FrameInvalidations<LodNodeKey> invalidations = new FrameInvalidations<>();
    private final dev.farfield.lod.selection.TickWorkBudget frameWorkBudget=new dev.farfield.lod.selection.TickWorkBudget(6_000_000L);
    private long maintenanceFrames;
    private final Map<LodNodeKey,Long> invalidatedSources=new HashMap<>();
    private final it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap skyExitMaskByOwner=new it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap();
    private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap skyPortalRefCount=new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
    private volatile int renderDistanceBlocks = 1024;
    private volatile boolean closed;
    private boolean sessionActive;
    private long residentGeneration;
    private boolean registered;
    private VulkanVisibility gpuVisibility;
    /** Measurement only (farfield.sectionTimeline): the nodes the GPU drew in its latest feedback frame. */
    public Set<dev.farfield.lod.hierarchy.LodNodeKey> debugRecentlyDrawn(){return gpuVisibility==null?Set.of():gpuVisibility.recentlyDrawn();}
    private boolean gpuVisibilityAttempted;
    private VulkanSsao ssao;
    private GpuBuffer disabledAo;
    private GpuBuffer distantFrameUniform;
    private static volatile boolean persistentDistantFrameRing = !"false".equalsIgnoreCase(System.getProperty("farfield.persistentDistantFrameRing", "true"));
    static void setPersistentDistantFrameRingForProbe(boolean value) { persistentDistantFrameRing = value; }
    private static volatile boolean packEarlyZSolid = !"false".equalsIgnoreCase(System.getProperty("farfield.packEarlyZSolid", "true"));
    static void setPackEarlyZSolidForProbe(boolean value) { packEarlyZSolid = value; }
    private static final int DISTANT_RING_CAM_SLOTS = 4;
    private static final int DISTANT_RING_SHADOW_SLOTS = 8;
    private static final int DISTANT_RING_SLOTS = DISTANT_RING_CAM_SLOTS + DISTANT_RING_SHADOW_SLOTS;
    private GpuBuffer distantFrameRing;
    private GpuBufferSlice.MappedView distantFrameRingMapped;
    private ByteBuffer distantFrameRingBase;
    private int distantFrameRingStride;
    private GpuBufferSlice[] distantFrameRingSlices;
    private final long[] distantFrameSlotSubmit = new long[DISTANT_RING_SLOTS];
    private int distantFrameCamCursor, distantFrameShadowCursor;
    private int lastDistantCamSlot = -1, lastDistantShadowSlot = -1;
    private float lastDistantCamRange = Float.NaN, lastDistantCamReject = Float.NaN;
    private float lastDistantShadowRange = Float.NaN, lastDistantShadowReject = Float.NaN;
    private float lastDistantShadowOx = Float.NaN, lastDistantShadowOy = Float.NaN, lastDistantShadowOz = Float.NaN;
    private GpuBufferSlice activeCameraDistantFrameSlice;
    private boolean ssaoAttempted;
    private volatile boolean ssaoEnabled = true;
    private volatile int ssaoStrength = 50;
    private String ssaoFailure = "", ssaoPath = "not-drawn";
    private boolean ssaoHookWarning;
    private boolean gpuCullingEnabled = !Boolean.getBoolean("farfield.disableGpuCulling");
    private boolean secondPassOcclusionEnabled = !Boolean.getBoolean("farfield.disableSecondPassOcclusion");
    /** farfield.motionPrepass keeps the depth prepass and second cull on every frame that misses the reuse cache. */
    private static final boolean MOTION_PREPASS = Boolean.getBoolean("farfield.motionPrepass");
    private static final boolean DISABLE_MOTION_COALESCE = Boolean.getBoolean("farfield.disableMotionCoalesce");
    private static final boolean MOTION_SKIP_TEMPORAL = !Boolean.getBoolean("farfield.disableMotionSkipTemporal");
    private static final boolean MOTION_PACING = !Boolean.getBoolean("farfield.disableMotionPacing");

    static boolean shouldPublishSceneReadiness(boolean gpuDriven, boolean useGpuCulling, boolean desiredKeysEmpty) {
        return !gpuDriven || !useGpuCulling || !desiredKeysEmpty;
    }

    static final class CameraMotionTracker {
        static final long HOLD_NANOS = 200_000_000L;
        static final long ANCHOR_WINDOW_NANOS = 200_000_000L;
        static final double MOVE_DIST_SQ = 0.25;
        static final float TURN_DOT = 0.9996f;
        private boolean initialized;
        private double lastX, lastY, lastZ;
        private float lastFx, lastFy, lastFz;
        private double anchorX, anchorY, anchorZ;
        private float anchorFx, anchorFy, anchorFz;
        private long anchorSetNs;
        private long motionUntilNs;

        boolean update(double x, double y, double z, float fx, float fy, float fz, long nowNs) {
            if (!initialized) {
                lastX = x; lastY = y; lastZ = z;
                lastFx = fx; lastFy = fy; lastFz = fz;
                anchorX = x; anchorY = y; anchorZ = z;
                anchorFx = fx; anchorFy = fy; anchorFz = fz;
                anchorSetNs = nowNs;
                initialized = true;
                return false;
            }
            double dx = x - lastX, dy = y - lastY, dz = z - lastZ;
            double distSq = dx * dx + dy * dy + dz * dz;
            float dot = fx * lastFx + fy * lastFy + fz * lastFz;
            lastX = x; lastY = y; lastZ = z;
            lastFx = fx; lastFy = fy; lastFz = fz;

            double adx = x - anchorX, ady = y - anchorY, adz = z - anchorZ;
            double anchorDistSq = adx * adx + ady * ady + adz * adz;
            float anchorDot = fx * anchorFx + fy * anchorFy + fz * anchorFz;

            if (distSq >= MOVE_DIST_SQ || dot < TURN_DOT
                    || anchorDistSq >= MOVE_DIST_SQ || anchorDot < TURN_DOT) {
                motionUntilNs = nowNs + HOLD_NANOS;
                anchorX = x; anchorY = y; anchorZ = z;
                anchorFx = fx; anchorFy = fy; anchorFz = fz;
                anchorSetNs = nowNs;
            } else if (nowNs - anchorSetNs >= ANCHOR_WINDOW_NANOS) {
                anchorX = x; anchorY = y; anchorZ = z;
                anchorFx = fx; anchorFy = fy; anchorFz = fz;
                anchorSetNs = nowNs;
            }
            return nowNs < motionUntilNs;
        }

        void reset() {
            initialized = false;
            motionUntilNs = 0L;
            anchorSetNs = 0L;
        }
    }

    static final long READINESS_MOTION_INTERVAL_NANOS = Math.max(0L, Long.getLong("farfield.motionReadinessIntervalMs", 50L)) * 1_000_000L;
    static final long STREAMING_DRAIN_INTERVAL_NANOS = Math.max(0L, Long.getLong("farfield.liveStreamingDrainMs", 32L)) * 1_000_000L;

    static boolean shouldDeferReadinessPoll(boolean motionActive, boolean sourceChanged,
                                            boolean hasCachedReadiness, boolean hasCachedTemplate,
                                            boolean allReadinessDirty, boolean useGpuCulling,
                                            long nowNanos, long lastApplyNanos, long intervalNanos) {
        return motionActive && !sourceChanged && hasCachedReadiness && hasCachedTemplate
                && !allReadinessDirty && useGpuCulling && intervalNanos > 0L
                && lastApplyNanos != 0L && (nowNanos - lastApplyNanos) < intervalNanos;
    }

    private final CameraMotionTracker cameraMotion = new CameraMotionTracker();
    private boolean cameraMotionActive;
    private boolean terrainMotionActive;
    public void setTerrainMotionActive(boolean active) { this.terrainMotionActive = active; }
    public boolean isCameraMotionActive() { return MOTION_PACING && cameraMotionActive; }
    private boolean motionActive() { return MOTION_PACING && (cameraMotionActive || terrainMotionActive); }
    private long lastAlphaSortNanos;
    private long lastReadinessApplyNanos;
    private long lastStreamingDrainNanos;
    /**
     * farfield.temporalOcclusion (default on, read per frame; false restores single-stage moving frames): a frame drawn
     * from its first-stage cut draws only nodes that passed their last own-depth test, culls the rest against the depth
     * those draws wrote, then draws the newly visible. Without it a moving frame has native-depth occlusion only and
     * draws buried far terrain. Paired turning A/B: opaque 0.956 -> 0.655 ms, world 1.66 -> 1.39 ms, late cull 0.08 ms.
     */
    private static boolean temporalOcclusion(){return !"false".equalsIgnoreCase(System.getProperty("farfield.temporalOcclusion"));}
    /** Draws the late-stage commands of a temporal frame after its first-stage commands. */
    private void drawLateOpaque(LevelRenderState state,RenderPass pass,PreparedFrame frame){
        var gpu=frame.gpuFrame();if(gpu==null||!gpu.lateDrawn||gpu.lateFoldedThisDraw)return;
        gpu.drawLate=true;
        try{drawFrame(state,pass,SurfacePass.OPAQUE);}finally{gpu.drawLate=false;}
    }
    private boolean staticReuseEnabled = true;
    private boolean framePayloadCacheEnabled = !Boolean.getBoolean("farfield.disableFramePayloadCache");
    private String gpuFallbackReason = "not initialized";
    private List<LodNodeKey> gpuOrder = List.of();
    private List<ResidentMesh> gpuResidentOrder = List.of();
    private List<LayoutBatch> gpuLayout = List.of();
    private List<Batch> gpuBatches = List.of();
    private List<VulkanVisibility.Candidate> gpuCandidates = List.of();
    private final it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<LodNodeKey> gpuNodeIndices = new it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap<>();
    { gpuNodeIndices.defaultReturnValue(-1); }
    private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap gpuNodeIndexByPacked = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap(4096);
    { gpuNodeIndexByPacked.defaultReturnValue(-1); }
    private final ObjectLinkedOpenHashSet<LodNodeKey> dirtyGeometry = new ObjectLinkedOpenHashSet<>(256);
    private final IntLinkedOpenHashSet dirtyFrameNodes = new IntLinkedOpenHashSet(256);
    private StableSceneSlots<LodNodeKey,MeshPart,BatchKey> stableSlots;
    private SceneList<StableSceneSlots.Part<MeshPart>> previousSceneParts = SceneList.empty();
    private SceneList<StableSceneSlots.Bucket<BatchKey>> previousSceneBuckets = SceneList.empty();
    private SceneList<FrameNode> stableFrameNodes = SceneList.empty();
    private SceneList<LayoutPart> stableInstances = SceneList.empty();
    private FrameNode[] liveFrameNodes = new FrameNode[0];
    private int liveFrameNodeCount;
    private LayoutPart[] liveInstances = new LayoutPart[0];
    private int liveInstanceCount;
    private LodNodeKey[] liveOrder = new LodNodeKey[0];
    private int liveOrderCount;
    private ResidentMesh[] liveResidentOrder = new ResidentMesh[0];
    private int liveResidentOrderCount;
    private LodNodeKey getLiveOrder(int index) {
        return index >= 0 && index < liveOrderCount ? liveOrder[index] : null;
    }
    private void setLiveOrder(int index, LodNodeKey key) {
        if (index >= liveOrder.length) {
            liveOrder = Arrays.copyOf(liveOrder, Math.max(256, Integer.highestOneBit(Math.max(1, index)) << 1));
        }
        liveOrder[index] = key;
        if (index >= liveOrderCount) liveOrderCount = index + 1;
    }
    private ResidentMesh getLiveResident(int index) {
        return index >= 0 && index < liveResidentOrderCount ? liveResidentOrder[index] : null;
    }
    private void setLiveResident(int index, ResidentMesh mesh) {
        if (index >= liveResidentOrder.length) {
            liveResidentOrder = Arrays.copyOf(liveResidentOrder, Math.max(256, Integer.highestOneBit(Math.max(1, index)) << 1));
        }
        liveResidentOrder[index] = mesh;
        if (index >= liveResidentOrderCount) liveResidentOrderCount = index + 1;
    }
    private boolean lastGpuViewValid;
    private double lastGpuViewX, lastGpuViewY, lastGpuViewZ;
    private int lastGpuViewW, lastGpuViewH, lastGpuViewFovOpt;
    private float lastGpuViewThresholdPx, lastGpuViewZoom = 1.0f;
    private final Matrix4f lastGpuViewRot = new Matrix4f();
    private final Matrix4f lastGpuViewProj = new Matrix4f();
    private long lastResidencyViewUpdateNanos;
    private FrameNode getLiveFrameNode(int index) {
        return index >= 0 && index < liveFrameNodeCount ? liveFrameNodes[index] : null;
    }
    private void setLiveFrameNode(int index, FrameNode node) {
        if (index >= liveFrameNodes.length) {
            liveFrameNodes = Arrays.copyOf(liveFrameNodes, Math.max(256, Integer.highestOneBit(Math.max(1, index)) << 1));
        }
        liveFrameNodes[index] = node;
        if (index >= liveFrameNodeCount) liveFrameNodeCount = index + 1;
    }
    private LayoutPart getLiveInstance(int index) {
        return index >= 0 && index < liveInstanceCount ? liveInstances[index] : null;
    }
    private void setLiveInstance(int index, LayoutPart part) {
        if (index >= liveInstances.length) {
            liveInstances = Arrays.copyOf(liveInstances, Math.max(256, Integer.highestOneBit(Math.max(1, index)) << 1));
        }
        liveInstances[index] = part;
        if (index >= liveInstanceCount) liveInstanceCount = index + 1;
    }
    private final SceneColumnIndex readinessIndex = new SceneColumnIndex();
    private final ReadinessMaskAllocator maskAllocator = new ReadinessMaskAllocator();
    private boolean maskLimitResolved;
    private final IntArrayList dirtyRemovalsScratch = new IntArrayList(256);
    private final IntArrayList dirtyNearScratch = new IntArrayList(256);
    private final IntArrayList dirtyFarScratch = new IntArrayList(512);
    private final IntLinkedOpenHashSet nearMaskNodes = new IntLinkedOpenHashSet(1024);
    private final IntLinkedOpenHashSet nextNearMaskNodes = new IntLinkedOpenHashSet(1024);
    private long gpuLayoutBuilds, gpuLayoutPatches, gpuPatchedNodes, gpuTemplateBuilds, gpuTemplatePatches;
    private long gpuInstanceRevision;
    private int gpuPartCount;
    private int gpuCoveredChunks;
    private long residentRevision;
    private long geometryRevision;
    private long gpuOrderRevision = -1;
    private Set<LodNodeKey> candidateKeys = Set.of(), desiredRoots = Set.of();
    private boolean pendingUploads = true;
    private volatile boolean sceneBackpressured;
    private volatile boolean catchUpBurstActive;
    private volatile int scenePublicationBacklog;
    private boolean hotRestoreUploads;
    private boolean externalHotRestore;
    private final java.util.ArrayDeque<RenderTile> transitionUploads=new java.util.ArrayDeque<>();
    private long transitionUploadNanos;
    private final Set<LodNodeKey> debugEvicted = new HashSet<>();
    private final BoundedRequestQueue<LodNodeKey> streamingFeedback = new BoundedRequestQueue<>(16384, key -> key.level() > 0);
    private PersistentRingBuffer frameStream;
    private PersistentRingBuffer readinessStream;
    private final IdentityHashMap<GpuBuffer, GpuFramePayload> gpuFramePayloads = new IdentityHashMap<>();
    private final IdentityHashMap<GpuBuffer, ShadowPlan> shadowPlans = new IdentityHashMap<>();
    private TranslucencyPlan translucentPlan;
    private SparseDepthOrder alphaOrder=new SparseDepthOrder();
    private List<LayoutBatch> indexedAlphaLayout=List.of();
    private boolean sparseAlphaValid;
    /** Camera position the alpha keys are measured from; a background sort moves it after the camera does. */
    private double alphaOriginX,alphaOriginY,alphaOriginZ;
    private java.util.concurrent.CompletableFuture<AlphaSort> alphaSortJob;
    private java.util.concurrent.ExecutorService alphaSorter;
    private long alphaBackgroundSorts;
    private static final double ALPHA_RESORT_SQUARED=Math.pow(Math.max(0.0,
            Double.parseDouble(System.getProperty("farfield.alphaResortBlocks","1"))),2);
    private List<LayoutBatch> legacyAlphaLayout;
    private Set<LodNodeKey> legacyAlphaCut;
    private GpuTranslucencyPlan gpuTranslucencyPlan;
    private GpuShadowPlan gpuShadowPlan;
    private Matrix4f previousTransparencyView;
    private double previousTransparencyX,previousTransparencyY,previousTransparencyZ;
    private static final boolean GPU_SORT=Boolean.parseBoolean(System.getProperty("farfield.gpuSort","true"));
    private static final boolean GPU_SHADOW=Boolean.parseBoolean(System.getProperty("farfield.gpuShadow","true"));
    private boolean orderedTranslucencyOptimizations = true;
    private long translucentPlanBuilds, translucentPlanHits;
    private long framePayloadCacheHits, framePayloadWrites;
    private final GeometryAddressIndex geometryAddressIndex=new GeometryAddressIndex();
    private SceneList<LayoutPart> indexedAddressParts=SceneList.empty();
    private long frameAddressPatches,frameInstanceWrites,framePayloadFullWrites,framePayloadImageCopies;
    private static final boolean LEGACY_PAYLOAD_IMAGE=Boolean.getBoolean("farfield.legacyPayloadImage");
    private static final boolean PAYLOAD_IMAGE=LEGACY_PAYLOAD_IMAGE&&!Boolean.getBoolean("farfield.disablePayloadImage");
    private long payloadImage,maskImage,payloadImageBytes,maskImageBytes;
    private IntBuffer maskImageInts;
    private GpuFramePayload payloadImageState;
    private ByteBuffer uploadScratch;
    private ByteBuffer uploadScratch(int bytes) {
        if(uploadScratch==null||uploadScratch.capacity()<bytes) {
            int cap=Math.max(65536,bytes);
            if(cap<(1<<30))cap=Math.max(cap,Integer.highestOneBit(Math.max(1,bytes)-1)<<1);
            ByteBuffer next=uploadScratch==null?MemoryUtil.memAlloc(cap):MemoryUtil.memRealloc(uploadScratch,cap);
            if(next==null)throw new OutOfMemoryError("FarField upload scratch: "+cap);
            uploadScratch=next;
        }
        return uploadScratch.slice(0,bytes).order(ByteOrder.LITTLE_ENDIAN);
    }
    // Reused per frame: the mirror update and then the ring buffer write each clear them first.
    private final BitSet payloadParts=new BitSet(),payloadMasks=new BitSet();
    private SodiumBridge.ReadinessSnapshot cachedSodiumReadiness;
    private FrameReadinessCache cachedReadinessPages;
    private FrameReadinessCache clippedReadinessPages;
    private static final boolean INCREMENTAL_READINESS_PATCH = !Boolean.getBoolean("farfield.disableIncrementalReadinessPatch");
    private static final boolean INCREMENTAL_UNDERLAY_PATCH = !Boolean.getBoolean("farfield.disableUnderlayTexelPatch");
    private static final class RawReadiness {
        static final RawReadiness EMPTY = new RawReadiness(DescendantMasks.EMPTY_MASKS, 0);
        final int[] masks;
        int nonZeroCols;
        RawReadiness(int[] masks, int nonZeroCols) { this.masks = masks; this.nonZeroCols = nonZeroCols; }
    }
    private static void clearIntSet(IntLinkedOpenHashSet set, int baseCap) {
        int prev = set.size();
        if (prev == 0) return;
        if (prev <= 32) { while (!set.isEmpty()) set.removeFirstInt(); return; }
        set.clear();
        if (prev > baseCap * 4) set.trim(baseCap);
    }
    private static <T> void clearObjSet(ObjectLinkedOpenHashSet<T> set, int baseCap) {
        int prev = set.size();
        if (prev == 0) return;
        if (prev <= 32) { while (!set.isEmpty()) set.removeFirst(); return; }
        set.clear();
        if (prev > baseCap * 4) set.trim(baseCap);
    }
    private final IdentityHashMap<RenderTile, int[]> tileReadinessMasks = new IdentityHashMap<>();
    private final IdentityHashMap<RenderTile, RawReadiness> rawTileReadinessMasks = new IdentityHashMap<>();
    private final ReadinessTexelPatchLog readinessPatchLog = new ReadinessTexelPatchLog();
    private final int[] readinessScratch4 = new int[4];
    private long rawReadinessEpoch;
    private long tileReadinessHits, tileReadinessMisses;
    private long readinessColumnPatches, readinessColumnSkips, texelPatchesApplied, underlayTexelPatches;
    /** Diagnostic: where prepares over 10 ms spent their time (phase totals and maxima). */
    private final SlowFrameProfile slowPrepare=new SlowFrameProfile(10_000_000L);
    private static final boolean GPU_DIAGNOSTICS = Boolean.getBoolean("farfield.gpuDiagnostics");
    public static boolean gpuDiagnosticsEnabled() { return GPU_DIAGNOSTICS; }
    private static final String[] RENDER_PHASE_NAMES = {
            "begin.idMesherPoll", "begin.idMesherSubmit", "begin.paged", "begin.drain", "begin.total",
            "opaque.ssaoCapture", "opaque.dispatch", "opaque.drawFirst", "opaque.dispatchLate",
            "opaque.drawLate", "opaque.dispatchFinal", "opaque.ssaoDispatch", "opaque.ssaoComposite", "opaque.total",
            "classic.transPlan", "classic.gather", "classic.draw",
            "end.gpuVis", "end.paged", "end.idMesher", "end.streamRotate", "end.total",
            "gap.endToBegin", "gap.beginToPrepare", "gap.prepareToOpaque", "gap.opaqueToClassic", "gap.classicToEnd"
    };
    private final long[] renderPhaseNanos = new long[RENDER_PHASE_NAMES.length];
    private final long[] renderPhaseMaxNanos = new long[RENDER_PHASE_NAMES.length];
    private final long[] renderPhaseCalls = new long[RENDER_PHASE_NAMES.length];
    private long frameGapStampNs;
    private int frameGapStage;
    private static long encoderSubmitNanos, encoderSubmitMaxNanos, encoderSubmitCalls;
    private static final long[] ENCODER_SUBMIT_STAGE_NANOS = new long[7];
    private static final long[] ENCODER_SUBMIT_STAGE_CALLS = new long[7];
    private static volatile int activeFrameGapStage;
    private RenderThreadSampler renderThreadSampler;
    private void setFrameGapStage(int stage, long stampNs) {
        frameGapStage = stage;
        frameGapStampNs = stampNs;
        activeFrameGapStage = stage;
    }
    public static void recordEncoderSubmit(long elapsedNanos) {
        encoderSubmitNanos += elapsedNanos;
        if (elapsedNanos > encoderSubmitMaxNanos) encoderSubmitMaxNanos = elapsedNanos;
        encoderSubmitCalls++;
        int stage = activeFrameGapStage;
        if (stage < 0 || stage >= ENCODER_SUBMIT_STAGE_NANOS.length) stage = 0;
        ENCODER_SUBMIT_STAGE_NANOS[stage] += elapsedNanos;
        ENCODER_SUBMIT_STAGE_CALLS[stage]++;
    }
    private static final class RenderThreadSampler {
        private static final String[] STAGE_NAMES = {
                "init", "beginToPrepare", "prepareToOpaque", "opaqueToClassic", "classicToEnd", "endToBegin", "inFarField"
        };
        private final long renderThreadId;
        private final long[] stageCounts = new long[STAGE_NAMES.length];
        private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.LongAdder> stacks =
                new java.util.concurrent.ConcurrentHashMap<>(512);
        private final Thread thread;
        private volatile boolean running = true;

        RenderThreadSampler(long renderThreadId) {
            this.renderThreadId = renderThreadId;
            this.thread = new Thread(this::run, "FarField-Diag-Sampler");
            this.thread.setDaemon(true);
            this.thread.setPriority(Thread.NORM_PRIORITY - 1);
            this.thread.start();
        }

        private void run() {
            var mx = java.lang.management.ManagementFactory.getThreadMXBean();
            while (running) {
                java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L);
                if (!running) break;
                int stage = activeFrameGapStage;
                if (stage <= 0 || stage >= stageCounts.length) continue;
                var info = mx.getThreadInfo(renderThreadId, 28);
                if (info == null) continue;
                stageCounts[stage]++;
                String key = sanitize(STAGE_NAMES[stage] + "|" + info.getThreadState() + "|" + summarizeStack(info.getStackTrace()));
                stacks.computeIfAbsent(key, k -> new java.util.concurrent.atomic.LongAdder()).increment();
            }
        }

        private static boolean isWrapperFrame(String cls) {
            return cls.startsWith("java.") || cls.startsWith("jdk.") || cls.startsWith("sun.")
                    || cls.startsWith("org.lwjgl.system.");
        }

        private static String summarizeStack(StackTraceElement[] trace) {
            if (trace == null || trace.length == 0) return "<empty>";
            var sb = new StringBuilder(128);
            int added = 0;
            for (int i = 0; i < trace.length && added < 3; i++) {
                if (!isWrapperFrame(trace[i].getClassName())) {
                    if (added > 0) sb.append(" <- ");
                    appendFrame(sb, trace[i]);
                    added++;
                }
            }
            if (added == 0) {
                for (int i = 0; i < trace.length && i < 2; i++) {
                    if (i > 0) sb.append(" <- ");
                    appendFrame(sb, trace[i]);
                }
            }
            return sb.toString();
        }

        private static void appendFrame(StringBuilder sb, StackTraceElement e) {
            String cls = e.getClassName();
            int dot = cls.lastIndexOf('.');
            String shortCls = dot >= 0 ? cls.substring(dot + 1) : cls;
            int slash = shortCls.indexOf('/');
            if (slash >= 0) shortCls = shortCls.substring(0, slash);
            sb.append(shortCls).append('.').append(e.getMethodName()).append(':').append(e.getLineNumber());
        }

        private static String sanitize(String s) {
            return s.replace(',', '_').replace('=', '_').replace('{', '_').replace('}', '_')
                    .replace('[', '_').replace(']', '_');
        }

        Map<String, Object> snapshot() {
            var out = new LinkedHashMap<String, Object>();
            long total = 0L;
            for (int i = 1; i < STAGE_NAMES.length; i++) {
                total += stageCounts[i];
                out.put("_stage_" + STAGE_NAMES[i], stageCounts[i]);
            }
            out.put("_totalSamples", total);
            record Entry(String key, long count) {}
            var entries = new ArrayList<Entry>(stacks.size());
            for (var e : stacks.entrySet()) {
                entries.add(new Entry(e.getKey(), e.getValue().sum()));
            }
            entries.sort((a, b) -> Long.compare(b.count(), a.count()));
            int limit = Math.min(40, entries.size());
            for (int i = 0; i < limit; i++) {
                var e = entries.get(i);
                out.put(e.key(), e.count());
            }
            return out;
        }

        void stop() {
            running = false;
            thread.interrupt();
        }
    }
    private void recordRenderPhase(int idx, long elapsed) {
        renderPhaseNanos[idx] += elapsed;
        if (elapsed > renderPhaseMaxNanos[idx]) renderPhaseMaxNanos[idx] = elapsed;
        renderPhaseCalls[idx]++;
    }
    private static final String[] TEMPLATE_BREAKDOWN_NAMES={"readiness","build","paged","materials","stream"};
    private final long[] templateBreakdownNanos=new long[TEMPLATE_BREAKDOWN_NAMES.length];
    private final long[] templateBreakdownMaxNanos=new long[TEMPLATE_BREAKDOWN_NAMES.length];
    private void recordTemplateBreakdown(int idx,long elapsed){
        templateBreakdownNanos[idx]+=elapsed;
        if(elapsed>templateBreakdownMaxNanos[idx])templateBreakdownMaxNanos[idx]=elapsed;
    }
    private long nearRingPatches;
    /** Horizontal radius (blocks) inside which surfaces yield to ready native sections, as last sent to the shaders. */
    private float nativeCoverageRadius;
    private long shaderPackShadowSkips;
    /** Diagnostic: shader-pack opaque passes, those with a depth prepass, and frames without a GPU cull dispatch. */
    private long shaderPackOpaquePasses, shaderPackDepthPasses, shaderPackEqualPasses, shaderPackUndispatched;
    private CachedFramePreparation cachedGpuFramePreparation;
    private GpuFrameTemplate cachedGpuFrameTemplate;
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
    /** Render-thread CPU totals since start, for per-frame averages while moving. */
    private long prepareNanosTotal,prepareCalls;
    private long beginFrameNanosTotal,beginFrameCalls,endFrameNanosTotal,endFrameCalls;
    private long prevBeginFrameNs,wallActiveNanos,wallActiveFrames;
    private LodNodeKey[] evictionScratchKeys=new LodNodeKey[0];
    private long[] evictionScratchScores=new long[0];
    private volatile long drawNanosLastFrame;
    private volatile long shaderPackOpaqueNanosLastFrame;
    private volatile long shaderPackTranslucentNanosLastFrame;
    private volatile long shaderPackShadowPrepareNanosLastFrame;
    private volatile long shaderPackShadowDrawNanosLastFrame;
    private long beginFrameTraceCalls,beginFrameTraceNanos,endFrameTraceCalls,endFrameTraceNanos;
    private volatile String activeFingerprint = fingerprint(List.of());
    private volatile String frameFingerprint = "nodes=0;quads=0;fnv64=0";
    private volatile PreparedFrame fingerprintFrame;
    private boolean activeFingerprintDirty;
    private volatile boolean indirectActive;

    /** Register this static listener on the mod event bus. */
    public static void registerPipelines(RegisterRenderPipelinesEvent event) {
        for (RenderPipeline pipeline : COMPACT_PIPELINES) event.registerPipeline(pipeline);
        for (RenderPipeline pipeline : EXPANDED_PIPELINES) event.registerPipeline(pipeline);
        event.registerPipeline(INDEXED_SOLID_OPAQUE);
        event.registerPipeline(INDEXED_SOLID_OPAQUE_NO_SSAO);
        event.registerPipeline(INDEXED_SOLID_PRE_DEPTH);
        event.registerPipeline(INDEXED_CUTOUT_COMPACT_OPAQUE);
        event.registerPipeline(INDEXED_CUTOUT_COMPACT_OPAQUE_NO_SSAO);
        event.registerPipeline(INDEXED_CLASSIC_COMPACT);
        event.registerPipeline(SSAO_COMPOSITE_PIPELINE);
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
        setTiles(tiles, PersistentEmptyMap.EmptyDelta.EMPTY, desiredKeys, knownDiskKeys);
    }

    public synchronized void setTiles(List<RenderTile> tiles, PersistentEmptyMap.EmptyDelta emptyDelta,
                                      Set<LodNodeKey> desiredKeys, Set<LodNodeKey> knownDiskKeys) {
        if (!closed) sceneInputs.replace(tiles,emptyDelta,desiredKeys,knownDiskKeys);
    }

    /** Ordinary updates carry only changed geometry and disk membership; the target cut is optional. */
    public void updateTiles(Collection<RenderTile> changed,Set<LodNodeKey> removed,
                            Set<LodNodeKey> desired,Set<LodNodeKey> knownAdded,Set<LodNodeKey> knownRemoved) {
        updateTiles(changed,removed,PersistentEmptyMap.EmptyDelta.EMPTY,desired,knownAdded,knownRemoved);
    }

    public void updateTiles(Collection<RenderTile> changed,Set<LodNodeKey> removed,
                            PersistentEmptyMap.EmptyDelta emptyDelta,
                            Set<LodNodeKey> desired,Set<LodNodeKey> knownAdded,Set<LodNodeKey> knownRemoved) {
        if(!closed)sceneInputs.updateDelta(changed,removed,emptyDelta,desired,knownAdded,knownRemoved);
    }

    /** Invalidate stale geometry without flushing unrelated coverage or GPU pages. */
    public synchronized void invalidateNodes(Set<LodNodeKey> keys) {
        if (keys.isEmpty()) return;
        Set<LodNodeKey> removed = Set.copyOf(keys);
        long version=sceneInputs.invalidate(removed);
        invalidations.add(removed,version);
    }

    public void setRenderDistanceBlocks(int distance) {
        int next=Math.max(16,distance);
        if(renderDistanceBlocks!=next){cachedGpuFramePreparation=null;staticSceneEpoch++;}
        renderDistanceBlocks = next;
    }

    int shaderPackTerrainRangeBlocks() {
        return closed || !input.hasNodes() ? 0 : renderDistanceBlocks;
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
        long next = GeometryMode.budgetBytes(Integer.toString(budget));
        if (next == maxArenaBytes) return;
        maxArenaBytes = next;
        residentBudgetBytes = GeometryCapacity.residentLimit(next,PAGED);
        refinementDirty=true;
        if(PAGED&&pagedGeometry!=null){
            if(pagedGeometry.setBudget(next)){
                geometryMigrations.clear();
                residents.keySet().stream().sorted(Comparator.comparingInt(LodNodeKey::level).reversed())
                        .forEach(geometryMigrations::addLast);
            }
            return;
        }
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
        result.put("initializationFailure", ssaoFailure); result.put("ordinaryPath", ssaoPath);
        if (ssao != null) result.putAll(ssao.diagnostics());
        return Map.copyOf(result);
    }

    private void extendDistanceFog(ViewportEvent.RenderFog event) {
        if (closed || !input.hasNodes()) {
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

    public void setSessionActive(boolean active) {
        RenderSystem.assertOnRenderThread();
        sessionActive = active;
    }

    /** Invalidates old-world snapshots immediately; GPU disposal stays on the render thread. */
    public synchronized void clear() {
        if (prepareCalls > 0 || shaderPackOpaquePasses > 0 || beginFrameCalls > 0) {
            double prepMs = prepareNanosTotal / 1_000_000.0;
            double beginMs = beginFrameNanosTotal / 1_000_000.0;
            double endMs = endFrameNanosTotal / 1_000_000.0;
            double wallAvgMs = wallActiveFrames > 0 ? (wallActiveNanos / 1_000_000.0) / wallActiveFrames : 0.0;
            double wallFps = wallActiveNanos > 0L ? (wallActiveFrames * 1_000_000_000.0) / wallActiveNanos : 0.0;
            FarField.LOGGER.info(
                    "FarField session render CPU summary: prepareCalls={} prepareMs={} ({} ms/call), beginMs={} ({} ms/call), endMs={} ({} ms/call), wall[frames={}, frameMs={}, activeFps={}], packOpaquePasses={} (depth={} equal={} undispatched={}), packMs[dispatch={}, opaqueDraw={}, opaque={}, translucent={}, shadowPrepare={}, shadowDraw={}], gpuVis[cachedFrames={}, visResolves={}, visCutoutDraws={}, softDispatches={}, nativeSolidMeshDraws={}], reclaims={}, deferrals={}, residentMiB={}",
                    prepareCalls, String.format(java.util.Locale.ROOT, "%.1f", prepMs),
                    String.format(java.util.Locale.ROOT, "%.3f", prepareCalls > 0 ? prepMs / prepareCalls : 0.0),
                    String.format(java.util.Locale.ROOT, "%.1f", beginMs),
                    String.format(java.util.Locale.ROOT, "%.3f", beginFrameCalls > 0 ? beginMs / beginFrameCalls : 0.0),
                    String.format(java.util.Locale.ROOT, "%.1f", endMs),
                    String.format(java.util.Locale.ROOT, "%.3f", endFrameCalls > 0 ? endMs / endFrameCalls : 0.0),
                    wallActiveFrames,
                    String.format(java.util.Locale.ROOT, "%.3f", wallAvgMs),
                    String.format(java.util.Locale.ROOT, "%.1f", wallFps),
                    shaderPackOpaquePasses, shaderPackDepthPasses, shaderPackEqualPasses, shaderPackUndispatched,
                    String.format(java.util.Locale.ROOT, "%.1f", packPathNanos[0] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", packPathNanos[1] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", packPathNanos[2] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", packPathNanos[3] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", packPathNanos[4] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", packPathNanos[5] / 1_000_000.0),
                    gpuVisibility == null ? 0 : gpuVisibility.cachedFramesCount(),
                    gpuVisibility == null ? 0 : gpuVisibility.visResolvesCount(),
                    gpuVisibility == null ? 0 : gpuVisibility.packVisCutoutDrawsCount(),
                    gpuVisibility == null ? 0 : gpuVisibility.softDispatchesCount(),
                    gpuVisibility == null ? 0 : gpuVisibility.nativeSolidMeshDrawsCount(),
                    budgetReclaims, budgetDeferrals, residentBytes / (1024L * 1024L));
            if (gpuVisibility != null) {
                FarField.LOGGER.info("FarField session GPU visibility prep summary: {}", gpuVisibility.sessionPrepSummary());
                FarField.LOGGER.info("FarField session GPU timings: {}", gpuVisibility.sessionGpuTimingsSummary());
            }
            var templateSummary = new StringBuilder(128);
            for (int i = 0; i < TEMPLATE_BREAKDOWN_NAMES.length; i++) {
                if (i > 0) templateSummary.append(", ");
                templateSummary.append(TEMPLATE_BREAKDOWN_NAMES[i]).append('=')
                        .append(String.format(java.util.Locale.ROOT, "%.1f", templateBreakdownNanos[i] / 1e6))
                        .append(" (max=").append(String.format(java.util.Locale.ROOT, "%.2f", templateBreakdownMaxNanos[i] / 1e6)).append(')');
            }
            FarField.LOGGER.info("FarField session prepare CPU breakdown: templateMs=[{}], slowPrepare={}",
                    templateSummary, slowPrepare.snapshot());
            Arrays.fill(templateBreakdownNanos, 0L);
            Arrays.fill(templateBreakdownMaxNanos, 0L);
            prepareCalls = prepareNanosTotal = 0L;
            beginFrameCalls = beginFrameNanosTotal = 0L;
            endFrameCalls = endFrameNanosTotal = 0L;
            prevBeginFrameNs = wallActiveNanos = wallActiveFrames = 0L;
            shaderPackOpaquePasses = shaderPackDepthPasses = shaderPackEqualPasses = shaderPackUndispatched = 0;
            Arrays.fill(packPathNanos, 0L);
        }
        sceneInputs.clear(); input = sceneInputs.latest();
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
        prioritizeInitialUpload(tiles,packed,PersistentEmptyMap.EMPTY,topology);
    }
    public void prioritizeInitialUpload(Map<LodNodeKey,RenderTile> tiles,
                                        Map<LodNodeKey,PackedGeometry> packed,
                                        PersistentEmptyMap empty,HotGpuTopology topology) {
        clearEncodedResults();
        prepackedGeometry.clear();
        hotPackedBytes=0;
        pendingHotTopology=topology;
        if (GEOMETRY_MODE == GeometryMode.COMPACT) for (var entry : packed.entrySet()) {
            RenderTile tile = tiles.get(entry.getKey());
            if (tile != null && !tile.knownEmpty() && entry.getValue().quads() == tile.mesh().quadCount()) {
                prepackedGeometry.put(tile.mesh(), entry.getValue());
                hotPackedBytes+=entry.getValue().bytes();
            }
        }
        if (empty != null && !empty.isEmpty()) {
            boolean gpuDriven = gpuDrivenMode();
            empty.forEachPacked(
                    (pk, flags) -> {
                        if (gpuDriven) putEmptyPacked(pk, flags);
                        else {
                            LodNodeKey k = LodNodeKey.unpack(pk);
                            if (geometryDemandTargets.contains(k)) putEmptyPacked(pk, flags);
                        }
                    },
                    (k, flags) -> {
                        if (gpuDriven || geometryDemandTargets.contains(k)) putEmptyOverflow(k, flags);
                    });
        }
        hotRestoreUploads=true; invalidateUploadQueue();
    }
    /** Prime the initial GPU tree from an off-thread working set before Frame 1 renders. */
    public void primeHotTopology(HotGpuTopology topology) { pendingHotTopology=topology; }
    public boolean initialUploadComplete() { return !hotRestoreUploads && sceneInputs.idle(); }
    public void setHotRestoreActive(boolean active) {
        RenderSystem.assertOnRenderThread();
        externalHotRestore = active;
        if (active) hotRestoreUploads = true;
    }
    /** Caller has verified the same world, source and persisted resource identity. */
    public void restoreGeometryWorkingSet(Set<LodNodeKey> previousTargets,Set<LodNodeKey> previous) {
        RenderSystem.assertOnRenderThread();
        long now=System.nanoTime()/1_000_000L;
        recentDraws.observe(previous,now);recentGeometry=recentDraws.snapshot(now);
        if(gpuDrivenMode())return;
        refinementService.restoreTargets(previousTargets);
        refinementDirty=true;
    }
    /** Local material tokens and immutable source identity survive a verified hot snapshot. */
    public Map<LodNodeKey,PackedGeometry> resolvedHotGeometry(Map<LodNodeKey,RenderTile> tiles) {
        RenderSystem.assertOnRenderThread();
        if(materialGeneration!=MaterialResolver.generation())return Map.of();
        var result=new HashMap<LodNodeKey,PackedGeometry>();
        for(var tile:tiles.values()) {
            var packed=prepackedGeometry.get(tile.mesh());
            if(packed!=null)result.put(tile.key(),packed.residentForm());
        }
        return result;
    }
    public boolean allUploadsCompleteForTelemetry() { return !pendingUploads && sceneInputs.idle() && (gpuDrivenMode() || !refinementDirty && refinementService.idle()); }
    /** Pause optional derived loading while the authoritative upload queue drains. */
    public boolean sceneBackpressured() { return sceneBackpressured; }
    public void setCatchUpBurstActive(boolean active) { this.catchUpBurstActive = active; }
    /** Published by the render owner; admission also reserves outstanding CPU reads. */
    public int scenePublicationBacklog() { return scenePublicationBacklog; }

    private int selectGeometryPageBytes() {
        int supported=Math.min(VulkanGeometryLimits.pageBytes(GEOMETRY_MODE),
                (int)Long.highestOneBit(maxArenaBytes/2));
        // Larger Vulkan pages remove an entire set of draw submissions for a
        // large hot window. Small and cold worlds keep the old 32 MiB ceiling.
        return hotPackedBytes>32L*1024*1024?supported:Math.min(supported,32*1024*1024);
    }

    /** Populate immutable world geometry while the loading transition is still active. */
    public void preloadHotGeometry(Collection<RenderTile> restored,int loadingDistanceBlocks) {
        RenderSystem.assertOnRenderThread();
        if(closed||!hotRestoreUploads||GEOMETRY_MODE!=GeometryMode.COMPACT)return;
        // The cache owner has already validated these immutable meshes. Source publication
        // is asynchronous now; the loading transition must not miss its one preupload call
        // merely because that source version is still being indexed by the worker.
        var player=Minecraft.getInstance().player;
        if(player==null)return;
        transitionUploads.clear();
        restored.stream().filter(tile->!tile.knownEmpty()&&rootOf(tile.key()).distanceSquaredTo(
                player.getX(),player.getY(),player.getZ())<=(double)loadingDistanceBlocks*loadingDistanceBlocks)
                .sorted(Comparator.comparingInt((RenderTile tile)->tile.key().level()).reversed()
                        .thenComparingDouble(tile->tile.key().distanceSquaredTo(player.getX(),player.getY(),player.getZ())))
                .forEach(transitionUploads::addLast);
        pumpTransitionUploads();
    }

    /** Overlap ready geometry with loading frames; one pending encoding cannot block its peers. */
    private void pumpTransitionUploads() {
        if(transitionUploads.isEmpty()||closed)return;
        if(!geometryPageLimitChecked) {
            geometryPageLimitChecked=true;
            geometryPageBytes=selectGeometryPageBytes();
            geometryPlans.setPageBytes(geometryPageBytes);
        }
        materialGeneration=MaterialResolver.generation();
        residentGeneration=generation.get();
        long started=System.nanoTime();
        long budget=Math.max(0,HOT_UPLOAD_NANOS_PER_FRAME-transitionUploadNanos);
        long repayment=Math.min(uploadDebtNanos,budget);uploadDebtNanos-=repayment;budget-=repayment;
        if(budget==0)return;
        int attempts=Math.min(128,transitionUploads.size());long bytes=0;
        bulkUpload=PAGED?null:new BulkUpload();
        try {
            for(int attempt=0;attempt<attempts&&!transitionUploads.isEmpty();attempt++) {
                if(attempt>0&&(System.nanoTime()-started>=budget||bytes>=HOT_UPLOAD_BYTES_PER_FRAME))break;
                RenderTile tile=transitionUploads.removeFirst();
                QuadMesh mesh=tile.mesh();
                if(residents.containsKey(tile.key()))continue;
                if(mesh.quadCount()==0) {
                    putResident(tile.key(),new ResidentMesh(tile,List.of(),null,0,0,0,0,0));
                    continue;
                }
                PackedGeometry packed=prepackedGeometry.get(mesh);
                if(packed==null)continue;
                boolean ready=true;
                for(String key:mesh.materialKeys())if(!key.isEmpty()&&!MaterialResolver.prepare(key)){ready=false;break;}
                if(!ready){transitionUploads.addLast(tile);continue;}
                if(residentBytes+packed.bytes()>residentBudgetBytes)continue;
                if(bytes>0&&bytes+packed.bytes()>HOT_UPLOAD_BYTES_PER_FRAME){transitionUploads.addFirst(tile);break;}
                UploadResult uploaded=uploadPacked(tile,packed,null);
                if(uploaded==null){transitionUploads.addLast(tile);continue;}
                putResident(tile.key(),uploaded.resident());
                residentBytes+=uploaded.resident().bytes();
                residentQuads+=mesh.quadCount();
                bytes+=packed.bytes();
            }
            if(bulkUpload!=null)bulkUpload.flush();
        } finally {bulkUpload=null;}
        activeFingerprintDirty=true;
        materials.uploadPending();
        long elapsed=System.nanoTime()-started;transitionUploadNanos+=elapsed;
        if(elapsed>budget){uploadDebtNanos+=elapsed-budget;uploadOverruns++;}
    }

    @Override
    public void close() {
        closed = true;
        if (renderThreadSampler != null) {
            renderThreadSampler.stop();
            renderThreadSampler = null;
        }
        clear();
        sceneInputs.close();
        refinementService.close();
        if(alphaSorter!=null){alphaSorter.shutdownNow();alphaSorter=null;alphaSortJob=null;}
        freePayloadImage();
        if(uploadScratch!=null){MemoryUtil.memFree(uploadScratch);uploadScratch=null;}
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
    public dev.farfield.lod.selection.ScreenSpaceView residencyView() { return residencyView; }
    public long residencyViewEpoch() { return residencyViewEpoch; }
    public Set<LodNodeKey> recentGeometryUse(){return recentGeometry;}
    public Set<LodNodeKey> geometryWorkingSet(){return gpuDrivenMode()?Set.copyOf(residentKeys):geometryTargets;}
    public boolean geometryReady(RenderTile tile){
        if(tile.knownEmpty())return emptyResidents.contains(tile.key());
        var uploaded=residents.get(tile.key());
        return uploaded!=null&&uploaded.sameSource(tile.mesh())
                &&(!gpuCullingEnabled||gpuVisibility==null||gpuReadyKeys.contains(tile.key()));
    }
    /** Copy ownership has transferred; GPU visibility feedback is intentionally independent. */
    public boolean geometryUploaded(RenderTile tile){
        if(tile.knownEmpty())return emptyResidents.contains(tile.key());
        var gpu=residents.get(tile.key());return gpu!=null&&gpu.sameSource(tile.mesh());
    }
    /** A current GPU descriptor can satisfy demand after CPU metadata eviction. */
    public boolean geometryUploaded(LodNodeKey key){return activeUploadReadyKeysEd != null ? activeUploadReadyKeysEd.contains(key) : uploadReadyKeys.contains(key);}
    public void setCpuGeometrySinks(java.util.function.Consumer<RenderTile> uploaded,java.util.function.Consumer<RenderTile> missing,
                                    java.util.function.Consumer<LodNodeKey> evicted){
        uploadedGeometrySink=java.util.Objects.requireNonNull(uploaded);missingCpuGeometrySink=java.util.Objects.requireNonNull(missing);
        evictedGeometrySink=java.util.Objects.requireNonNull(evicted);
    }
    public void releaseCpuGeometry(RenderTile tile){
        RenderSystem.assertOnRenderThread();geometryPlans.remove(tile.mesh());releasePrepacked(tile.mesh());
        encodingRequests.remove(tile.mesh());
    }
    public void setResolvedGeometrySink(java.util.function.BiFunction<RenderTile,PackedGeometry,RenderTile> sink){
        resolvedGeometrySink=java.util.Objects.requireNonNull(sink);
    }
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
    public long shaderPackOpaqueNanosLastFrame() { return shaderPackOpaqueNanosLastFrame; }
    public long shaderPackTranslucentNanosLastFrame() { return shaderPackTranslucentNanosLastFrame; }
    public long shaderPackShadowPrepareNanosLastFrame() { return shaderPackShadowPrepareNanosLastFrame; }
    public long shaderPackShadowDrawNanosLastFrame() { return shaderPackShadowDrawNanosLastFrame; }
    public Map<String,Long> debugFrameEventTimings() {
        return Map.of("beginFrameCalls",beginFrameTraceCalls,"beginFrameNanos",beginFrameTraceNanos,
                "endFrameCalls",endFrameTraceCalls,"endFrameNanos",endFrameTraceNanos);
    }
    public String debugInputFingerprint() {
        if (input.emptyMap().isEmpty()) return fingerprint(input.tiles());
        var all = new ArrayList<RenderTile>(input.tiles().size() + input.emptyMap().size());
        all.addAll(input.tiles());
        input.emptyMap().forEachKey(k -> all.add(RenderTile.empty(k)));
        return fingerprint(all);
    }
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
        if(gpuCullingEnabled!=enabled){cachedGpuFramePreparation=null;staticSceneEpoch++;if(enabled)cpuReadyCoverage.clear();}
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

    /** Isolated same-scene comparison; does not change sorting or visibility. */
    public void setOrderedTranslucencyOptimizationsEnabled(boolean enabled) {
        RenderSystem.assertOnRenderThread();
        orderedTranslucencyOptimizations = enabled;
        translucentPlan = null;
        alphaOrder=new SparseDepthOrder();indexedAlphaLayout=List.of();sparseAlphaValid=false;legacyAlphaLayout=null;legacyAlphaCut=null;
        gpuTranslucencyPlan = null;
        gpuShadowPlan = null;
    }

    /** Fixed-scene probe: compare ring-slot reuse with the full host upload. */
    public void setFramePayloadCacheEnabled(boolean enabled) {
        RenderSystem.assertOnRenderThread();
        framePayloadCacheEnabled = enabled;
        if (!enabled) gpuFramePayloads.clear();
    }

    public int streamingFeedbackSize() {
        return streamingFeedback.size();
    }

    public boolean hasStreamingFeedback() {
        return streamingFeedbackSize() > 0;
    }

    /** GPU feedback plus bounded screen demand beyond the sparse startup metadata index. */
    public List<LodNodeKey> drainStreamingRequests() {
        return drainStreamingRequests(Set.of());
    }
    public List<LodNodeKey> drainStreamingRequests(Set<LodNodeKey> unavailable) {
        return drainStreamingRequests(unavailable,Set.of(),Integer.MAX_VALUE);
    }
    public List<LodNodeKey> drainStreamingRequests(Set<LodNodeKey> unavailable,Set<LodNodeKey> alreadyQueued,int maximum) {
        if(gpuDrivenMode()){
            return streamingFeedback.drainWithPriority(key->!unavailable.contains(key)&&!alreadyQueued.contains(key),Math.max(0,maximum),4096);
        }
        var result=streamingFeedback.drain(refinementSourceRequests,
                key->!unavailable.contains(key)&&!alreadyQueued.contains(key),maximum);
        List<LodNodeKey> rejected=null;
        for(var request:refinementSourceRequests){
            if(!unavailable.contains(request))continue;
            if(rejected==null)rejected=new ArrayList<>();
            rejected.add(request);
        }
        // Resource/GPU resets can forget negatives while the source cache survives.
        // Relearn only outstanding discovery requests: repeated GPU readback of a
        // known missing node must not continuously restart background planning.
        if(rejected!=null)streamingSourceAvailable(rejected,false);
        return result;
    }

    /** Negative reads must release discovery slots; a source change makes the exact key eligible again. */
    public void streamingSourceAvailable(Collection<LodNodeKey> keys,boolean available) {
        RenderSystem.assertOnRenderThread();
        if(keys.isEmpty()||gpuDrivenMode())return;
        refinementService.sourceAvailable(keys,available);refinementDirty=true;
    }
    public void resetStreamingSources() {
        RenderSystem.assertOnRenderThread();if(gpuDrivenMode())return;refinementService.resetSourceAvailability();refinementDirty=true;
    }
    /** Vanilla coverage changed independently of camera position or LOD quality. */
    public void nativeViewChanged(){
        RenderSystem.assertOnRenderThread();
        cachedSodiumReadiness=null;cachedGpuFramePreparation=null;cachedGpuFrameTemplate=null;
        residencyView=null;residencyViewEpoch++;refinementDirty=true;staticSceneEpoch++;
    }
    public Set<LodNodeKey> refinementSourceGaps(){return refinementSourceGaps;}

    /** Probe: force a real missing GPU node until its GPU request is read back. */
    public boolean debugEvictGpuNode(LodNodeKey key) {
        RenderSystem.assertOnRenderThread();
        if (!input.knownDiskKeys().contains(key)) return false;
        ResidentMesh resident = removeResident(key);
        if (resident != null) {
            retire(resident); debugEvicted.add(key); activeFingerprintDirty = true;
            return true;
        }
        if (removeEmptyKey(key)) {
            debugEvicted.add(key); activeFingerprintDirty = true;
            return true;
        }
        return false;
    }

    /** GUI-only scalar snapshot. Does not inspect visibility readback or create timestamp queries. */
    public dev.farfield.client.monitor.MonitorSnapshot.Geometry monitorSnapshot() {
        RenderSystem.assertOnRenderThread();
        return new dev.farfield.client.monitor.MonitorSnapshot.Geometry(
                pagedGeometry==null?residentBytes:pagedGeometry.liveBytes(),
                pagedGeometry==null?allocatedArenaBytes:pagedGeometry.allocatedBytes(),
                pagedGeometry==null?0:pagedGeometry.retiredBytes(),
                pagedGeometry==null?residentBudgetBytes:pagedGeometry.dataCapacityBytes(),maxArenaBytes,
                pendingSceneUploads.size(),refinementDeferredGroups,geometryMigrations.size(),
                gpuCullingEnabled&&gpuVisibility!=null?gpuCoveredChunks:residents.isEmpty()&&emptyResidents.isEmpty()?0:-1,
                refinementCoverageBytes,residentBudgetBytes,refinementGroups,refinementStatus);
    }

    /** Completed GPU counters, read without waiting from fenced frame slots. */
    /** GPU stage timings (farfield.gpuTimestamps), or empty when the probe is off or the visibility pass is not built. */
    @SuppressWarnings("unchecked")
    /** GPU visibility counters (submitted quads need farfield.gpuDiagnostics), for measurement probes. */
    public Map<String, Object> gpuVisibilityDiagnostics() { return gpuVisibility == null ? Map.of() : gpuVisibility.diagnostics(); }
    public Map<String, Object> gpuTimingSnapshot() {
        if (gpuVisibility == null) return Map.of();
        var timings = gpuVisibility.diagnostics().get("gpuTimings");
        return timings instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }
    public Map<String, Object> debugGpuCulling() {
        RenderSystem.assertOnRenderThread();
        var result = new LinkedHashMap<String, Object>();
        result.put("gpuNodeTableCapacity",GpuHierarchy.Persistent.MAX_NODES);
        result.put("gpuPartTableCapacity",GpuHierarchy.Persistent.MAX_PARTS);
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
        result.put("lastShadowUseNodes",shadowUseSample.size());
        result.put("framePayloadCache", framePayloadCacheEnabled);
        result.put("framePayloadCacheHits", framePayloadCacheHits);
        result.put("framePayloadWrites", framePayloadWrites);
        result.put("frameAddressPatches",frameAddressPatches);
        result.put("frameInstanceWrites",frameInstanceWrites);
        result.put("framePayloadFullWrites",framePayloadFullWrites);result.put("framePayloadImageCopies",framePayloadImageCopies);
        result.put("directAddressIndexedInstances",geometryAddressIndex.slots());
        result.put("framePreparationCacheHits", framePreparationCacheHits);
        result.put("translucentPlanBuilds", translucentPlanBuilds);
        result.put("translucentPlanHits", translucentPlanHits);
        result.put("alphaBackgroundSorts", alphaBackgroundSorts);
        if(gpuVisibility!=null)result.putAll(gpuVisibility.submissionDiagnostics());
        result.put("orderedTranslucencyOptimizations", orderedTranslucencyOptimizations);
        result.put("indirectDrawLimit", Integer.toUnsignedLong(
                RenderSystem.getDevice().getDeviceInfo().limits().maxDrawIndirectDrawCount()));
        result.put("tileReadinessHits", tileReadinessHits);
        result.put("slowPrepare", slowPrepare.snapshot());
        var templateBreakdown = new LinkedHashMap<String, Object>();
        for (int i = 0; i < TEMPLATE_BREAKDOWN_NAMES.length; i++) {
            templateBreakdown.put(TEMPLATE_BREAKDOWN_NAMES[i] + "TotalMs", templateBreakdownNanos[i] / 1e6);
            templateBreakdown.put(TEMPLATE_BREAKDOWN_NAMES[i] + "MaxMs", templateBreakdownMaxNanos[i] / 1e6);
        }
        result.put("templateBreakdown", templateBreakdown);
        if (GPU_DIAGNOSTICS) {
            var phaseBreakdown = new LinkedHashMap<String, Object>();
            for (int i = 0; i < RENDER_PHASE_NAMES.length; i++) {
                String name = RENDER_PHASE_NAMES[i];
                phaseBreakdown.put(name + "TotalMs", renderPhaseNanos[i] / 1e6);
                phaseBreakdown.put(name + "MaxMs", renderPhaseMaxNanos[i] / 1e6);
                phaseBreakdown.put(name + "Calls", renderPhaseCalls[i]);
            }
            result.put("renderPhaseBreakdown", phaseBreakdown);
            var encoderSubmit = new LinkedHashMap<String, Object>();
            encoderSubmit.put("totalMs", encoderSubmitNanos / 1e6);
            encoderSubmit.put("maxMs", encoderSubmitMaxNanos / 1e6);
            encoderSubmit.put("calls", encoderSubmitCalls);
            String[] submitStageNames = {"init", "beginToPrepare", "prepareToOpaque", "opaqueToClassic", "classicToEnd", "endToBegin", "inFarField"};
            for (int i = 0; i < submitStageNames.length; i++) {
                encoderSubmit.put(submitStageNames[i] + "Ms", ENCODER_SUBMIT_STAGE_NANOS[i] / 1e6);
                encoderSubmit.put(submitStageNames[i] + "Calls", ENCODER_SUBMIT_STAGE_CALLS[i]);
            }
            result.put("encoderSubmit", encoderSubmit);
            if (renderThreadSampler != null) {
                result.put("renderStackTop", renderThreadSampler.snapshot());
            }
            result.put("ringBufferWaits", PersistentRingBuffer.diagnostics());
            var gcMap = new LinkedHashMap<String, Object>();
            for (var bean : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
                gcMap.put(bean.getName().replace(',', ';').replace('=', ':'),
                        Map.of("count", bean.getCollectionCount(), "timeMs", bean.getCollectionTime()));
            }
            result.put("gcStats", gcMap);
            var mx = java.lang.management.ManagementFactory.getThreadMXBean();
            if (mx.isThreadCpuTimeSupported()) {
                if (!mx.isThreadCpuTimeEnabled()) {
                    try { mx.setThreadCpuTimeEnabled(true); } catch (SecurityException ignored) {}
                }
                long[] ids = mx.getAllThreadIds();
                var infos = mx.getThreadInfo(ids, 0);
                record ThreadCpu(String label, double ms) {}
                var entries = new ArrayList<ThreadCpu>(ids.length);
                double sumAllMs = 0.0;
                for (int i = 0; i < ids.length; i++) {
                    long cpuNs = mx.getThreadCpuTime(ids[i]);
                    if (cpuNs > 0) {
                        double ms = cpuNs / 1e6;
                        sumAllMs += ms;
                        String tName = infos[i] != null ? infos[i].getThreadName() : "thread";
                        tName = tName.replace(',', ';').replace('=', ':').replace('{', '(').replace('}', ')');
                        entries.add(new ThreadCpu(tName + "#" + ids[i], ms));
                    }
                }
                entries.sort((a, b) -> Double.compare(b.ms(), a.ms()));
                var top = new LinkedHashMap<String, Object>();
                top.put("_sumAllThreadsMs", sumAllMs);
                int limit = Math.min(30, entries.size());
                for (int i = 0; i < limit; i++) {
                    top.put(entries.get(i).label(), entries.get(i).ms());
                }
                result.put("threadCpuTop", top);
            }
        }
        result.put("prepareCalls", prepareCalls);result.put("prepareNanosTotal", prepareNanosTotal);
        for (int i = 0; i < PACK_PATH_STEPS.length; i++) result.put("packPath." + PACK_PATH_STEPS[i] + "Nanos", packPathNanos[i]);
        result.put("shadowCasterBuilds", shadowCasterBuilds);result.put("shadowCasterNodes", shadowCasterNodes);
        result.put("shadowCasterOverlapNodes", shadowCasterOverlapNodes);result.put("shadowCasterCutNodes", shadowCasterCutNodes);
        result.put("nearRingPatches", nearRingPatches);
        result.put("shaderPackOpaquePasses", shaderPackOpaquePasses);
        result.put("shaderPackDepthPasses", shaderPackDepthPasses);
        result.put("shaderPackEqualPasses", shaderPackEqualPasses);
        result.put("shaderPackUndispatched", shaderPackUndispatched);
        result.put("shaderPackShadowSkips", shaderPackShadowSkips);
        result.put("sodiumSectionEvents", dev.farfield.client.SodiumBridge.sectionEvents());
        result.put("sodiumReadinessEvents", dev.farfield.client.SodiumBridge.readinessEvents());
        result.put("sodiumBuiltColumns", dev.farfield.client.SodiumBridge.builtColumnCount());
        result.put("sodiumReadinessVerifyReads", dev.farfield.client.SodiumBridge.readinessVerifyReads());
        result.put("sodiumReadinessVerifyMismatches", dev.farfield.client.SodiumBridge.readinessVerifyMismatches());
        result.put("maskSpan", maskAllocator.maskSpan());
        result.put("allocatedMaskTexels", maskAllocator.allocatedTexels());
        result.put("maxMaskTexels", maskAllocator.maxTexels());
        result.put("maskAllocFailures", maskAllocator.farAllocFailures());
        result.put("nearMaskAllocFailures", maskAllocator.nearAllocFailures());
        result.put("nearMaskReclaims", maskAllocator.nearReclaims());
        result.put("nearMaskNodeCount", nearMaskNodes.size());
        result.put("maskedUnderlayCount", maskedUnderlayKeys.size());
        result.put("tileReadinessMisses", tileReadinessMisses);
        result.put("readinessColumnPatches", readinessColumnPatches);
        result.put("readinessColumnSkips", readinessColumnSkips);
        result.put("texelPatchesApplied", texelPatchesApplied);
        result.put("underlayTexelPatches", underlayTexelPatches);
        result.put("gpuPartCount", gpuPartCount);
        result.putAll(sceneInputs.stats());
        result.put("sceneUploadQueue",pendingSceneUploads.size());
        result.put("geometryBudgetWaiting",geometryBudgetWaiting);
        result.put("refinementSourceRequests",refinementSourceRequests.size());
        result.put("refinementGroups",refinementGroups);result.put("refinementDeferredGroups",refinementDeferredGroups);
        result.put("refinementStatus",refinementStatus);
        result.put("refinementPlannedBytes",refinementPlannedBytes);result.put("refinementPlanNanos",refinementPlanNanos);
        result.put("geometryCachedNodes",geometryCachedNodes);result.put("geometryCachedBytes",geometryCachedBytes);
        result.put("geometryRetainedPlanBytes",refinementPlannedBytes+geometryCachedBytes);
        result.put("geometryRetainedActualBytes",geometryRetainedActualBytes);
        result.put("geometryPressureRetiredBytes",geometryPressureRetiredBytes);
        result.put("geometryUnselectedRetiredBytes",geometryUnselectedRetiredBytes);
        result.put("geometryDetachedRetiredBytes",geometryDetachedRetiredBytes);
        result.put("minimumGeometryCoverageBytes",refinementCoverageBytes);
        result.put("refinementApplyNanos",refinementApplyNanos);
        result.put("geometryRetirementVisits",geometryRetirement.visited());
        result.put("geometryRetirementPending",geometryRetirement.pending());
        result.put("refinementPlansBuilt",refinementService.plansBuilt());result.put("refinementPlansReused",refinementService.plansReused());
        result.put("refinementIncrementalPlans",refinementService.incrementalPlans());result.put("refinementGlobalPlans",refinementService.globalPlans());
        result.put("refinementSelectionNodes",refinementService.selectionNodes());
        result.put("refinementSourceCompetitionPlans",refinementService.sourceCompetitionPlans());
        result.put("refinementIncrementalSourcePlans",refinementService.incrementalSourcePlans());
        result.put("refinementSourceTraversalNodes",refinementService.sourceTraversalNodes());result.put("refinementSourceResultReuses",refinementService.sourceResultReuses());
        result.put("geometryUploadPlanPending",geometryUploadCursor.pending());
        result.put("minimumCoverageBudgetShortfall",Math.max(0,refinementCoverageBytes-residentBudgetBytes));
        result.put("gpuLiveParts",stableSlots==null?0:stableSlots.liveParts());
        result.put("gpuPartSpan",gpuPartCount);
        result.put("gpuLayoutBuilds", gpuLayoutBuilds);
        result.put("gpuLayoutPatches", gpuLayoutPatches);
        result.put("gpuPatchedNodes", gpuPatchedNodes);
        result.put("gpuTemplateBuilds", gpuTemplateBuilds);
        result.put("gpuTemplatePatches", gpuTemplatePatches);
        result.put("geometryPageBytes", PAGED?GeometryPageTable.PAGE_BYTES:geometryPageBytes);
        result.put("geometryMaxPartBytes",geometryPageBytes);
        result.put("geometryArenaCount", pagedGeometry==null?arenas.size():pagedGeometry.bankCount());
        result.put("geometryAbi",PAGED?2:1);
        result.put("backgroundEncodedTiles",backgroundEncodedTiles);result.put("backgroundEncodingFailures",backgroundEncodingFailures);
        result.put("backgroundEncodingBytes",encodingBytes.used());result.put("encodedEvictions",encodedEvictions);result.put("encodedDiscards",encodedDiscards);
        result.put("encodeRequestsFull",encodeRequestsFull);result.put("encodeRequestsNoLease",encodeRequestsNoLease);result.put("encodeRequestsRejected",encodeRequestsRejected);result.put("backgroundEncodingQueued",encodingRequests.size());
        if(pagedGeometry!=null){
            result.put("geometryAllocatedBytes",pagedGeometry.allocatedBytes());
            result.put("geometryTransitionBytes",pagedGeometry.transitionBytes());
            result.put("geometryMigrationPending",geometryMigrations.size());
            result.put("geometryDataCapacityBytes",pagedGeometry.dataCapacityBytes());
            result.put("geometryMigrationBlockedForCoverage",!geometryMigrations.isEmpty()&&residentBytes>pagedGeometry.dataCapacityBytes());
            result.put("geometryMigratedBytes",migratedGeometryBytes);
            result.put("geometryLiveBytes",pagedGeometry.liveBytes());
            result.put("geometryRetiredBytes",pagedGeometry.retiredBytes());
            result.put("geometryMappedBytes",pagedGeometry.mappedBytes());
            result.put("geometryPageTableBytes",pagedGeometry.mappingBytes());
            result.put("geometryPageTableWrittenBytes",pagedGeometry.mappingWrittenBytes());
            result.put("geometryMovedBytes",pagedGeometry.movedBytes());
            result.put("geometryTranslucentBanks",pagedGeometry.translucentBanks());
            result.put("geometryLayerBankFallbacks",pagedGeometry.layerBankFallbacks());
            result.put("geometryTrimmedBytes",pagedGeometry.trimmedBytes());
            result.put("geometryUploadCalls",pagedGeometry.uploadCalls());
            result.put("geometryBindings",pagedGeometry.binds());
            result.put("geometryUploadedBytes",pagedGeometry.uploadedBytes());
            result.put("geometryUploadStagingPeakBytes",pagedGeometry.stagingPeakBytes());
            result.put("geometryDescriptorCapacityBytes",gpuPartCount*8L*3);
            result.put("geometryFrameBufferBytes",frameStream==null?0:frameStream.size()*3L);
        }
        result.put("uploadDebtNanos",uploadDebtNanos);result.put("uploadOverruns",uploadOverruns);
        result.put("materialDeferredUploads",materialDeferredUploads.size());result.put("sceneBackpressured",sceneBackpressured);
        result.put("geometryResidentBudgetOverage",Math.max(0,residentBytes-residentBudgetBytes));
        result.put("geometryCoverageBudgetShortfall",Math.max(0,residentBytes-maxArenaBytes));
        result.put("selectedNodes", (int) counts.selectedNodes());
        result.put("selectedCoarse", (int) counts.selectedCoarse());
        result.put("hierarchyRejected", (int) counts.hierarchyRejected());
        result.put("completeParents", (int) counts.completeParents());
        result.put("fallbackReason", gpuFallbackReason);
        if (gpuVisibility != null) result.putAll(gpuVisibility.diagnostics());
        if (VulkanIdMesher.ENABLED) result.put("gpuIdMesh", VulkanIdMesher.stats());
        return Map.copyOf(result);
    }

    private void beginFrame(RenderFrameEvent.Pre event) {
        frameWorkBudget.nextTick();maintenanceFrames++;
        invalidations.beginFrame(512,500_000L);
        long started=System.nanoTime();
        if (GPU_DIAGNOSTICS && gpuVisibility != null && gpuVisibility.frames() > 0) {
            if (frameGapStage == 5) recordRenderPhase(22, started - frameGapStampNs);
            activeFrameGapStage = 6;
            if (renderThreadSampler == null) {
                renderThreadSampler = new RenderThreadSampler(Thread.currentThread().threadId());
            }
        }
        try {beginFrameWork(event);}
        finally {
            long now = System.nanoTime();
            long elapsed = now - started;
            beginFrameNanosTotal += elapsed;
            beginFrameCalls++;
            boolean activeFrame = sessionActive && Minecraft.getInstance().level != null && preparedScene.hasNodes();
            if (activeFrame) {
                if (prevBeginFrameNs != 0L) {
                    long dt = now - prevBeginFrameNs;
                    if (dt > 0L && dt < 250_000_000L) {
                        wallActiveNanos += dt;
                        wallActiveFrames++;
                    }
                }
                prevBeginFrameNs = now;
            } else {
                prevBeginFrameNs = 0L;
            }
            chargeClientFrameWork(elapsed);
            if(TRACE_FRAME_EVENTS){beginFrameTraceCalls++;beginFrameTraceNanos+=elapsed;}
            if (GPU_DIAGNOSTICS) {
                recordRenderPhase(4, elapsed);
                if (gpuVisibility != null && gpuVisibility.frames() > 0) {
                    setFrameGapStage(1, now);
                } else {
                    frameGapStage = 0;
                    activeFrameGapStage = 0;
                }
            }
        }
    }

    /** Shared allowance for client frame callbacks and render preparation; drawing remains unconditional. */
    public void chargeClientFrameWork(long nanos){frameWorkBudget.charge(nanos);}
    public boolean canPrepareClientFrameWork(){return frameWorkBudget.remainingNanos()>250_000L;}
    /** Bounded UI query. No sampling or history exists while the panel is closed. */
    public int monitorCoveringLevel(LodNodeKey requested){
        for(var key=requested;;key=key.parent()){
            if(residents.containsKey(key)||emptyResidents.contains(key))return key.level();
            if(key.level()==GpuHierarchy.ROOT_LEVEL)return -1;
        }
    }

    private void drainEvictionAwareRequest(LodNodeKey key, boolean known) {
        if (debugEvicted.remove(key)) {
            RenderTile tile = input.tileMap().get(key);
            if (tile != null) { pendingSceneUploads.put(key, tile); pendingUploads = true; }
            else {
                byte emptyFlags = input.emptyMap().get(key);
                if (emptyFlags != 0) putEmptyKey(key, emptyFlags);
            }
        }
        if (known) streamingFeedback.add(key);
    }

    private void beginFrameWork(RenderFrameEvent.Pre event) {
        long drainAcc = 0L, pagedAcc = 0L;
        transitionUploadNanos=0;
        shadowUseChecked=false;sampleShadowUse=false;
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
        long tDrain = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
        applyInvalidations();
        drainEncodedResults();
        if (GPU_DIAGNOSTICS) drainAcc += System.nanoTime() - tDrain;
        if(pagedGeometry!=null) {
            long tPaged = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
            pagedGeometry.poll();
            if (GPU_DIAGNOSTICS) pagedAcc += System.nanoTime() - tPaged;
        }
        long tStale = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
        drainStaleGpuInvalidations();
        if (GPU_DIAGNOSTICS) drainAcc += System.nanoTime() - tStale;
        boolean canInitGpu = Minecraft.getInstance().level != null
                && (sessionActive || sceneInputs.latest().hasNodes() || preparedScene.hasNodes() || !residents.isEmpty());
        boolean moving = motionActive();
        boolean burst = catchUpBurstActive && !moving;
        boolean liveCoalesce = !DISABLE_MOTION_COALESCE && !hotRestoreUploads && !burst
                && preparedScene.hasNodes() && residentTileCount >= 256;
        if (gpuVisibility != null) gpuVisibility.setCatchUpBurstActive(burst);
        if (VulkanIdMesher.ENABLED && PAGED && PagedGeometryCodec.DIRECT_8B_ENABLED && GeometryInstanceHeader.ENABLED && !closed) {
            if (canInitGpu && !idMesherAttempted) {
                idMesherAttempted = true;
                idMesher = VulkanIdMesher.create();
            }
            if (idMesher != null) {
                long tPoll = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                idMesher.pollFinished(this, liveCoalesce, moving, burst);
                if (GPU_DIAGNOSTICS) recordRenderPhase(0, System.nanoTime() - tPoll);
                long tSub = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                idMesher.submitPending(this, liveCoalesce, moving, burst);
                if (GPU_DIAGNOSTICS) recordRenderPhase(1, System.nanoTime() - tSub);
            }
        }
        if(pagedGeometry!=null) {
            long tPaged2 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
            pagedGeometry.prepare();
            if (GPU_DIAGNOSTICS) pagedAcc += System.nanoTime() - tPaged2;
        }
        if (GPU_DIAGNOSTICS && pagedAcc > 0) recordRenderPhase(2, pagedAcc);
        if(hotRestoreUploads&&!preparedScene.hasNodes())pumpTransitionUploads();
        else transitionUploads.clear();
        if (!closed) {
            if (canInitGpu && disabledAo == null) disabledAo = VulkanSsao.createDisabledData();
            if (canInitGpu && ssaoEnabled && !ssaoAttempted) {
                ssaoAttempted = true;
                try {
                    ssao = VulkanSsao.create();
                    if(ssao==null)ssaoFailure="Vulkan graphics queue with compute support unavailable";
                }
                catch (RuntimeException | LinkageError failure) {
                    ssaoFailure = failure.toString();
                    FarField.LOGGER.warn("FarField SSAO unavailable; retaining terrain rendering", failure);
                }
            }
            if (ssao != null) ssao.beginFrame();
            ssaoPath="not-drawn";
        }
        long tReq = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
        long nowDrain = System.nanoTime();
        long drainInterval = (moving && streamingFeedback.size() >= 256)
                ? Math.max(STREAMING_DRAIN_INTERVAL_NANOS, 64_000_000L)
                : STREAMING_DRAIN_INTERVAL_NANOS;
        boolean drainStreaming = !liveCoalesce || drainInterval <= 0L
                || lastStreamingDrainNanos == 0L || (nowDrain - lastStreamingDrainNanos) >= drainInterval;
        if (moving && streamingFeedback.size() >= 1024) drainStreaming = false;
        int drainLimit = hotRestoreUploads
                ? Math.min(streamingFeedback.remaining(), 2048)
                : (burst ? Math.min(streamingFeedback.remaining(), 4096)
                        : (liveCoalesce ? Math.min(streamingFeedback.remaining(), moving ? 256 : 512) : streamingFeedback.remaining()));
        if (gpuVisibility != null && drainStreaming && drainLimit > 0) {
            lastStreamingDrainNanos = nowDrain;
            int highDrainLimit = Math.min(streamingFeedback.highRemaining(), moving ? drainLimit : VulkanVisibility.REQUEST_CAPACITY);
            PersistentKeySet knownDisk = input.knownDiskKeys();
            if (debugEvicted.isEmpty()) {
                gpuVisibility.drainStreamingRequestsPacked(drainLimit, highDrainLimit, pk -> {
                    if (knownDisk.containsPacked(pk)) streamingFeedback.add(LodNodeKey.unpack(pk));
                }, key -> {
                    if (knownDisk.contains(key)) streamingFeedback.add(key);
                });
            } else {
                gpuVisibility.drainStreamingRequestsPacked(drainLimit, highDrainLimit,
                        pk -> drainEvictionAwareRequest(LodNodeKey.unpack(pk), knownDisk.containsPacked(pk)),
                        key -> drainEvictionAwareRequest(key, knownDisk.contains(key)));
            }
        }
        if (GPU_DIAGNOSTICS) {
            drainAcc += System.nanoTime() - tReq;
            if (drainAcc > 0) recordRenderPhase(3, drainAcc);
        }
        if (canInitGpu && gpuCullingEnabled && !gpuVisibilityAttempted && !closed) {
            gpuVisibilityAttempted = true;
            try {
                gpuVisibility = VulkanVisibility.create();
                if (gpuVisibility != null) {
                    gpuVisibility.setScreenPixels(lodPixels);
                    gpuVisibility.setQuadIndexingEnabled(PAGED&&!Boolean.getBoolean("farfield.disableIndexedQuads"));
                }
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
        shaderPackOpaqueNanosLastFrame = 0;
        shaderPackTranslucentNanosLastFrame = 0;
        shaderPackShadowPrepareNanosLastFrame = 0;
        shaderPackShadowDrawNanosLastFrame = 0;
        fingerprintFrame = null;
        frameFingerprint = "nodes=0;quads=0;fnv64=0";
        deferredTiles = 0;
    }

    private void endFrame(RenderFrameEvent.Post event) {
        long started = System.nanoTime();
        if (GPU_DIAGNOSTICS) {
            if (frameGapStage == 4) recordRenderPhase(26, started - frameGapStampNs);
            if (gpuVisibility != null && gpuVisibility.frames() > 0) activeFrameGapStage = 6;
        }
        try {endFrameWork(event);}
        finally {
            long now = System.nanoTime();
            long elapsed = now - started;
            endFrameNanosTotal += elapsed;
            endFrameCalls++;
            if(TRACE_FRAME_EVENTS){endFrameTraceCalls++;endFrameTraceNanos+=elapsed;}
            if (GPU_DIAGNOSTICS) {
                recordRenderPhase(21, elapsed);
                if (gpuVisibility != null && gpuVisibility.frames() > 0) {
                    setFrameGapStage(5, now);
                } else {
                    frameGapStage = 0;
                    activeFrameGapStage = 0;
                }
            }
        }
    }

    private VulkanBakeKernel bakeKernel;private boolean bakeKernelAttempted;
    private VulkanIdMesher idMesher;private boolean idMesherAttempted;
    private final ConcurrentLinkedQueue<Map.Entry<LodNodeKey,QuadMesh>> staleGpuInvalidations=new ConcurrentLinkedQueue<>();

    public void invalidateStaleGpuMesh(LodNodeKey key, QuadMesh mesh) {
        if (key != null && mesh != null) staleGpuInvalidations.add(Map.entry(key, mesh));
    }

    private void drainStaleGpuInvalidations() {
        for (Map.Entry<LodNodeKey, QuadMesh> entry; (entry = staleGpuInvalidations.poll()) != null; ) {
            LodNodeKey key = entry.getKey();
            ResidentMesh cur = residents.get(key);
            if (cur != null && cur.sameSource(entry.getValue())) {
                ResidentMesh removed = removeResident(key);
                if (removed != null) retire(removed);
                updateUploadReady(key, false);
            }
        }
    }

    MaterialTable materialTable() { return materials; }

    private final MeshPart[] gpuInstallParts = new MeshPart[5];
    private final long[] gpuInstallSrcOffsets = new long[5];
    private final net.minecraft.core.BlockPos.MutableBlockPos cameraProbePos = new net.minecraft.core.BlockPos.MutableBlockPos();
    private final IdentityHashMap<GpuBuffer, BatchKey> opaqueBankBatchKeys = new IdentityHashMap<>(8);
    private final IdentityHashMap<GpuBuffer, BatchKey> transBankBatchKeys = new IdentityHashMap<>(8);

    private BatchKey bankBatchKey(GpuBuffer token, int layerMask) {
        var cache = layerMask == 2 ? transBankBatchKeys : opaqueBankBatchKeys;
        BatchKey existing = cache.get(token);
        if (existing != null) return existing;
        BatchKey created = new BatchKey(null, token, layerMask);
        cache.put(token, created);
        return created;
    }

    private static List<MeshPart> copySmallParts(MeshPart[] parts, int count) {
        return switch (count) {
            case 1 -> List.of(parts[0]);
            case 2 -> List.of(parts[0], parts[1]);
            case 3 -> List.of(parts[0], parts[1], parts[2]);
            case 4 -> List.of(parts[0], parts[1], parts[2], parts[3]);
            case 5 -> List.of(parts[0], parts[1], parts[2], parts[3], parts[4]);
            default -> List.of();
        };
    }

    static boolean shouldCullSubterranean(boolean disabled, boolean hasSkyLight, boolean nightVision,
                                          boolean insideSolid, int cameraBlockY, int levelMinY,
                                          int levelMaxYExclusive, int cameraSkyLight) {
        return shouldCullSubterranean(disabled, hasSkyLight, nightVision, insideSolid,
                cameraBlockY, levelMinY, levelMaxYExclusive, cameraSkyLight, 1.0f);
    }

    static boolean shouldCullSubterranean(boolean disabled, boolean hasSkyLight, boolean nightVision,
                                          boolean insideSolid, int cameraBlockY, int levelMinY,
                                          int levelMaxYExclusive, int cameraSkyLight, float zoomFactor) {
        if (disabled || !hasSkyLight || nightVision || insideSolid || cameraBlockY < levelMinY) return false;
        if (Float.isNaN(zoomFactor) || zoomFactor > 1.25f) return false;
        if (cameraBlockY >= levelMaxYExclusive) return true;
        return cameraSkyLight >= 12;
    }

    private boolean shouldCullSubterranean(ClientLevel level, CameraRenderState camera, float zoomFactor) {
        if (level == null || camera == null || camera.pos == null) return false;
        boolean disabled = Boolean.getBoolean("farfield.disableSubterraneanCull");
        if (disabled || !level.dimensionType().hasSkyLight() || Float.isNaN(zoomFactor) || zoomFactor > 1.25f) return false;
        var player = Minecraft.getInstance().player;
        boolean nightVision = player != null && player.hasEffect(net.minecraft.world.effect.MobEffects.NIGHT_VISION);
        if (nightVision) return false;
        int cx = (int) Math.floor(camera.pos.x);
        int cy = (int) Math.floor(camera.pos.y);
        int cz = (int) Math.floor(camera.pos.z);
        int minY = level.getMinY();
        int maxYExcl = minY + level.getHeight();
        if (cy < minY) return false;
        if (cy >= maxYExcl) return true;
        cameraProbePos.set(cx, cy, cz);
        boolean insideSolid = level.getBlockState(cameraProbePos).isSolidRender();
        int skyLight = insideSolid ? 0 : level.getBrightness(net.minecraft.world.level.LightLayer.SKY, cameraProbePos);
        return shouldCullSubterranean(false, true, false, insideSolid, cy, minY, maxYExcl, skyLight, zoomFactor);
    }

    void beginGpuInstallBatch() {
        if (gpuInstallBatchDepth++ == 0) {
            if (pagedGeometry != null) pagedGeometry.beginBatch();
            activeResidentKeysEd = residentKeys.edit();
            activeUnderlayKeysEd = gpuUnderlayKeys.edit();
            activeUploadReadyKeysEd = uploadReadyKeys.edit();
        }
    }

    void endGpuInstallBatch() {
        if (gpuInstallBatchDepth <= 0) return;
        if (--gpuInstallBatchDepth == 0) {
            var resEd = activeResidentKeysEd;
            var undEd = activeUnderlayKeysEd;
            var upEd = activeUploadReadyKeysEd;
            activeResidentKeysEd = null;
            activeUnderlayKeysEd = null;
            activeUploadReadyKeysEd = null;
            try {
                if (resEd != null) residentKeys = resEd.finish();
                if (undEd != null) gpuUnderlayKeys = undEd.finish();
                if (upEd != null) uploadReadyKeys = upEd.finish();
            } finally {
                if (pagedGeometry != null) pagedGeometry.endBatch();
            }
        }
    }

    void flushPagedCopies(java.util.function.Supplier<org.lwjgl.vulkan.VkCommandBuffer> copyCmdSupplier,
                          VulkanVisibility.NativeBuffer srcBuf, MemoryStack stack) {
        if (pagedGeometry != null && pagedGeometry.hasQueuedCopies()) {
            pagedGeometry.flushCopies(copyCmdSupplier.get(), srcBuf, stack);
        }
    }

    void discardPagedCopies() {
        if (pagedGeometry != null) pagedGeometry.discardQueuedCopies();
    }

    RenderTile installGpuResident(
            java.util.function.Supplier<org.lwjgl.vulkan.VkCommandBuffer> copyCmdSupplier,
            VulkanVisibility.NativeBuffer srcBuf,
            long jobByteOffset,
            VulkanIdMesher.ResultHeader hdr,
            VulkanIdMesher.BaseWork work,
            boolean isCoarse,
            long[] copiedOut,
            MemoryStack stack) {
        if (closed || !PAGED) return null;
        if (pagedGeometry == null) {
            pagedGeometry = new PagedGeometryStore(maxArenaBytes, VulkanGeometryLimits.pageBytes(GeometryMode.COMPACT));
            if (gpuInstallBatchDepth > 0) pagedGeometry.beginBatch();
        }
        LodNodeKey owner = work.owner();
        int opaqueCount = hdr.opaqueCount, rectCount = hdr.rectCount;
        int decorCount = hdr.decorCount;
        int darkCount = hdr.darkCount;
        int transCount = hdr.transCount;
        int totalQuads = opaqueCount + rectCount + decorCount + darkCount + transCount;
        if (totalQuads <= 0) return null;

        int palPadBytes = (hdr.opaqueTintCount & 1) == 0 ? 4 : 0;
        boolean oFaces = OpaqueFaceGroups.ENABLED && opaqueCount >= 8;
        int oPrefix = oFaces ? OpaqueFaceGroups.HEADER_BYTES : 0;
        int oRawBytes = opaqueCount * 8 + 4 + hdr.opaqueTintCount * 4 + palPadBytes + ((opaqueCount + 7) >>> 3) * 8 + hdr.aoPatchWords * 4;
        int oAllocBytes = opaqueCount == 0 ? 0 : (oPrefix + oRawBytes + 63) & ~63;

        boolean rFaces = OpaqueFaceGroups.ENABLED && rectCount >= 8;
        int rPrefix = rFaces ? OpaqueFaceGroups.HEADER_BYTES : 0;
        boolean rDirect = !isCoarse || hdr.r1Direct;
        int rRawBytes = rDirect
                ? (rectCount * 8 + 4 + hdr.opaqueTintCount * 4 + palPadBytes + ((rectCount + 7) >>> 3) * 8)
                : rectCount * 16;
        int rAllocBytes = rectCount == 0 ? 0 : (rPrefix + rRawBytes + 63) & ~63;

        boolean dFaces = OpaqueFaceGroups.ENABLED && decorCount >= 8;
        int dPrefix = dFaces ? OpaqueFaceGroups.HEADER_BYTES : 0;
        int dRawBytes = decorCount * 8 + 4 + hdr.opaqueTintCount * 4 + palPadBytes + ((decorCount + 7) >>> 3) * 8;
        int dAllocBytes = decorCount == 0 ? 0 : (dPrefix + dRawBytes + 63) & ~63;

        boolean dkFaces = OpaqueFaceGroups.ENABLED && darkCount >= 8;
        int dkPrefix = dkFaces ? OpaqueFaceGroups.HEADER_BYTES : 0;
        int dkRawBytes = darkCount == 0 ? 0 : (darkCount * 8 + 4 + hdr.opaqueTintCount * 4 + palPadBytes + ((darkCount + 7) >>> 3) * 8);
        int dkAllocBytes = darkCount == 0 ? 0 : (dkPrefix + dkRawBytes + 63) & ~63;

        boolean tDirect = isCoarse && hdr.r2Direct;
        boolean tFaces = OpaqueFaceGroups.ENABLED && transCount >= 8 && (!isCoarse || tDirect);
        int tPrefix = tFaces ? OpaqueFaceGroups.HEADER_BYTES : 0;
        int tRawBytes = tDirect
                ? (transCount * 8 + 4 + hdr.opaqueTintCount * 4 + palPadBytes + ((transCount + 7) >>> 3) * 8)
                : transCount * 16;
        int tAllocBytes = transCount == 0 ? 0 : (tPrefix + tRawBytes + 63) & ~63;
        long totalBytes = (long) oAllocBytes + rAllocBytes + dAllocBytes + dkAllocBytes + tAllocBytes;
        if (totalBytes > maxArenaBytes) {
            budgetDeferrals++;
            return null;
        }

        ResidentMesh previous = residents.get(owner);
        long oldBytes = previous == null ? 0L : previous.bytes();
        long fillBudget = dev.farfield.lod.selection.ResidencyAdmission.fillLimit(residentBudgetBytes);
        long admissionBudget = (pendingGroupRetirement || pagedGeometry.transitionBytes() > 0)
                ? Math.max(residentBudgetBytes, maxArenaBytes * 31L / 32L)
                : residentBudgetBytes;
        if (residentBytes + totalBytes - oldBytes > admissionBudget) {
            if (!reclaimGeometry(owner, residentBytes + totalBytes - oldBytes - fillBudget)
                    || residentBytes + totalBytes - oldBytes > admissionBudget) {
                budgetDeferrals++;
                return null;
            }
        }

        float centerX = (hdr.minX + hdr.maxX) * 0.5f;
        float centerY = (hdr.minY + hdr.maxY) * 0.5f;
        float centerZ = (hdr.minZ + hdr.maxZ) * 0.5f;
        int expBits = 4 + owner.level();
        long r1WordOffset = isCoarse ? VulkanIdMesher.COARSE_R1_WORD_OFFSET : VulkanIdMesher.R1_WORD_OFFSET;
        long r2WordOffset = isCoarse ? VulkanIdMesher.COARSE_R2_WORD_OFFSET : VulkanIdMesher.R2_WORD_OFFSET;
        long r3WordOffset = isCoarse ? VulkanIdMesher.COARSE_R3_WORD_OFFSET : VulkanIdMesher.R3_WORD_OFFSET;
        long r4WordOffset = isCoarse ? VulkanIdMesher.COARSE_R4_WORD_OFFSET : VulkanIdMesher.R4_WORD_OFFSET;

        int partCount = 0;
        boolean complete = false;
        try {
            if (opaqueCount > 0) {
                var alloc = pagedGeometry.allocate(oAllocBytes, 1);
                if (alloc == null) { budgetDeferrals++; return null; }
                var batch = bankBatchKey(alloc.bank().token(), 1);
                OpaqueFaceGroups fg = oFaces ? new OpaqueFaceGroups(hdr.of0, hdr.of1, hdr.of2) : null;
                int header = isCoarse
                        ? GeometryInstanceHeader.encodeDirect8b(opaqueCount, hdr.opaqueTintCount, expBits)
                        : GeometryInstanceHeader.encodeDirect8bCell(opaqueCount, hdr.opaqueTintCount, expBits);
                gpuInstallParts[partCount] = new MeshPart(null, alloc.range().offset() + oPrefix, opaqueCount, oAllocBytes,
                        true, false, 1, batch, centerX, centerY, centerZ, header, alloc, fg,
                        (hdr.r0DiscardFree && (!isCoarse || COARSE_EARLY_Z_SOLID))
                                ? VulkanVisibility.SOLID_ALWAYS : VulkanVisibility.SOLID_COMPACT_CUTOUT);
                gpuInstallSrcOffsets[partCount++] = jobByteOffset + (oFaces ? 0L : 16L);
            }
            if (rectCount > 0) {
                var alloc = pagedGeometry.allocate(rAllocBytes, 1);
                if (alloc == null) { budgetDeferrals++; return null; }
                var batch = bankBatchKey(alloc.bank().token(), 1);
                OpaqueFaceGroups fg = rFaces ? new OpaqueFaceGroups(hdr.rf0, hdr.rf1, hdr.rf2) : null;
                int rHeader = isCoarse
                        ? (hdr.r1Direct ? GeometryInstanceHeader.encodeDirect8b(rectCount, hdr.opaqueTintCount, expBits)
                                : PagedGeometryCodec.RECT)
                        : GeometryInstanceHeader.encodeDirect8bCell(rectCount, hdr.opaqueTintCount, expBits);
                int r1Mode = (isCoarse && hdr.r1DiscardFree && COARSE_EARLY_Z_SOLID)
                        ? (hdr.r1Subterranean ? VulkanVisibility.SOLID_SUBTERRANEAN : VulkanVisibility.SOLID_ALWAYS)
                        : (hdr.r1Subterranean ? VulkanVisibility.SOLID_SUBTERRANEAN_CUTOUT : VulkanVisibility.SOLID_COMPACT_CUTOUT);
                gpuInstallParts[partCount] = new MeshPart(null, alloc.range().offset() + rPrefix, rectCount, rAllocBytes,
                        true, false, 1, batch, centerX, centerY, centerZ, rHeader, alloc, fg, r1Mode);
                gpuInstallSrcOffsets[partCount++] = jobByteOffset + r1WordOffset * 4L + (rFaces ? 0L : 16L);
            }
            if (decorCount > 0) {
                var alloc = pagedGeometry.allocate(dAllocBytes, 1);
                if (alloc == null) { budgetDeferrals++; return null; }
                var batch = bankBatchKey(alloc.bank().token(), 1);
                OpaqueFaceGroups fg = dFaces ? new OpaqueFaceGroups(hdr.df0, hdr.df1, hdr.df2) : null;
                int dHeader = isCoarse
                        ? GeometryInstanceHeader.encodeDirect8b(decorCount, hdr.opaqueTintCount, expBits)
                        : GeometryInstanceHeader.encodeDirect8bCell(decorCount, hdr.opaqueTintCount, expBits);
                int r3Mode = hdr.r3Subterranean
                        ? VulkanVisibility.SOLID_SUBTERRANEAN_CUTOUT
                        : (hdr.r3UnderwaterOnly ? VulkanVisibility.SOLID_DECOR_CULL_WATER : VulkanVisibility.SOLID_DECOR_CULL);
                gpuInstallParts[partCount] = new MeshPart(null, alloc.range().offset() + dPrefix, decorCount, dAllocBytes,
                        true, false, 1, batch, centerX, centerY, centerZ, dHeader, alloc, fg, r3Mode);
                gpuInstallSrcOffsets[partCount++] = jobByteOffset + r3WordOffset * 4L + (dFaces ? 0L : 16L);
            }
            if (darkCount > 0) {
                var alloc = pagedGeometry.allocate(dkAllocBytes, 1);
                if (alloc == null) { budgetDeferrals++; return null; }
                var batch = bankBatchKey(alloc.bank().token(), 1);
                OpaqueFaceGroups fg = dkFaces ? new OpaqueFaceGroups(hdr.dkf0, hdr.dkf1, hdr.dkf2) : null;
                int dkHeader = isCoarse
                        ? GeometryInstanceHeader.encodeDirect8b(darkCount, hdr.opaqueTintCount, expBits)
                        : GeometryInstanceHeader.encodeDirect8bCell(darkCount, hdr.opaqueTintCount, expBits);
                int dkMode = (!isCoarse || COARSE_EARLY_Z_SOLID)
                        ? VulkanVisibility.SOLID_SUBTERRANEAN : VulkanVisibility.SOLID_COMPACT_CUTOUT;
                gpuInstallParts[partCount] = new MeshPart(null, alloc.range().offset() + dkPrefix, darkCount, dkAllocBytes,
                        true, false, 1, batch, centerX, centerY, centerZ, dkHeader, alloc, fg, dkMode);
                gpuInstallSrcOffsets[partCount++] = jobByteOffset + r4WordOffset * 4L + (dkFaces ? 0L : 16L);
            }
            if (transCount > 0) {
                var alloc = pagedGeometry.allocate(tAllocBytes, 2);
                if (alloc == null) { budgetDeferrals++; return null; }
                var batch = bankBatchKey(alloc.bank().token(), 2);
                float tcx = (hdr.tMinX + hdr.tMaxX) * 0.5f;
                float tcy = (hdr.tMinY + hdr.tMaxY) * 0.5f;
                float tcz = (hdr.tMinZ + hdr.tMaxZ) * 0.5f;
                int tHeader = tDirect
                        ? GeometryInstanceHeader.encodeDirect8b(transCount, hdr.opaqueTintCount, expBits)
                        : PagedGeometryCodec.RECT;
                OpaqueFaceGroups tFg = tFaces ? new OpaqueFaceGroups(hdr.tf0, hdr.tf1, hdr.tf2) : null;
                int tMode = hdr.r2Subterranean ? VulkanVisibility.SOLID_SUBTERRANEAN_TRANSLUCENT : VulkanVisibility.SOLID_COMPACT_TRANSLUCENT;
                gpuInstallParts[partCount] = new MeshPart(null, alloc.range().offset() + tPrefix, transCount, tAllocBytes,
                        true, false, 2, batch, tcx, tcy, tcz, tHeader, alloc, tFg, tMode);
                gpuInstallSrcOffsets[partCount++] = jobByteOffset + r2WordOffset * 4L + ((!isCoarse || tDirect) ? (tFaces ? 0L : 16L) : 0L);
            }

            if (gpuInstallBatchDepth > 0) {
                for (int i = 0; i < partCount; i++) {
                    pagedGeometry.queueCopyFromBuffer(srcBuf, gpuInstallSrcOffsets[i], gpuInstallParts[i].paged());
                    uploadCallsTotal++;
                }
            } else {
                var cmd = copyCmdSupplier.get();
                int stackPtr = stack.getPointer();
                try {
                    for (int i = 0; i < partCount; i++) {
                        pagedGeometry.copyFromBuffer(cmd, srcBuf, gpuInstallSrcOffsets[i], gpuInstallParts[i].paged(), stack);
                        uploadCallsTotal++;
                    }
                } finally {
                    stack.setPointer(stackPtr);
                }
            }

            var bounds = new QuadMesh.Bounds(hdr.minX, hdr.minY, hdr.minZ, hdr.maxX, hdr.maxY, hdr.maxZ);
            var mesh = QuadMesh.gpuProduced(totalQuads, bounds, work.sourceStamp());
            var stamp = new RenderTile.CacheStamp(work.sourceStamp(), work.derivedVer());
            float lodError = (isCoarse && hdr.exposed) ? 1.733f * ((1 << owner.level()) - 1) : 0f;
            var tile = new RenderTile(owner, owner.originBlockY(), mesh, null, lodError, stamp, false);

            if (previous != null) retire(previous);
            var resident = new ResidentMesh(tile, copySmallParts(gpuInstallParts, partCount),
                    new AABB(bounds.minX(), bounds.minY(), bounds.minZ(), bounds.maxX(), bounds.maxY(), bounds.maxZ()),
                    totalBytes, hdr.texturedQuads, 0, hdr.cutoutQuads, transCount);
            putResident(owner, resident, true);
            updateSkyExitMask(owner, hdr.skyExitMask);
            if (!pendingSceneUploads.isEmpty()) pendingSceneUploads.remove(owner);
            if (!materialDeferredUploads.isEmpty()) materialDeferredUploads.remove(owner);
            residentBytes += totalBytes;
            residentQuads += totalQuads;
            allocatedArenaBytes = pagedGeometry.allocatedBytes();
            copiedOut[0] = totalBytes;
            complete = true;
            return tile;
        } finally {
            for (int i = 0; i < partCount; i++) {
                MeshPart part = gpuInstallParts[i];
                gpuInstallParts[i] = null;
                if (!complete && part != null) pagedGeometry.cancel(part.paged());
            }
        }
    }
    private void endFrameWork(RenderFrameEvent.Post event) {
        if (gpuVisibility != null) {
            long t = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
            gpuVisibility.endFrame();
            if (GPU_DIAGNOSTICS) recordRenderPhase(17, System.nanoTime() - t);
        }
        if ((VulkanBakeKernel.CHECK_EVERY > 0 || VulkanBakeKernel.GPU_BAKE) && !closed) {
            if (!bakeKernelAttempted) { bakeKernelAttempted = true; bakeKernel = VulkanBakeKernel.create(); }
            if (bakeKernel != null) bakeKernel.frame();
        }
        if(pagedGeometry!=null) {
            long t = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
            pagedGeometry.endFrame();
            if (GPU_DIAGNOSTICS) recordRenderPhase(18, System.nanoTime() - t);
        }
        if (idMesher != null) {
            long t = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
            idMesher.endFrame();
            if (GPU_DIAGNOSTICS) recordRenderPhase(19, System.nanoTime() - t);
        }
        if (frameStreamUsed && frameStream != null) {
            // Vanilla's three-buffer ring supplies fences before CPU reuse.
            // Creating a fence here is safe: the opaque pass has been closed.
            long t = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
            frameStream.rotate();
            readinessStream.rotate();
            frameStreamUsed = false;
            if (GPU_DIAGNOSTICS) recordRenderPhase(20, System.nanoTime() - t);
        }
    }

    private void extract(ExtractLevelRenderStateEvent event) {
        // Read the generation first: a concurrent clear must never label an old
        // tile list with the new world's generation.
        long snapshotGeneration = generation.get();
        SceneInputService.State published = sceneInputs.latest();
        input = published;
        Collection<RenderTile> currentTiles = closed ? List.of() : published.tiles();
        event.getRenderState().setRenderData(SNAPSHOT,
                new Snapshot(snapshotGeneration, published.revision(), published.membershipRevision(),
                        event.getLevel(), currentTiles, published.desiredKeys(), published.knownDiskKeys(),published));
        if (!published.hasNodes()) {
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
        if (GPU_DIAGNOSTICS && gpuVisibility != null && gpuVisibility.frames() > 0) {
            if (frameGapStage == 1) recordRenderPhase(23, start - frameGapStampNs);
            activeFrameGapStage = 6;
        }
        try {
            prepareFrame(event);
        } finally {
            long now = System.nanoTime();
            prepareNanosLastFrame = now - start;
            prepareNanosTotal += prepareNanosLastFrame;prepareCalls++;
            frameWorkBudget.charge(prepareNanosLastFrame);
            if (GPU_DIAGNOSTICS && gpuVisibility != null && gpuVisibility.frames() > 0) {
                setFrameGapStage(2, now);
            }
        }
    }

    /** Geometry-to-batch order and GPU candidate commands change only with resident geometry. */
    private static dev.farfield.diagnostics.SourceTimeline.Receipt sourceReceipt(RenderTile tile){return tile.artifact()==null?null:tile.artifact().sourceReceipt();}
    private void updateGpuLayout() {
        if (stableSlots == null) {
            int capacity = StableSceneSlots.drawBucketCapacity(PAGED,VulkanVisibility.maxDrawsPerBatch(
                    RenderSystem.getDevice().getDeviceInfo().limits().maxDrawIndirectDrawCount()));
            stableSlots = new StableSceneSlots<>(capacity,MAX_DRAW_TILES,MeshPart::batchKey);
            gpuLayout = SceneList.empty(); gpuBatches = SceneList.empty(); gpuCandidates = SceneList.empty();
            gpuResidentOrder = SceneList.empty(); gpuOrder = SceneList.empty(); gpuLayoutBuilds++;
        }
        SceneList.Editor<ResidentMesh> residentOrderEd = ((SceneList<ResidentMesh>) gpuResidentOrder).edit();
        SceneSet.Editor<LodNodeKey> readyEd = gpuReadyKeys.edit();
        stableSlots.beginBatch();
        try {
            for (LodNodeKey key : dirtyGeometry) {
                int before = gpuNodeIndices.getInt(key);
                ResidentMesh now = residents.get(key);
                ResidentMesh old = before < 0 ? null : residentOrderEd.get(before);
                boolean admitted = stableSlots.replace(key,effectiveParts(key, now));
                int index = stableSlots.nodeId(key);
                if (now != null && admitted) {readyEd.add(key);if(now.receipt()!=null)now.receipt().mark(dev.farfield.diagnostics.SourceTimeline.Stage.GPU_READY);dev.farfield.diagnostics.TargetTimeline.mark(key,dev.farfield.diagnostics.TargetTimeline.Event.GPU_READY);dev.farfield.diagnostics.DisplayTrace.gpuReady(key);}
                else readyEd.remove(key);
                if (before >= 0) {
                    dirtyFrameNodes.add(before);
                    if (index != before) {
                        residentOrderEd.set(before,null);
                        setLiveResident(before, null);
                        setLiveOrder(before, null);
                        readinessIndex.remove(key);
                    }
                    if (old != null && (now == null || old.tile() != now.tile())) {
                        RawReadiness masks = rawTileReadinessMasks.remove(old.tile());
                        if (masks != null && now != null && old.tile().minY() == now.tile().minY())
                            rawTileReadinessMasks.put(now.tile(),masks);
                    }
                }
                long pk = key.packed();
                if (index >= 0) {
                    residentOrderEd.set(index,now);
                    setLiveResident(index, now);
                    setLiveOrder(index, key);
                    gpuNodeIndices.put(key,index); dirtyFrameNodes.add(index);
                    if (pk != LodNodeKey.UNPACKED) gpuNodeIndexByPacked.put(pk, index);
                    if (index != before) readinessIndex.put(key,index);
                } else {
                    gpuNodeIndices.removeInt(key);
                    if (pk != LodNodeKey.UNPACKED) gpuNodeIndexByPacked.remove(pk);
                }
            }
        } finally {
            gpuReadyKeys = readyEd.finish();
            stableSlots.endBatch();
        }
        gpuResidentOrder = residentOrderEd.finish();
        gpuOrder = stableSlots.nodes();
        int roSize = gpuResidentOrder.size();
        if (roSize < liveResidentOrderCount) Arrays.fill(liveResidentOrder, roSize, liveResidentOrderCount, null);
        liveResidentOrderCount = roSize;
        int goSize = gpuOrder.size();
        if (goSize < liveOrderCount) Arrays.fill(liveOrder, goSize, liveOrderCount, null);
        liveOrderCount = goSize;
        int capacity = stableSlots.bucketCapacity();
        var parts = stableSlots.parts();
        var sceneBuckets = stableSlots.buckets();
        int[] lastBucket = {-1};
        @SuppressWarnings("unchecked")
        StableSceneSlots.Bucket<BatchKey>[] lastBucketDesc = new StableSceneSlots.Bucket[1];
        SceneList.Editor<LayoutPart> instancesEd = stableInstances.edit();
        SceneList.Editor<VulkanVisibility.Candidate> candidatesEd = ((SceneList<VulkanVisibility.Candidate>) gpuCandidates).edit();
        SceneList.Editor<LayoutBatch>[] layoutEdRef = new SceneList.Editor[1];
        Int2ObjectOpenHashMap<SceneList.Editor<LayoutPart>>[] bucketEditorsRef = new Int2ObjectOpenHashMap[1];
        parts.changesWithValues(previousSceneParts, (index, oldSource, source) -> {
            LodNodeKey orderKey = source == null ? null : getLiveOrder(source.node());
            LayoutPart part = source == null ? null : new LayoutPart(source.node(), source.value(),
                    firstVertex(source.value()),
                    source.value().quadCount() * 6, instanceFlags(orderKey, source.value()));
            instancesEd.set(index, part);
            setLiveInstance(index, part);
            int bucket = index / capacity, first = bucket * capacity;
            if (bucket != lastBucket[0]) {
                lastBucket[0] = bucket;
                lastBucketDesc[0] = bucket < sceneBuckets.size() ? sceneBuckets.get(bucket) : null;
            }
            var description = lastBucketDesc[0];
            VulkanVisibility.Candidate candidate = null;
            if (part != null) {
                LodNodeKey nodeKey = orderKey;
                ResidentMesh resident = getLiveResident(part.nodeIndex());
                if (resident == null) resident = residents.get(nodeKey);
                AABB box = resident.bounds();
                double dy = resident.tile().minY() - nodeKey.originBlockY();
                int packedBounds = GpuHierarchy.packTightBounds(nodeKey,
                        box.minX, box.minY + dy, box.minZ,
                        box.maxX, box.maxY + dy, box.maxZ);
                candidate = new VulkanVisibility.Candidate(
                        nodeKey, part.vertexCount(), part.firstVertex(), index, bucket, first, capacity,
                        resident.tile().lodCode(), resident.receipt(), part.part().faces(), packedBounds,
                        part.part().solidMode());
            }
            candidatesEd.set(index, candidate);
            if (description != null && (description.key().layerMask() & 2) != 0) {
                var editors = bucketEditorsRef[0];
                if (editors == null) {
                    editors = new Int2ObjectOpenHashMap<>();
                    bucketEditorsRef[0] = editors;
                }
                SceneList.Editor<LayoutPart> entriesEd = editors.get(bucket);
                if (entriesEd == null) {
                    if (layoutEdRef[0] == null) layoutEdRef[0] = ((SceneList<LayoutBatch>) gpuLayout).edit();
                    LayoutBatch old = bucket < layoutEdRef[0].size() ? layoutEdRef[0].get(bucket) : null;
                    SceneList<LayoutPart> scene = old != null && old.parts() instanceof SceneList<LayoutPart> existing
                            ? existing : SceneList.<LayoutPart>empty().with(capacity - 1, null);
                    entriesEd = scene.edit();
                    editors.put(bucket, entriesEd);
                }
                entriesEd.set(index - first, part);
            }
        });
        if (bucketEditorsRef[0] != null) {
            if (layoutEdRef[0] == null) layoutEdRef[0] = ((SceneList<LayoutBatch>) gpuLayout).edit();
            for (var entry : bucketEditorsRef[0].int2ObjectEntrySet()) {
                int bucket = entry.getIntKey();
                var description = stableSlots.buckets().get(bucket);
                if (description != null) layoutEdRef[0].set(bucket, new LayoutBatch(description.key(), entry.getValue().finish()));
            }
        }
        SceneList.Editor<Batch> batchesEd = ((SceneList<Batch>) gpuBatches).edit();
        stableSlots.buckets().changesWithValues(previousSceneBuckets, (index, oldBucket, bucket) -> {
            if (bucket == null) {
                if (layoutEdRef[0] == null) layoutEdRef[0] = ((SceneList<LayoutBatch>) gpuLayout).edit();
                layoutEdRef[0].set(index, new LayoutBatch(null, List.of()));
                batchesEd.set(index, new Batch(null, index * capacity, 0, 0));
            } else {
                var current = index < batchesEd.size() ? batchesEd.get(index) : null;
                if (current == null || current.vertices() != bucket.key().vertices() || current.layerMask() != bucket.key().layerMask()) {
                    batchesEd.set(index, new Batch(bucket.key().vertices(), index * capacity, capacity, bucket.key().layerMask()));
                    if ((bucket.key().layerMask() & 2) == 0) {
                        if (layoutEdRef[0] == null) layoutEdRef[0] = ((SceneList<LayoutBatch>) gpuLayout).edit();
                        layoutEdRef[0].set(index, new LayoutBatch(bucket.key(), List.of()));
                    }
                }
            }
        });
        previousSceneParts = parts; previousSceneBuckets = stableSlots.buckets();
        gpuPartCount = stableSlots.partSpan();
        if (gpuPartCount > 0) {
            if (candidatesEd.size() < gpuPartCount) candidatesEd.set(gpuPartCount - 1, null);
            if (instancesEd.size() < gpuPartCount) instancesEd.set(gpuPartCount - 1, null);
        }
        stableInstances = instancesEd.finish();
        int instSize = stableInstances.size();
        if (instSize < liveInstanceCount) {
            Arrays.fill(liveInstances, instSize, liveInstanceCount, null);
        } else if (instSize > liveInstances.length) {
            liveInstances = Arrays.copyOf(liveInstances, Math.max(256, Integer.highestOneBit(Math.max(1, instSize - 1)) << 1));
        }
        liveInstanceCount = instSize;
        gpuCandidates = candidatesEd.finish();
        if (layoutEdRef[0] != null) gpuLayout = layoutEdRef[0].finish();
        gpuBatches = batchesEd.finish();
        gpuCoveredChunks = readinessIndex.coveredColumns();
        gpuLayoutPatches++; gpuPatchedNodes += dirtyGeometry.size(); gpuInstanceRevision++;
        clearObjSet(dirtyGeometry, 256); gpuOrderRevision = geometryRevision;
    }

    private GpuFrameTemplate buildGpuFrameTemplate(ClientLevel level, FrameReadinessCache rawPages,
            long readinessEpoch, int renderDistance, int cameraChunkX, int cameraChunkZ) {
        GpuFrameTemplate old = cachedGpuFrameTemplate;
        boolean windowChanged = old == null || old.level() != level || old.rawPages() != rawPages
                || old.renderDistance() != renderDistance || old.cameraChunkX() != cameraChunkX || old.cameraChunkZ() != cameraChunkZ;
        double centerX = cameraChunkX*16.0+8.0, centerZ = cameraChunkZ*16.0+8.0;
        double radius = (renderDistance+2)*16.0+32.0;
        // A raw readiness mask does not depend on the camera; only membership of the near ring does. When just the
        // camera chunk moved, rebuild the nodes entering or leaving it instead of every near node (tens of thousands,
        // twice a second at elytra speed). farfield.fullNearRebuild=true restores rebuilding all of them.
        boolean cameraOnly = old != null && !allReadinessDirty && old.level() == level && old.rawPages() == rawPages
                && old.renderDistance() == renderDistance && !Boolean.getBoolean("farfield.fullNearRebuild");
        if (windowChanged && cameraOnly) {
            clearIntSet(nextNearMaskNodes, 1024);
            int margin = renderDistance+5;
            readinessIndex.window(cameraChunkX-margin,cameraChunkZ-margin,cameraChunkX+margin,cameraChunkZ+margin,index -> {
                var key = getLiveOrder(index);
                if (key != null && key.distanceSquaredTo(centerX,centerZ) <= radius*radius) nextNearMaskNodes.add(index);
            });
            for (var it = nearMaskNodes.iterator(); it.hasNext(); ) {
                int index = it.nextInt();
                if (!nextNearMaskNodes.contains(index)) dirtyFrameNodes.add(index);
            }
            for (var it = nextNearMaskNodes.iterator(); it.hasNext(); ) {
                int index = it.nextInt();
                if (!nearMaskNodes.contains(index)) dirtyFrameNodes.add(index);
            }
            nearMaskNodes.clear(); nearMaskNodes.addAll(nextNearMaskNodes);
            clearIntSet(nextNearMaskNodes, 1024);
            nearRingPatches++;
        } else if (windowChanged || allReadinessDirty) {
            dirtyFrameNodes.addAll(nearMaskNodes);
            nearMaskNodes.clear();
            int margin = renderDistance+5;
            readinessIndex.window(cameraChunkX-margin,cameraChunkZ-margin,cameraChunkX+margin,cameraChunkZ+margin,index -> {
                var key = getLiveOrder(index);
                if (key != null && key.distanceSquaredTo(centerX,centerZ) <= radius*radius) nearMaskNodes.add(index);
            });
            dirtyFrameNodes.addAll(nearMaskNodes);
        }
        // Geometry replacement does not change coverage. Only the nearest ready ancestor's
        // descendant plane can change; higher planes already cover that ancestor's whole region.
        if (!gpuUnderlayKeys.isEmpty()) {
            PersistentEmptyMap emptySnapshot=emptyResidents.snapshot();
            boolean allowUnderlayTexelPatch = INCREMENTAL_UNDERLAY_PATCH && !allReadinessDirty && old != null;
            boolean ownerOnlyL0 = GpuHierarchy.OWNER_ONLY_L0;
            descendantMasks.replaceAndNotifyPackedDelta(gpuReadyKeys,emptySnapshot,
                    (ap, childPk, added) -> {
                        if (!gpuUnderlayPacked.contains(ap)) return;
                        int index = gpuNodeIndexByPacked.get(ap);
                        if (index < 0) return;
                        if (added && allowUnderlayTexelPatch && !dirtyFrameNodes.contains(index) && index < liveFrameNodeCount) {
                            FrameNode prev = getLiveFrameNode(index);
                            if (prev != null && prev.maskBase() != 0 && prev.hasDescendantBits()
                                    && DescendantMasks.patchDescendantBitsPacked(
                                            ap, childPk, ownerOnlyL0, prev.maskBase(), prev.sectionMasks(), readinessPatchLog)) {
                                underlayTexelPatches++;
                                return;
                            }
                        }
                        dirtyFrameNodes.add(index);
                    },
                    key->{
                        int index=gpuUnderlayKeys.contains(key)?gpuNodeIndices.getInt(key):-1;
                        if(index>=0)dirtyFrameNodes.add(index);
                    });
        } else {
            descendantMasks.clear();
        }
        resolveMaxMaskTexels();
        long[] metrics = {
                old == null ? 0 : old.texturedQuads(),
                old == null ? 0 : old.detailQuads(),
                old == null ? 0 : old.cutoutQuads(),
                old == null ? 0 : old.translucentQuads(),
                old == null ? 0 : old.visibleCount(),
                old == null ? 0 : old.coarseCount(),
                old == null ? 0 : old.cornerAttributeTiles()
        };
        if (!dirtyFrameNodes.isEmpty()) {
            dirtyRemovalsScratch.clear();
            dirtyNearScratch.clear();
            dirtyFarScratch.clear();
            for (var it = dirtyFrameNodes.iterator(); it.hasNext(); ) {
                int index = it.nextInt();
                ResidentMesh now = getLiveResident(index);
                if (now == null) {
                    dirtyRemovalsScratch.add(index);
                } else if (now.tile().key().distanceSquaredTo(centerX, centerZ) <= radius * radius) {
                    dirtyNearScratch.add(index);
                } else {
                    dirtyFarScratch.add(index);
                }
            }
            SceneList.Editor<FrameNode> frameNodesEditor = stableFrameNodes.edit();
            @SuppressWarnings("unchecked")
            SceneSet.Editor<LodNodeKey>[] maskedEdRef = new SceneSet.Editor[1];
            for (int i = 0, n = dirtyRemovalsScratch.size(); i < n; i++) {
                processDirtyFrameNode(dirtyRemovalsScratch.getInt(i), rawPages, centerX, centerZ, radius, frameNodesEditor, maskedEdRef, metrics);
            }
            for (int i = 0, n = dirtyNearScratch.size(); i < n; i++) {
                processDirtyFrameNode(dirtyNearScratch.getInt(i), rawPages, centerX, centerZ, radius, frameNodesEditor, maskedEdRef, metrics);
            }
            for (int i = 0, n = dirtyFarScratch.size(); i < n; i++) {
                processDirtyFrameNode(dirtyFarScratch.getInt(i), rawPages, centerX, centerZ, radius, frameNodesEditor, maskedEdRef, metrics);
            }
            stableFrameNodes = frameNodesEditor.finish();
            int fnSize = stableFrameNodes.size();
            if (fnSize < liveFrameNodeCount) {
                Arrays.fill(liveFrameNodes, fnSize, liveFrameNodeCount, null);
            } else if (fnSize > liveFrameNodes.length) {
                liveFrameNodes = Arrays.copyOf(liveFrameNodes, Math.max(256, Integer.highestOneBit(Math.max(1, fnSize - 1)) << 1));
            }
            liveFrameNodeCount = fnSize;
            if (maskedEdRef[0] != null) maskedUnderlayKeys = maskedEdRef[0].finish();
            clearIntSet(dirtyFrameNodes, 256);
        }
        allReadinessDirty=false;
        if(old==null)gpuTemplateBuilds++;else gpuTemplatePatches++;
        return new GpuFrameTemplate(level,gpuOrder,residentRevision,geometryRevision,rawPages,readinessEpoch,
                renderDistance,cameraChunkX,cameraChunkZ,stableFrameNodes,gpuReadyKeys,
                (int) metrics[4], (int) metrics[5], maskAllocator.maskSpan(),
                Math.max(0,residentKeys.size()-gpuReadyKeys.size()),
                metrics[0], metrics[1], metrics[2], metrics[3], (int) metrics[6]);
    }

    private int resolveMaxMaskTexels() {
        if (!maskLimitResolved) {
            maskLimitResolved = true;
            maskAllocator.setMaxTexels(VulkanGeometryLimits.maxMaskTexels());
        }
        return maskAllocator.maxTexels();
    }

    private void clearMaskedUnderlay(LodNodeKey key, SceneSet.Editor<LodNodeKey>[] maskedEdRef) {
        long pk = key.packed();
        if (isMaskedUnderlay(key, pk)) {
            if (maskedEdRef[0] == null) maskedEdRef[0] = maskedUnderlayKeys.edit();
            maskedEdRef[0].remove(key);
            if (pk != LodNodeKey.UNPACKED) maskedUnderlayPacked.remove(pk);
        }
    }

    private void processDirtyFrameNode(int index, FrameReadinessCache rawPages, double centerX, double centerZ,
            double radius, SceneList.Editor<FrameNode> frameNodesEditor, SceneSet.Editor<LodNodeKey>[] maskedEdRef,
            long[] metrics) {
        FrameNode previous = getLiveFrameNode(index);
        ResidentMesh now = getLiveResident(index);
        if (previous != null) {
            var mesh = previous.resident();
            metrics[0] -= mesh.texturedQuads();
            metrics[1] -= mesh.detailQuads();
            metrics[2] -= mesh.cutoutQuads();
            metrics[3] -= mesh.translucentQuads();
            metrics[4]--;
            if (mesh.hasCornerAttributes()) metrics[6]--;
            if (mesh.tile().key().level() > 0) metrics[5]--;
        }
        if (now == null) {
            releaseNodeMask(index, previous);
            nearMaskNodes.remove(index);
            if (previous != null) clearMaskedUnderlay(previous.resident().tile().key(), maskedEdRef);
            frameNodesEditor.set(index, null);
            setLiveFrameNode(index, null);
            return;
        }
        RenderTile tile = now.tile();
        LodNodeKey key = tile.key();
        long pk = key.packed();
        boolean isUnderlay = isGpuUnderlay(key, pk);
        boolean near = key.distanceSquaredTo(centerX, centerZ) <= radius * radius;
        int[] masks = DescendantMasks.EMPTY_MASKS;
        int base = 0;
        if (near) {
            nearMaskNodes.add(index);
            RawReadiness raw = rawTileReadinessMasks.get(tile);
            if (raw == null) {
                raw = readinessForTile(rawPages, tile);
                rawTileReadinessMasks.put(tile, raw);
                tileReadinessMisses++;
            } else {
                tileReadinessHits++;
            }
            masks = raw.masks;
        } else {
            nearMaskNodes.remove(index);
        }
        boolean hasDescendantBits;
        if (!isUnderlay && masks.length == 0) {
            masks = DescendantMasks.EMPTY_MASKS;
            hasDescendantBits = false;
        } else {
            masks = descendantMasks.compose(key, masks, isUnderlay, previous == null ? null : previous.sectionMasks());
            hasDescendantBits = descendantMasks.lastComposeHadDescendants();
        }
        int area = masks.length / 4;
        if (area != 0 && previous != null && previous.maskBase() != 0 && maskAllocator.capacityOf(index) == area) {
            base = previous.maskBase();
            maskAllocator.markNearState(index, near);
        } else {
            releaseNodeMask(index, previous);
            if (area != 0) {
                base = allocateMask(index, area, near);
                if (base == 0 && near) {
                    reclaimFarUnderlayMasksForNear(area, centerX, centerZ, frameNodesEditor, maskedEdRef);
                    base = allocateMask(index, area, near);
                    if (base == 0) maskAllocator.recordNearAllocFailure();
                }
            }
        }
        if (base == 0) masks = DescendantMasks.EMPTY_MASKS;
        boolean wantMasked = base != 0 && isUnderlay;
        boolean wasMasked = isMaskedUnderlay(key, pk);
        if (wantMasked != wasMasked) {
            if (maskedEdRef[0] == null) maskedEdRef[0] = maskedUnderlayKeys.edit();
            if (wantMasked) {
                maskedEdRef[0].add(key);
                if (pk != LodNodeKey.UNPACKED) maskedUnderlayPacked.add(pk);
            } else {
                maskedEdRef[0].remove(key);
                if (pk != LodNodeKey.UNPACKED) maskedUnderlayPacked.remove(pk);
            }
        }
        FrameNode nextNode = new FrameNode(now, tile.chunkX() * 16, tile.minY(), tile.chunkZ() * 16, masks, base, false, hasDescendantBits);
        frameNodesEditor.set(index, nextNode);
        setLiveFrameNode(index, nextNode);
        metrics[0] += now.texturedQuads();
        metrics[1] += now.detailQuads();
        metrics[2] += now.cutoutQuads();
        metrics[3] += now.translucentQuads();
        if (now.hasCornerAttributes()) metrics[6]++;
        metrics[4]++;
        if (key.level() > 0) metrics[5]++;
    }

    private void reclaimFarUnderlayMasksForNear(int neededSize, double centerX, double centerZ,
            SceneList.Editor<FrameNode> frameNodesEditor, SceneSet.Editor<LodNodeKey>[] maskedEdRef) {
        IntOpenHashSet farNodes = maskAllocator.farMaskedNodes();
        if (farNodes.isEmpty()) return;
        int n = farNodes.size();
        long[] entries = new long[n];
        int count = 0;
        for (var it = farNodes.iterator(); it.hasNext(); ) {
            int idx = it.nextInt();
            if (idx < 0 || idx >= (1 << 24)) continue;
            FrameNode node = getLiveFrameNode(idx);
            if (node == null || node.maskBase() == 0) continue;
            int cap = maskAllocator.capacityOf(idx);
            if (cap <= 0) continue;
            long distShifted = Math.min(0xFFFFFL, ((long) Math.max(0.0, node.resident().tile().key().distanceSquaredTo(centerX, centerZ))) >>> 8);
            entries[count++] = ((long) Math.min(cap, 0x7FFFF) << 44) | (distShifted << 24) | (idx & 0xFFFFFFL);
        }
        if (count == 0) return;
        Arrays.sort(entries, 0, count);
        for (int i = count - 1; i >= 0 && !maskAllocator.canFitNear(neededSize); i--) {
            int idx = (int) (entries[i] & 0xFFFFFFL);
            FrameNode prev = getLiveFrameNode(idx);
            if (prev == null || prev.maskBase() == 0) continue;
            releaseNodeMask(idx, prev);
            clearMaskedUnderlay(prev.resident().tile().key(), maskedEdRef);
            FrameNode cleared = new FrameNode(prev.resident(), prev.x(), prev.y(), prev.z(), DescendantMasks.EMPTY_MASKS, 0, prev.cpuSelected(), false);
            frameNodesEditor.set(idx, cleared);
            setLiveFrameNode(idx, cleared);
            maskAllocator.recordNearReclaim();
        }
    }

    private int allocateMask(int index, int size, boolean near) {
        return maskAllocator.allocate(index, size, near);
    }

    private void releaseNodeMask(int index, FrameNode previous) {
        maskAllocator.release(index, previous == null ? 0 : previous.maskBase());
    }


    private void prepareFrame(PrepareRenderBuffersEvent event) {
        long maintenanceStarted=System.nanoTime();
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
            FarField.LOGGER.info("FarField geometry: physical page {} KiB, part limit {} KiB (mode={})",
                    (PAGED?GeometryPageTable.PAGE_BYTES:geometryPageBytes)/1024,geometryPageBytes/1024,GEOMETRY_MODE.property);
        }
        CameraRenderState camera = event.getLevelRenderState().cameraRenderState;
        lastCameraX=camera.pos.x;lastCameraY=camera.pos.y;lastCameraZ=camera.pos.z;
        boolean gpuDriven=gpuDrivenMode();
        slowPrepare.begin();
        adoptScene(snapshot.scene(),camera);slowPrepare.mark(0);
        if(gpuDriven){
            updateGpuDrivenView(camera);slowPrepare.mark(1);slowPrepare.mark(2);slowPrepare.mark(3);
        }else{
            planRefinements(camera);slowPrepare.mark(1);
            geometryRetirement.beginFrame(512,System.nanoTime()+500_000L);
            retireUnplannedGeometry();slowPrepare.mark(2);
            queuePlannedUploads();slowPrepare.mark(3);
        }
        long uploadedBytes = 0;
        long uploadByteBudget=hotRestoreUploads?64L*1024*1024:UPLOAD_BYTES_PER_FRAME;
        long hotUploadNanos=hotRestoreUploads&&pendingSceneUploads.size()>=128?24_000_000L:HOT_UPLOAD_NANOS_PER_FRAME;
        long uploadTimeBudget=Math.max(0,(hotRestoreUploads?hotUploadNanos:UPLOAD_NANOS_PER_FRAME)-transitionUploadNanos);
        long sharedRemaining=Math.max(0,frameWorkBudget.remainingNanos()-(System.nanoTime()-maintenanceStarted));
        // An expensive indivisible adoption repays future allowance. Guarantee a small
        // periodic upload/encode floor (stronger when queued) so transient spikes never stall uploads.
        if(!pendingSceneUploads.isEmpty()&&((maintenanceFrames&1)==0||pendingSceneUploads.size()>=128))
            sharedRemaining=Math.max(sharedRemaining,pendingSceneUploads.size()>=128?(hotRestoreUploads?hotUploadNanos:1_500_000L):500_000L);
        else if((maintenanceFrames&7)==0)sharedRemaining=Math.max(sharedRemaining,250_000L);
        uploadTimeBudget=Math.min(uploadTimeBudget,sharedRemaining);
        long repayment=hotRestoreUploads?0L:Math.min(uploadDebtNanos,uploadTimeBudget);
        uploadDebtNanos-=repayment;uploadTimeBudget-=repayment;
        int materialDeferrals=0, attempted=0, checked=0;
        long uploadStart=System.nanoTime();
        // Bytes, CPU time and node count are bounded independently (including empty or deferred nodes).
        // Coalescing retains the newest authoritative mesh at each key; unprocessed work stays queued.
        int attempts=uploadTimeBudget==0?0:Math.min(pendingSceneUploads.size(),hotRestoreUploads?1024:128);
        int maxScans=uploadTimeBudget==0?0:Math.min(pendingSceneUploads.size(),Math.max(attempts,Math.min(4096,materialDeferredUploads.size()+attempts)));
        bulkUpload = hotRestoreUploads && GEOMETRY_MODE == GeometryMode.COMPACT && !PAGED ? new BulkUpload() : null;
        int emptyDrained = 0;
        try {
            while (attempted < attempts && checked < maxScans && !pendingSceneUploads.isEmpty()) {
                if (checked > 0 && (uploadedBytes >= uploadByteBudget
                        || System.nanoTime()-uploadStart >= uploadTimeBudget)) break;
                var first=pendingSceneUploads.firstEntry();
                pendingSceneUploads.remove(first.getKey()); checked++;
                // Plans and queued retries can span source publications; upload only the current mesh.
                RenderTile tile=preparedScene.tileMap().get(first.getKey());
                if(tile==null||preparedScene.inputVersion()<invalidatedSources.getOrDefault(first.getKey(),0L))continue;
                if (debugEvicted.contains(tile.key())) continue;
                if(!gpuDriven&&!geometryDemandTargets.contains(tile.key())){refinementDirty=true;continue;}
                ResidentMesh resident=residents.get(tile.key());
                if (resident != null && resident.sameSource(tile.mesh())) continue;
                if (tile.mesh().vertexCount()==0) {
                    materialDeferredUploads.remove(tile.key());
                    if (resident!=null) retire(resident);
                    putResident(tile.key(),new ResidentMesh(tile,List.of(),null,0,0,0,0,0));
                    if (emptyDrained++ < 4096) checked--;
                    continue;
                }
                if(!tile.mesh().sourceAvailable()){
                    attempted++;
                    missingCpuGeometrySink.accept(tile);pendingSceneUploads.put(tile.key(),tile);continue;
                }
                boolean materialsReady=true;
                for(String key:tile.mesh().materialKeys())
                    if(!key.isEmpty()&&!MaterialResolver.prepare(key)){materialsReady=false;break;}
                if(!materialsReady) {materialDeferrals++;materialDeferredUploads.add(tile.key());pendingSceneUploads.put(tile.key(),tile);continue;}
                materialDeferredUploads.remove(tile.key());
                attempted++;
                PackedGeometry packed=prepackedGeometry.get(tile.mesh());
                if(packed==null&&GEOMETRY_MODE==GeometryMode.COMPACT&&tile.artifact()!=null
                        &&tile.artifact().resourceGeneration()==MaterialResolver.generation())packed=tile.artifact().geometry();
                if(packed==null&&PAGED) {
                    requestEncoding(tile,null);pendingSceneUploads.put(tile.key(),tile);continue;
                }
                var geometryPlan=packed==null?geometryPlans.get(tile.mesh()):null;
                long bytes=packed==null?geometryPlan.bytes():packed.bytes();
                if(uploadedBytes>0&&uploadedBytes+bytes>uploadByteBudget) {
                    pendingSceneUploads.putFirst(tile.key(),tile);break;
                }
                long oldBytes=resident==null?0:resident.bytes();
                long fillBudget=dev.farfield.lod.selection.ResidencyAdmission.fillLimit(residentBudgetBytes);
                // The planner reserves the whole group. The hard cap also permits
                // a pending member of an existing group to consume its growth reserve.
                long admissionBudget=PAGED&&(pendingGroupRetirement||pagedGeometry!=null&&pagedGeometry.transitionBytes()>0)
                        ?Math.max(residentBudgetBytes,maxArenaBytes*31/32):residentBudgetBytes;
                boolean withinBudget=residentBytes+bytes-oldBytes<=admissionBudget;
                if(!withinBudget&&bytes<=admissionBudget&&reclaimGeometry(tile.key(),residentBytes+bytes-oldBytes-fillBudget))
                    withinBudget=residentBytes+bytes-oldBytes<=admissionBudget;
                if(!withinBudget)budgetDeferrals++;
                geometryEncodingDeferred=false;
                long retiringBeforeUpload=pagedGeometry==null?0:pagedGeometry.retiredBytes();
                UploadResult uploaded=withinBudget?(packed==null?upload(tile,geometryPlan,resident):uploadPacked(tile,packed,resident)):null;
                while(withinBudget&&uploaded==null&&!geometryEncodingDeferred
                        &&bytes<=maxArenaBytes
                        &&GeometryResidency.canReclaimAfterAllocationFailure(PAGED,retiringBeforeUpload)
                        &&reclaimGeometry(tile.key(),bytes)) {
                    // Paged ranges remain occupied until their GPU fence completes.
                    // Retiring more nodes in this frame cannot make that space reusable.
                    if(PAGED)break;
                    uploaded=packed==null?upload(tile,geometryPlan,resident):uploadPacked(tile,packed,resident);
                }
                if(uploaded==null) {pendingSceneUploads.put(tile.key(),tile);continue;}
                if(resident!=null) {
                    if(uploaded.reused()) {residentBytes-=resident.bytes();residentQuads-=resident.source().quadCount();}
                    else retire(resident);
                }
                resident=uploaded.resident();putResident(tile.key(),resident);
                if(tile.artifact()!=null&&tile.artifact().submittedNanos()>0)dev.farfield.diagnostics.PerformanceMetrics.end(
                        dev.farfield.diagnostics.PerformanceMetrics.Stage.BUILD_TO_UPLOAD,tile.artifact().submittedNanos());
                residentBytes+=bytes;residentQuads+=resident.source().quadCount();uploadedBytes+=bytes;
            }
            if(bulkUpload!=null) {
                long flushStarted=profileHot?System.nanoTime():0;bulkUpload.flush();
                if(profileHot)bulkFlushNanosLastFrame=System.nanoTime()-flushStarted;
            }
        } finally {bulkUpload=null;}
        if(uploadTimeBudget>0&&uploadedBytes<uploadByteBudget&&System.nanoTime()-uploadStart<uploadTimeBudget)
            uploadedBytes+=migrateGeometry(uploadByteBudget-uploadedBytes,uploadStart+uploadTimeBudget);
        long uploadElapsed=System.nanoTime()-uploadStart;
        if(attempts>0||uploadedBytes>0){
            dev.farfield.diagnostics.PerformanceMetrics.elapsed(dev.farfield.diagnostics.PerformanceMetrics.Stage.GPU_UPLOAD,uploadElapsed);
            if(uploadElapsed>uploadTimeBudget){uploadDebtNanos+=uploadElapsed-uploadTimeBudget;uploadOverruns++;}
        }
        if(!gpuDriven&&pendingGroupRetirement&&uploadedBytes>0)retireUnplannedGeometry();
        slowPrepare.mark(4);
        pendingUploads=!pendingSceneUploads.isEmpty()||geometryUploadCursor.pending();deferredTiles=pendingSceneUploads.size();
        if(!materialDeferredUploads.isEmpty())materialDeferredUploads.removeIf(k->!pendingSceneUploads.containsKey(k));
        int readyBacklog=Math.max(0,pendingSceneUploads.size()-materialDeferredUploads.size());
        scenePublicationBacklog=readyBacklog;
        int readyTrigger=hotRestoreUploads?8192:512, readyRelease=hotRestoreUploads?2048:128;
        if(readyBacklog>=readyTrigger||pendingSceneUploads.size()>=16384)sceneBackpressured=true;
        else if(readyBacklog<=readyRelease&&pendingSceneUploads.size()<16384)sceneBackpressured=false;
        // An empty queue before the asynchronous scene/plan arrives is not a
        // completed restore. Keep the existing startup allowance until that
        // plan has been applied and its ready geometry has drained.
        if(gpuDriven){
            if(!externalHotRestore&&!pendingUploads&&sceneInputs.idle()&&preparedScene.hasNodes())hotRestoreUploads=false;
        }else{
            var initialPlan=refinementService.latest();
            if(!externalHotRestore&&!pendingUploads&&!refinementDirty&&refinementService.idle()&&sceneInputs.idle()
                    &&initialPlan!=null&&initialPlan.revision()==refinementAppliedRevision
                    &&preparedScene.hasNodes())hotRestoreUploads=false;
        }
        long profileUploadEnd=profileHot?System.nanoTime():0;
        boolean useGpuCulling=gpuCullingEnabled&&gpuVisibility!=null;
        adoptCoverage(snapshot.scene().cut());
        if(!dirtyGeometry.isEmpty())discardEmptyArenas();
        if(useGpuCulling&&(stableSlots==null||gpuOrderRevision!=geometryRevision))updateGpuLayout();
        // Coverage is published by the worker only after this frame has completed its uploads.
        // This frame keeps its extracted source version and the previous fallback cut.
        if (shouldPublishSceneReadiness(gpuDriven, useGpuCulling, snapshot.scene().desiredKeys().isEmpty())) {
            sceneInputs.ready(useGpuCulling ? gpuReadyKeys : residentKeys, snapshot.scene().inputVersion());
        }
        slowPrepare.mark(5);
        long profileCoverageEnd=profileHot?System.nanoTime():0;

        Map<BatchKey, List<LayoutPart>> dynamicGroups = useGpuCulling ? null : new LinkedHashMap<>();
        int visibleCount = 0, coarseCount = 0, coveredChunks = 0, maskTexels = READINESS_HEADER_TEXELS, cornerAttributeTiles = 0;
        Set<Long> coveredColumns = useGpuCulling ? null : new HashSet<>();
        Set<LodNodeKey> preparedNodes = Set.of();
        long texturedQuads = 0, detailQuads = 0, cutoutQuads = 0, translucentQuads = 0;
        double readinessRadius = (event.getOptionsRenderState().renderDistance + 2) * 16.0;
        long tplReadinessStart = System.nanoTime();
        Matrix4f view = new Matrix4f(camera.viewRotationMatrix);
        cameraMotionActive = MOTION_PACING && cameraMotion.update(
                camera.pos.x, camera.pos.y, camera.pos.z,
                view.m02(), view.m12(), view.m22(), tplReadinessStart);
        var sodiumReadiness = SodiumBridge.readinessSnapshot(snapshot.level());
        boolean readinessSourceChanged=!sodiumReadiness.sameSourceAs(cachedSodiumReadiness);
        boolean deferReadiness = shouldDeferReadinessPoll(
                motionActive() && !DISABLE_MOTION_COALESCE,
                readinessSourceChanged,
                cachedSodiumReadiness != null,
                cachedGpuFrameTemplate != null,
                allReadinessDirty,
                useGpuCulling,
                tplReadinessStart,
                lastReadinessApplyNanos,
                READINESS_MOTION_INTERVAL_NANOS);
        boolean readinessChanged;
        if (deferReadiness) {
            sodiumReadiness = cachedSodiumReadiness;
            readinessChanged = false;
        } else {
            readinessChanged=!sodiumReadiness.sameReadinessAs(cachedSodiumReadiness);
            if(readinessSourceChanged) {
                SodiumBridge.drainReadinessChanges();
                rawTileReadinessMasks.clear();
                rawReadinessEpoch++; allReadinessDirty=true;
                var rawSource=sodiumReadiness;
                cachedReadinessPages = new FrameReadinessCache(snapshot.level().getMinSectionY(),
                        snapshot.level().getMaxSectionY(), rawSource::rawSectionMasksReadOnly);
            } else if(cachedSodiumReadiness.revision()!=sodiumReadiness.revision()) {
                var changes=SodiumBridge.drainReadinessChanges();
                if(changes.all()||changes.isEmpty()) {
                    cachedReadinessPages.clear();
                    rawTileReadinessMasks.clear();
                    rawReadinessEpoch++; allReadinessDirty=true;
                } else if (INCREMENTAL_READINESS_PATCH && useGpuCulling && !allReadinessDirty && cachedGpuFrameTemplate != null) {
                    long[] cols = changes.packedColumns();
                    cachedReadinessPages.invalidateColumns(cols);
                    var pages = cachedReadinessPages;
                    for (int ci = 0; ci < cols.length; ci++) {
                        long column = cols[ci];
                        int cx = (int) (column >> 32), cz = (int) column;
                        readinessIndex.column(column, index -> {
                            ResidentMesh resident = getLiveResident(index);
                            if (!nearMaskNodes.contains(index)) {
                                if (resident != null) rawTileReadinessMasks.remove(resident.tile());
                                return;
                            }
                            if (resident == null) return;
                            RenderTile tile = resident.tile();
                            int span = dev.farfield.lod.MeshGroups.maskSpan(tile.key());
                            int lx = cx - tile.chunkX(), lz = cz - tile.chunkZ();
                            if (lx < 0 || lx >= span || lz < 0 || lz >= span) return;
                            RawReadiness raw = rawTileReadinessMasks.get(tile);
                            if (raw == null) {
                                dirtyFrameNodes.add(index);
                                return;
                            }
                            int firstSectionY = Math.floorDiv(tile.minY(), 16) - 1;
                            pages.masksInto(cx, cz, firstSectionY, readinessScratch4, 0);
                            int n0 = readinessScratch4[0], n1 = readinessScratch4[1];
                            int n2 = readinessScratch4[2], n3 = readinessScratch4[3];
                            boolean nowNz = (n0 | n1 | n2 | n3) != 0;
                            int colIdx = lz * span + lx;
                            if (raw == RawReadiness.EMPTY) {
                                if (!nowNz) { readinessColumnSkips++; return; }
                                int[] arr = new int[span * span * 4];
                                int b = colIdx * 4;
                                arr[b] = n0; arr[b + 1] = n1; arr[b + 2] = n2; arr[b + 3] = n3;
                                rawTileReadinessMasks.put(tile, new RawReadiness(arr, 1));
                                FrameNode prev = getLiveFrameNode(index);
                                if (!dirtyFrameNodes.contains(index) && prev != null && prev.maskBase() != 0
                                        && prev.resident() == resident && prev.sectionMasks().length == span * span * 8) {
                                    int mb = colIdx * 8;
                                    int[] dst = prev.sectionMasks();
                                    dst[mb] = n0; dst[mb + 1] = n1; dst[mb + 2] = n2; dst[mb + 3] = n3;
                                    readinessPatchLog.append(prev.maskBase() + colIdx * 2, n0, n1, n2, n3);
                                    readinessColumnPatches++;
                                } else {
                                    dirtyFrameNodes.add(index);
                                }
                            } else {
                                int b = colIdx * 4;
                                int o0 = raw.masks[b], o1 = raw.masks[b + 1], o2 = raw.masks[b + 2], o3 = raw.masks[b + 3];
                                if (o0 == n0 && o1 == n1 && o2 == n2 && o3 == n3) { readinessColumnSkips++; return; }
                                boolean wasNz = (o0 | o1 | o2 | o3) != 0;
                                raw.masks[b] = n0; raw.masks[b + 1] = n1; raw.masks[b + 2] = n2; raw.masks[b + 3] = n3;
                                raw.nonZeroCols += (nowNz ? 1 : 0) - (wasNz ? 1 : 0);
                                if (raw.nonZeroCols <= 0) rawTileReadinessMasks.put(tile, RawReadiness.EMPTY);
                                FrameNode prev = getLiveFrameNode(index);
                                if (!dirtyFrameNodes.contains(index) && prev != null && prev.maskBase() != 0
                                        && prev.resident() == resident && prev.sectionMasks().length == span * span * 8
                                        && (raw.nonZeroCols > 0 || prev.hasDescendantBits())) {
                                    int mb = colIdx * 8;
                                    int[] dst = prev.sectionMasks();
                                    dst[mb] = n0; dst[mb + 1] = n1; dst[mb + 2] = n2; dst[mb + 3] = n3;
                                    readinessPatchLog.append(prev.maskBase() + colIdx * 2, n0, n1, n2, n3);
                                    readinessColumnPatches++;
                                } else {
                                    dirtyFrameNodes.add(index);
                                }
                            }
                        });
                    }
                    rawReadinessEpoch++;
                } else {
                    long[] cols = changes.packedColumns();
                    cachedReadinessPages.invalidateColumns(cols);
                    for (int ci = 0; ci < cols.length; ci++) readinessIndex.column(cols[ci], index -> {
                        ResidentMesh resident=getLiveResident(index);
                        if(resident!=null)rawTileReadinessMasks.remove(resident.tile());
                        dirtyFrameNodes.add(index);
                    });
                    rawReadinessEpoch++;
                }
            }
            if (readinessSourceChanged || readinessChanged || lastReadinessApplyNanos == 0L) {
                lastReadinessApplyNanos = tplReadinessStart;
            }
        }
        if (readinessChanged) {
            tileReadinessMasks.clear();
            cachedSodiumReadiness = sodiumReadiness;
            clippedReadinessPages = null;
        } else sodiumReadiness=cachedSodiumReadiness;
        if (!useGpuCulling && clippedReadinessPages == null) {
            var rawPages = cachedReadinessPages;
            var viewSnapshot = sodiumReadiness;
            clippedReadinessPages=new FrameReadinessCache(snapshot.level().getMinSectionY(),
                    snapshot.level().getMaxSectionY(),(chunkX,chunkZ,start)->{
                        int[] masks=rawPages.masks(chunkX,chunkZ,start);
                        viewSnapshot.clipToCamera(chunkX,chunkZ,start,masks,0);
                        return masks;
                    });
        }
        var readinessCache = clippedReadinessPages;
        long tplBuildStart = System.nanoTime();
        recordTemplateBreakdown(0, tplBuildStart - tplReadinessStart);
        List<FrameNode> frameNodes;
        Set<LodNodeKey> frameCut=activeCut;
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
            cornerAttributeTiles = cached.cornerAttributeTiles();
            framePreparationCacheHits++;
        } else {
            if(Boolean.getBoolean("farfield.legacyPublicationEpoch")||cached==null||!cached.matchesGpuScene(snapshot,residentRevision,geometryRevision,gpuVisibility,
                    cachedSodiumReadiness,activeCut,event.getOptionsRenderState().renderDistance,camera))staticSceneEpoch++;
            if (useGpuCulling) {
                int cameraChunkX = Math.floorDiv((int) Math.floor(camera.pos.x), 16);
                int cameraChunkZ = Math.floorDiv((int) Math.floor(camera.pos.z), 16);
                GpuFrameTemplate template = cachedGpuFrameTemplate;
                if (template == null || !template.matches(snapshot.level(), gpuOrder, residentRevision,
                        geometryRevision, cachedReadinessPages, rawReadinessEpoch,
                        event.getOptionsRenderState().renderDistance, cameraChunkX, cameraChunkZ)) {
                    template = buildGpuFrameTemplate(snapshot.level(), cachedReadinessPages,
                            rawReadinessEpoch, event.getOptionsRenderState().renderDistance,
                            cameraChunkX, cameraChunkZ);
                    cachedGpuFrameTemplate = template;
                } else framePreparationCacheHits++;
                frameNodes = template.nodes();
                preparedNodes = template.preparedNodes();
                visibleCount = template.visibleCount();
                coarseCount = template.coarseCount();
                coveredChunks = gpuCoveredChunks;
                maskTexels = template.maskTexels();
                deferredTiles = template.deferredTiles();
                texturedQuads = template.texturedQuads();
                detailQuads = template.detailQuads();
                cutoutQuads = template.cutoutQuads();
                translucentQuads = template.translucentQuads();
                cornerAttributeTiles = template.cornerAttributeTiles();
            } else {
                // The margin covers bob/hurt effects added later to the projection UBO.
                Matrix4f cullProjection = new Matrix4f(camera.projectionMatrix);
                cullProjection.m00(cullProjection.m00() / 1.1f);
                cullProjection.m11(cullProjection.m11() / 1.1f);
                Frustum frustum = new Frustum(camera.viewRotationMatrix, cullProjection);
                frustum.prepare(camera.pos.x, camera.pos.y, camera.pos.z);
                var cpuView=new dev.farfield.lod.selection.ScreenSpaceView(camera.pos.x,camera.pos.y,camera.pos.z,
                        camera.viewRotationMatrix,camera.projectionMatrix,Minecraft.getInstance().gameRenderer.mainRenderTarget().width,
                        Minecraft.getInstance().gameRenderer.mainRenderTarget().height,lodPixels);
                PersistentEmptyMap cpuEmpty = emptyResidents.snapshot();
                Set<LodNodeKey> cpuReady = combineReadyKeys(residentKeys, cpuEmpty);
                Set<LodNodeKey> cpuUploadReady = combineReadyKeys(uploadReadyKeys, cpuEmpty);
                frameCut=cpuReadyCoverage.resolve(snapshot.desiredKeys(),cpuReady,activeCut,cpuView,
                        key->{var r=residents.get(key);return r!=null?r.tile().lodCode():dev.farfield.lod.selection.ContentLod.EMPTY_CODE;},
                        residentRevision,
                        key->gpuUnderlayKeys.contains(key)||PersistentEmptyMap.isUnderlay(cpuEmpty.get(key)),
                        cpuUploadReady);
                var blockedUnderlays=new java.util.HashSet<LodNodeKey>();
                List<LodNodeKey> visibleKeys = frameCut.stream()
                        .sorted(Comparator.comparingInt(LodNodeKey::level).reversed()
                                .thenComparingDouble(key->key.distanceSquaredTo(camera.pos.x,camera.pos.y,camera.pos.z)).thenComparingInt(LodNodeKey::x)
                                .thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z)).toList();
                if(visibleKeys.size()>MAX_DRAW_TILES){deferredTiles+=visibleKeys.size()-MAX_DRAW_TILES;visibleKeys=visibleKeys.subList(0,MAX_DRAW_TILES);}
                var currentDrawn=new java.util.HashSet<LodNodeKey>();for(var k:visibleKeys)if(uploadReadyKeys.contains(k))currentDrawn.add(k);
                descendantMasks.replace(currentDrawn,cpuEmpty);
                frameNodes = new ArrayList<>();
                for (int keyIndex = 0; keyIndex < visibleKeys.size(); keyIndex++) {
                    LodNodeKey key = visibleKeys.get(keyIndex);
                    boolean blocked=false;for(var a=key;a.level()<GpuHierarchy.ROOT_LEVEL;){a=a.parent();if(blockedUnderlays.contains(a)){blocked=true;break;}}
                    if(blocked)continue;
                    if(!VisibleDistance.intersects(key,camera.pos.x,camera.pos.y,camera.pos.z,renderDistanceBlocks))continue;
                    ResidentMesh resident = residents.get(key);
                    if (resident == null) {
                        continue;
                    }
                    RenderTile tile = resident.tile();
                    if (resident.bytes() == 0) continue;
                    double x = tile.chunkX() * 16.0, y = tile.minY(), z = tile.chunkZ() * 16.0;
                    if (!frustum.isVisible(resident.bounds().move(x, y, z))) {
                        continue;
                    }
                    if (visibleCount >= MAX_DRAW_TILES) {
                        deferredTiles++;
                        continue;
                    }
                    // Query after Sodium has processed mesh builds/uploads. A loaded chunk
                    // alone is insufficient, and underground sections need not be built.
                    int[] sectionMasks = DescendantMasks.EMPTY_MASKS;
                    int maskBase = 0;
                    int maxMaskTexels = resolveMaxMaskTexels();
                    int area = dev.farfield.lod.MeshGroups.maskSpan(key) * dev.farfield.lod.MeshGroups.maskSpan(key);
                    // Sodium uses a horizontal cylinder plus an independent Y bound;
                    // the bridge checks each section's actual vertical readiness.
                    if (key.distanceSquaredTo(camera.pos.x, camera.pos.z) <= readinessRadius * readinessRadius
                            && maskTexels + area <= maxMaskTexels) {
                        sectionMasks = tileReadinessMasks.get(tile);
                        if (sectionMasks == null) {
                            sectionMasks = readinessForTile(readinessCache,tile).masks;
                            tileReadinessMasks.put(tile, sectionMasks);
                            tileReadinessMisses++;
                        } else tileReadinessHits++;
                    }
                    sectionMasks = underlayMasks(tile, sectionMasks, null);
                    area=sectionMasks.length/4;
                    if (sectionMasks.length > 0 && maskTexels + area <= maxMaskTexels) {
                        maskBase = maskTexels;
                        maskTexels += area;
                    } else {sectionMasks = DescendantMasks.EMPTY_MASKS;if(gpuUnderlayKeys.contains(key))blockedUnderlays.add(key);}
                    texturedQuads += resident.texturedQuads();
                    detailQuads += resident.detailQuads();
                    cutoutQuads += resident.cutoutQuads();
                    translucentQuads += resident.translucentQuads();
                    if (resident.hasCornerAttributes()) cornerAttributeTiles++;
                    FrameNode node = new FrameNode(resident, tile.chunkX() * 16, tile.minY(), tile.chunkZ() * 16,
                            sectionMasks, maskBase, true, false);
                    int nodeIndex = frameNodes.size();
                    frameNodes.add(node);
                    for (MeshPart part : resident.parts()) {
                        dynamicGroups.computeIfAbsent(part.batchKey(), ignored -> new ArrayList<>())
                                .add(new LayoutPart(nodeIndex, part,
                                        firstVertex(part),
                                        part.quadCount() * 6, instanceFlags(key, part)));
                    }
                    visibleCount++;
                    if (key.level() > 0) coarseCount++;
                    for (int dz = 0; dz < key.spanChunks(); dz++) for (int dx = 0; dx < key.spanChunks(); dx++)
                        coveredColumns.add(((long) (key.originChunkX() + dx) << 32) | Integer.toUnsignedLong(key.originChunkZ() + dz));
                }
                coveredChunks = coveredColumns.size();
            }
            // Queued/encoding uploads are not yet part of the rendered scene.
            // Retain its identity even while CPU preparation must keep checking
            // that queue. Actual residency, geometry, cut, readiness, and camera
            // changes still invalidate matchesScene and the native table version.
            if (useGpuCulling && gpuPartCount != 0)
                cachedGpuFramePreparation = new CachedFramePreparation(snapshot.revision(), residentRevision,
                        geometryRevision, snapshot.level(), gpuVisibility, cachedSodiumReadiness, activeCut,
                        event.getOptionsRenderState().renderDistance, camera.pos.x, camera.pos.y, camera.pos.z,
                        new Matrix4f(camera.viewRotationMatrix), new Matrix4f(camera.projectionMatrix),
                        frameNodes, preparedNodes, visibleCount, coarseCount, maskTexels, deferredTiles,
                        texturedQuads, detailQuads, cutoutQuads, translucentQuads, cornerAttributeTiles);
        }
        long tplBuildEnd = System.nanoTime();
        recordTemplateBreakdown(1, tplBuildEnd - tplBuildStart);
        residentTileCount = residents.size() + emptyResidents.size();
        uploadedBytesLastFrame = uploadedBytes;
        List<LayoutBatch> layout;
        if (useGpuCulling) layout = gpuLayout;
        else {
            layout = new ArrayList<>(dynamicGroups.size());
            for (var group : dynamicGroups.entrySet()) layout.add(new LayoutBatch(group.getKey(), group.getValue()));
        }
        if (layout.isEmpty() || useGpuCulling && stableSlots.liveParts()==0) {
            return;
        }
        PersistentEmptyMap emptySnapshot = useGpuCulling ? emptyResidents.snapshot() : PersistentEmptyMap.EMPTY;
        if (useGpuCulling && pendingHotTopology == null && !gpuCandidates.isEmpty()) {
            gpuVisibility.setMotionActive(motionActive());
            gpuVisibility.kickAsyncTopology(gpuCandidates, preparedNodes, emptySnapshot, snapshot.knownDiskKeys(),
                    SceneSet.empty(), maskedUnderlayKeys, stableSlots.owners(), residentRevision);
        }
        long tplPagedStart = System.nanoTime();
        if(pagedGeometry!=null){
            if(System.nanoTime()-uploadStart<uploadTimeBudget)
                uploadedBytes+=pagedGeometry.compact((int)Math.max(0,uploadByteBudget-uploadedBytes));
            pagedGeometry.prepare();allocatedArenaBytes=pagedGeometry.allocatedBytes();
            uploadedBytesLastFrame=uploadedBytes;
        }
        long tplMatStart = System.nanoTime();
        recordTemplateBreakdown(2, tplMatStart - tplPagedStart);
        GpuBuffer materialBuffer = materials.uploadPending();
        long tplStreamStart = System.nanoTime();
        recordTemplateBreakdown(3, tplStreamStart - tplMatStart);

        int count = useGpuCulling ? gpuPartCount : layout.stream().mapToInt(batch -> batch.parts().size()).sum();
        // Native visibility writes its own indirect commands. Keep CPU commands
        // only for the explicit CPU path; a failed native dispatch can draw the
        // retained layout directly without an otherwise redundant host upload.
        int commandBytes = useGpuCulling ? 0 : Math.multiplyExact(count, COMMAND_BYTES);
        int instanceBytes = Math.multiplyExact(count, INSTANCE_BYTES);
        int transitionBytes = Math.multiplyExact(count, TRANSITION_BYTES);
        // The spare tail holds a compact light-space command list when a package
        // requests shadow casters. It is never part of the main-camera commands.
        int shadowCommandBytes = Math.multiplyExact(count, COMMAND_BYTES);
        ensureFrameStream(Math.addExact(Math.addExact(commandBytes + instanceBytes, transitionBytes), shadowCommandBytes));
        ensureReadinessStream(maskTexels * 16);
        GpuBuffer stream = frameStream.currentBuffer();
        GpuBuffer readiness = readinessStream.currentBuffer();
        recordTemplateBreakdown(4, System.nanoTime() - tplStreamStart);
        List<Batch> batches = useGpuCulling ? gpuBatches : new ArrayList<>();
        if (!useGpuCulling) { gpuFramePayloads.clear(); shadowPlans.clear(); }
        if(useGpuCulling) {
            slowPrepare.mark(6);
            writeGpuFramePayload(stream,readiness,camera,sodiumReadiness.radius(),maskTexels,instanceBytes,transitionBytes);
            slowPrepare.mark(7);
        } else {
            try(GpuBufferSlice.MappedView mapped=stream.slice(0,commandBytes+instanceBytes+transitionBytes).map(false,true);
                GpuBufferSlice.MappedView maskMapped=readiness.slice(0,maskTexels*16L).map(false,true)) {
                long commandAddress=MemoryUtil.memAddress(mapped.data()),instanceAddress=commandAddress+commandBytes;
                MemoryUtil.memSet(instanceAddress+instanceBytes,0,transitionBytes);
                ByteBuffer masks=maskMapped.data().order(ByteOrder.nativeOrder());
                writeReadinessHeader(masks,camera,sodiumReadiness.radius());
                for(FrameNode node:frameNodes)writeNodeMask(masks,node);
                int instance=0;
                for(LayoutBatch group:layout) {
                    int first=instance;
                    for(LayoutPart geometry:group.parts()) {
                        FrameNode node=frameNodes.get(geometry.nodeIndex());
                        long command=commandAddress+(long)instance*COMMAND_BYTES;
                        MemoryUtil.memPutInt(command,node.cpuSelected()?geometry.vertexCount():0);
                        MemoryUtil.memPutInt(command+4,1);MemoryUtil.memPutInt(command+8,geometry.firstVertex());
                        MemoryUtil.memPutInt(command+12,instance);
                        writeInstance(instanceAddress+(long)instance*INSTANCE_BYTES,node,geometry);instance++;
                    }
                    batches.add(new Batch(group.key().vertices(),first,instance-first,group.key().layerMask()));
                }
            }
            framePayloadWrites++;
        }
        frameStreamUsed = true;
        if(useGpuCulling&&pendingHotTopology!=null&&(!pendingUploads||(pendingHotTopology.ready().isEmpty()&&pendingHotTopology.empty().isEmpty()))) {
            // The prebuilt tree has no geometry ownership; bind our stable part slots below.
            gpuVisibility.primeTopology(pendingHotTopology,gpuReadyKeys,emptySnapshot,snapshot.knownDiskKeys(),residentRevision);
            pendingHotTopology=null;
        }
        GpuBufferSlice transform = RenderSystem.getDynamicUniforms()
                .writeTransform(view);
        float zoomFactor = useGpuCulling ? (gpuDriven && lastGpuViewValid ? lastGpuViewZoom : computeZoomFactor(camera)) : 1.0f;
        boolean cullSubterranean = useGpuCulling && shouldCullSubterranean(snapshot.level(), camera, zoomFactor);
        if (useGpuCulling) gpuVisibility.setMotionActive(motionActive());
        event.getLevelRenderState().setRenderData(PREPARED, new PreparedFrame(snapshot.generation(), snapshot.revision(), stream,
                commandBytes, instanceBytes, transform, readiness, materialBuffer, visibleCount, coarseCount, coveredChunks,
                texturedQuads, detailQuads, cutoutQuads, translucentQuads, cornerAttributeTiles,
                useGpuCulling?batches:List.copyOf(batches), layout, useGpuCulling ? stableInstances : List.of(), frameNodes, view, new Matrix4f(camera.projectionMatrix), frameCut,
                camera.pos.x, camera.pos.y, camera.pos.z,
                useGpuCulling ? gpuVisibility.prepare(gpuCandidates, preparedNodes, emptySnapshot, snapshot.knownDiskKeys(), SceneSet.empty(), maskedUnderlayKeys, batches.size(), stableSlots.owners(),
                        snapshot.revision(), residentRevision, camera.pos.x, camera.pos.y, camera.pos.z,
                        !Minecraft.getInstance().gameRenderer.useImprovedTransparency(),staticSceneEpoch,
                        Minecraft.getInstance().gameRenderer.mainRenderTarget().width,
                        Minecraft.getInstance().gameRenderer.mainRenderTarget().height,
                        staticReuseEnabled&&secondPassOcclusionEnabled,renderDistanceBlocks,event.getOptionsRenderState().renderDistance,zoomFactor,cullSubterranean) : null));
        slowPrepare.end();
        if(profileHot)FarField.LOGGER.info("FARFIELD_HOT_FRAME scanUpload={} ms bulkFlush={} ms coverage={} ms frameTail={} ms residentQuads={} residentTiles={} transferCalls={} packedTiles={} layerRemapTiles={} layerRemapQuads={} materialDeferrals={} pendingModels={} projectionActive={} projectionQueue={} pending={}",
                (profileUploadEnd-profileStarted)/1e6,bulkFlushNanosLastFrame/1e6,
                (profileCoverageEnd-profileUploadEnd)/1e6,(System.nanoTime()-profileCoverageEnd)/1e6,
                residentQuads,residents.size(),uploadCallsTotal,packedUsedTiles,packedLayerRemapTiles,packedLayerRemapQuads,
                materialDeferrals,MaterialResolver.pendingCount(),TerrainWorkExecutor.projectionActive(),
                TerrainWorkExecutor.projectionQueued(),pendingUploads);
    }

    private void dispatchNativeSoftIfActive(PreparedFrame frame, GpuTextureView passDepth, GpuTextureView nativeDepthSnapshot, GpuBufferSlice projection) {
        if (frame == null || frame.gpuFrame() == null || !frame.gpuFrame().nativeComputeRaster
                || gpuVisibility == null || pagedGeometry == null || passDepth == null) {
            return;
        }
        var mc = Minecraft.getInstance();
        gpuVisibility.dispatchNativeSoftRaster(
                frame.gpuFrame(), frame.batches(), pagedGeometry,
                frame.stream(), frame.commandBytes(),
                frame.readiness(), frame.materials(),
                materials.bakedTexture(), mc.gameRenderer.levelLightmap(),
                passDepth, nativeDepthSnapshot, projection, frame.transform());
    }

    private void compositeSsao(RenderPassDescriptor descriptor, PreparedFrame frame) {
        if (ssao == null || !ssao.isActive() || descriptor.depthAttachment() == null) return;
        var nativeDepth = ssao.nativeDepthView();
        if (nativeDepth == null) return;
        var timing = frame.gpuFrame() == null ? null : frame.gpuFrame().timing();
        var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        try (RenderPass composite = RenderSystem.getDevice().createCommandEncoder()
                .createRenderPass(VulkanPassHooks.colorOnly(descriptor, "FarField SSAO composite"))) {
            if (timing != null) timing.beginGraphics(composite, VulkanGpuTimings.Stage.SSAO_COMPOSITE);
            try {
                boolean useTiles = ssao.useTileComposite()
                        && RenderSystem.getDevice().getDeviceInfo().features().drawIndirect();
                composite.setPipeline(RenderSystem.getCompiledPipeline(SSAO_COMPOSITE_PIPELINE));
                RenderSystem.bindDefaultUniforms(composite);
                composite.setUniform("DynamicTransforms", frame.transform());
                composite.setUniform("LodAo", ssao.data());
                composite.setUniform("SsaoActiveTiles", useTiles ? ssao.activeTilesData() : ssao.disabledActiveTilesData());
                composite.setUniform("SceneDepth", descriptor.depthAttachment().textureView(), nearest);
                composite.setUniform("NativeDepth", nativeDepth, nearest);
                TexelBufferViews.beginScope();
                try {
                    if (useTiles) composite.drawIndirect(ssao.tileIndirectBuffer().slice(0, 16), 1);
                    else composite.draw(3, 1, 0, 0);
                } finally {
                    TexelBufferViews.endScope();
                }
                ssao.recordComposite();
            } finally {
                if (timing != null) timing.endGraphics(composite, VulkanGpuTimings.Stage.SSAO_COMPOSITE);
            }
        }
    }

    static boolean shouldSkipRefinedPostSsao(boolean captured, boolean canReuseSsao) {
        return captured && canReuseSsao;
    }

    private void draw(RenderLevelStageEvent.AfterOpaqueBlocks event) {
        if (ShaderPackBridge.nativeWorldFrame()) {
            if (ssao != null) {
                ssao.disable();
                ssao.reclaimIdleResources(System.nanoTime(), VulkanVisibility.MODE_IDLE_RECLAIM_NANOS);
            }
            return;
        }
        PreparedFrame frame = event.getLevelRenderState().getRenderData(PREPARED);
        GpuBufferSlice projection = RenderSystem.getProjectionMatrixBuffer();
        boolean computeAo = ssaoEnabled && ssaoStrength > 0 && ssao != null;
        if (!computeAo && ssao != null) {
            ssao.disable();
            ssao.reclaimIdleResources(System.nanoTime(), VulkanVisibility.MODE_IDLE_RECLAIM_NANOS);
        }
        boolean postSsao = computeAo && !LEGACY_INLINE_SSAO;
        boolean legacyAo = computeAo && LEGACY_INLINE_SSAO;
        ssaoPath=!ssaoEnabled?"disabled":ssaoStrength==0?"zero-strength":ssao==null?"unavailable":"pending";
        if(frame!=null && projection!=null && staticReuseEnabled && secondPassOcclusionEnabled && frame.gpuFrame()!=null
                && gpuVisibility!=null) {
            var depth=VulkanPassHooks.depth(event.getRenderPass());
            if(depth!=null && gpuVisibility.canReuse(frame.gpuFrame(),depth) && (!computeAo||ssao.reuse(depth,postSsao))) {
                if(!postSsao && !frame.gpuFrame().nativeComputeRaster) {
                    if(legacyAo)ssaoPath="reused";
                    long start=System.nanoTime();
                    if (GPU_DIAGNOSTICS) {
                        if (frameGapStage == 2) recordRenderPhase(24, start - frameGapStampNs);
                        if (gpuVisibility != null && gpuVisibility.frames() > 0) activeFrameGapStage = 6;
                    }
                    try {
                        long t1 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                        if (frame.gpuFrame() != null) frame.gpuFrame().lateFoldedThisDraw = false;
                        drawFrame(event.getLevelRenderState(),event.getRenderPass(),SurfacePass.OPAQUE);
                        drawLateOpaque(event.getLevelRenderState(),event.getRenderPass(),frame);
                        if (GPU_DIAGNOSTICS) recordRenderPhase(7, System.nanoTime() - t1);
                    }
                    finally {
                        long now = System.nanoTime();
                        long elapsed = now - start;
                        drawNanosLastFrame += elapsed;
                        if (GPU_DIAGNOSTICS) {
                            recordRenderPhase(13, elapsed);
                            setFrameGapStage(3, now);
                        }
                    }
                    if(!frame.gpuFrame().finalStage)VulkanPassHooks.afterClose(event.getRenderPass(),descriptor->{
                        long refineStart=System.nanoTime();
                        // These very commands have already written this frame's color
                        // and depth. Refine only their selected cut for subsequent frames.
                        // Never change parent/child representation after drawing it.
                        long t2 = GPU_DIAGNOSTICS ? refineStart : 0L;
                        gpuVisibility.dispatchFinal(frame.gpuFrame(),descriptor.depthAttachment().textureView(),projection,frame.transform());
                        if (GPU_DIAGNOSTICS) recordRenderPhase(10, System.nanoTime() - t2);
                        long t3 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                        if(legacyAo)ssaoPath=ssao.dispatch(descriptor.depthAttachment().textureView(),projection,ssaoStrength/100.0f,frame.gpuFrame().timing(),false)?"refined":"dispatch-skipped";
                        if (GPU_DIAGNOSTICS && legacyAo) recordRenderPhase(11, System.nanoTime() - t3);
                        long now = System.nanoTime();
                        long elapsed = now - refineStart;
                        drawNanosLastFrame += elapsed;
                        if (GPU_DIAGNOSTICS) {
                            recordRenderPhase(13, elapsed);
                            setFrameGapStage(3, now);
                        }
                    });
                    return;
                }
                if(VulkanPassHooks.afterClose(event.getRenderPass(),descriptor->{
                    if(closed||frame.generation()!=generation.get()||frame.revision()!=input.revision())return;
                    long start=System.nanoTime();
                    if (GPU_DIAGNOSTICS) {
                        if (frameGapStage == 2) recordRenderPhase(24, start - frameGapStampNs);
                        if (gpuVisibility != null && gpuVisibility.frames() > 0) activeFrameGapStage = 6;
                    }
                    try {
                        var passDepth=descriptor.depthAttachment().textureView();
                        var timing=frame.gpuFrame().timing();
                        long t0 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                        boolean captured=postSsao && ssao.captureNativeDepth(passDepth,timing);
                        if (GPU_DIAGNOSTICS && postSsao) recordRenderPhase(5, System.nanoTime() - t0);
                        dispatchNativeSoftIfActive(frame, passDepth, captured ? ssao.nativeDepthView() : null, projection);
                        long t1 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                        try(RenderPass color=RenderSystem.getDevice().createCommandEncoder()
                                .createRenderPass(VulkanPassHooks.continuation(descriptor))) {
                            if (frame.gpuFrame() != null) frame.gpuFrame().lateFoldedThisDraw = false;
                            drawFrame(event.getLevelRenderState(),color,SurfacePass.OPAQUE);
                            drawLateOpaque(event.getLevelRenderState(),color,frame);
                        } finally {
                            gpuVisibility.waitPendingNativeSoftAsync();
                        }
                        if (GPU_DIAGNOSTICS) recordRenderPhase(7, System.nanoTime() - t1);
                        if(!frame.gpuFrame().finalStage) {
                            long t2 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                            gpuVisibility.dispatchFinal(frame.gpuFrame(),passDepth,projection,frame.transform());
                            if (GPU_DIAGNOSTICS) recordRenderPhase(10, System.nanoTime() - t2);
                            if (postSsao) {
                                if (shouldSkipRefinedPostSsao(captured, ssao.reuse(passDepth, true))) {
                                    ssaoPath="refined-reused-composite";
                                    long t4 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                                    compositeSsao(descriptor,frame);
                                    if (GPU_DIAGNOSTICS) recordRenderPhase(12, System.nanoTime() - t4);
                                } else {
                                    long t3 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                                    boolean ssaoOk = captured&&ssao.dispatch(passDepth,projection,ssaoStrength/100.0f,timing,true);
                                    if (GPU_DIAGNOSTICS && captured) recordRenderPhase(11, System.nanoTime() - t3);
                                    if(ssaoOk) {
                                        ssaoPath="refined-composite";
                                        long t4 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                                        compositeSsao(descriptor,frame);
                                        if (GPU_DIAGNOSTICS) recordRenderPhase(12, System.nanoTime() - t4);
                                    } else {
                                        ssaoPath="dispatch-skipped";
                                    }
                                }
                            }
                        } else if(postSsao && captured&&ssao.reuse(passDepth,true)) {
                            ssaoPath="reused-composite";
                            long t4 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                            compositeSsao(descriptor,frame);
                            if (GPU_DIAGNOSTICS) recordRenderPhase(12, System.nanoTime() - t4);
                        } else if (postSsao) {
                            ssaoPath="dispatch-skipped";
                        }
                    } finally {
                        long now = System.nanoTime();
                        long elapsed = now - start;
                        drawNanosLastFrame+=elapsed;
                        if (GPU_DIAGNOSTICS) {
                            recordRenderPhase(13, elapsed);
                            setFrameGapStage(3, now);
                        }
                    }
                })) {
                    ssaoPath="scheduled";
                    return;
                }
            }
        }
        if (frame != null && projection != null && (computeAo || frame.gpuFrame() != null && gpuVisibility != null)
                && VulkanPassHooks.afterClose(event.getRenderPass(), descriptor -> {
                    if (closed || frame.generation() != generation.get() || frame.revision() != input.revision()) return;
                    long start = System.nanoTime();
                    if (GPU_DIAGNOSTICS) {
                        if (frameGapStage == 2) recordRenderPhase(24, start - frameGapStampNs);
                        if (gpuVisibility != null && gpuVisibility.frames() > 0) activeFrameGapStage = 6;
                    }
                    try {
                        var passDepth = descriptor.depthAttachment().textureView();
                        var timing = frame.gpuFrame() == null ? null : frame.gpuFrame().timing();
                        long t0 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                        boolean captured = postSsao && ssao.captureNativeDepth(passDepth, timing);
                        if (GPU_DIAGNOSTICS && postSsao) recordRenderPhase(5, System.nanoTime() - t0);
                        // A frame that misses the reuse cache (moving camera, changed scene) skips the depth
                        // prepass and second cull, which cost more than the ~15% of parts that cull removes, and
                        // draws its first-stage cut. Post-OPAQUE SSAO keeps singleStage + temporal active; legacy
                        // inline SSAO retains PRE_DEPTH because AO computed from the previous frame flickered.
                        boolean singleStage = !MOTION_PREPASS && !legacyAo;
                        if (frame.gpuFrame() != null) {
                            frame.gpuFrame().singleStage = singleStage;
                            boolean skipTemporalForMotion = MOTION_SKIP_TEMPORAL && motionActive();
                            frame.gpuFrame().temporal = !skipTemporalForMotion && !legacyAo
                                    && (singleStage || frame.gpuFrame().progressiveRefresh)
                                    && gpuVisibility != null && gpuVisibility.temporalSupported() && temporalOcclusion();
                        }
                        long t1 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                        boolean dispatched = frame.gpuFrame() != null && gpuVisibility != null
                                && gpuVisibility.dispatch(frame.gpuFrame(), passDepth, projection, frame.transform());
                        if (GPU_DIAGNOSTICS && frame.gpuFrame() != null && gpuVisibility != null) {
                            recordRenderPhase(6, System.nanoTime() - t1);
                        }
                        if(dispatched&&(singleStage||frame.gpuFrame().progressiveRefresh
                                &&(!legacyAo||ssao.reuse(passDepth,false)))) {
                            dispatchNativeSoftIfActive(frame, passDepth, captured ? ssao.nativeDepthView() : null, projection);
                            // The unchanged scene can first render its conservative
                            // native-depth cut. Its next reuse refines that same cut
                            // against the depth it actually wrote, without a second draw.
                            long t2 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                            try(RenderPass color=RenderSystem.getDevice().createCommandEncoder()
                                    .createRenderPass(VulkanPassHooks.continuation(descriptor))) {
                                drawFrame(event.getLevelRenderState(),color,SurfacePass.OPAQUE);
                            } finally {
                                if (gpuVisibility != null) gpuVisibility.waitPendingNativeSoftAsync();
                            }
                            if (GPU_DIAGNOSTICS) recordRenderPhase(7, System.nanoTime() - t2);
                            // Temporal split: the first draws covered only last-visible nodes. Cull the rest of this
                            // cut against the depth they and native terrain wrote, then draw what became visible.
                            if(frame.gpuFrame().temporal) {
                                long t3 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                                boolean lateDispatched = gpuVisibility.dispatchLate(frame.gpuFrame(),passDepth,projection,frame.transform());
                                if (GPU_DIAGNOSTICS) recordRenderPhase(8, System.nanoTime() - t3);
                                if (lateDispatched) {
                                    long t4 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                                    try(RenderPass late=RenderSystem.getDevice().createCommandEncoder()
                                            .createRenderPass(VulkanPassHooks.continuation(descriptor))) {
                                        drawLateOpaque(event.getLevelRenderState(),late,frame);
                                    }
                                    if (GPU_DIAGNOSTICS) recordRenderPhase(9, System.nanoTime() - t4);
                                }
                            }
                            if(postSsao) {
                                long t5 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                                boolean ssaoOk = captured&&ssao.dispatch(passDepth,projection,ssaoStrength/100.0f,timing,true);
                                if (GPU_DIAGNOSTICS && captured) recordRenderPhase(11, System.nanoTime() - t5);
                                if(ssaoOk) {
                                    ssaoPath="post-composite";
                                    long t6 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                                    compositeSsao(descriptor,frame);
                                    if (GPU_DIAGNOSTICS) recordRenderPhase(12, System.nanoTime() - t6);
                                } else {
                                    ssaoPath="dispatch-skipped";
                                }
                            } else if(legacyAo) {
                                long t5 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                                ssaoPath=ssao.dispatch(passDepth,projection,ssaoStrength/100.0f,timing,false)?"computed":"dispatch-skipped";
                                if (GPU_DIAGNOSTICS) recordRenderPhase(11, System.nanoTime() - t5);
                            }
                            return;
                        }
                        if (legacyAo || dispatched && secondPassOcclusionEnabled) {
                            // The exact GPU-selected cut writes current-frame opaque/cutout depth.
                            // Final compute may only cull that same cut, never switch parent/child geometry.
                            long t2 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                            try (RenderPass depthPass = RenderSystem.getDevice().createCommandEncoder()
                                    .createRenderPass(VulkanPassHooks.continuation(descriptor))) {
                                drawFrame(event.getLevelRenderState(), depthPass, SurfacePass.PRE_DEPTH);
                            }
                            if (GPU_DIAGNOSTICS) recordRenderPhase(7, System.nanoTime() - t2);
                            if (dispatched && secondPassOcclusionEnabled) {
                                long t3 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                                gpuVisibility.dispatchFinal(frame.gpuFrame(), passDepth, projection, frame.transform());
                                if (GPU_DIAGNOSTICS) recordRenderPhase(10, System.nanoTime() - t3);
                            }
                            if (legacyAo) {
                                long t4 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                                ssaoPath=ssao.dispatch(passDepth, projection, ssaoStrength / 100.0f,
                                        timing, false)?"computed":"dispatch-skipped";
                                if (GPU_DIAGNOSTICS) recordRenderPhase(11, System.nanoTime() - t4);
                            }
                        }
                        dispatchNativeSoftIfActive(frame, passDepth, captured ? ssao.nativeDepthView() : null, projection);
                        long t5 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                        try (RenderPass resumed = RenderSystem.getDevice().createCommandEncoder()
                                .createRenderPass(VulkanPassHooks.continuation(descriptor))) {
                            drawFrame(event.getLevelRenderState(), resumed, SurfacePass.OPAQUE);
                        } finally {
                            if (gpuVisibility != null) gpuVisibility.waitPendingNativeSoftAsync();
                        }
                        if (GPU_DIAGNOSTICS) recordRenderPhase(7, System.nanoTime() - t5);
                        if (postSsao) {
                            long t6 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                            boolean ssaoOk = captured && ssao.dispatch(passDepth, projection, ssaoStrength / 100.0f, timing, true);
                            if (GPU_DIAGNOSTICS && captured) recordRenderPhase(11, System.nanoTime() - t6);
                            if (ssaoOk) {
                                ssaoPath = "post-composite";
                                long t7 = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                                compositeSsao(descriptor, frame);
                                if (GPU_DIAGNOSTICS) recordRenderPhase(12, System.nanoTime() - t7);
                            } else {
                                ssaoPath = "dispatch-skipped";
                            }
                        }
                    } finally {
                        long now = System.nanoTime();
                        long elapsed = now - start;
                        drawNanosLastFrame += elapsed;
                        if (GPU_DIAGNOSTICS) {
                            recordRenderPhase(13, elapsed);
                            setFrameGapStage(3, now);
                        }
                    }
                })) {
            if(computeAo)ssaoPath="scheduled";
            return;
        }
        if(computeAo) {
            ssao.disable();
            ssao.reclaimIdleResources(System.nanoTime(), VulkanVisibility.MODE_IDLE_RECLAIM_NANOS);
            ssaoPath=frame==null?"missing-frame":projection==null?"missing-projection":"missing-pass-hook";
            if(frame!=null&&projection!=null&&!ssaoHookWarning) {
                ssaoHookWarning=true;
                FarField.LOGGER.warn("FARFIELD_SSAO ordinary path cannot schedule compute: missing depth/pass-close hook");
            }
        }
        long start = System.nanoTime();
        if (GPU_DIAGNOSTICS) {
            if (frameGapStage == 2) recordRenderPhase(24, start - frameGapStampNs);
            if (gpuVisibility != null && gpuVisibility.frames() > 0) activeFrameGapStage = 6;
        }
        try {
            drawFrame(event.getLevelRenderState(), event.getRenderPass(), SurfacePass.OPAQUE);
        } finally {
            long now = System.nanoTime();
            long elapsed = now - start;
            drawNanosLastFrame += elapsed;
            if (GPU_DIAGNOSTICS) {
                recordRenderPhase(7, elapsed);
                recordRenderPhase(13, elapsed);
                setFrameGapStage(3, now);
            }
        }
    }

    /** Called after the native shader pack's opaque terrain pass has closed. The target is borrowed for this frame only. */
    // Live diagnostic switches for measuring FarField's share of a shader-pack frame (read every frame).
    private static boolean packDistantDisabled() { return "false".equals(System.getProperty("farfield.packDistant")); }
    /** farfield.packSkip (diagnostic, read live): comma list of dispatch, opaque, translucent, shadow pack-path steps to skip. */
    private static boolean packSkips(String step) {
        String skip = System.getProperty("farfield.packSkip");
        return skip != null && ("," + skip + ",").contains("," + step + ",");
    }
    /** Pack-path render-thread CPU since start, waits included: dispatch, opaque draw, opaque, translucent, shadow prepare/draw. */
    private final long[] packPathNanos = new long[6];
    private long shadowCasterBuilds,shadowCasterNodes,shadowCasterOverlapNodes,shadowCasterCutNodes;
    private static final String[] PACK_PATH_STEPS = {"dispatch", "opaqueDraw", "opaque", "translucent", "shadowPrepare", "shadowDraw"};
    private int activePackColorVkFormat, activePackDepthVkFormat;
    private static int targetColorVkFormat(RenderTarget target) {
        var color = target == null ? null : target.getColorTextureView();
        return color == null ? 0 : VulkanConst.toVk(color.texture().getFormat());
    }
    private static int targetDepthVkFormat(RenderTarget target) {
        var depth = target == null ? null : target.getDepthTextureView();
        return depth == null ? VK10.VK_FORMAT_D32_SFLOAT : VulkanConst.toVk(depth.texture().getFormat());
    }
    private record PreparedPackOpaque(PreparedFrame frame, ShaderPackBridge.Program shading, GpuBufferSlice distantFrameSlice, int colorVkFormat, int depthVkFormat) {}
    private record PreparedPackTranslucent(PreparedFrame frame, TranslucencyPlan plan, boolean compacted, GpuBufferSlice distantFrameSlice) {}
    private record PreparedPackShadow(PreparedFrame frame, AABB bounds, boolean indirectShadow, boolean gpuShadow,
                                      boolean[] casterNodes, List<Batch> shadowBatches, int shadowCommandOffset,
                                      GpuBufferSlice distantFrameSlice) {}

    Object tryPrepareShaderPackReusedOpaque(LevelRenderState state, RenderTarget target, ShaderPackBridge.Program program) {
        if (packDistantDisabled() || packSkips("opaque") || packSkips("dispatch")
                || Boolean.getBoolean("farfield.packPrepass")
                || !staticReuseEnabled || !secondPassOcclusionEnabled) return null;
        PreparedFrame frame = state.getRenderData(PREPARED);
        if (closed || frame == null || program == null || target.getColorTextureView() == null
                || target.getDepthTextureView() == null || frame.generation() != generation.get()
                || frame.revision() != input.revision()
                || frame.gpuFrame() == null || gpuVisibility == null) return null;
        if (!gpuVisibility.canReuse(frame.gpuFrame(), target.getDepthTextureView())) return null;
        long start = System.nanoTime();
        GpuBufferSlice dfSlice = uploadDistantFrameSlice(false, 0, 0, 0);
        activeCameraDistantFrameSlice = dfSlice;
        long elapsed = System.nanoTime() - start;
        packPathNanos[2] += elapsed;
        drawNanosLastFrame += elapsed;
        shaderPackOpaqueNanosLastFrame += elapsed;
        return new PreparedPackOpaque(frame, program, dfSlice, targetColorVkFormat(target), targetDepthVkFormat(target));
    }

    Object prepareShaderPackOpaque(LevelRenderState state, RenderTarget target, ShaderPackBridge.Program program) {
        if (packDistantDisabled() || packSkips("opaque")) return null;
        PreparedFrame frame = state.getRenderData(PREPARED);
        if (closed || frame == null || program == null || target.getColorTextureView() == null
                || target.getDepthTextureView() == null || frame.generation() != generation.get()
                || frame.revision() != input.revision()) return null;
        GpuBufferSlice dfSlice = uploadDistantFrameSlice(false, 0, 0, 0);
        activeCameraDistantFrameSlice = dfSlice;
        long start = System.nanoTime();
        var projection = RenderSystem.getProjectionMatrixBuffer();
        var depth = target.getDepthTextureView();
        boolean packPrepass = Boolean.getBoolean("farfield.packPrepass");
        if (frame.gpuFrame() != null && !packPrepass) {
            frame.gpuFrame().singleStage = true;
            frame.gpuFrame().temporal = gpuVisibility != null && gpuVisibility.temporalSupported() && temporalOcclusion();
        }
        // The package owns scene AO. Its full-scene pass will read the depth written here.
        long dispatchStart = System.nanoTime();
        boolean dispatched = projection != null && frame.gpuFrame() != null && gpuVisibility != null && !packSkips("dispatch")
                && gpuVisibility.dispatch(frame.gpuFrame(), depth, projection, frame.transform());
        packPathNanos[0] += System.nanoTime() - dispatchStart;
        // The depth pass reuses the pack's vertex program, so its jitter and any displacement match the shading pass.
        ShaderPackBridge.Program depthProgram = program.depthOnly();
        ShaderPackBridge.Program shading = program;
        if (!dispatched) shaderPackUndispatched++;
        // The final stage only prunes the first-stage cut. Pack programs discard, so neither the prepass nor an
        // EQUAL pass gets early depth tests; at 1080p each extra pass rasterized 3-4M hidden fragments (+0.14 ms)
        // while the final stage pruned nothing. farfield.packPrepass=true (read per frame) restores it.
        if (dispatched && secondPassOcclusionEnabled && depthProgram != null && packPrepass) {
            shaderPackDepthPasses++;
            try (RenderPass preDepth = shaderPackPass(target)) {
                drawFrame(state, preDepth, SurfacePass.PRE_DEPTH_HDR, depthProgram);
            }
            gpuVisibility.dispatchFinal(frame.gpuFrame(), depth, projection, frame.transform());
            ShaderPackBridge.Program equal = program.equalShading();
            if (equal != null) {
                // EQUAL shading needs depth from exactly the commands it draws, and the prepass ran before the final
                // cut; write depth for the final set again (unchanged pixels just fail the depth test).
                try (RenderPass additions = shaderPackPass(target)) {
                    drawFrame(state, additions, SurfacePass.PRE_DEPTH_HDR, depthProgram);
                }
                shading = equal;
                shaderPackEqualPasses++;
            }
        }
        long elapsed = System.nanoTime() - start;
        packPathNanos[2] += elapsed;
        drawNanosLastFrame += elapsed;
        shaderPackOpaqueNanosLastFrame += elapsed;
        return new PreparedPackOpaque(frame, shading, dfSlice, targetColorVkFormat(target), targetDepthVkFormat(target));
    }

    boolean drawShaderPackOpaqueInto(LevelRenderState state, RenderPass opaquePass, Object preparedObj) {
        if (closed || opaquePass == null || !(preparedObj instanceof PreparedPackOpaque prepared)) return false;
        activeCameraDistantFrameSlice = prepared.distantFrameSlice();
        activePackColorVkFormat = prepared.colorVkFormat();
        activePackDepthVkFormat = prepared.depthVkFormat();
        int before = drawCalls;
        shaderPackOpaquePasses++;
        long opaqueDrawStart = System.nanoTime();
        try {
            var gpu = prepared.frame().gpuFrame();
            if (gpu != null) gpu.lateFoldedThisDraw = false;
            drawFrame(state, opaquePass, SurfacePass.OPAQUE_HDR, prepared.shading());
            if (gpu != null && gpu.lateDrawn && !gpu.lateFoldedThisDraw) {
                gpu.drawLate = true;
                try {
                    drawFrame(state, opaquePass, SurfacePass.OPAQUE_HDR, prepared.shading());
                } finally {
                    gpu.drawLate = false;
                }
            }
        } finally {
            activePackColorVkFormat = 0;
            activePackDepthVkFormat = 0;
            long elapsed = System.nanoTime() - opaqueDrawStart;
            packPathNanos[1] += elapsed;
            packPathNanos[2] += elapsed;
            drawNanosLastFrame += elapsed;
            shaderPackOpaqueNanosLastFrame += elapsed;
        }
        return drawCalls > before;
    }

    boolean needsShaderPackOpaqueFinish(Object preparedObj) {
        if (closed || !(preparedObj instanceof PreparedPackOpaque prepared)) return false;
        var gpu = prepared.frame().gpuFrame();
        if (gpu == null || gpuVisibility == null || !gpu.dispatched || gpu.finalStage) return false;
        return (!gpu.cached && gpu.temporal && !gpu.lateDrawn) || secondPassOcclusionEnabled;
    }

    boolean finishShaderPackOpaque(LevelRenderState state, RenderTarget target, Object preparedObj,
                                   java.util.function.Consumer<java.util.function.Consumer<RenderPass>> latePassHost) {
        if (closed || target == null || !(preparedObj instanceof PreparedPackOpaque prepared)) return false;
        var frame = prepared.frame();
        var gpu = frame.gpuFrame();
        if (gpu == null || gpuVisibility == null || !gpu.dispatched || gpu.finalStage) return false;
        var projection = RenderSystem.getProjectionMatrixBuffer();
        var depth = target.getDepthTextureView();
        if (projection == null || depth == null) return false;
        activeCameraDistantFrameSlice = prepared.distantFrameSlice();
        activePackColorVkFormat = prepared.colorVkFormat();
        activePackDepthVkFormat = prepared.depthVkFormat();
        long start = System.nanoTime();
        boolean drewLate = false;
        try {
            if (!gpu.cached && gpu.temporal && !gpu.lateDrawn) {
                long dispatchStart = System.nanoTime();
                boolean lateDispatched = gpuVisibility.dispatchLate(gpu, depth, projection, frame.transform());
                packPathNanos[0] += System.nanoTime() - dispatchStart;
                if (lateDispatched && latePassHost != null) {
                    int before = drawCalls;
                    shaderPackOpaquePasses++;
                    long drawStart = System.nanoTime();
                    latePassHost.accept(latePass -> {
                        if (latePass == null) return;
                        gpu.drawLate = true;
                        try {
                            drawFrame(state, latePass, SurfacePass.OPAQUE_HDR, prepared.shading());
                        } finally {
                            gpu.drawLate = false;
                        }
                    });
                    long drawElapsed = System.nanoTime() - drawStart;
                    packPathNanos[1] += drawElapsed;
                    drewLate = drawCalls > before;
                }
            } else if (secondPassOcclusionEnabled) {
                long dispatchStart = System.nanoTime();
                gpuVisibility.dispatchFinal(gpu, depth, projection, frame.transform());
                packPathNanos[0] += System.nanoTime() - dispatchStart;
            }
        } finally {
            activePackColorVkFormat = 0;
            activePackDepthVkFormat = 0;
            long elapsed = System.nanoTime() - start;
            packPathNanos[2] += elapsed;
            drawNanosLastFrame += elapsed;
            shaderPackOpaqueNanosLastFrame += elapsed;
        }
        return drewLate;
    }

    boolean drawShaderPackOpaque(LevelRenderState state, RenderTarget target, ShaderPackBridge.Program program) {
        Object prepared = prepareShaderPackOpaque(state, target, program);
        if (prepared == null) return false;
        boolean drawn;
        try (RenderPass opaque = shaderPackPass(target)) {
            drawn = drawShaderPackOpaqueInto(state, opaque, prepared);
        }
        if (needsShaderPackOpaqueFinish(prepared)) {
            drawn |= finishShaderPackOpaque(state, target, prepared, lateDrawer -> {
                try (RenderPass late = shaderPackPass(target)) {
                    lateDrawer.accept(late);
                }
            });
        }
        return drawn;
    }

    Object prepareShaderPackTranslucent(LevelRenderState state, RenderTarget target) {
        return prepareShaderPackTranslucent(state, target, false);
    }

    Object prepareShaderPackTranslucent(LevelRenderState state, RenderTarget target, boolean indexed) {
        if (packDistantDisabled() || packSkips("translucent")) return null;
        PreparedFrame frame = state.getRenderData(PREPARED);
        if (closed || frame == null || frame.translucentQuads() == 0
                || target.getColorTextureView() == null || target.getDepthTextureView() == null
                || frame.generation() != generation.get() || frame.revision() != input.revision()) return null;
        GpuBufferSlice dfSlice = uploadDistantFrameSlice(false, 0, 0, 0);
        activeCameraDistantFrameSlice = dfSlice;
        long start = System.nanoTime();
        TranslucencyPlan plan = null;
        boolean compacted = false;
        if (frame.gpuFrame() != null && frame.gpuFrame().dispatched && gpuVisibility != null
                && RenderSystem.getDevice().getDeviceInfo().features().multiDrawIndirect()) {
            plan = sortedOnGpu(frame);
            if (plan != null) compacted = true;
            else {
                plan = orderedTranslucency(frame);
                boolean useIndexed = indexed && frame.gpuFrame().indexedCommands != null
                        && !"false".equals(System.getProperty("farfield.packIndexed"))
                        && !Boolean.getBoolean("farfield.disableClassicIndexed");
                compacted = gpuVisibility.gatherOrdered(frame.gpuFrame(), plan.instances(),
                        orderedTranslucencyOptimizations, useIndexed, drawRanges(plan.batches()));
            }
        }
        long elapsed = System.nanoTime() - start;
        drawNanosLastFrame += elapsed;
        shaderPackTranslucentNanosLastFrame += elapsed;
        packPathNanos[3] += elapsed;
        return new PreparedPackTranslucent(frame, plan, compacted, dfSlice);
    }

    boolean drawShaderPackTranslucentInto(LevelRenderState state, RenderPass translucentPass, Object preparedObj,
                                          ShaderPackBridge.Program program) {
        if (closed || translucentPass == null || program == null
                || !(preparedObj instanceof PreparedPackTranslucent prepared)) return false;
        activeCameraDistantFrameSlice = prepared.distantFrameSlice();
        int before = drawCalls;
        long start = System.nanoTime();
        try {
            drawFrame(state, translucentPass, SurfacePass.TRANSLUCENT_HDR, program, prepared.plan(), prepared.compacted());
        } finally {
            long elapsed = System.nanoTime() - start;
            drawNanosLastFrame += elapsed;
            shaderPackTranslucentNanosLastFrame += elapsed;
            packPathNanos[3] += elapsed;
        }
        translucentDrawCalls += drawCalls - before;
        return drawCalls > before;
    }

    /** Ordered translucent geometry uses the package's own target and shading program. */
    boolean drawShaderPackTranslucent(LevelRenderState state, RenderTarget target, ShaderPackBridge.Program program) {
        if (program == null) return false;
        Object preparedObj = prepareShaderPackTranslucent(state, target, program.indexed() != null);
        if (!(preparedObj instanceof PreparedPackTranslucent prepared)) return false;
        boolean drawn;
        try (RenderPass translucent = shaderPackPass(target)) {
            drawn = drawShaderPackTranslucentInto(state, translucent, prepared, program);
        }
        if (gpuVisibility != null) gpuVisibility.beginPostTiming(prepared.frame().gpuFrame());
        return drawn;
    }

    Object prepareShaderPackShadow(LevelRenderState state, RenderTarget target, AABB bounds,
                                   double originX, double originY, double originZ) {
        if (packDistantDisabled() || packSkips("shadow") || "false".equals(System.getProperty("farfield.packShadowCasters"))) return null;
        PreparedFrame shadowFrame = state.getRenderData(PREPARED);
        // Every distant surface inside the native radius yields to ready native sections, so a light volume within it
        // receives no distant casters: skip the pass (two chunks of margin for the per-chunk test).
        if (shadowFrame != null && bounds != null && !Boolean.getBoolean("farfield.packShadowInsideNative")) {
            double inner = nativeCoverageRadius - 32, dx = Math.max(Math.abs(bounds.minX - shadowFrame.cameraX()), Math.abs(bounds.maxX - shadowFrame.cameraX())),
                    dz = Math.max(Math.abs(bounds.minZ - shadowFrame.cameraZ()), Math.abs(bounds.maxZ - shadowFrame.cameraZ()));
            if (inner > 0 && dx * dx + dz * dz < inner * inner) { shaderPackShadowSkips++; return null; }
        }
        PreparedFrame frame = state.getRenderData(PREPARED);
        if (closed || frame == null || bounds == null
                || frame.generation() != generation.get() || frame.revision() != input.revision()
                || frame.layout().isEmpty() || target.getDepthTextureView() == null)
            return null;
        long shadowPrepareStart = System.nanoTime();
        // Casters wholly inside the native radius only draw surfaces that yield to native sections.
        float shadowExclusion = Boolean.getBoolean("farfield.packShadowInsideNative") ? 0f : Math.max(0f, nativeCoverageRadius - 32f);
        var features = RenderSystem.getDevice().getDeviceInfo().features();
        boolean indirectShadow = features.drawIndirect() && features.nonZeroFirstInstance()
                && features.multiDrawIndirect();
        int shadowCommandOffset = frame.commandBytes() + frame.instanceBytes()
                + frame.instanceBytes() / INSTANCE_BYTES * TRANSITION_BYTES;
        boolean gpuShadow=GPU_SHADOW&&indirectShadow&&frame.gpuFrame()!=null&&gpuVisibility!=null
                &&gpuVisibility.supportsSubmissions()&&frame.gpuFrame().count<=VulkanSubmission.MAXIMUM_PARTS
                &&gpuVisibility.shadowCommands(frame.gpuFrame(),shadowCasters(frame),bounds,shadowExclusion);
        ShadowPlan shadowPlan = indirectShadow ? shadowPlans.get(frame.stream()) : null;
        if(!gpuShadow) {
        if (shadowPlan == null || !shadowPlan.matches(frame, bounds, shadowCommandOffset)) {
            // Shadow coverage follows the same resolved LOD cut as the visible terrain.
            // A GPU candidate may contain both an ancestor and a resident child; drawing
            // every resident would project both into the light map. Select nodes before
            // opening a pass so a shadow range with no distant terrain has no GPU cost.
            boolean[] casterNodes = new boolean[frame.frameNodes().size()];
            boolean anyCaster = false;
            for (int index = 0; index < casterNodes.length; index++) {
                FrameNode node = frame.frameNodes().get(index);
                if(node==null)continue;
                AABB local = node.resident().bounds();
                if (local.maxX + node.x() <= bounds.minX || local.minX + node.x() >= bounds.maxX
                        || local.maxY + node.y() <= bounds.minY || local.minY + node.y() >= bounds.maxY
                        || local.maxZ + node.z() <= bounds.minZ || local.minZ + node.z() >= bounds.maxZ)
                    continue;
                if (!frame.activeCut().contains(node.resident().tile().key())) continue;
                if (shadowExclusion > 0) {
                    double farX = Math.max(Math.abs(local.minX + node.x() - frame.cameraX()), Math.abs(local.maxX + node.x() - frame.cameraX()));
                    double farZ = Math.max(Math.abs(local.minZ + node.z() - frame.cameraZ()), Math.abs(local.maxZ + node.z() - frame.cameraZ()));
                    if (farX * farX + farZ * farZ < (double) shadowExclusion * shadowExclusion) continue;
                }
                for (MeshPart part : node.resident().parts()) if ((part.layerMask() & 1) != 0) {
                    casterNodes[index] = true;
                    anyCaster = true;
                    break;
                }
            }
            List<Batch> shadowBatches = List.of();
            if (indirectShadow && anyCaster) {
                var compacted = new ArrayList<Batch>();
                try (GpuBufferSlice.MappedView mapped = frame.stream().slice(shadowCommandOffset,
                        (long) frame.instanceBytes() / INSTANCE_BYTES * COMMAND_BYTES).map(false, true)) {
                    ByteBuffer commands = mapped.data().order(ByteOrder.nativeOrder());
                    int written = 0;
                    for (int batchIndex = 0; batchIndex < frame.batches().size(); batchIndex++) {
                        Batch batch = frame.batches().get(batchIndex);
                        if ((batch.layerMask() & 1) == 0) continue;
                        int first = written;
                        var parts = frame.layout().get(batchIndex).parts();
                        if (!parts.isEmpty()) {
                            for (int index = 0; index < parts.size(); index++) {
                                LayoutPart geometry = parts.get(index);
                                if (geometry==null || !casterNodes[geometry.nodeIndex()]) continue;
                                int offset = written++ * COMMAND_BYTES;
                                commands.putInt(offset, geometry.vertexCount());
                                commands.putInt(offset + 4, 1);
                                commands.putInt(offset + 8, geometry.firstVertex());
                                commands.putInt(offset + 12, batch.first() + index);
                            }
                        } else if (!frame.instances().isEmpty()) {
                            var instances = frame.instances();
                            int limit = Math.min(batch.count(), Math.max(0, instances.size() - batch.first()));
                            for (int index = 0; index < limit; index++) {
                                LayoutPart geometry = instances == stableInstances ? getLiveInstance(batch.first() + index) : instances.get(batch.first() + index);
                                if (geometry==null || !casterNodes[geometry.nodeIndex()]) continue;
                                int offset = written++ * COMMAND_BYTES;
                                commands.putInt(offset, geometry.vertexCount());
                                commands.putInt(offset + 4, 1);
                                commands.putInt(offset + 8, geometry.firstVertex());
                                commands.putInt(offset + 12, batch.first() + index);
                            }
                        }
                        if (written != first) compacted.add(new Batch(batch.vertices(), first, written - first, 1));
                    }
                }
                shadowBatches = List.copyOf(compacted);
            }
            shadowPlan = new ShadowPlan(frame.layout(), frame.instances(), frame.frameNodes(), frame.activeCut(), bounds,
                    shadowCommandOffset, casterNodes, anyCaster, shadowBatches);
            if (indirectShadow) shadowPlans.put(frame.stream(), shadowPlan);
        }
        if (!shadowPlan.anyCaster()) return null;
        }
        boolean[] casterNodes = gpuShadow?null:shadowPlan.casterNodes();
        List<Batch> shadowBatches = gpuShadow?frame.batches():shadowPlan.batches();
        // Light-view programs expect positions relative to the integer light origin, like the loader's own casters.
        GpuBufferSlice dfSlice = uploadDistantFrameSlice(true, (float) (frame.cameraX() - originX), (float) (frame.cameraY() - originY), (float) (frame.cameraZ() - originZ));
        long prepareElapsed = System.nanoTime() - shadowPrepareStart;
        shaderPackShadowPrepareNanosLastFrame += prepareElapsed;
        packPathNanos[4] += prepareElapsed;
        return new PreparedPackShadow(frame, bounds, indirectShadow, gpuShadow, casterNodes, shadowBatches, shadowCommandOffset, dfSlice);
    }

    boolean drawShaderPackShadowInto(LevelRenderState state, RenderPass pass, Object preparedObj,
                                     ShaderPackBridge.Program program) {
        if (closed || pass == null || program == null || !(preparedObj instanceof PreparedPackShadow prepared)) return false;
        PreparedFrame frame = prepared.frame();
        AABB bounds = prepared.bounds();
        boolean indirectShadow = prepared.indirectShadow();
        boolean gpuShadow = prepared.gpuShadow();
        boolean[] casterNodes = prepared.casterNodes();
        List<Batch> shadowBatches = prepared.shadowBatches();
        int shadowCommandOffset = prepared.shadowCommandOffset();
        int submitted = 0;
        long start = System.nanoTime();
        VulkanGpuTimings.Ticket shadowTiming = frame.gpuFrame() == null || frame.gpuFrame().shadowTimed ? null : frame.gpuFrame().timing();
        if (shadowTiming != null) shadowTiming.beginGraphics(pass, VulkanGpuTimings.Stage.SHADOW_DRAW);
        pass.pushDebugGroup(() -> "FarField distant shadow casters");
        try {
            pass.setPipeline(program.pipeline());
            if (pagedGeometry != null) pagedGeometry.resetBindings();
            RenderSystem.bindDefaultUniforms(pass);
            pass.setUniform("DynamicTransforms", frame.transform());
            pass.setUniform("SectionReadiness", frame.readiness());
            if (UNIFORM_CAMERA) pass.setUniform("LodCamera", frame.readiness().slice(0, 32));
            pass.setUniform("MaterialFaces", frame.materials());
            pass.setUniform("ExtraLayers", materials.extraBuffer());
            pass.setUniform("LodAo", disabledAoBuffer());
            pass.setUniform("DistantFrame", prepared.distantFrameSlice());
            var mc = Minecraft.getInstance();
            var atlas = mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
            pass.setUniform("BlockAtlas", atlas.getTextureView(), terrainSampler());
            pass.setUniform("ModelBakeAtlas", materials.bakedTexture(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST, true));
            pass.setUniform("Lightmap", mc.gameRenderer.levelLightmap(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            program.bind().accept(pass);
            if (indirectShadow) {
                pass.setVertexBuffer(1, frame.stream().slice(frame.commandBytes(), frame.instanceBytes()));
                pass.setVertexBuffer(2, frame.stream().slice(frame.commandBytes() + frame.instanceBytes(),
                        (long) frame.instanceBytes() / INSTANCE_BYTES * TRANSITION_BYTES));
                int maxDraws = VulkanVisibility.maxDrawsPerBatch(
                        RenderSystem.getDevice().getDeviceInfo().limits().maxDrawIndirectDrawCount());
                GpuBuffer lastBank = null;
                for (int batchIndex = 0; batchIndex < shadowBatches.size(); batchIndex++) {
                    Batch batch = shadowBatches.get(batchIndex);
                    if ((batch.layerMask() & 1) == 0) continue;
                    lastBank = bindGeometryIfChanged(pass, lastBank, batch.vertices());
                    if (gpuShadow) {
                        gpuVisibility.drawShadow(frame.gpuFrame(), pass, batchIndex, batch.first(), batch.count());
                        submitted += batch.count(); continue;
                    }
                    int end = batch.first() + batch.count();
                    for (int first = batch.first(); first < end;) {
                        int count = Math.min(maxDraws, end - first);
                        pass.drawIndirect(frame.stream().slice(shadowCommandOffset + (long) first * COMMAND_BYTES,
                                (long) count * COMMAND_BYTES), count);
                        first += count;
                    }
                    submitted += batch.count();
                }
            } else {
                for (int batchIndex = 0; batchIndex < frame.batches().size(); batchIndex++) {
                    Batch batch = frame.batches().get(batchIndex);
                    if ((batch.layerMask() & 1) == 0) continue;
                    var parts = frame.layout().get(batchIndex).parts();
                    bindGeometry(pass, batch.vertices());
                    if (!parts.isEmpty()) {
                        for (int index = 0; index < parts.size(); index++) {
                            LayoutPart geometry = parts.get(index);
                            if (geometry == null || !casterNodes[geometry.nodeIndex()]) continue;
                            int instance = batch.first() + index;
                            pass.setVertexBuffer(1, frame.stream().slice(frame.commandBytes() + (long) instance * INSTANCE_BYTES,
                                    INSTANCE_BYTES));
                            pass.setVertexBuffer(2, frame.stream().slice(frame.commandBytes() + frame.instanceBytes()
                                    + (long) instance * TRANSITION_BYTES, TRANSITION_BYTES));
                            pass.draw(geometry.vertexCount(), 1, geometry.firstVertex(), 0);
                            submitted++;
                        }
                    } else if (!frame.instances().isEmpty()) {
                        var instances = frame.instances();
                        int limit = Math.min(batch.count(), Math.max(0, instances.size() - batch.first()));
                        for (int index = 0; index < limit; index++) {
                            LayoutPart geometry = instances == stableInstances ? getLiveInstance(batch.first() + index) : instances.get(batch.first() + index);
                            if (geometry == null || !casterNodes[geometry.nodeIndex()]) continue;
                            int instance = batch.first() + index;
                            pass.setVertexBuffer(1, frame.stream().slice(frame.commandBytes() + (long) instance * INSTANCE_BYTES,
                                    INSTANCE_BYTES));
                            pass.setVertexBuffer(2, frame.stream().slice(frame.commandBytes() + frame.instanceBytes()
                                    + (long) instance * TRANSITION_BYTES, TRANSITION_BYTES));
                            pass.draw(geometry.vertexCount(), 1, geometry.firstVertex(), 0);
                            submitted++;
                        }
                    }
                }
            }
        } finally {
            if (shadowTiming != null) shadowTiming.endGraphics(pass, VulkanGpuTimings.Stage.SHADOW_DRAW);
            pass.popDebugGroup();
            if (frame.gpuFrame() != null) frame.gpuFrame().shadowTimed = true;
            long elapsed = System.nanoTime() - start;
            drawNanosLastFrame += elapsed;
            shaderPackShadowDrawNanosLastFrame += elapsed;
            packPathNanos[5] += elapsed;
        }
        if (submitted != 0) recordShadowUse(frame, bounds);
        return submitted != 0;
    }

    /** Light-space selection is independent of the main camera's Hi-Z command list. */
    boolean drawShaderPackShadow(LevelRenderState state, RenderTarget target, AABB bounds,
                                 double originX, double originY, double originZ, ShaderPackBridge.Program program) {
        if (program == null) return false;
        Object prepared = prepareShaderPackShadow(state, target, bounds, originX, originY, originZ);
        if (prepared == null) return false;
        try (RenderPass pass = shaderPackPass(target)) {
            return drawShaderPackShadowInto(state, pass, prepared, program);
        }
    }

    /** Union all sampled cascades. Shadow-only use must not look like an unused camera cache. */
    private void recordShadowUse(PreparedFrame frame,AABB bounds){
        if(!shadowUseChecked){
            shadowUseChecked=true;long now=System.nanoTime();
            sampleShadowUse=now-lastShadowUseSample>=250_000_000L;
            if(sampleShadowUse){lastShadowUseSample=now;shadowUseSample.clear();}
        }
        if(!sampleShadowUse)return;
        var used=new ArrayList<LodNodeKey>();
        for(var node:frame.frameNodes()){
            if(shadowUseSample.size()>=4096)break;
            if(node==null)continue;
            var box=node.resident().bounds();
            if(box.maxX+node.x()<=bounds.minX||box.minX+node.x()>=bounds.maxX
                    ||box.maxY+node.y()<=bounds.minY||box.minY+node.y()>=bounds.maxY
                    ||box.maxZ+node.z()<=bounds.minZ||box.minZ+node.z()>=bounds.maxZ)continue;
            var key=node.resident().tile().key();
            if(shadowUseSample.contains(key)||!frame.activeCut().contains(key))continue;
            for(var part:node.resident().parts())if((part.layerMask()&1)!=0){shadowUseSample.add(key);used.add(key);break;}
        }
        // Same active cut, bounds and opaque eligibility as the submitted shadow commands.
        // This conservative hint does not claim the caster contributed a visible shadow pixel.
        recentDraws.observe(used,System.nanoTime()/1_000_000L);
    }

    private static com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder resolveVulkanEncoder() {
        return RenderSystem.getDevice() instanceof dev.farfield.mixin.FrontendDeviceAccessor access
                && access.farfield$backend() instanceof com.mojang.renderpearl.backend.vulkan.VulkanDevice vd
                ? vd.createCommandEncoder() : null;
    }

    private boolean ensureDistantFrameRing() {
        if (distantFrameRing != null && distantFrameRingBase != null && distantFrameRingSlices != null) return true;
        closeDistantFrameRing();
        try {
            int align = Math.max(256, RenderSystem.getDevice().getDeviceInfo().limits().minUniformOffsetAlignment());
            distantFrameRingStride = align;
            distantFrameRing = RenderSystem.getDevice().createBuffer(() -> "FarField distant frame ring",
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE, (long) DISTANT_RING_SLOTS * align);
            distantFrameRingMapped = distantFrameRing.map(false, true);
            distantFrameRingBase = distantFrameRingMapped.data().duplicate().order(ByteOrder.nativeOrder());
            distantFrameRingSlices = new GpuBufferSlice[DISTANT_RING_SLOTS];
            for (int i = 0; i < DISTANT_RING_SLOTS; i++) {
                distantFrameRingSlices[i] = distantFrameRing.slice((long) i * align, 32);
            }
            Arrays.fill(distantFrameSlotSubmit, -1L);
            distantFrameCamCursor = 0;
            distantFrameShadowCursor = 0;
            return true;
        } catch (RuntimeException | Error failure) {
            closeDistantFrameRing();
            return false;
        }
    }

    private void closeDistantFrameRing() {
        if (distantFrameRingMapped != null) { distantFrameRingMapped.close(); distantFrameRingMapped = null; }
        if (distantFrameRing != null) { distantFrameRing.close(); distantFrameRing = null; }
        distantFrameRingBase = null;
        distantFrameRingSlices = null;
        distantFrameRingStride = 0;
        Arrays.fill(distantFrameSlotSubmit, -1L);
        lastDistantCamSlot = -1;
        lastDistantShadowSlot = -1;
        lastDistantCamRange = Float.NaN;
        lastDistantCamReject = Float.NaN;
        lastDistantShadowRange = Float.NaN;
        lastDistantShadowReject = Float.NaN;
        lastDistantShadowOx = Float.NaN;
        lastDistantShadowOy = Float.NaN;
        lastDistantShadowOz = Float.NaN;
        activeCameraDistantFrameSlice = null;
    }

    private int acquireDistantFrameSlot(int start, int count, int cursor, long currentSubmit, long completedSubmit) {
        for (int i = 0; i < count; i++) {
            int slot = start + ((cursor + i) % count);
            if (distantFrameSlotSubmit[slot] <= completedSubmit) {
                distantFrameSlotSubmit[slot] = currentSubmit;
                if (start == 0) distantFrameCamCursor = (slot - start + 1) % count;
                else distantFrameShadowCursor = (slot - start + 1) % count;
                return slot;
            }
        }
        return -1;
    }

    private GpuBufferSlice writeDistantFrameSlot(int slot, float range, float earlyReject,
                                               float originX, float originY, float originZ) {
        int base = slot * distantFrameRingStride;
        distantFrameRingBase.putFloat(base, 0f);
        distantFrameRingBase.putFloat(base + 4, 0f);
        distantFrameRingBase.putFloat(base + 8, range);
        distantFrameRingBase.putFloat(base + 12, earlyReject);
        distantFrameRingBase.putFloat(base + 16, originX);
        distantFrameRingBase.putFloat(base + 20, originY);
        distantFrameRingBase.putFloat(base + 24, originZ);
        distantFrameRingBase.putFloat(base + 28, 0f);
        return distantFrameRingSlices[slot];
    }

    /**
     * DistantFrame: (unused jitter xy, range in blocks, early rejection), then the offset added to camera-relative
     * positions. farfield.earlyReject (default on, read per upload) collapses quads farfieldDiscards would remove whole.
     */
    private GpuBufferSlice uploadDistantFrameSlice(boolean shadow, float originX, float originY, float originZ) {
        float range = renderDistanceBlocks;
        float earlyReject = "false".equals(System.getProperty("farfield.earlyReject")) ? 0f : 1f;
        var vkEnc = persistentDistantFrameRing ? resolveVulkanEncoder() : null;
        if (vkEnc != null && ensureDistantFrameRing()) {
            long currentSubmit = VulkanCommandEncoderAccess.currentSubmitIndex(vkEnc);
            long completedSubmit = VulkanCommandEncoderAccess.completedSubmitIndex(vkEnc);
            if (!shadow) {
                if (lastDistantCamSlot >= 0 && lastDistantCamRange == range && lastDistantCamReject == earlyReject
                        && originX == 0f && originY == 0f && originZ == 0f) {
                    if (currentSubmit > distantFrameSlotSubmit[lastDistantCamSlot]) {
                        distantFrameSlotSubmit[lastDistantCamSlot] = currentSubmit;
                    }
                    return distantFrameRingSlices[lastDistantCamSlot];
                }
                int slot = acquireDistantFrameSlot(0, DISTANT_RING_CAM_SLOTS, distantFrameCamCursor, currentSubmit, completedSubmit);
                if (slot >= 0) {
                    var slice = writeDistantFrameSlot(slot, range, earlyReject, originX, originY, originZ);
                    if (originX == 0f && originY == 0f && originZ == 0f) {
                        lastDistantCamSlot = slot;
                        lastDistantCamRange = range;
                        lastDistantCamReject = earlyReject;
                    } else {
                        lastDistantCamSlot = -1;
                    }
                    return slice;
                }
            } else {
                if (lastDistantShadowSlot >= 0 && lastDistantShadowRange == range && lastDistantShadowReject == earlyReject
                        && lastDistantShadowOx == originX && lastDistantShadowOy == originY && lastDistantShadowOz == originZ) {
                    if (currentSubmit > distantFrameSlotSubmit[lastDistantShadowSlot]) {
                        distantFrameSlotSubmit[lastDistantShadowSlot] = currentSubmit;
                    }
                    return distantFrameRingSlices[lastDistantShadowSlot];
                }
                int slot = acquireDistantFrameSlot(DISTANT_RING_CAM_SLOTS, DISTANT_RING_SHADOW_SLOTS,
                        distantFrameShadowCursor, currentSubmit, completedSubmit);
                if (slot >= 0) {
                    var slice = writeDistantFrameSlot(slot, range, earlyReject, originX, originY, originZ);
                    lastDistantShadowSlot = slot;
                    lastDistantShadowRange = range;
                    lastDistantShadowReject = earlyReject;
                    lastDistantShadowOx = originX;
                    lastDistantShadowOy = originY;
                    lastDistantShadowOz = originZ;
                    return slice;
                }
            }
        }
        uploadDistantFrame(originX, originY, originZ);
        return distantFrameUniform.slice();
    }

    private void uploadDistantFrame(float originX, float originY, float originZ) {
        if (distantFrameUniform == null)
            distantFrameUniform = RenderSystem.getDevice().createBuffer(() -> "FarField native package frame",
                    GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, 32);
        try (var stack = MemoryStack.stackPush()) {
            var bytes = stack.malloc(32).order(ByteOrder.nativeOrder());
            bytes.putFloat(0).putFloat(0).putFloat(renderDistanceBlocks).putFloat("false".equals(System.getProperty("farfield.earlyReject")) ? 0 : 1)
                    .putFloat(originX).putFloat(originY).putFloat(originZ).putFloat(0).flip();
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(distantFrameUniform.slice(), bytes);
        }
    }

    private static RenderPass shaderPackPass(RenderTarget target) {
        var descriptor = RenderPassDescriptor.builder(() -> "FarField shader-pack geometry")
                .withDepthAttachment(target.getDepthTextureView());
        if (target.getColorTextureView() != null) descriptor.withColorAttachment(target.getColorTextureView());
        return RenderSystem.getDevice().createCommandEncoder().createRenderPass(descriptor.build());
    }

    private void drawClassic(RenderLevelStageEvent.AfterTranslucentBlocks event) {
        if (ShaderPackBridge.nativeWorldFrame()) return;
        PreparedFrame frame=event.getLevelRenderState().getRenderData(PREPARED);
        // Classic vanilla keeps opaque and alpha in the same pass. Its opaque-close
        // continuation must finish visibility before the ordered alpha gather runs.
        if(!Boolean.getBoolean("farfield.disableClassicFastPath")&&frame!=null&&frame.gpuFrame()!=null&&gpuVisibility!=null
                &&VulkanPassHooks.afterClose(event.getRenderPass(),descriptor->{
                    long start=System.nanoTime();
                    if (GPU_DIAGNOSTICS) {
                        if (frameGapStage == 3) recordRenderPhase(25, start - frameGapStampNs);
                        if (gpuVisibility != null && gpuVisibility.frames() > 0) activeFrameGapStage = 6;
                    }
                    try {
                        var plan=prepareOrderedTranslucency(frame,true);
                        drawNanosLastFrame+=System.nanoTime()-start;
                        long drawStart = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
                        try(RenderPass alpha=RenderSystem.getDevice().createCommandEncoder()
                                .createRenderPass(VulkanPassHooks.continuation(descriptor,"FarField batched translucent terrain"))){
                            drawTransparent(event.getLevelRenderState(),alpha,SurfacePass.CLASSIC,plan,plan!=null);
                        } finally {
                            if (GPU_DIAGNOSTICS) recordRenderPhase(16, System.nanoTime() - drawStart);
                        }
                    } finally {
                        if (GPU_DIAGNOSTICS) {
                            setFrameGapStage(4, System.nanoTime());
                        }
                    }
                }))return;
        long start = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
        if (GPU_DIAGNOSTICS) {
            if (frameGapStage == 3) recordRenderPhase(25, start - frameGapStampNs);
            if (gpuVisibility != null && gpuVisibility.frames() > 0) activeFrameGapStage = 6;
        }
        try {
            drawTransparent(event.getLevelRenderState(), event.getRenderPass(), SurfacePass.CLASSIC);
        } finally {
            if (GPU_DIAGNOSTICS) {
                long now = System.nanoTime();
                recordRenderPhase(16, now - start);
                setFrameGapStage(4, now);
            }
        }
    }

    private void drawOit(RenderLevelStageEvent.OitTranslucent event) {
        if (ShaderPackBridge.nativeWorldFrame()) return;
        SurfacePass pass = switch (event.getOitStage()) {
            case DEPTH_BOUNDS -> SurfacePass.DEPTH_BOUNDS;
            case TRANSMITTANCE -> SurfacePass.TRANSMITTANCE;
            case ACCUMULATE -> SurfacePass.ACCUMULATE;
        };
        drawTransparent(event.getLevelRenderState(), event.getRenderPass(), pass);
    }

    private void drawTransparent(LevelRenderState state, RenderPass pass, SurfacePass surface) {
        drawTransparent(state,pass,surface,null,false);
    }
    private void drawTransparent(LevelRenderState state, RenderPass pass, SurfacePass surface,TranslucencyPlan plan,boolean compacted) {
        long start = System.nanoTime();
        int before = drawCalls;
        try {
            drawFrame(state,pass,surface,null,plan,compacted);
        }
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

    private TranslucencyPlan prepareOrderedTranslucency(PreparedFrame frame,boolean indexed){
        if(closed||frame==null||frame.generation()!=generation.get()||frame.revision()!=input.revision()
                ||frame.gpuFrame()==null||!frame.gpuFrame().dispatched||gpuVisibility==null
                ||!RenderSystem.getDevice().getDeviceInfo().features().multiDrawIndirect())return null;
        long tPlan = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
        var plan=sortedOnGpu(frame);if(plan!=null){if(GPU_DIAGNOSTICS)recordRenderPhase(14,System.nanoTime()-tPlan);return plan;}
        plan=orderedTranslucency(frame);
        if (GPU_DIAGNOSTICS) recordRenderPhase(14, System.nanoTime() - tPlan);
        long tGather = GPU_DIAGNOSTICS ? System.nanoTime() : 0L;
        boolean gathered = gpuVisibility.gatherOrdered(frame.gpuFrame(),plan.instances(),orderedTranslucencyOptimizations,
                indexed&&!Boolean.getBoolean("farfield.disableClassicIndexed"),drawRanges(plan.batches()));
        if (GPU_DIAGNOSTICS) recordRenderPhase(15, System.nanoTime() - tGather);
        return gathered ? plan : null;
    }
    /** first,end pairs of each bank batch, in draw order. */
    private static int[] drawRanges(List<Batch> batches) {
        int[] ranges=new int[batches.size()*2];
        for(int i=0;i<batches.size();i++){ranges[2*i]=batches.get(i).first();ranges[2*i+1]=batches.get(i).first()+batches.get(i).count();}
        return ranges;
    }

    private void drawFrame(LevelRenderState state, RenderPass pass, SurfacePass surface) {
        drawFrame(state, pass, surface, null);
    }

    private void drawFrame(LevelRenderState state, RenderPass pass, SurfacePass surface, ShaderPackBridge.Program program) {
        drawFrame(state, pass, surface, program, null, false);
    }

    private void drawFrame(LevelRenderState state, RenderPass pass, SurfacePass surface, ShaderPackBridge.Program program,
                           TranslucencyPlan sortedTranslucency, boolean compactedTranslucency) {
        PreparedFrame frame = state.getRenderData(PREPARED);
        if (closed || frame == null || frame.generation() != generation.get() || frame.revision() != input.revision()) {
            return;
        }
        if (surface != SurfacePass.OPAQUE && surface != SurfacePass.PRE_DEPTH
                && surface != SurfacePass.OPAQUE_HDR && surface != SurfacePass.PRE_DEPTH_HDR
                && frame.translucentQuads() == 0) return;
        VulkanGpuTimings.Ticket timing = frame.gpuFrame() == null ? null : frame.gpuFrame().timing();
        VulkanGpuTimings.Stage timingStage = switch (surface) {
            case OPAQUE, OPAQUE_HDR -> frame.gpuFrame() != null && frame.gpuFrame().drawLate ? VulkanGpuTimings.Stage.OPAQUE_LATE : VulkanGpuTimings.Stage.OPAQUE;
            case PRE_DEPTH -> VulkanGpuTimings.Stage.PRE_DEPTH;
            case PRE_DEPTH_HDR -> VulkanGpuTimings.Stage.PRE_DEPTH;
            case CLASSIC -> VulkanGpuTimings.Stage.CLASSIC_TRANSLUCENCY;
            case DEPTH_BOUNDS -> VulkanGpuTimings.Stage.OIT_DEPTH_BOUNDS;
            case TRANSMITTANCE -> VulkanGpuTimings.Stage.OIT_TRANSMITTANCE;
            case ACCUMULATE -> VulkanGpuTimings.Stage.OIT_ACCUMULATION;
            case TRANSLUCENT_HDR -> VulkanGpuTimings.Stage.CLASSIC_TRANSLUCENCY;
        };
        if (timing != null) timing.beginGraphics(pass, timingStage);
        var features = RenderSystem.getDevice().getDeviceInfo().features();
        int maxIndirectDraws = VulkanVisibility.maxDrawsPerBatch(
                RenderSystem.getDevice().getDeviceInfo().limits().maxDrawIndirectDrawCount());
        indirectActive = features.drawIndirect() && features.nonZeroFirstInstance();
        boolean gpuCommands = frame.gpuFrame() != null && frame.gpuFrame().dispatched;
        boolean useMeshShader = PAGED && program == null && gpuCommands && frame.commandBytes() == 0
                && (surface == SurfacePass.OPAQUE || surface == SurfacePass.PRE_DEPTH)
                && gpuVisibility != null && gpuVisibility.meshShaderActive();
        boolean indexedSurface=program==null
                ?surface==SurfacePass.OPAQUE||surface==SurfacePass.PRE_DEPTH||surface==SurfacePass.DEPTH_BOUNDS
                ||surface==SurfacePass.TRANSMITTANCE||surface==SurfacePass.ACCUMULATE
                ||surface==SurfacePass.CLASSIC&&compactedTranslucency&&sortedTranslucency!=null
                &&!sortedTranslucency.gpuSorted()&&frame.gpuFrame().orderedIndexed
                :program.indexed()!=null&&(surface==SurfacePass.OPAQUE_HDR||surface==SurfacePass.PRE_DEPTH_HDR
                    ||(surface==SurfacePass.TRANSLUCENT_HDR&&compactedTranslucency&&sortedTranslucency!=null
                        &&!sortedTranslucency.gpuSorted()&&frame.gpuFrame().orderedIndexed))
                    &&!"false".equals(System.getProperty("farfield.packIndexed"));
        boolean indexedQuads=!useMeshShader&&PAGED&&gpuCommands&&frame.gpuFrame().indexedCommands!=null&&indexedSurface;
        Frustum fallbackFrustum = null;
        if (frame.commandBytes() == 0 && !gpuCommands) {
            Matrix4f cullProjection = new Matrix4f(frame.projection());
            cullProjection.m00(cullProjection.m00() / 1.1f);
            cullProjection.m11(cullProjection.m11() / 1.1f);
            fallbackFrustum = new Frustum(frame.view(), cullProjection);
            fallbackFrustum.prepare(frame.cameraX(), frame.cameraY(), frame.cameraZ());
        }
        boolean canIndirect = gpuCommands || indirectActive && frame.commandBytes() != 0;
        GpuBuffer commandSource = gpuCommands ? frame.gpuFrame().commands() : frame.stream();
        boolean meshBound = false;
        pass.pushDebugGroup(() -> "FarField distant terrain " + surface);
        try {
            boolean ssaoActive = LEGACY_INLINE_SSAO && ssao != null && surface == SurfacePass.OPAQUE && ssaoEnabled && ssao.isActive();
            CompiledRenderPipeline pipeline = program == null ? RenderSystem.getCompiledPipeline(
                    surface == SurfacePass.OPAQUE && !ssaoActive
                            ? (indexedQuads ? INDEXED_OPAQUE_NO_SSAO
                                    : GEOMETRY_MODE == GeometryMode.COMPACT ? COMPACT_OPAQUE_NO_SSAO : EXPANDED_OPAQUE_NO_SSAO)
                            : (indexedQuads ? INDEXED_PIPELINES : GEOMETRY_MODE == GeometryMode.COMPACT ? COMPACT_PIPELINES : EXPANDED_PIPELINES)[surface.ordinal()])
                    : indexedQuads ? program.indexed() : program.pipeline();
            boolean packEarlyZSplit = !useMeshShader && gpuCommands && indexedQuads && program != null
                    && program.indexedSolid() != null && packEarlyZSolid
                    && surface == SurfacePass.OPAQUE_HDR
                    && frame.gpuFrame().splitIndexed && frame.gpuFrame().indexedSplitCounts != null
                    && !Boolean.getBoolean("farfield.disableEarlyZSolid");
            boolean earlyZSplit = packEarlyZSplit || (!useMeshShader && gpuCommands && indexedQuads && program == null
                    && frame.gpuFrame().splitIndexed && frame.gpuFrame().indexedSplitCounts != null
                    && (surface == SurfacePass.OPAQUE || surface == SurfacePass.PRE_DEPTH)
                    && !Boolean.getBoolean("farfield.disableEarlyZSolid"));
            if (earlyZSplit) {
                var gpu = frame.gpuFrame();
                boolean isLatePass = gpu != null && gpu.drawLate;
                boolean timeSplit = timing != null && (surface == SurfacePass.OPAQUE || surface == SurfacePass.OPAQUE_HDR) && !isLatePass;
                boolean foldCachedLate = (packEarlyZSplit || (program == null && surface == SurfacePass.OPAQUE))
                        && !isLatePass && gpu != null && gpu.lateDrawn;
                CompiledRenderPipeline solidPipeline = packEarlyZSplit
                        ? program.indexedSolid()
                        : RenderSystem.getCompiledPipeline(
                                surface == SurfacePass.PRE_DEPTH
                                        ? INDEXED_SOLID_PRE_DEPTH
                                        : (ssaoActive ? INDEXED_SOLID_OPAQUE : INDEXED_SOLID_OPAQUE_NO_SSAO));
                var mc = Minecraft.getInstance();
                var blockAtlasView = mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS).getTextureView();
                var blockSampler = terrainSampler();
                var samplerCache = RenderSystem.getSamplerCache();
                var bakedSampler = samplerCache.getClampToEdge(FilterMode.NEAREST, true);
                var lightmapView = mc.gameRenderer.levelLightmap();
                var lightmapSampler = samplerCache.getClampToEdge(FilterMode.LINEAR);
                bindCommonSurfaceBuffers(pass, frame, gpuCommands, true);
                String meshSolidSource = program != null ? program.meshSolidSource() : null;
                String meshDiscardSource = program != null ? program.meshDiscardSource() : null;
                boolean nativeSolidMesh = !packEarlyZSplit && gpuVisibility != null
                        && gpuVisibility.nativeSolidMeshActive() && SOLID_COMPACT_IO;
                boolean packMeshSolid = packEarlyZSplit && meshSolidSource != null
                        && activePackColorVkFormat != 0 && gpuVisibility.packMeshShaderActive();
                boolean packMeshDiscard = Boolean.getBoolean("farfield.packMeshDiscard") && packEarlyZSplit
                        && meshDiscardSource != null
                        && activePackColorVkFormat != 0 && gpuVisibility.packMeshShaderActive();
                if (timeSplit) timing.beginGraphics(pass, VulkanGpuTimings.Stage.OPAQUE_SOLID);
                boolean usedMeshSolid = false;
                boolean[] visCutoutHandled = new boolean[1];
                try {
                    pass.setPipeline(solidPipeline);
                    bindCommonSurfaceUniforms(pass, frame, surface, program, ssaoActive,
                            blockAtlasView, blockSampler, bakedSampler, lightmapView, lightmapSampler);
                    boolean hasSolidBatches = false;
                    for (int batchIndex = 0; batchIndex < frame.batches().size(); batchIndex++) {
                        if ((frame.batches().get(batchIndex).layerMask() & 1) != 0) {
                            hasSolidBatches = true;
                            break;
                        }
                    }
                    boolean hasCompactCutout = gpu != null && gpu.indexedCutout != null && gpu.indexedCutoutCounts != null;
                    boolean canVisBuffer = hasSolidBatches && packEarlyZSplit && !isLatePass
                            && meshSolidSource != null
                            && activePackColorVkFormat != 0
                            && gpuVisibility.packVisBufferActive();
                    java.util.function.IntSupplier cutoutVisDrawer = (hasCompactCutout
                            && gpuVisibility.packVisCutoutActive()
                            && meshSolidSource != null && meshSolidSource.contains("FF_CUTOUT_VIS_PASS"))
                            ? () -> runEarlyZStages(gpu, foldCachedLate,
                                    () -> drawPackVisCutoutStage(frame, pass, meshSolidSource, packMeshSolid))
                            : null;
                    int visDraws = canVisBuffer
                            ? gpuVisibility.drawPackVisSolidAndResolve(
                                    gpu, pass, meshSolidSource, activePackColorVkFormat, activePackDepthVkFormat,
                                    gpu.packComputeRaster,
                                    () -> runEarlyZStages(gpu, foldCachedLate,
                                            () -> drawPackVisSolidStage(frame, pass, meshSolidSource, packMeshSolid)),
                                    cutoutVisDrawer,
                                    visCutoutHandled,
                                    () -> {
                                        GpuBuffer softBank = null;
                                        for (int batchIndex = 0; batchIndex < frame.batches().size(); batchIndex++) {
                                            Batch batch = frame.batches().get(batchIndex);
                                            if ((batch.layerMask() & 1) == 0) continue;
                                            softBank = bindGeometryIfChanged(pass, softBank, batch.vertices());
                                            gpuVisibility.dispatchPackSoftRasterSplit(
                                                    gpu, pass, meshSolidSource,
                                                    batchIndex, frame.stream(), frame.commandBytes());
                                        }
                                    })
                            : -1;
                    if (visDraws >= 0) {
                        drawCalls += visDraws;
                        if (gpu.packComputeRaster) {
                            bindCommonSurfaceBuffers(pass, frame, gpuCommands, true);
                        }
                    } else {
                        boolean[] usedMesh = new boolean[1];
                        drawCalls += runEarlyZStages(gpu, foldCachedLate, () -> drawSplitSurfaceStage(
                                frame, pass, true, packMeshSolid, nativeSolidMesh,
                                surface == SurfacePass.PRE_DEPTH, meshSolidSource, usedMesh));
                        usedMeshSolid = usedMesh[0];
                        if (!packEarlyZSplit && !isLatePass && surface == SurfacePass.OPAQUE && program == null
                                && gpu != null && gpu.nativeComputeRaster) {
                            drawCalls += gpuVisibility.drawNativeSoftSpillAndMerge(
                                    gpu, pass, frame.batches(), pagedGeometry, frame.stream(), frame.commandBytes());
                        }
                    }
                } finally {
                    if (usedMeshSolid) gpuVisibility.restoreMeshPass(pass);
                    if (timeSplit) timing.endGraphics(pass, VulkanGpuTimings.Stage.OPAQUE_SOLID);
                }
                if (timeSplit) timing.beginGraphics(pass, VulkanGpuTimings.Stage.OPAQUE_DISCARD);
                boolean usedMeshDiscard = false;
                try {
                    boolean hasCompactCutout = gpu != null && gpu.indexedCutout != null && gpu.indexedCutoutCounts != null;
                    boolean cutoutAlreadyInVis = visCutoutHandled[0];
                    boolean useNativeCompactCutout = !packEarlyZSplit
                            && hasCompactCutout && surface == SurfacePass.OPAQUE && SOLID_COMPACT_IO;
                    boolean usePackCompactCutout = packEarlyZSplit
                            && hasCompactCutout && !cutoutAlreadyInVis && program != null && program.indexedCutout() != null;
                    boolean useCompactCutoutPipeline = useNativeCompactCutout || usePackCompactCutout;
                    if (useCompactCutoutPipeline) {
                        if (pagedGeometry != null) pagedGeometry.resetBindings();
                        CompiledRenderPipeline cutoutPipeline = usePackCompactCutout
                                ? program.indexedCutout()
                                : RenderSystem.getCompiledPipeline(
                                        ssaoActive ? INDEXED_CUTOUT_COMPACT_OPAQUE : INDEXED_CUTOUT_COMPACT_OPAQUE_NO_SSAO);
                        pass.setPipeline(cutoutPipeline);
                        bindCommonSurfaceUniforms(pass, frame, surface, program, ssaoActive,
                                blockAtlasView, blockSampler, bakedSampler, lightmapView, lightmapSampler);
                        drawCalls += runEarlyZStages(gpu, foldCachedLate, () -> drawSplitCutoutStage(frame, pass));
                        if (!packEarlyZSplit && !isLatePass && program == null && gpu != null && gpu.nativeComputeRaster) {
                            drawCalls += gpuVisibility.drawNativeSoftCutoutSpill(
                                    gpu, pass, frame.batches(), pagedGeometry, frame.stream(), frame.commandBytes());
                        }
                    }
                    if (pagedGeometry != null) pagedGeometry.resetBindings();
                    pass.setPipeline(pipeline);
                    if (!packEarlyZSplit || usePackCompactCutout) {
                        bindCommonSurfaceUniforms(pass, frame, surface, program, ssaoActive,
                                blockAtlasView, blockSampler, bakedSampler, lightmapView, lightmapSampler);
                    }
                    if (hasCompactCutout && !cutoutAlreadyInVis && !useCompactCutoutPipeline) {
                        drawCalls += runEarlyZStages(gpu, foldCachedLate, () -> drawSplitCutoutStage(frame, pass));
                    }
                    boolean[] usedMesh = new boolean[1];
                    drawCalls += runEarlyZStages(gpu, foldCachedLate, () -> drawSplitSurfaceStage(
                            frame, pass, false, packMeshDiscard, false, false, meshDiscardSource, usedMesh));
                    usedMeshDiscard = usedMesh[0];
                } finally {
                    if (usedMeshDiscard) gpuVisibility.restoreMeshPass(pass);
                    if (timeSplit) timing.endGraphics(pass, VulkanGpuTimings.Stage.OPAQUE_DISCARD);
                }
                if (foldCachedLate) gpu.lateFoldedThisDraw = true;
            } else {
            pass.setPipeline(pipeline);
            GpuBufferSlice transitions = bindCommonSurfaceState(pass, frame, surface, program, gpuCommands, ssaoActive, indexedQuads);
            if (surface == SurfacePass.CLASSIC || surface == SurfacePass.TRANSLUCENT_HDR) {
                // Classic alpha sorts bounded transparent parts by view depth.
                // OIT handles intersecting faces without this ordering limit.
                List<ClassicDraw> ordered = compactedTranslucency?List.of():classicDraws(frame,fallbackFrustum);
                if (compactedTranslucency) {
                    var batches=sortedTranslucency.batches();
                    boolean usePackTranslucentSplit = surface == SurfacePass.TRANSLUCENT_HDR
                            && program != null && program.indexedSolid() != null
                            && !sortedTranslucency.gpuSorted()
                            && frame.gpuFrame().orderedCompacted && frame.gpuFrame().orderedClassicSplit
                            && indexedQuads;
                    boolean useClassicCompactSplit = (surface == SurfacePass.CLASSIC && !sortedTranslucency.gpuSorted()
                            && frame.gpuFrame().orderedCompacted && frame.gpuFrame().orderedClassicSplit
                            && indexedQuads && SOLID_COMPACT_IO) || usePackTranslucentSplit;
                    CompiledRenderPipeline classicCompactPipeline = usePackTranslucentSplit
                            ? program.indexedSolid()
                            : (useClassicCompactSplit ? RenderSystem.getCompiledPipeline(INDEXED_CLASSIC_COMPACT) : null);
                    Minecraft classicMc = useClassicCompactSplit ? Minecraft.getInstance() : null;
                    GpuTextureView classicAtlas = useClassicCompactSplit
                            ? classicMc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS).getTextureView() : null;
                    GpuSampler classicSampler = useClassicCompactSplit ? terrainSampler() : null;
                    var classicSamplerCache = useClassicCompactSplit ? RenderSystem.getSamplerCache() : null;
                    GpuSampler classicBakedSampler = useClassicCompactSplit
                            ? classicSamplerCache.getClampToEdge(FilterMode.NEAREST, true) : null;
                    GpuTextureView classicLightmap = useClassicCompactSplit ? classicMc.gameRenderer.levelLightmap() : null;
                    GpuSampler classicLightmapSampler = useClassicCompactSplit
                            ? classicSamplerCache.getClampToEdge(FilterMode.LINEAR) : null;
                    for (int range=0;range<batches.size();range++) {
                        Batch batch=batches.get(range);
                        if (useClassicCompactSplit) {
                            bindGeometry(pass, batch.vertices());
                            gpuVisibility.drawOrderedCountSplit(frame.gpuFrame(), pass, range, batch.first(), batch.count(), 0);
                            drawCalls++;

                            if (pagedGeometry != null) pagedGeometry.resetBindings();
                            pass.setPipeline(classicCompactPipeline);
                            bindCommonSurfaceUniforms(pass, frame, surface, program, false,
                                    classicAtlas, classicSampler, classicBakedSampler, classicLightmap, classicLightmapSampler);
                            bindGeometry(pass, batch.vertices());
                            gpuVisibility.drawOrderedCountSplit(frame.gpuFrame(), pass, range, batch.first(), batch.count(), 1);
                            drawCalls++;

                            if (pagedGeometry != null) pagedGeometry.resetBindings();
                            pass.setPipeline(pipeline);
                            bindCommonSurfaceUniforms(pass, frame, surface, program, false,
                                    classicAtlas, classicSampler, classicBakedSampler, classicLightmap, classicLightmapSampler);
                            bindGeometry(pass, batch.vertices());
                            gpuVisibility.drawOrderedCountSplit(frame.gpuFrame(), pass, range, batch.first(), batch.count(), 2);
                            drawCalls++;
                            continue;
                        }
                        bindGeometry(pass, batch.vertices());
                        if(sortedTranslucency.gpuSorted()) {
                            drawCalls+=gpuVisibility.drawSorted(frame.gpuFrame(),pass,batch.count());
                            continue;
                        }
                        if(frame.gpuFrame().orderedCompacted) {
                            // Hidden parts were dropped on the GPU; the tail of each range is stale.
                            gpuVisibility.drawOrderedCount(frame.gpuFrame(),pass,range,batch.first(),batch.count(),indexedQuads);
                            drawCalls++;
                            continue;
                        }
                        int end = batch.first() + batch.count();
                        for (int run = batch.first(); run < end;) {
                            int count = Math.min(maxIndirectDraws, end - run);
                            if(indexedQuads)pass.drawIndexedIndirect(frame.gpuFrame().sortedCommands().slice((long)run*20,count*20L),count);
                            else pass.drawIndirect(frame.gpuFrame().sortedCommands().slice((long) run * COMMAND_BYTES,
                                    (long) count * COMMAND_BYTES), count);
                            drawCalls++;
                            run += count;
                        }
                    }
                } else for (ClassicDraw entry : ordered) {
                    if (!gpuCommands && !entry.cpuSelected()) continue;
                    bindGeometry(pass, entry.vertices());
                    if (gpuCommands) pass.drawIndirect(frame.gpuFrame().orderedCommands().slice((long) entry.instance() * COMMAND_BYTES, COMMAND_BYTES), 1);
                    else {
                        pass.setVertexBuffer(1, frame.stream().slice(
                                frame.commandBytes() + (long) entry.instance() * INSTANCE_BYTES, INSTANCE_BYTES));
                        pass.setVertexBuffer(2, transitions.buffer().slice(transitions.offset() + entry.instance() * (long) TRANSITION_BYTES, TRANSITION_BYTES));
                        pass.draw(entry.vertexCount(), 1, entry.firstVertex(), 0);
                    }
                    drawCalls++;
                }
            } else for (int batchIndex = 0; batchIndex < frame.batches().size(); batchIndex++) {
                Batch batch = frame.batches().get(batchIndex);
                int passMask = surface == SurfacePass.OPAQUE || surface == SurfacePass.PRE_DEPTH
                        || surface == SurfacePass.OPAQUE_HDR || surface == SurfacePass.PRE_DEPTH_HDR ? 1 : 2;
                if ((batch.layerMask() & passMask) == 0) continue;
                bindGeometry(pass, batch.vertices());
                if (useMeshShader && gpuVisibility.drawMeshBatch(frame.gpuFrame(), pass,
                        surface == SurfacePass.PRE_DEPTH, batchIndex, batch.first(), batch.count(), frame.stream())) {
                    meshBound = true;
                    drawCalls++;
                    continue;
                }
                if (gpuCommands && gpuVisibility.drawCount(frame.gpuFrame(), pass, batchIndex, batch.first(), batch.count(),indexedQuads)) {
                    drawCalls++;
                    // Translucent batches of a temporal frame include its late-stage parts in the same pass;
                    // its late opaque parts are drawn by drawLateOpaque after the late cull.
                    var gpu=frame.gpuFrame();
                    if(passMask==2&&gpu.lateDrawn&&!gpu.drawLate){
                        gpu.drawLate=true;
                        try{if(gpuVisibility.drawCount(gpu,pass,batchIndex,batch.first(),batch.count(),indexedQuads))drawCalls++;}
                        finally{gpu.drawLate=false;}
                    }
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
                    var batchParts = frame.layout().get(batchIndex).parts();
                    var batchInstances = frame.instances();
                    for (int i = batch.first(); i < batch.first() + batch.count(); i++) {
                        LayoutPart geometry = !batchParts.isEmpty() ? batchParts.get(i - batch.first())
                                : (i < batchInstances.size() ? (batchInstances == stableInstances ? getLiveInstance(i) : batchInstances.get(i)) : null);
                        if (geometry==null || !gpuCommands && !cpuSelected(frame, frame.frameNodes().get(geometry.nodeIndex()), fallbackFrustum)) continue;
                        if (canIndirect) {
                            pass.drawIndirect(commandSource.slice((long) i * COMMAND_BYTES, COMMAND_BYTES), 1);
                        } else {
                            pass.setVertexBuffer(1, frame.stream().slice(
                                    frame.commandBytes() + (long) i * INSTANCE_BYTES, INSTANCE_BYTES));
                            pass.setVertexBuffer(2, transitions.buffer().slice(transitions.offset() + i * (long) TRANSITION_BYTES, TRANSITION_BYTES));
                            pass.draw(geometry.vertexCount(), 1, geometry.firstVertex(), 0);
                        }
                        drawCalls++;
                    }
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
            if (surface != SurfacePass.OPAQUE && surface != SurfacePass.PRE_DEPTH
                    && surface != SurfacePass.OPAQUE_HDR && surface != SurfacePass.PRE_DEPTH_HDR)
                renderedTranslucentQuads = frame.translucentQuads();
            frameFingerprint = null;
            fingerprintFrame = frame;
        } finally {
            if (meshBound) gpuVisibility.restoreMeshPass(pass);
            pass.popDebugGroup();
            if (timing != null) timing.endGraphics(pass, timingStage);
        }
        // Supplied game passes remain owned by Minecraft. Only the post-compute
        // LOAD continuation created by draw() is closed by FarField.
    }

    private GpuBufferSlice bindCommonSurfaceState(RenderPass pass, PreparedFrame frame, SurfacePass surface,
            ShaderPackBridge.Program program, boolean gpuCommands, boolean ssaoActive, boolean indexedQuads) {
        var mc = Minecraft.getInstance();
        var atlas = mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
        var samplerCache = RenderSystem.getSamplerCache();
        bindCommonSurfaceUniforms(pass, frame, surface, program, ssaoActive,
                atlas.getTextureView(), terrainSampler(),
                samplerCache.getClampToEdge(FilterMode.NEAREST, true),
                mc.gameRenderer.levelLightmap(),
                samplerCache.getClampToEdge(FilterMode.LINEAR));
        return bindCommonSurfaceBuffers(pass, frame, gpuCommands, indexedQuads);
    }

    private GpuBuffer disabledAoBuffer() {
        if (disabledAo == null) disabledAo = VulkanSsao.createDisabledData();
        return disabledAo;
    }

    private void bindCommonSurfaceUniforms(RenderPass pass, PreparedFrame frame, SurfacePass surface,
            ShaderPackBridge.Program program, boolean ssaoActive,
            GpuTextureView blockAtlasView, GpuSampler blockSampler, GpuSampler bakedSampler,
            GpuTextureView lightmapView, GpuSampler lightmapSampler) {
        if (pagedGeometry != null) pagedGeometry.resetBindings();
        RenderSystem.bindDefaultUniforms(pass);
        pass.setUniform("DynamicTransforms", frame.transform());
        // RenderPearl texel-buffer bindings require the entire buffer, not a slice.
        pass.setUniform("SectionReadiness", frame.readiness());
        if (UNIFORM_CAMERA) pass.setUniform("LodCamera", frame.readiness().slice(0, 32));
        pass.setUniform("MaterialFaces", frame.materials());
        pass.setUniform("ExtraLayers", materials.extraBuffer());
        pass.setUniform("LodAo", ssaoActive ? ssao.data(true) : disabledAoBuffer());
        if (surface == SurfacePass.OPAQUE_HDR || surface == SurfacePass.PRE_DEPTH_HDR || surface == SurfacePass.TRANSLUCENT_HDR)
            pass.setUniform("DistantFrame", activeCameraDistantFrameSlice != null ? activeCameraDistantFrameSlice : distantFrameUniform.slice());
        pass.setUniform("BlockAtlas", blockAtlasView, blockSampler);
        pass.setUniform("ModelBakeAtlas", materials.bakedTexture(), bakedSampler);
        pass.setUniform("Lightmap", lightmapView, lightmapSampler);
        if (program != null) program.bind().accept(pass);
    }

    private GpuBufferSlice bindCommonSurfaceBuffers(RenderPass pass, PreparedFrame frame,
            boolean gpuCommands, boolean indexedQuads) {
        if (indexedQuads) gpuVisibility.bindQuadIndices(pass, frame.gpuFrame());
        // OIT passes already carry DepthBoundsSampler/Coeff bindings from
        // OitRenderPassProvider; retain those game-owned targets and passes.
        pass.setVertexBuffer(1, frame.stream().slice(frame.commandBytes(), frame.instanceBytes()));
        GpuBufferSlice transitions = gpuCommands ? frame.gpuFrame().transitions().slice()
                : frame.stream().slice(frame.commandBytes() + frame.instanceBytes(), frame.instanceBytes() / INSTANCE_BYTES * (long) TRANSITION_BYTES);
        pass.setVertexBuffer(2, transitions);
        return transitions;
    }

    private static int runEarlyZStages(VulkanVisibility.Frame gpu, boolean foldCachedLate,
            java.util.function.IntSupplier drawStage) {
        int count = drawStage.getAsInt();
        if (foldCachedLate && gpu != null) {
            gpu.drawLate = true;
            try {
                count += drawStage.getAsInt();
            } finally {
                gpu.drawLate = false;
            }
        }
        return count;
    }

    private int drawPackVisSolidStage(PreparedFrame frame, RenderPass pass, String meshSource, boolean packMeshSolid) {
        int count = 0;
        GpuBuffer lastBank = null;
        for (int batchIndex = 0; batchIndex < frame.batches().size(); batchIndex++) {
            Batch batch = frame.batches().get(batchIndex);
            if ((batch.layerMask() & 1) == 0) continue;
            lastBank = bindGeometryIfChanged(pass, lastBank, batch.vertices());
            if (packMeshSolid && gpuVisibility.drawPackMeshSplit(
                    frame.gpuFrame(), pass, meshSource, true, true,
                    activePackColorVkFormat, activePackDepthVkFormat,
                    batchIndex, batch.first(), batch.count(), frame.stream(), frame.commandBytes())) {
                count++;
            } else if (gpuVisibility.drawPackIndexedVisSplit(
                    frame.gpuFrame(), pass, meshSource,
                    activePackDepthVkFormat, batchIndex, batch.first(), batch.count(),
                    frame.stream(), frame.commandBytes())) {
                count++;
            }
        }
        return count;
    }

    private int drawSplitSurfaceStage(PreparedFrame frame, RenderPass pass, boolean solid, boolean usePackMesh,
            boolean useNativeSolidMesh, boolean preDepth, String meshSource, boolean[] usedMeshOut) {
        int count = 0;
        GpuBuffer lastBank = null;
        for (int batchIndex = 0; batchIndex < frame.batches().size(); batchIndex++) {
            Batch batch = frame.batches().get(batchIndex);
            if ((batch.layerMask() & 1) == 0) continue;
            lastBank = bindGeometryIfChanged(pass, lastBank, batch.vertices());
            if (usePackMesh && gpuVisibility.drawPackMeshSplit(
                    frame.gpuFrame(), pass, meshSource, solid,
                    activePackColorVkFormat, activePackDepthVkFormat,
                    batchIndex, batch.first(), batch.count(), frame.stream(), frame.commandBytes())) {
                usedMeshOut[0] = true;
                count++;
            } else if (solid && useNativeSolidMesh && gpuVisibility.drawNativeSolidMeshSplit(
                    frame.gpuFrame(), pass, preDepth, batchIndex, frame.stream(), frame.commandBytes())) {
                usedMeshOut[0] = true;
                count++;
            } else if (gpuVisibility.drawIndexedSplit(frame.gpuFrame(), pass, batchIndex, batch.first(), batch.count(), solid)) {
                count++;
            }
        }
        return count;
    }

    private int drawPackVisCutoutStage(PreparedFrame frame, RenderPass pass, String meshSource, boolean packMeshSolid) {
        int count = 0;
        GpuBuffer lastBank = null;
        for (int batchIndex = 0; batchIndex < frame.batches().size(); batchIndex++) {
            Batch batch = frame.batches().get(batchIndex);
            if ((batch.layerMask() & 1) == 0) continue;
            lastBank = bindGeometryIfChanged(pass, lastBank, batch.vertices());
            if (packMeshSolid && gpuVisibility.drawPackMeshCutoutVisSplit(
                    frame.gpuFrame(), pass, meshSource,
                    activePackColorVkFormat, activePackDepthVkFormat,
                    batchIndex, frame.stream(), frame.commandBytes())) {
                count++;
            } else if (gpuVisibility.drawPackIndexedCutoutVisSplit(
                    frame.gpuFrame(), pass, meshSource,
                    activePackDepthVkFormat, batchIndex, batch.first(), batch.count(),
                    frame.stream(), frame.commandBytes())) {
                count++;
            } else {
                return -1;
            }
        }
        return count;
    }

    private int drawSplitCutoutStage(PreparedFrame frame, RenderPass pass) {
        int count = 0;
        GpuBuffer lastBank = null;
        for (int batchIndex = 0; batchIndex < frame.batches().size(); batchIndex++) {
            Batch batch = frame.batches().get(batchIndex);
            if ((batch.layerMask() & 1) == 0) continue;
            lastBank = bindGeometryIfChanged(pass, lastBank, batch.vertices());
            if (gpuVisibility.drawIndexedCutout(frame.gpuFrame(), pass, batchIndex, batch.first(), batch.count())) {
                count++;
            }
        }
        return count;
    }

    private GpuBuffer bindGeometryIfChanged(RenderPass pass, GpuBuffer lastBank, GpuBuffer vertices) {
        if (vertices == lastBank) return lastBank;
        bindGeometry(pass, vertices);
        return vertices;
    }

    private void bindGeometry(RenderPass pass, GpuBuffer vertices) {
        if (GEOMETRY_MODE == GeometryMode.COMPACT) {
            pass.setVertexBuffer(0, null);
            if(PAGED)pagedGeometry.bind(pass,vertices);else pass.setUniform("QuadRecords", vertices);
        } else pass.setVertexBuffer(0, vertices.slice());
    }

    private static boolean cpuSelected(PreparedFrame frame, FrameNode node, Frustum fallbackFrustum) {
        if (fallbackFrustum == null) return node.cpuSelected();
        return frame.activeCut().contains(node.resident().tile().key())
                && fallbackFrustum.isVisible(node.resident().bounds().move(node.x(), node.y(), node.z()));
    }

    private static List<ClassicDraw> classicDraws(PreparedFrame frame, Frustum fallbackFrustum) {
        List<ClassicDraw> draws = new ArrayList<>();
        Matrix4f view = frame.view();
        for (int batchIndex = 0; batchIndex < frame.layout().size(); batchIndex++) {
            LayoutBatch group = frame.layout().get(batchIndex);
            if((group.key().layerMask()&2)==0)continue;
            int instance = frame.batches().get(batchIndex).first();
            for (LayoutPart geometry : group.parts()) {
                if(geometry==null){instance++;continue;}
                MeshPart part = geometry.part();
                if ((part.layerMask() & 2) != 0) {
                    FrameNode node = frame.frameNodes().get(geometry.nodeIndex());
                    double centerX = node.x() - frame.cameraX() + part.centerX();
                    double centerY = node.y() - frame.cameraY() + part.centerY();
                    double centerZ = node.z() - frame.cameraZ() + part.centerZ();
                    double depth = -(view.m02() * centerX + view.m12() * centerY + view.m22() * centerZ + view.m32());
                    draws.add(new ClassicDraw(group.key().vertices(), geometry.vertexCount(), geometry.firstVertex(),
                            instance, cpuSelected(frame, node, fallbackFrustum), depth));
                }
                instance++;
            }
        }
        draws.sort(Comparator.comparingDouble(ClassicDraw::depth).reversed());
        return draws;
    }

    /**
     * Far-to-near by squared distance from an origin near the camera. The key ignores rotation, so
     * turning in place keeps the order. Once the camera is farther than farfield.alphaResortBlocks
     * from the origin, a worker sorts an immutable layout snapshot; until it lands, layout edits
     * stay incremental against the old origin. Only the first frame after a reset sorts here.
     */
    private TranslucencyPlan orderedTranslucency(PreparedFrame frame) {
        if(Boolean.getBoolean("farfield.disableSparseAlpha"))return legacyOrderedTranslucency(frame);
        int capacity=stableSlots.bucketCapacity();
        boolean adopted=false;
        if(alphaSortJob!=null&&alphaSortJob.isDone()) {
            AlphaSort sorted=null;
            try{sorted=alphaSortJob.join();}
            catch(RuntimeException error){FarField.LOGGER.warn("FarField background alpha order failed; keeping the previous order",error);}
            alphaSortJob=null;
            // A reset replaces alphaOrder, so a result for an older index or slot layout is dropped.
            if(sorted!=null&&sorted.target()==alphaOrder&&sorted.capacity()==capacity&&sparseAlphaValid&&orderedTranslucencyOptimizations) {
                alphaOrder.adopt(sorted.order());indexedAlphaLayout=sorted.layout();
                alphaOriginX=sorted.x();alphaOriginY=sorted.y();alphaOriginZ=sorted.z();adopted=true;alphaBackgroundSorts++;
            }
        }
        double mx=frame.cameraX()-alphaOriginX,my=frame.cameraY()-alphaOriginY,mz=frame.cameraZ()-alphaOriginZ;
        double distSq=mx*mx+my*my+mz*mz;
        long nowNs=System.nanoTime();
        boolean moved=(motionActive()&&translucentPlan!=null)
                ?(distSq>=ALPHA_RESORT_SQUARED*4.0&&(nowNs-lastAlphaSortNanos)>=100_000_000L)
                :(distSq>=ALPHA_RESORT_SQUARED);
        boolean snapshots=frame.layout() instanceof SceneList<LayoutBatch>&&frame.frameNodes() instanceof SceneList<FrameNode>;
        if(!sparseAlphaValid||!orderedTranslucencyOptimizations||moved&&!snapshots) {
            lastAlphaSortNanos=nowNs;
            var sorted=sortAlpha(alphaOrder,frame.layout(),frame.frameNodes(),frame.cameraX(),frame.cameraY(),frame.cameraZ(),capacity);
            indexedAlphaLayout=frame.layout();sparseAlphaValid=true;alphaSortJob=null;
            alphaOriginX=sorted.x();alphaOriginY=sorted.y();alphaOriginZ=sorted.z();
            return alphaPlan(frame,alphaOrder.adopt(sorted.order()),capacity);
        }
        if(alphaSortJob==null&&moved) {
            lastAlphaSortNanos=nowNs;
            var target=alphaOrder;var layout=frame.layout();var nodes=frame.frameNodes();
            double x=frame.cameraX(),y=frame.cameraY(),z=frame.cameraZ();
            if(alphaSorter==null)alphaSorter=java.util.concurrent.Executors.newSingleThreadExecutor(task->{
                var thread=new Thread(task,"FarField alpha order");thread.setDaemon(true);thread.setPriority(Thread.NORM_PRIORITY-1);return thread;});
            alphaSortJob=java.util.concurrent.CompletableFuture.supplyAsync(()->sortAlpha(target,layout,nodes,x,y,z,capacity),alphaSorter);
        }
        if(!adopted&&indexedAlphaLayout==frame.layout()&&translucentPlan!=null){translucentPlanHits++;return translucentPlan;}
        boolean[] changed={adopted};
        for(int i=0;i<Math.max(indexedAlphaLayout.size(),frame.layout().size());i++) {
            LayoutBatch before=i<indexedAlphaLayout.size()?indexedAlphaLayout.get(i):null;
            LayoutBatch now=i<frame.layout().size()?frame.layout().get(i):null;
            if(!alphaBatch(before))before=null;if(!alphaBatch(now))now=null;
            if(before==now)continue;
            int first=i*capacity;List<LayoutPart> oldParts=before==null?SceneList.empty():before.parts();
            if(now==null) {
                forChangedParts(oldParts,SceneList.empty(),local->changed[0]|=alphaOrder.remove(first+local));
            } else {
                if(before==null||!before.key().equals(now.key()))changed[0]=true;
                List<LayoutPart> parts=now.parts();
                forChangedParts(parts,oldParts,local->{
                    LayoutPart part=local<parts.size()?parts.get(local):null;
                    if(part==null||(part.part().layerMask()&2)==0){changed[0]|=alphaOrder.remove(first+local);return;}
                    changed[0]|=alphaOrder.put(first+local,alphaKey(frame.frameNodes().get(part.nodeIndex()),part.part(),alphaOriginX,alphaOriginY,alphaOriginZ));
                });
            }
        }
        indexedAlphaLayout=frame.layout();
        if(!changed[0]&&translucentPlan!=null){translucentPlanHits++;return translucentPlan;}
        return alphaPlan(frame,alphaOrder.instances(),capacity);
    }
    private static double alphaKey(FrameNode node,MeshPart mesh,double x,double y,double z) {
        double dx=node.x()-x+mesh.centerX(),dy=node.y()-y+mesh.centerY(),dz=node.z()-z+mesh.centerZ();
        return dx*dx+dy*dy+dz*dz;
    }
    /** Reads only immutable layout and node snapshots, so it may run on the alpha order worker. */
    private static AlphaSort sortAlpha(SparseDepthOrder target,List<LayoutBatch> layout,List<FrameNode> nodes,
                                       double x,double y,double z,int capacity) {
        int[] count={0};
        for(var group:layout)if(alphaBatch(group))forPresentParts(group.parts(),(part,local)->{if((part.part().layerMask()&2)!=0)count[0]++;});
        int[] slots=new int[count[0]];double[] keys=new double[count[0]];int[] cursor={0};
        for(int i=0;i<layout.size();i++) {
            LayoutBatch group=layout.get(i);if(!alphaBatch(group))continue;
            int first=i*capacity;
            forPresentParts(group.parts(),(part,local)->{
                if((part.part().layerMask()&2)==0)return;
                slots[cursor[0]]=first+local;keys[cursor[0]++]=alphaKey(nodes.get(part.nodeIndex()),part.part(),x,y,z);
            });
        }
        return new AlphaSort(target,layout,capacity,x,y,z,SparseDepthOrder.sort(slots,keys,count[0]));
    }
    private static void forPresentParts(List<LayoutPart> parts,java.util.function.ObjIntConsumer<LayoutPart> action) {
        if(parts instanceof SceneList<LayoutPart> scene){scene.forEachPresent(action);return;}
        for(int i=0;i<parts.size();i++){var part=parts.get(i);if(part!=null)action.accept(part,i);}
    }
    private TranslucencyPlan alphaPlan(PreparedFrame frame,int[] instances,int capacity) {
        var batches=new ArrayList<Batch>();
        GpuBuffer[] banks=new GpuBuffer[frame.layout().size()];
        for(int i=0;i<banks.length;i++)if(alphaBatch(frame.layout().get(i)))banks[i]=frame.layout().get(i).key().vertices();
        for(int first=0;first<instances.length;) {
            GpuBuffer bank=banks[instances[first]/capacity];int end=first+1;
            while(end<instances.length&&banks[instances[end]/capacity]==bank)end++;
            batches.add(new Batch(bank,first,end-first,2));first=end;
        }
        translucentPlanBuilds++;
        return translucentPlan=new TranslucencyPlan(new Matrix4f(frame.view()),frame.cameraX(),frame.cameraY(),frame.cameraZ(),instances,List.copyOf(batches),false);
    }
    private static boolean alphaBatch(LayoutBatch batch){return batch!=null&&batch.key()!=null&&(batch.key().layerMask()&2)!=0;}
    private static void forChangedParts(List<LayoutPart> now,List<LayoutPart> before,java.util.function.IntConsumer changed) {
        if(now instanceof SceneList<LayoutPart> scene)scene.changesFrom(before,changed);
        else for(int i=0;i<Math.max(now.size(),before.size());i++)if((i<now.size()?now.get(i):null)!=(i<before.size()?before.get(i):null))changed.accept(i);
    }
    /** Original whole-list sort retained for controlled comparisons and diagnosis. */
    private TranslucencyPlan legacyOrderedTranslucency(PreparedFrame frame) {
        sparseAlphaValid=false;
        if (orderedTranslucencyOptimizations && translucentPlan != null && legacyAlphaLayout==frame.layout()
                &&legacyAlphaCut==frame.activeCut()&&translucentPlan.matches(frame)) {
            translucentPlanHits++;
            return translucentPlan;
        }
        int count=0;
        for(var group:frame.layout())if((group.key().layerMask()&2)!=0)
            for(var geometry:group.parts())if(geometry!=null&&(geometry.part().layerMask()&2)!=0)count++;
        double[] depths=new double[count];
        int[] sourceInstances=new int[count];
        GpuBuffer[] verticesByPart=new GpuBuffer[count];
        int cursor=0;Matrix4f view=frame.view();
        for(int batch=0;batch<frame.layout().size();batch++) {
            var group=frame.layout().get(batch);if((group.key().layerMask()&2)==0)continue;
            int instance=frame.batches().get(batch).first();
            for(var geometry:group.parts()) {
                if(geometry!=null&&(geometry.part().layerMask()&2)!=0) {
                    var node=frame.frameNodes().get(geometry.nodeIndex());var part=geometry.part();
                    double x=node.x()-frame.cameraX()+part.centerX();
                    double y=node.y()-frame.cameraY()+part.centerY();
                    double z=node.z()-frame.cameraZ()+part.centerZ();
                    depths[cursor]=-(view.m02()*x+view.m12()*y+view.m22()*z+view.m32());
                    sourceInstances[cursor]=instance;verticesByPart[cursor]=group.key().vertices();cursor++;
                }
                instance++;
            }
        }
        int[] order=DepthOrder.farToNear(depths),instances=new int[count];
        List<Batch> batches = new ArrayList<>();
        for (int first = 0; first < count;) {
            GpuBuffer vertices = verticesByPart[order[first]];
            int end = first;
            do { instances[end] = sourceInstances[order[end]]; end++; }
            while (end < count && verticesByPart[order[end]] == vertices);
            batches.add(new Batch(vertices, first, end - first, 2));
            first = end;
        }
        translucentPlanBuilds++;
        legacyAlphaLayout=frame.layout();legacyAlphaCut=frame.activeCut();
        translucentPlan = new TranslucencyPlan(new Matrix4f(frame.view()), frame.cameraX(), frame.cameraY(), frame.cameraZ(),
                instances, List.copyOf(batches),false);
        return translucentPlan;
    }

    private TranslucencyPlan sortedOnGpu(PreparedFrame frame) {
        if(!GPU_SORT||!orderedTranslucencyOptimizations||!gpuVisibility.supportsSubmissions())return null;
        // The default CPU order is by distance and survives turning; alternating it with this
        // view-depth order would make overlapping water pop when the camera stops.
        if(!Boolean.getBoolean("farfield.disableSparseAlpha"))return null;
        // A stationary camera amortizes the CPU order once; the cheap existing gather
        // still consumes this frame's visibility. Moving/turning cameras use GPU keys.
        boolean stationary=previousTransparencyView!=null&&previousTransparencyView.equals(frame.view())
                &&previousTransparencyX==frame.cameraX()&&previousTransparencyY==frame.cameraY()&&previousTransparencyZ==frame.cameraZ();
        if(previousTransparencyView==null)previousTransparencyView=new Matrix4f(frame.view());else previousTransparencyView.set(frame.view());
        previousTransparencyX=frame.cameraX();previousTransparencyY=frame.cameraY();previousTransparencyZ=frame.cameraZ();
        if(stationary)return null;
        if(gpuTranslucencyPlan==null||gpuTranslucencyPlan.layout()!=frame.layout()) {
            GpuBuffer token=null;int count=0;boolean singleBank=true;
            for(var group:frame.layout())for(var geometry:group.parts())if(geometry!=null&&(geometry.part().layerMask()&2)!=0) {
                if(token==null)token=group.key().vertices();else if(token!=group.key().vertices())singleBank=false;
                count++;
            }
            // Cross-bank alpha order requires intervening binds; retain the exact CPU route.
            byte[] centers=singleBank&&VulkanSubmission.sortSize(count)?new byte[count*32]:null;
            if(centers!=null) {
                ByteBuffer b=ByteBuffer.wrap(centers).order(ByteOrder.nativeOrder());
                for(int batch=0;batch<frame.layout().size();batch++) {
                    int instance=frame.batches().get(batch).first();
                    for(var geometry:frame.layout().get(batch).parts()) {
                        if(geometry!=null&&(geometry.part().layerMask()&2)!=0) {
                            var n=frame.frameNodes().get(geometry.nodeIndex());var p=geometry.part();
                            b.putInt(n.x()).putInt(n.y()).putInt(n.z()).putInt(instance)
                                    .putFloat(p.centerX()).putFloat(p.centerY()).putFloat(p.centerZ()).putFloat(0);
                        }
                        instance++;
                    }
                }
            }
            var plan=centers==null?null:new TranslucencyPlan(null,0,0,0,
                    null,List.of(new Batch(token,0,count,2)),true);
            gpuTranslucencyPlan=new GpuTranslucencyPlan(frame.layout(),centers,count,plan);
        }
        var p=gpuTranslucencyPlan;
        return p.centers()!=null&&gpuVisibility.sortTranslucency(frame.gpuFrame(),p.centers(),p.count(),frame.view())?p.plan():null;
    }

    /**
     * farfield.shadowCasterLevel (read per rebuild, default 2, 0 = off): distant shadow casters finer than this level draw their
     * GPU-ready ancestor at that level instead. Shadow casters lie beyond the native radius and are drawn in every
     * direction around the camera, while moving the cut there grows 26-39% finer, and their shadows are far smaller on
     * screen than the terrain itself. Siblings share the ancestor, so no surface is cast twice. Level 2 (4-block cells)
     * halved distant shadow GPU while moving (0.47 -> 0.24 ms) with no visible change at noon or low sun; level 3
     * cast more, since its ancestors are less often ready.
     */
    private Set<LodNodeKey> shadowCut(Set<LodNodeKey> cut,int level) {
        if(level<=0){shadowSource=null;shadowPicks.clear();shadowPickCounts.clear();shadowCutSet=SceneSet.empty();return cut;}
        SceneSet<LodNodeKey> source=SceneSet.copyOf(cut);
        // Edit the persistent set through the cut's own changes: a rebuilt set shares no structure with the last one, so
        // the caster diff below walked every node, and while terrain streams the cut changes almost every frame.
        long now=System.nanoTime();
        boolean refresh=shadowSource==null||shadowSourceLevel!=level
                ||shadowReadyKeys!=gpuReadyKeys&&now-shadowRefreshNanos>2_000_000_000L;
        if(refresh){
            // Ancestors can become ready, or be evicted, without the cut changing: re-pick all, at most every 2 s.
            shadowPicks.clear();shadowPickCounts.clear();
            for(LodNodeKey key:source)addShadowPick(key,level);
            for(LodNodeKey key:List.copyOf(shadowCutSet))if(!shadowPickCounts.containsKey(key))shadowCutSet=shadowCutSet.without(key);
            for(LodNodeKey key:shadowPickCounts.keySet())if(!shadowCutSet.contains(key))shadowCutSet=shadowCutSet.with(key);
            shadowReadyKeys=gpuReadyKeys;shadowRefreshNanos=now;shadowSourceLevel=level;
        } else if(source!=shadowSource) {
            source.changesFrom(shadowSource,(key,present)->{
                if(present){if(addShadowPick(key,level))shadowCutSet=shadowCutSet.with(shadowPicks.get(key));}
                else {
                    LodNodeKey pick=shadowPicks.remove(key);
                    if(pick!=null&&shadowPickCounts.merge(pick,-1,Integer::sum)==0){shadowPickCounts.remove(pick);shadowCutSet=shadowCutSet.without(pick);}
                }
            });
        }
        shadowSource=source;
        if(Boolean.getBoolean("farfield.validateGpuSubmissions")){
            // Same picks from scratch, against the readiness the incremental set last refreshed with.
            var expected=new HashSet<LodNodeKey>();
            for(LodNodeKey key:source)expected.add(shadowPicks.get(key));
            if(!expected.equals(new HashSet<>(shadowCutSet))||shadowPicks.size()!=source.size())
                throw new IllegalStateException("Incremental shadow cut differs: "+expected.size()+" vs "+shadowCutSet.size());
        }
        return shadowCutSet;
    }
    /** Records the caster for one cut node; true when its pick is newly cast. */
    private boolean addShadowPick(LodNodeKey key,int level){
        LodNodeKey pick=key;
        if(key.level()<level){
            LodNodeKey ancestor=key;while(ancestor.level()<level)ancestor=ancestor.parent();
            if(gpuReadyKeys.contains(ancestor)&&castsOpaque(ancestor))pick=ancestor;
        }
        LodNodeKey previous=shadowPicks.put(key,pick);
        if(previous!=null&&shadowPickCounts.merge(previous,-1,Integer::sum)==0)shadowPickCounts.remove(previous);
        return shadowPickCounts.merge(pick,1,Integer::sum)==1;
    }
    private SceneSet<LodNodeKey> shadowSource,shadowCutSet=SceneSet.empty();private Set<LodNodeKey> shadowReadyKeys;
    private long shadowRefreshNanos;private int shadowSourceLevel;
    private final Map<LodNodeKey,LodNodeKey> shadowPicks=new HashMap<>();private final Map<LodNodeKey,Integer> shadowPickCounts=new HashMap<>();
    private boolean castsOpaque(LodNodeKey key) {
        List<Integer> parts=stableSlots.owners().get(key);
        if(parts==null)return false;
        for(int instance:parts){LayoutPart geometry=getLiveInstance(instance);
            if(geometry!=null&&(geometry.part().layerMask()&1)!=0)return true;}
        return false;
    }
    private SceneList<VulkanSubmission.Caster> shadowCasters(PreparedFrame frame) {
        int casterLevel=Integer.getInteger("farfield.shadowCasterLevel",2);
        if(gpuShadowPlan!=null&&gpuShadowPlan.instances()==stableInstances&&gpuShadowSourceCut==frame.activeCut()&&gpuShadowLevel==casterLevel)
            return gpuShadowPlan.casters();
        gpuShadowSourceCut=frame.activeCut();gpuShadowLevel=casterLevel;
        SceneSet<LodNodeKey> cut=SceneSet.copyOf(shadowCut(frame.activeCut(),casterLevel));
        SceneList<VulkanSubmission.Caster> data=gpuShadowPlan==null?SceneList.empty():gpuShadowPlan.casters();
        BitSet dirty=new BitSet();
        stableInstances.changesFrom(gpuShadowPlan==null?SceneList.empty():gpuShadowPlan.instances(),dirty::set);
        cut.changesFrom(gpuShadowPlan==null?SceneSet.empty():gpuShadowPlan.cut(),(key,present)->{
            List<Integer> parts=stableSlots.owners().get(key);if(parts!=null)parts.forEach(dirty::set);
        });
        for(int instance=dirty.nextSetBit(0);instance>=0;instance=dirty.nextSetBit(instance+1)) {
            LayoutPart geometry=getLiveInstance(instance);
            VulkanSubmission.Caster caster=null;
            if(geometry!=null&&(geometry.part().layerMask()&1)!=0) {
                FrameNode node=frame.frameNodes()==stableFrameNodes?getLiveFrameNode(geometry.nodeIndex()):frame.frameNodes().get(geometry.nodeIndex());
                if(cut.contains(node.resident().tile().key())) {
                    AABB box=node.resident().bounds();
                    caster=new VulkanSubmission.Caster(box.minX+node.x(),box.minY+node.y(),box.minZ+node.z(),
                            box.maxX+node.x(),box.maxY+node.y(),box.maxZ+node.z());
                }
            }
            if(instance>=data.size()||!java.util.Objects.equals(data.get(instance),caster))data=data.with(instance,caster);
        }
        // farfield.shadowCasterStats (diagnostic, read per rebuild): caster nodes in the cut, and those also covered by
        // a caster ancestor (drawn twice into the light map), to compare static and moving frames.
        if(Boolean.getBoolean("farfield.shadowCasterStats")) {
            var casterKeys=new HashSet<LodNodeKey>();
            for(int instance=0;instance<data.size()&&instance<liveInstanceCount;instance++){
                LayoutPart geometry=getLiveInstance(instance);
                if(data.get(instance)!=null&&geometry!=null){
                    FrameNode node=frame.frameNodes()==stableFrameNodes?getLiveFrameNode(geometry.nodeIndex()):frame.frameNodes().get(geometry.nodeIndex());
                    casterKeys.add(node.resident().tile().key());
                }
            }
            int overlaps=0;
            for(var key:casterKeys)for(var a=key;a.level()<GpuHierarchy.ROOT_LEVEL;){a=a.parent();if(casterKeys.contains(a)){overlaps++;break;}}
            shadowCasterBuilds++;shadowCasterNodes+=casterKeys.size();shadowCasterOverlapNodes+=overlaps;shadowCasterCutNodes+=cut.size();
        }
        if(Boolean.getBoolean("farfield.validateGpuSubmissions")) {
            for(int batch=0;batch<frame.layout().size();batch++) {
                int instance=frame.batches().get(batch).first();
                var batchParts=frame.layout().get(batch).parts();
                if(!batchParts.isEmpty()) {
                    for(LayoutPart part:batchParts) {
                        VulkanSubmission.Caster expected=null;
                        if(part!=null&&(part.part().layerMask()&1)!=0) {
                            FrameNode node=frame.frameNodes()==stableFrameNodes?getLiveFrameNode(part.nodeIndex()):frame.frameNodes().get(part.nodeIndex());
                            AABB box=node.resident().bounds();
                            if(cut.contains(node.resident().tile().key()))expected=new VulkanSubmission.Caster(
                                    box.minX+node.x(),box.minY+node.y(),box.minZ+node.z(),box.maxX+node.x(),box.maxY+node.y(),box.maxZ+node.z());
                        }
                        if(!java.util.Objects.equals(expected,instance<data.size()?data.get(instance):null))
                            throw new IllegalStateException("Incremental caster differs at instance "+instance);
                        instance++;
                    }
                } else if(!frame.instances().isEmpty()) {
                    var instances=frame.instances();
                    int count=frame.batches().get(batch).count();
                    for(int k=0;k<count&&instance<instances.size();k++) {
                        LayoutPart part=instances==stableInstances?getLiveInstance(instance):instances.get(instance);
                        VulkanSubmission.Caster expected=null;
                        if(part!=null&&(part.part().layerMask()&1)!=0) {
                            FrameNode node=frame.frameNodes()==stableFrameNodes?getLiveFrameNode(part.nodeIndex()):frame.frameNodes().get(part.nodeIndex());
                            AABB box=node.resident().bounds();
                            if(cut.contains(node.resident().tile().key()))expected=new VulkanSubmission.Caster(
                                    box.minX+node.x(),box.minY+node.y(),box.minZ+node.z(),box.maxX+node.x(),box.maxY+node.y(),box.maxZ+node.z());
                        }
                        if(!java.util.Objects.equals(expected,instance<data.size()?data.get(instance):null))
                            throw new IllegalStateException("Incremental caster differs at instance "+instance);
                        instance++;
                    }
                }
            }
        }
        gpuShadowPlan=new GpuShadowPlan(stableInstances,cut,data);return data;
    }

    private static int firstVertex(MeshPart part){return PAGED?0:GEOMETRY_MODE.firstVertex(part.offset(),part.rectangle(),part.detailAttributes());}

    /** Instance bit 29 (shaders): a mesh-group owner, whose readiness mask spans two chunks per side at cell scale one. */
    private static final int GROUP_MASK_FLAG = 1 << 29;
    private static int instanceFlags(LodNodeKey key, MeshPart part) {
        return key.spanChunks() | (dev.farfield.lod.MeshGroups.isOwner(key) ? GROUP_MASK_FLAG : 0)
                | (part.rectangle() ? GeometryEncoder.RECTANGLE_FLAG : 0)
                | (part.detailAttributes() ? GeometryEncoder.DETAIL_ATTRIBUTES_FLAG : 0);
    }

    private UploadResult upload(RenderTile tile, GeometryPlanCache.Plan geometryPlan, ResidentMesh previous) {
        if(PAGED)return uploadPaged(tile,null);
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
            if (oldGeometryOverwritten && residents.get(tile.key()) == previous) {
                removeResident(tile.key());
                // A failed queued copy cannot be advertised as intact old geometry.
                // Propagate the GPU failure; do not silently switch encoding modes.
                retire(previous);
                pendingSceneUploads.put(tile.key(),tile);pendingUploads=true;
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

    /** Reclassification and cache misses are CPU jobs; the render owner supplies only a frozen layer map. */
    private void requestEncoding(RenderTile tile,int[] layers) {
        if(!tile.mesh().sourceAvailable()){missingCpuGeometrySink.accept(tile);return;}
        QuadMesh mesh=tile.mesh();long epoch=generation.get(),resource=MaterialResolver.generation();
        if(encodingRequests.containsKey(mesh))return;
        if(encodingRequests.size()>=dev.farfield.client.TerrainWorkExecutor.ENCODE_IN_FLIGHT){encodeRequestsFull++;return;}
        PackedGeometry resident=layers==null?prepackedGeometry.get(mesh):null;
        if(resident==null&&layers==null&&tile.artifact()!=null&&tile.artifact().resourceGeneration()==resource)
            resident=tile.artifact().geometry();
        final PackedGeometry compact=resident!=null&&!resident.uploadReady()?resident:null;
        long bytes=compact!=null?compact.expansionWorkBytes():1L*1024*1024+Math.max(dev.farfield.lod.VoxelMemory.estimatedBytes(mesh)*5,mesh.byteSize()*5L);
        var lease=dev.farfield.lod.selection.SnapshotLease.tryAcquire(encodingBytes,bytes);
        if(lease==null){encodeRequestsNoLease++;return;}
        long request=++encodingSequence;
        encodingRequests.put(mesh,request);
        boolean accepted=dev.farfield.client.TerrainWorkExecutor.tryExecuteEncoding(()->{
            PackedGeometry packed=null;Throwable failure=null;
            long started=dev.farfield.diagnostics.PerformanceMetrics.start();
            try {
                if(epoch==generation.get()&&resource==MaterialResolver.generation()) {
                    if(compact!=null)packed=compact.prepareForUpload();
                    else try(var source=mesh.openSource(lease)) {
                        packed=(layers==null?PackedGeometry.pack(mesh):PackedGeometry.packWithLayers(mesh,layers)).prepareWithResidentCopy();
                    }
                }
            }catch(Throwable error){failure=error;}
            finally{dev.farfield.diagnostics.PerformanceMetrics.end(dev.farfield.diagnostics.PerformanceMetrics.Stage.GEOMETRY_ENCODE,started);}
            synchronized(encodingLock) {
                if(closed||epoch!=generation.get()||resource!=MaterialResolver.generation()){lease.close();return;}
                encodedResults.addLast(new EncodedResult(tile,packed,epoch,resource,request,lease,failure));
            }
        });
        if(!accepted){encodingRequests.remove(mesh);lease.close();encodeRequestsRejected++;}
    }
    private void drainEncodedResults() {
        for(;;) {
            EncodedResult result;synchronized(encodingLock){result=encodedResults.pollFirst();}
            if(result==null)return;
            QuadMesh mesh=result.tile().mesh();
            Long pending=encodingRequests.get(mesh);
            boolean requested=pending!=null&&pending.longValue()==result.request();
            if(requested)encodingRequests.remove(mesh);
            var source=input.tileMap().get(result.tile().key());
            if(!requested||result.generation()!=generation.get()||result.materials()!=MaterialResolver.generation()
                    ||(source==null?!(hotRestoreUploads&&prepackedGeometry.containsKey(mesh)):source.mesh()!=mesh)||result.packed()==null
                    ||!gpuDrivenMode()&&refinementAppliedRevision>=0&&preparedScene.hasNodes()&&!geometryDemandTargets.contains(result.tile().key())
                    ||residents.containsKey(result.tile().key())&&residents.get(result.tile().key()).sameSource(mesh)) {
                result.lease().close();encodedDiscards++;
                if(result.failure()!=null){backgroundEncodingFailures++;FarField.LOGGER.warn("Background geometry encoding failed",result.failure());}
                continue;
            }
            releasePrepacked(mesh);prepackedGeometry.put(mesh,result.packed());encodedLeases.put(mesh,result.lease());encodedOwners.put(mesh,result.tile().key());backgroundEncodedTiles++;
            if(!gpuDrivenMode())updateRefinementCost(result.tile());
        }
    }
    private void releasePrepacked(QuadMesh mesh) {
        prepackedGeometry.remove(mesh);encodedOwners.remove(mesh);var lease=encodedLeases.remove(mesh);if(lease!=null)lease.close();
    }
    private void clearEncodedResults() {
        encodingRequests.clear();encodedLeases.values().forEach(dev.farfield.lod.selection.SnapshotLease::close);encodedLeases.clear();encodedOwners.clear();
        synchronized(encodingLock){EncodedResult result;while((result=encodedResults.pollFirst())!=null)result.lease().close();}
    }

    private UploadResult uploadPaged(RenderTile tile,PackedGeometry cached) {
        if(pagedGeometry==null)pagedGeometry=new PagedGeometryStore(maxArenaBytes,VulkanGeometryLimits.pageBytes(GeometryMode.COMPACT));
        QuadMesh mesh=tile.mesh();PackedGeometry packed=cached;int[] ids=null,idLayers=null;
        if(packed!=null){
            String[] keys=mesh.materialKeys();ids=new int[keys.length*8];idLayers=new int[keys.length*8];boolean layerChanged=false;
            for(var material:packed.usedMaterials()){
                int local=material.token()>>>3,face=material.token()&7;
                if(local==0||local>=keys.length||face>5)throw new IllegalArgumentException("Invalid hot material token");
                int id=materials.resolve(keys[local],face);
                int layer=materials.layer(id);
                ids[material.token()]=id;
                idLayers[material.token()]=layer;
                layerChanged|=(layer==2)!=(material.layer()==2);
            }
            if(layerChanged){
                geometryEncodingDeferred=true;
                // This ready upload cannot be used with the new layer classification. Release its
                // expansion before reserving the replacement, so a full work budget cannot deadlock.
                releasePrepacked(mesh);
                requestEncoding(tile,idLayers);packedLayerRemapTiles++;packedLayerRemapQuads+=mesh.quadCount();return null;
            }
        }
        if(packed==null){geometryEncodingDeferred=true;requestEncoding(tile,null);return null;}
        if(packed.bytes()>maxArenaBytes){budgetDeferrals++;return null;}
        var parts=new ArrayList<MeshPart>(packed.parts().size());boolean complete=false;
        try{
            for(var source:packed.parts()){
                var faces=source.opaqueFaceGroups();
                int size=source.bytes()+(faces==null?0:64),prefix=faces==null?0:OpaqueFaceGroups.HEADER_BYTES;
                var allocation=pagedGeometry.allocate(size,source.layerMask());
                if(allocation==null){budgetDeferrals++;return null;}
                var batch=new BatchKey(null,allocation.bank().token(),source.layerMask());
                parts.add(new MeshPart(null,allocation.range().offset()+prefix,source.quadCount(),size,
                        source.rectangle(),source.detailAttributes(),source.layerMask(),batch,source.centerX(),source.centerY(),source.centerZ(),GeometryInstanceHeader.encode(source),allocation,faces));
            }
            long totalPartBytes=0L;
            for(int i=0;i<parts.size();i++){
                var source=packed.parts().get(i);
                var target=parts.get(i);int prefix=target.faces()==null?0:OpaqueFaceGroups.HEADER_BYTES;
                totalPartBytes+=target.bytes();
                ByteBuffer upload=uploadScratch(target.bytes());
                long uploadAddr=MemoryUtil.memAddress(upload);
                if(prefix>0)MemoryUtil.memSet(uploadAddr,0,prefix);
                int tail=target.bytes()-prefix-source.bytes();
                if(tail>0)MemoryUtil.memSet(uploadAddr+prefix+source.bytes(),0,tail);
                ByteBuffer bytes=upload.slice(prefix,source.bytes()).order(ByteOrder.LITTLE_ENDIAN);
                source.copyTo(bytes);bytes.flip();
                if(ids!=null){
                    long baseAddr=uploadAddr+prefix;
                    int matCount=source.materialCount();
                    if(ByteOrder.nativeOrder()==ByteOrder.LITTLE_ENDIAN){
                        for(int q=0;q<matCount;q++){
                            long p=baseAddr+source.materialOffset(q);
                            int metadata=MemoryUtil.memGetInt(p),local=metadata&65535;
                            if(local!=0){int token=(local<<3)|((metadata>>>24)&7);MemoryUtil.memPutInt(p,MaterialTable.remapMetadata(metadata,ids[token],idLayers[token]));}
                        }
                    }else{
                        for(int q=0;q<matCount;q++){
                            int at=source.materialOffset(q),metadata=bytes.getInt(at),local=metadata&65535;
                            if(local!=0){int token=(local<<3)|((metadata>>>24)&7);bytes.putInt(at,MaterialTable.remapMetadata(metadata,ids[token],idLayers[token]));}
                        }
                    }
                }
                if(target.faces()!=null){
                    if(!source.faceOrdered())target.faces().reorder(bytes,source.format(),source.quadCount());
                    upload.putInt(0,target.faces().first()).putInt(4,target.faces().second()).putInt(8,target.faces().third());
                }
                pagedGeometry.write(target.paged(),upload);uploadedBytesTotal+=target.bytes();uploadCallsTotal++;
            }
            tile=resolvedGeometrySink.apply(tile,packed.residentForm());
            var b=mesh.bounds();var resident=new ResidentMesh(tile,List.copyOf(parts),
                    new AABB(b.minX(),b.minY(),b.minZ(),b.maxX(),b.maxY(),b.maxZ()),totalPartBytes,
                    packed.texturedQuads(),packed.detailQuads(),packed.cutoutQuads(),packed.translucentQuads());
            if(cached!=null){releasePrepacked(mesh);packedUsedTiles++;}
            allocatedArenaBytes=pagedGeometry.allocatedBytes();complete=true;return new UploadResult(resident,false);
        }finally{if(!complete)for(var part:parts)pagedGeometry.cancel(part.paged());}
    }

    /** Restore pre-encoded compact bytes, changing only local face IDs to this session's material table. */
    private UploadResult uploadPacked(RenderTile tile, PackedGeometry packed, ResidentMesh previous) {
        if(!packed.uploadReady()){geometryEncodingDeferred=true;requestEncoding(tile,null);return null;}
        if(PAGED)return uploadPaged(tile,packed);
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
                ByteBuffer source=part.readOnlyData();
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
                    source.copyTo(data);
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
            tile=resolvedGeometrySink.apply(tile,packed.residentForm());
            var bounds = mesh.bounds();
            var resident = new ResidentMesh(tile, List.copyOf(parts),
                    new AABB(bounds.minX(),bounds.minY(),bounds.minZ(),bounds.maxX(),bounds.maxY(),bounds.maxZ()),
                    packed.bytes(),packed.texturedQuads(),packed.detailQuads(),cutout,translucent);
            releasePrepacked(mesh);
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
                            source.copyTo(data);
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
        int capacity = 4 * 1024 * 1024;
        while (capacity < requiredBytes) {
            capacity *= 2;
        }
        if (frameStream != null) {
            frameStream.close();
            frameStream = null;
        }
        gpuFramePayloads.clear();
        shadowPlans.clear();
        frameStream = new PersistentRingBuffer(() -> "FarField indirect commands and tile instances",
                GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDIRECT_PARAMETERS
                        | GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER, capacity);
    }

    private void ensureReadinessStream(int requiredBytes) {
        if (readinessStream != null && readinessStream.size() >= requiredBytes) return;
        int capacity = 4 * 1024 * 1024;
        while (capacity < requiredBytes) capacity *= 2;
        if (readinessStream != null) {
            readinessStream.close();
            readinessStream = null;
        }
        gpuFramePayloads.clear();
        shadowPlans.clear();
        readinessStream = new PersistentRingBuffer(() -> "FarField native section readiness",
                GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_MAP_WRITE
                        |(UNIFORM_CAMERA?GpuBuffer.USAGE_UNIFORM:0), capacity);
    }

    /** Two texels shared by the vertex and fragment shaders; only this header changes as the camera moves. */
    private void writeReadinessHeader(ByteBuffer buffer, CameraRenderState camera, float radius) {
        nativeCoverageRadius = radius;
        buffer.order(ByteOrder.nativeOrder());
        int x = (int) Math.floor(camera.pos.x), y = (int) Math.floor(camera.pos.y), z = (int) Math.floor(camera.pos.z);
        buffer.putInt(0, x).putInt(4, y).putInt(8, z).putFloat(12, radius);
        buffer.putFloat(16, (float) (camera.pos.x - x)).putFloat(20, (float) (camera.pos.y - y))
                .putFloat(24, (float) (camera.pos.z - z)).putInt(28, VisibleDistance.packedOptions(renderDistanceBlocks,
                        Minecraft.getInstance().options.textureFiltering().get() == net.minecraft.client.TextureFilteringMethod.RGSS));
    }

    private void writeReadinessHeaderAddress(long addr, CameraRenderState camera, float radius) {
        nativeCoverageRadius = radius;
        int x = (int) Math.floor(camera.pos.x), y = (int) Math.floor(camera.pos.y), z = (int) Math.floor(camera.pos.z);
        MemoryUtil.memPutInt(addr, x);
        MemoryUtil.memPutInt(addr + 4L, y);
        MemoryUtil.memPutInt(addr + 8L, z);
        MemoryUtil.memPutFloat(addr + 12L, radius);
        MemoryUtil.memPutFloat(addr + 16L, (float) (camera.pos.x - x));
        MemoryUtil.memPutFloat(addr + 20L, (float) (camera.pos.y - y));
        MemoryUtil.memPutFloat(addr + 24L, (float) (camera.pos.z - z));
        MemoryUtil.memPutInt(addr + 28L, VisibleDistance.packedOptions(renderDistanceBlocks,
                Minecraft.getInstance().options.textureFiltering().get() == net.minecraft.client.TextureFilteringMethod.RGSS));
    }

    private void writeFullStream(long address, int instanceBytes, int transitionBytes) {
        MemoryUtil.memSet(address, 0, instanceBytes + transitionBytes);
        stableInstances.forEachPresent((part, slot) -> {
            if ((long) (slot + 1) * INSTANCE_BYTES <= instanceBytes) {
                frameInstanceWrites++;
                writeInstance(address + (long) slot * INSTANCE_BYTES, getLiveFrameNode(part.nodeIndex()), part);
            }
        });
    }

    private void writeGpuFramePayload(GpuBuffer stream,GpuBuffer readiness,CameraRenderState camera,
            float radius,int maskTexels,int instanceBytes,int transitionBytes) {
        GpuFramePayload previous=framePayloadCacheEnabled?gpuFramePayloads.get(stream):null;
        long geometryMoves=pagedGeometry==null||!GeometryInstanceAddress.ENABLED?0:pagedGeometry.movedBytes();
        var addresses=pagedGeometry==null||!GeometryInstanceAddress.ENABLED?null:pagedGeometry.addressSnapshot();
        long patchSeq = readinessPatchLog.sequence();
        if(previous!=null&&previous.readiness()!=readiness)previous=null;
        if(previous!=null&&previous.maskPatchSeq()!=patchSeq&&!readinessPatchLog.canReplay(previous.maskPatchSeq()))previous=null;
        if(addresses!=null){
            var indexed=indexedAddressParts;
            stableInstances.changesWithValues(indexed,(slot,old,now)->{
                if(old!=null&&old.part().paged()!=null){var allocation=old.part().paged();geometryAddressIndex.remove(allocation.bank(),allocation.range().offset(),allocation.range().bytes(),slot);}
                if(now!=null&&now.part().paged()!=null){var allocation=now.part().paged();geometryAddressIndex.add(allocation.bank(),allocation.range().offset(),allocation.range().bytes(),slot);}
            });
            indexedAddressParts=stableInstances;
        }
        boolean mirrored=framePayloadCacheEnabled&&PAYLOAD_IMAGE;
        if(mirrored)updatePayloadImage(maskTexels,instanceBytes,geometryMoves,addresses);
        if(previous==null&&mirrored) {
            // A new or regrown ring buffer copies the mirror instead of serializing every part and mask again.
            try(GpuBufferSlice.MappedView mapped=stream.slice(0,instanceBytes+transitionBytes).map(false,true)) {
                long address=MemoryUtil.memAddress(mapped.data());
                MemoryUtil.memCopy(payloadImage,address,instanceBytes);MemoryUtil.memSet(address+instanceBytes,0,transitionBytes);
            }
            try(GpuBufferSlice.MappedView mapped=readiness.slice(0,maskTexels*16L).map(false,true)) {
                MemoryUtil.memCopy(maskImage,MemoryUtil.memAddress(mapped.data()),maskTexels*16L);
                writeReadinessHeader(mapped.data(),camera,radius);
            }
            framePayloadFullWrites++;framePayloadImageCopies++;framePayloadWrites++;
        } else if (previous == null) {
            if (stream instanceof VulkanVisibility.NativeBuffer sNb && sNb.mappedAddress() != 0L) {
                writeFullStream(sNb.mappedAddress(), instanceBytes, transitionBytes);
            } else {
                try (GpuBufferSlice.MappedView mapped = stream.slice(0, instanceBytes + transitionBytes).map(false, true)) {
                    writeFullStream(MemoryUtil.memAddress(mapped.data()), instanceBytes, transitionBytes);
                }
            }
            if (readiness instanceof VulkanVisibility.NativeBuffer rNb && rNb.mappedAddress() != 0L) {
                writeReadinessHeaderAddress(rNb.mappedAddress(), camera, radius);
                stableFrameNodes.forEachPresent((node, idx) -> {
                    if (node.maskBase() != 0 && node.maskBase() + node.sectionMasks().length / 4 <= maskTexels) {
                        writeNodeMaskToNative(rNb, node);
                    }
                });
            } else {
                try (GpuBufferSlice.MappedView mapped = readiness.slice(0, maskTexels * 16L).map(false, true)) {
                    ByteBuffer masks = mapped.data().order(ByteOrder.nativeOrder());
                    writeReadinessHeader(masks, camera, radius);
                    IntBuffer masksInts = masks.asIntBuffer();
                    stableFrameNodes.forEachPresent((node, idx) -> {
                        if (node.maskBase() != 0 && node.maskBase() + node.sectionMasks().length / 4 <= maskTexels) {
                            writeNodeMask(masksInts, node);
                        }
                    });
                }
            }
            framePayloadFullWrites++;
            framePayloadWrites++;
        } else {
            boolean hasTexelPatches = previous.maskPatchSeq() != patchSeq;
            boolean sameTables = previous.instances() == stableInstances
                    && previous.nodes() == stableFrameNodes
                    && previous.geometryMoves() == geometryMoves
                    && previous.instanceBytes() == instanceBytes
                    && previous.maskTexels() == maskTexels;
            if (sameTables) {
                if (readiness instanceof VulkanVisibility.NativeBuffer rNb && rNb.mappedAddress() != 0L) {
                    long rAddr = rNb.mappedAddress();
                    writeReadinessHeaderAddress(rAddr, camera, radius);
                    if (hasTexelPatches) {
                        texelPatchesApplied += readinessPatchLog.replayToAddress(previous.maskPatchSeq(), maskTexels, rAddr);
                    }
                } else {
                    long readinessMapBytes = !hasTexelPatches ? READINESS_HEADER_TEXELS * 16L : maskTexels * 16L;
                    try (GpuBufferSlice.MappedView mapped = readiness.slice(0, readinessMapBytes).map(false, true)) {
                        ByteBuffer masks = mapped.data().order(ByteOrder.nativeOrder());
                        writeReadinessHeader(masks, camera, radius);
                        if (hasTexelPatches) {
                            texelPatchesApplied += readinessPatchLog.replayToBuffer(previous.maskPatchSeq(), maskTexels, masks.asIntBuffer());
                        }
                    }
                }
                if (!hasTexelPatches) {
                    framePayloadCacheHits++;
                    return;
                }
                framePayloadWrites++;
            } else {
                BitSet changedParts=payloadParts,changedMasks=payloadMasks;changedParts.clear();changedMasks.clear();
                payloadChanges(previous,geometryMoves,addresses,changedParts,changedMasks);
                // Each ring buffer keeps its own immutable snapshot. Skipped publications are diffed
                // against that slot, after its fence, so slot reuse cannot overwrite an in-flight frame.
                if(!changedParts.isEmpty()) {
                    if (stream instanceof VulkanVisibility.NativeBuffer sNb && sNb.mappedAddress() != 0L) {
                        long address = sNb.mappedAddress();
                        if (previous.instanceBytes() != instanceBytes) {
                            MemoryUtil.memSet(address + instanceBytes, 0, transitionBytes);
                        }
                        if (mirrored) copyPartsFromPayloadImage(address, changedParts, instanceBytes);
                        else writeParts(address, changedParts);
                    } else {
                        try(GpuBufferSlice.MappedView mapped=stream.slice(0,instanceBytes+transitionBytes).map(false,true)) {
                            long address=MemoryUtil.memAddress(mapped.data());
                            if(previous.instanceBytes()!=instanceBytes)
                                MemoryUtil.memSet(address+instanceBytes,0,transitionBytes);
                            if (mirrored) copyPartsFromPayloadImage(address, changedParts, instanceBytes);
                            else writeParts(address, changedParts);
                        }
                    }
                }
                if (readiness instanceof VulkanVisibility.NativeBuffer rNb && rNb.mappedAddress() != 0L) {
                    long rAddr = rNb.mappedAddress();
                    writeReadinessHeaderAddress(rAddr, camera, radius);
                    if (hasTexelPatches) {
                        texelPatchesApplied += readinessPatchLog.replayToAddress(previous.maskPatchSeq(), maskTexels, rAddr);
                    }
                    if (!changedMasks.isEmpty()) {
                        for (int index = changedMasks.nextSetBit(0); index >= 0; index = changedMasks.nextSetBit(index + 1)) {
                            writeNodeMaskToNative(rNb, getLiveFrameNode(index));
                        }
                    }
                } else {
                    long readinessMapBytes = (changedMasks.isEmpty() && !hasTexelPatches)
                            ? READINESS_HEADER_TEXELS * 16L : maskTexels * 16L;
                    try(GpuBufferSlice.MappedView mapped=readiness.slice(0,readinessMapBytes).map(false,true)) {
                        ByteBuffer masks=mapped.data().order(ByteOrder.nativeOrder());writeReadinessHeader(masks,camera,radius);
                        if (hasTexelPatches || !changedMasks.isEmpty()) {
                            IntBuffer masksInts = masks.asIntBuffer();
                            if (hasTexelPatches) {
                                texelPatchesApplied += readinessPatchLog.replayToBuffer(previous.maskPatchSeq(), maskTexels, masksInts);
                            }
                            if (!changedMasks.isEmpty()) {
                                for(int index=changedMasks.nextSetBit(0);index>=0;index=changedMasks.nextSetBit(index+1))
                                    writeNodeMask(masksInts,getLiveFrameNode(index));
                            }
                        }
                    }
                }
                if(changedParts.isEmpty()&&changedMasks.isEmpty()&&!hasTexelPatches)framePayloadCacheHits++;
                else framePayloadWrites++;
            }
        }
        if(framePayloadCacheEnabled)gpuFramePayloads.put(stream,new GpuFramePayload(readiness,stableInstances,stableFrameNodes,maskTexels,instanceBytes,geometryMoves,addresses,patchSeq));
    }
    /** Parts and node masks that differ from a snapshot (all of them without one), including moved geometry pages. */
    private void payloadChanges(GpuFramePayload previous,long geometryMoves,GeometryAddressIndex.Snapshot addresses,
                                BitSet changedParts,BitSet changedMasks) {
        SceneList<LayoutPart> oldParts=previous==null?SceneList.empty():previous.instances();
        SceneList<FrameNode> oldNodes=previous==null?SceneList.empty():previous.nodes();
        stableInstances.changesFrom(oldParts,changedParts::set);
        // Keep each slot's mapping root until its fence completes. A move repairs only
        // current owners of changed physical pages, including moves skipped by this slot.
        if(addresses!=null&&previous!=null&&previous.geometryMoves()!=geometryMoves){
            int before=changedParts.cardinality();
            geometryAddressIndex.changes(previous.addresses(),addresses,changedParts::set);
            frameAddressPatches+=changedParts.cardinality()-before;
        }
        stableFrameNodes.changesWithValues(oldNodes,(index,before,now)->{
            if(now==null)return;
            if(before==null||now.maskBase()!=before.maskBase()||(now.sectionMasks()!=before.sectionMasks()&&!Arrays.equals(now.sectionMasks(),before.sectionMasks())))
                changedMasks.set(index);
            if(before==null||now.maskBase()!=before.maskBase()||now.x()!=before.x()||now.y()!=before.y()||now.z()!=before.z()) {
                List<Integer> parts=stableSlots.ownerParts(now.resident().tile().key());
                if(parts!=null)for(int i=0,n=parts.size();i<n;i++)changedParts.set(parts.get(i));
            }
        });
    }
    private void copyPartsFromPayloadImage(long dstAddress, BitSet changedParts, int instanceBytes) {
        int maxSlots = Math.min(liveInstanceCount, instanceBytes / INSTANCE_BYTES);
        int start = changedParts.nextSetBit(0);
        while (start >= 0 && start < maxSlots) {
            int end = Math.min(maxSlots, changedParts.nextClearBit(start));
            int count = end - start;
            MemoryUtil.memCopy(payloadImage + (long) start * INSTANCE_BYTES, dstAddress + (long) start * INSTANCE_BYTES, (long) count * INSTANCE_BYTES);
            frameInstanceWrites += count;
            start = changedParts.nextSetBit(end);
        }
    }
    private void writeParts(long address,BitSet changedParts) {
        for(int slot=changedParts.nextSetBit(0);slot>=0&&slot<liveInstanceCount;slot=changedParts.nextSetBit(slot+1)) {
            frameInstanceWrites++;
            LayoutPart part=getLiveInstance(slot);
            writeInstance(address+(long)slot*INSTANCE_BYTES,part==null?null:getLiveFrameNode(part.nodeIndex()),part);
        }
    }
    /**
     * CPU mirror of the instance and node-mask payload, brought up to date once per frame against its own
     * snapshot. Growing the ring buffers used to make each of them serialize every part and mask again
     * (30-60 ms per buffer while a large scene streamed in); now a new buffer copies the mirror.
     * farfield.disablePayloadImage restores the per-buffer full writes.
     */
    private void updatePayloadImage(int maskTexels,int instanceBytes,long geometryMoves,GeometryAddressIndex.Snapshot addresses) {
        long patchSeq = readinessPatchLog.sequence();
        GpuFramePayload previous=payloadImageState;
        if (previous != null && payloadImageBytes >= instanceBytes && maskImageBytes >= maskTexels * 16L
                && previous.instances() == stableInstances && previous.nodes() == stableFrameNodes
                && previous.geometryMoves() == geometryMoves && previous.maskPatchSeq() == patchSeq) {
            return;
        }
        if(payloadImageBytes<instanceBytes){
            long bytes=Math.max(4096,Long.highestOneBit(Math.max(1,instanceBytes-1))<<1);
            long next=MemoryUtil.nmemRealloc(payloadImage,bytes);
            if(next==0)throw new OutOfMemoryError("FarField payload mirror");
            payloadImage=next;
            MemoryUtil.memSet(payloadImage+payloadImageBytes,0,bytes-payloadImageBytes);payloadImageBytes=bytes;
        }
        if(maskImageBytes<maskTexels*16L){
            long bytes=Math.max(4096,Long.highestOneBit(Math.max(1,maskTexels*16L-1))<<1);
            long next=MemoryUtil.nmemRealloc(maskImage,bytes);
            if(next==0)throw new OutOfMemoryError("FarField mask mirror");
            maskImage=next;
            MemoryUtil.memSet(maskImage+maskImageBytes,0,bytes-maskImageBytes);maskImageBytes=bytes;
            maskImageInts=MemoryUtil.memByteBuffer(maskImage,(int)Math.min(Integer.MAX_VALUE,maskImageBytes)).order(ByteOrder.nativeOrder()).asIntBuffer();
        }
        if (previous != null && previous.maskPatchSeq() != patchSeq && !readinessPatchLog.canReplay(previous.maskPatchSeq())) {
            previous = null;
        }
        BitSet changedParts=payloadParts,changedMasks=payloadMasks;changedParts.clear();changedMasks.clear();
        payloadChanges(previous,geometryMoves,addresses,changedParts,changedMasks);
        writeParts(payloadImage,changedParts);
        boolean hasTexelPatches = previous != null && previous.maskPatchSeq() != patchSeq;
        if (hasTexelPatches) {
            readinessPatchLog.replayToAddress(previous.maskPatchSeq(), maskTexels, maskImage);
        }
        if(!changedMasks.isEmpty()){
            IntBuffer masksInts=maskImageInts!=null?maskImageInts:MemoryUtil.memByteBuffer(maskImage,(int)Math.min(Integer.MAX_VALUE,maskImageBytes)).order(ByteOrder.nativeOrder()).asIntBuffer();
            for(int index=changedMasks.nextSetBit(0);index>=0;index=changedMasks.nextSetBit(index+1))
                writeNodeMask(masksInts,getLiveFrameNode(index));
        }
        payloadImageState=new GpuFramePayload(null,stableInstances,stableFrameNodes,maskTexels,instanceBytes,geometryMoves,addresses,patchSeq);
    }
    private void freePayloadImage(){
        if(payloadImage!=0)MemoryUtil.nmemFree(payloadImage);
        if(maskImage!=0)MemoryUtil.nmemFree(maskImage);
        payloadImage=maskImage=0;payloadImageBytes=maskImageBytes=0;maskImageInts=null;payloadImageState=null;
    }
    private static void writeInstance(long data,FrameNode node,LayoutPart part) {
        if(node==null||part==null){MemoryUtil.memSet(data,0,INSTANCE_BYTES);return;}
        int addr=part.part().paged()==null?part.part().offset()/4:PagedGeometryStore.instanceAddress(part.part().paged())
                +(part.part().offset()-part.part().paged().range().offset())/4;
        if(NATIVE_LITTLE_ENDIAN){
            MemoryUtil.memPutLong(data,(node.x()&0xffffffffL)|((long)node.y()<<32));
            MemoryUtil.memPutLong(data+8,(node.z()&0xffffffffL)|((long)node.maskBase()<<32));
            MemoryUtil.memPutLong(data+16,(part.instanceFlags()&0xffffffffL)|((long)addr<<32));
            MemoryUtil.memPutInt(data+24,part.part().format());
        }else{
            MemoryUtil.memPutInt(data,node.x());MemoryUtil.memPutInt(data+4,node.y());MemoryUtil.memPutInt(data+8,node.z());
            MemoryUtil.memPutInt(data+12,node.maskBase());MemoryUtil.memPutInt(data+16,part.instanceFlags());
            MemoryUtil.memPutInt(data+20,addr);
            MemoryUtil.memPutInt(data+24,part.part().format());
        }
    }
    private static void writeNodeMask(ByteBuffer masks,FrameNode node) {
        writeNodeMask(masks.asIntBuffer(), node);
    }
    private static void writeNodeMask(IntBuffer masksInts,FrameNode node) {
        if(node==null||node.maskBase()==0)return;
        int[] src=node.sectionMasks();
        if(src.length==0)return;
        masksInts.put(node.maskBase()*4,src,0,src.length);
    }
    private static void writeNodeMaskToNative(VulkanVisibility.NativeBuffer nb, FrameNode node) {
        if (node == null || node.maskBase() == 0) return;
        int[] src = node.sectionMasks();
        if (src.length == 0) return;
        nb.putInts(node.maskBase() * 4, src, 0, src.length);
    }

    private static RawReadiness readinessForTile(FrameReadinessCache readiness,RenderTile tile) {
        int span = dev.farfield.lod.MeshGroups.maskSpan(tile.key());
        int[] masks = new int[span * span * 4];
        int nonZeroCols = 0;
        int chunkX = tile.chunkX(), chunkZ = tile.chunkZ();
        int firstSectionY = Math.floorDiv(tile.minY(), 16) - 1;
        for (int z = 0; z < span; z++) {
            for (int x = 0; x < span; x++) {
                int base = (z * span + x) * 4;
                readiness.masksInto(chunkX + x, chunkZ + z, firstSectionY, masks, base);
                if ((masks[base] | masks[base + 1] | masks[base + 2] | masks[base + 3]) != 0) {
                    nonZeroCols++;
                }
            }
        }
        return nonZeroCols > 0 ? new RawReadiness(masks, nonZeroCols) : RawReadiness.EMPTY;
    }

    /** Native clipping and progressive clipping have independent full-height planes. */
    private int[] underlayMasks(RenderTile tile,int[] readiness,int[] previous){
        return descendantMasks.compose(tile.key(),readiness,gpuUnderlayKeys.contains(tile.key()),previous);
    }

    private static LodNodeKey rootOf(LodNodeKey key) {
        return LodNodeKey.fromSection(dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL,
                key.originChunkX(), key.originSectionY(), key.originChunkZ());
    }

    private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<LodNodeKey> canonicalRoots = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(256);
    private static long rootPackedOf(long packed) {
        int level = LodNodeKey.unpackLevel(packed);
        int shift = dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL - level;
        int x = LodNodeKey.unpackX(packed), y = LodNodeKey.unpackY(packed), z = LodNodeKey.unpackZ(packed);
        int rx = shift >= 0 ? x >> shift : x << -shift;
        int ry = shift >= 0 ? y >> shift : y << -shift;
        int rz = shift >= 0 ? z >> shift : z << -shift;
        return LodNodeKey.pack(dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL, rx, ry, rz);
    }
    private LodNodeKey rootOfPacked(long packed) {
        int level = LodNodeKey.unpackLevel(packed);
        int shift = dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL - level;
        int x = LodNodeKey.unpackX(packed), y = LodNodeKey.unpackY(packed), z = LodNodeKey.unpackZ(packed);
        int rx = shift >= 0 ? x >> shift : x << -shift;
        int ry = shift >= 0 ? y >> shift : y << -shift;
        int rz = shift >= 0 ? z >> shift : z << -shift;
        long rootPacked = LodNodeKey.pack(dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL, rx, ry, rz);
        if (rootPacked == LodNodeKey.UNPACKED) return new LodNodeKey(dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL, rx, ry, rz);
        LodNodeKey cached = canonicalRoots.get(rootPacked);
        if (cached == null) {
            cached = new LodNodeKey(dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL, rx, ry, rz);
            canonicalRoots.put(rootPacked, cached);
        }
        return cached;
    }

    private void adoptScene(SceneInputService.State scene,CameraRenderState camera) {
        if(scene==preparedScene&&invalidatedSources.isEmpty())return;
        boolean gpuDriven=gpuDrivenMode();
        SceneInputService.State previous=preparedScene;
        candidateKeys=scene.candidateKeys();desiredRoots=scene.roots();
        var changedTiles=new HashMap<LodNodeKey,RenderTile>();
        scene.tileMap().changesFrom(previous.tileMap(),(key,old,tile)->{
            if(old!=null&&(tile==null||tile.mesh()!=old.mesh())) {
                geometryPlans.remove(old.mesh());releasePrepacked(old.mesh());
            }
            if(tile==null) {
                var gpu=residents.get(key);
                boolean saved=gpu!=null&&gpu.tile().cacheStamp()!=null
                        &&VisibleDistance.intersects(key,camera.pos.x,camera.pos.y,camera.pos.z,renderDistanceBlocks);
                if(!scene.emptyMap().contains(key)&&gpu!=null&&gpu.geometry().currentSource(null,saved,invalidatedSources.containsKey(key))){
                    // A CPU cache eviction does not revoke a current GPU copy.
                    orphanCandidates.add(key);pendingSceneUploads.remove(key);return;
                }
                updateUploadReady(key,false);
                if(!gpuDriven&&!scene.emptyMap().contains(key))forgetRefinementCost(key);
                pendingSceneUploads.remove(key);
                if(!scene.emptyMap().contains(key)&&(activeCut.contains(key)||(!gpuDriven&&geometryTargets.contains(key))))orphanCandidates.add(key);
                else {ResidentMesh stale=removeResident(key);if(stale!=null)retire(stale);}
            }
            else {
                if(!gpuDriven)updateRefinementCost(tile);
                orphanCandidates.remove(key);
                ResidentMesh current=residents.get(key);
                updateUploadReady(key,current!=null&&current.sameSource(tile.mesh()));
                if(scene.inputVersion()>=invalidatedSources.getOrDefault(key,0L)
                        &&(current==null||!current.sameSource(tile.mesh())))changedTiles.put(key,tile);
            }
        });
        if(scene.emptyMap()!=previous.emptyMap()){
            long invMax = invalidatedSourcesMax();
            scene.emptyMap().changesFrom(previous.emptyMap(),
                    (pk,oldF,newF)->adoptEmptyPacked(pk,newF,scene,changedTiles,gpuDriven,invMax),
                    (key,oldF,newF)->adoptEmptyObject(key,newF,scene,changedTiles,gpuDriven));
        }
        if (scene.knownDiskKeys() != previous.knownDiskKeys()) {
            double cx = camera.pos.x, cy = camera.pos.y, cz = camera.pos.z;
            scene.knownDiskKeys().forEachRemovalFrom(previous.knownDiskKeys(),
                    pk -> {
                        if (!scene.emptyMap().containsPacked(pk)) {
                            LodNodeKey key = LodNodeKey.unpack(pk);
                            cleanupIfEvictedDiskNode(key, scene, cx, cy, cz, gpuDriven);
                        }
                    },
                    key -> cleanupIfEvictedDiskNode(key, scene, cx, cy, cz, gpuDriven));
        }
        for(var iterator=invalidatedSources.entrySet().iterator();iterator.hasNext();) {
            var entry=iterator.next();if(scene.inputVersion()<entry.getValue())continue;
            var key=entry.getKey();
            var tile=scene.tileMap().get(key);var current=residents.get(key);
            if(tile!=null&&(current==null||!current.sameSource(tile.mesh())))changedTiles.put(key,tile);
            else if(tile==null){
                byte ef=scene.emptyMap().get(key);
                if(ef!=0&&!debugEvicted.contains(key)&&(gpuDriven||geometryDemandTargets.contains(key))){
                    putEmptyKey(key,ef);
                }
            }
            iterator.remove();
        }
        // The immutable hash trie intentionally has no draw/load order. Rank only non-empty
        // uploads; zero-vertex (known-air) tiles require no GPU upload and must not trip upload backpressure.
        var ordered=new ArrayList<RenderTile>(changedTiles.size());
        var emptyAdoptions=new ArrayList<RenderTile>();
        for(var tile:changedTiles.values()){
            if(!(gpuDriven||geometryDemandTargets.contains(tile.key())))continue;
            if(tile.mesh().vertexCount()==0&&!debugEvicted.contains(tile.key())){
                pendingSceneUploads.remove(tile.key());emptyAdoptions.add(tile);
            }else ordered.add(tile);
        }
        if (ordered.size() > 1) {
            boolean hasDesired = !scene.desiredKeys().isEmpty();
            ordered.sort(Comparator.comparingInt((RenderTile tile) -> hasDesired && scene.desiredKeys().contains(tile.key()) ? 0 : 1)
                    .thenComparing(Comparator.comparingInt((RenderTile tile) -> tile.key().level()).reversed())
                    .thenComparingDouble(tile -> tile.key().distanceSquaredTo(camera.pos.x, camera.pos.y, camera.pos.z)));
        }
        for(var tile:ordered)pendingSceneUploads.put(tile.key(),tile);
        scene.roots().changesFrom(previous.roots(),(root,present)->{
            if(!present&&!VisibleDistance.intersects(root,camera.pos.x,camera.pos.y,camera.pos.z,renderDistanceBlocks))removeResidentRoot(root,false);
        });
        preparedScene=scene;
        for(var tile:emptyAdoptions){
            ResidentMesh existing=residents.get(tile.key());
            if(existing==null||!existing.sameSource(tile.mesh())){
                if(existing!=null)retire(existing);
                putResident(tile.key(),new ResidentMesh(tile,List.of(),null,0,0,0,0,0));
            }
        }
        pendingUploads=!pendingSceneUploads.isEmpty()||geometryUploadCursor.pending();
    }

    private void cleanupIfEvictedDiskNode(LodNodeKey key, SceneInputService.State scene,
                                          double cameraX, double cameraY, double cameraZ, boolean gpuDriven) {
        if (!scene.containsNode(key)
                && !VisibleDistance.intersects(key, cameraX, cameraY, cameraZ, renderDistanceBlocks)) {
            ResidentMesh old = removeResident(key); if (old != null) retire(old);
            removeEmptyKey(key);
            if (!gpuDriven) forgetRefinementCost(key);
            orphanCandidates.remove(key); emptyOrphanCandidates.remove(key);
        }
    }

    private void adoptEmptyPacked(long pk,byte newF,SceneInputService.State scene,
                                  Map<LodNodeKey,RenderTile> changedTiles,boolean gpuDriven,long invMax){
        if(newF!=0){
            LodNodeKey unpacked=!gpuDriven||!debugEvicted.isEmpty()||scene.inputVersion()<invMax?LodNodeKey.unpack(pk):null;
            if(unpacked!=null){
                emptyOrphanCandidates.remove(unpacked);
                if(!gpuDriven)updateEmptyRefinementCost(unpacked);
                if(scene.inputVersion()<invalidatedSources.getOrDefault(unpacked,0L))return;
                if(debugEvicted.contains(unpacked))return;
                if(!gpuDriven&&!geometryDemandTargets.contains(unpacked))return;
            }
            putEmptyPacked(pk,newF);
            return;
        }
        LodNodeKey key=LodNodeKey.unpack(pk);
        if(changedTiles.containsKey(key)||scene.tileMap().containsKey(key)||pendingSceneUploads.containsKey(key))return;
        if(!gpuDriven){
            forgetRefinementCost(key);
            if(activeCut.contains(key)||geometryTargets.contains(key)){
                emptyOrphanCandidates.add(key);
                return;
            }
        }
        removeEmptyPacked(pk,key);
    }

    private void adoptEmptyObject(LodNodeKey key,byte newF,SceneInputService.State scene,
                                  Map<LodNodeKey,RenderTile> changedTiles,boolean gpuDriven){
        if(newF!=0){
            emptyOrphanCandidates.remove(key);
            if(!gpuDriven)updateEmptyRefinementCost(key);
            if(scene.inputVersion()<invalidatedSources.getOrDefault(key,0L))return;
            if(!debugEvicted.contains(key)&&(gpuDriven||geometryDemandTargets.contains(key)))putEmptyOverflow(key,newF);
            return;
        }
        if(changedTiles.containsKey(key)||scene.tileMap().containsKey(key)||pendingSceneUploads.containsKey(key))return;
        if(!gpuDriven){
            forgetRefinementCost(key);
            if(activeCut.contains(key)||geometryTargets.contains(key)){
                emptyOrphanCandidates.add(key);
                return;
            }
        }
        removeEmptyKey(key);
    }

    private long invalidatedSourcesMax(){
        if(invalidatedSources.isEmpty())return -1L;
        long max=-1L;for(long v:invalidatedSources.values())if(v>max)max=v;return max;
    }

    private void updateEmptyRefinementCost(LodNodeKey key){
        var state=refinementStates.get(key);
        if(state==null||state.submittedCost()!=0L||state.submittedCode()!=dev.farfield.lod.selection.ContentLod.EMPTY_CODE){
            refinementStates.put(key,new RefinementState(null,0L,dev.farfield.lod.selection.ContentLod.EMPTY_CODE));
            refinementService.update(key,0L,dev.farfield.lod.selection.ContentLod.EMPTY_CODE);
            refinementDirty=true;
        }
    }

    private void updateRefinementCost(RenderTile tile) {
        PackedGeometry packed=prepackedGeometry.get(tile.mesh());
        if(packed==null&&tile.artifact()!=null&&tile.artifact().resourceGeneration()==MaterialResolver.generation())packed=tile.artifact().geometry();
        var state=refinementStates.get(tile.key());var recorded=state==null?null:state.recorded();
        long bytes=tile.mesh().quadCount()==0?0:GEOMETRY_MODE==GeometryMode.EXPANDED?GEOMETRY_MODE.bytesForQuads(tile.mesh().quadCount()):packed!=null?packed.bytes():recorded!=null&&recorded.identity()==tile.mesh().sourceIdentity()?recorded.bytes():
                (long)tile.mesh().quadCount()*(GEOMETRY_MODE==GeometryMode.COMPACT?64:192);
        var uploaded=residents.get(tile.key());
        if(uploaded!=null&&uploaded.sameSource(tile.mesh()))bytes=uploaded.bytes();
        var old=residents.get(tile.key());
        long conservative=old==null?bytes:Math.max(bytes,old.bytes());
        boolean costChanged=state==null||state.submittedCost()!=conservative;
        boolean errorChanged=state==null||state.submittedCode()!=tile.lodCode();
        refinementStates.put(tile.key(),new RefinementState(new GeometryCost(tile.mesh().sourceIdentity(),bytes),conservative,tile.lodCode()));
        if(costChanged||errorChanged) {
            refinementService.update(tile.key(),conservative,tile.lodCode());refinementDirty=true;
        }
        if(RefinementService.PROGRESSIVE||RefinementService.ESTIMATE_BASE)refinementService.estimate(tile.key(),tile.cacheStamp()!=null&&tile.cacheStamp().derived()>=1L<<62);
    }

    /** farfield.gpuDriven: update screen view and recent-draw hint without invoking RefinementService. */
    private void updateGpuDrivenView(CameraRenderState camera) {
        long now=System.nanoTime();
        var rt=Minecraft.getInstance().gameRenderer.mainRenderTarget();
        int viewW=rt.width,viewH=rt.height;
        int fovOpt=Math.clamp(Minecraft.getInstance().options.fov().get(),30,110);
        float thresholdPx=lodPixels*(float)Math.sqrt(LodHandoff.MERGE_AREA_FACTOR);
        boolean sameCam=lastGpuViewValid&&residencyView!=null
                &&camera!=null&&camera.pos!=null&&camera.viewRotationMatrix!=null&&camera.projectionMatrix!=null
                &&Math.abs(camera.pos.x-lastGpuViewX)<1e-4
                &&Math.abs(camera.pos.y-lastGpuViewY)<1e-4
                &&Math.abs(camera.pos.z-lastGpuViewZ)<1e-4
                &&viewW==lastGpuViewW&&viewH==lastGpuViewH&&fovOpt==lastGpuViewFovOpt
                &&Float.compare(thresholdPx,lastGpuViewThresholdPx)==0
                &&lastGpuViewRot.equals(camera.viewRotationMatrix,1e-4f)
                &&lastGpuViewProj.equals(camera.projectionMatrix,1e-4f);
        if(!sameCam){
            float zoom=computeZoomFactor(camera);
            lastGpuViewZoom=zoom;
            if(zoom>1.5f)lastZoomNanos=now;
            boolean throttleMotionView = motionActive() && residencyView != null
                    && viewW == lastGpuViewW && viewH == lastGpuViewH && fovOpt == lastGpuViewFovOpt
                    && Float.compare(thresholdPx, lastGpuViewThresholdPx) == 0
                    && lastResidencyViewUpdateNanos != 0L && (now - lastResidencyViewUpdateNanos) < 40_000_000L;
            if(!throttleMotionView){
                lastGpuViewValid=camera!=null&&camera.pos!=null&&camera.viewRotationMatrix!=null&&camera.projectionMatrix!=null;
                if(lastGpuViewValid){
                    lastGpuViewX=camera.pos.x;lastGpuViewY=camera.pos.y;lastGpuViewZ=camera.pos.z;
                    lastGpuViewW=viewW;lastGpuViewH=viewH;lastGpuViewFovOpt=fovOpt;
                    lastGpuViewThresholdPx=thresholdPx;
                    lastGpuViewRot.set(camera.viewRotationMatrix);
                    lastGpuViewProj.set(camera.projectionMatrix);
                }
                lastResidencyViewUpdateNanos=now;
                var next=new dev.farfield.lod.selection.ScreenSpaceView(camera.pos.x,camera.pos.y,camera.pos.z,
                        camera.viewRotationMatrix,camera.projectionMatrix,viewW,viewH,thresholdPx,zoom);
                if(!next.similar(residencyView)){residencyView=next;residencyViewEpoch++;}
            }
        }else if(lastGpuViewZoom>1.5f){
            lastZoomNanos=now;
        }
        if(now-lastUseSample>=(motionActive()?1_000_000_000L:250_000_000L)){
            lastUseSample=now;
            var drawn=gpuCullingEnabled?(gpuVisibility!=null?gpuVisibility.recentlyDrawn():Set.<LodNodeKey>of()):residentKeys;
            if(drawn!=directlyDrawnGeometry)directlyDrawnGeometry=drawn;
            if(!drawn.isEmpty()||!recentGeometry.isEmpty()){
                long nowMs=now/1_000_000L;
                recentDraws.observe(drawn,nowMs);
                recentGeometry=recentDraws.snapshotNoDelta(nowMs,recentRetentionMillis(now));
            }
        }
    }

    private void planRefinements(CameraRenderState camera) {
        long now=System.nanoTime();
        float zoom=computeZoomFactor(camera);
        if(zoom>1.5f)lastZoomNanos=now;
        var next=new dev.farfield.lod.selection.ScreenSpaceView(camera.pos.x,camera.pos.y,camera.pos.z,
                camera.viewRotationMatrix,camera.projectionMatrix,Minecraft.getInstance().gameRenderer.mainRenderTarget().width,
                Minecraft.getInstance().gameRenderer.mainRenderTarget().height,lodPixels*(float)Math.sqrt(LodHandoff.MERGE_AREA_FACTOR),zoom);
        if(now-lastUseSample>=(motionActive()?1_000_000_000L:250_000_000L)){
            lastUseSample=now;
            {
                var drawn=gpuCullingEnabled&&gpuVisibility!=null?gpuVisibility.recentlyDrawn():cpuReadyCoverage.resolvedCut(activeCut);
                recentDraws.observe(drawn,now/1_000_000L);
                if(!drawn.equals(directlyDrawnGeometry)){directlyDrawnGeometry=drawn;refinementDirty=true;}
            }
            var used=recentDraws.snapshot(now/1_000_000L,recentRetentionMillis(now));
            if(used!=recentGeometry){recentGeometry=used;refinementDirty=true;}
        }
        boolean viewChanged=!next.similar(residencyView);
        if(viewChanged){residencyView=next;residencyViewEpoch++;refinementDirty=true;}
        // Startup streams exact costs and complete child groups in short bursts.
        // Coalesce those updates at one display interval; the ordinary cadence
        // still avoids repeated planning while playing or moving.
        long planInterval=hotRestoreUploads?16_000_000L:100_000_000L;
        if(refinementDirty&&now-lastRefinementPlan>=planInterval) {
            lastRefinementPlan=now;refinementDirty=false;
            refinementSubmittedReady=combineReadyKeys(uploadReadyKeys,emptyResidents.snapshot());
            refinementService.request(residencyView,residentBudgetBytes,recentGeometry,refinementSubmittedReady,directlyDrawnGeometry);
        }
        if(refinementService.failure()!=null)throw new IllegalStateException("Refinement planning failed",refinementService.failure());
        var result=refinementService.latest();
        if(result==null||result.revision()==refinementAppliedRevision||result.budget()!=residentBudgetBytes
                ||!residencyView.compatiblePlan(result.view()))return;
        long started=System.nanoTime();refinementAppliedRevision=result.revision();var plan=result.plan();
        geometryDemandTargets=plan.targets();geometryTargets=result.residency().targets();
        geometryColdOrder=result.retirementOrder();geometryRetainedActualBytes=result.residency().residentBytes();
        geometryRetirementNeeded=result.ready()==refinementSubmittedReady
                &&(result.residency().residentNodes()<refinementSubmittedReady.size()||residentKeys.size()>uploadReadyKeys.size());
        dev.farfield.diagnostics.TargetTimeline.markAll(geometryDemandTargets,dev.farfield.diagnostics.TargetTimeline.Event.PLANNED);
        geometryCachedNodes=result.residency().cachedNodes();geometryCachedBytes=result.residency().cachedBytes();
        refinementPlannedBytes=plan.bytes();refinementCoverageBytes=plan.coverageBytes();refinementGroups=plan.completeGroups();refinementDeferredGroups=plan.deferredGroups();
        refinementStatus=plan.status();
        // A view/budget change can abandon a ready upload without removing its CPU source.
        // Return the temporary expansion lease immediately; the compressed artifact can be reused later.
        for(var iterator=encodedOwners.entrySet().iterator();iterator.hasNext();){
            var encoded=iterator.next();if(geometryDemandTargets.contains(encoded.getValue()))continue;
            prepackedGeometry.remove(encoded.getKey());var lease=encodedLeases.remove(encoded.getKey());encodedEvictions++;
            if(lease!=null)lease.close();iterator.remove();
        }
        refinementSourceRequests=plan.sourceRequests();
        refinementSourceGaps=plan.sourceGaps();
        geometryRetirement.changed();
        boolean reorder=uploadPlanView!=result.view();uploadPlanView=result.view();
        // A camera change adopts the worker's new order without clearing/scanning the old map.
        // The complete immutable plan repopulates it over bounded frames, using current sources.
        if(reorder)pendingSceneUploads=new LinkedHashMap<>();
        geometryUploadCursor.update(result.uploadOrder(),reorder);
        geometryBudgetWaiting=Math.max(0,preparedScene.tileMap().size()-geometryTargets.size());
        refinementPlanNanos=result.nanos();refinementApplyNanos=System.nanoTime()-started;
    }

    private void queuePlannedUploads(){
        long deadline=System.nanoTime()+500_000L;
        for(int scanned=0;scanned<512&&System.nanoTime()<deadline;scanned++){
            var key=geometryUploadCursor.next();if(key==null)break;
            if(!geometryDemandTargets.contains(key)||debugEvicted.contains(key))continue;
            RenderTile tile=preparedScene.tileMap().get(key);var current=residents.get(key);
            if(tile!=null&&(current==null||!current.sameSource(tile.mesh()))){
                if(tile.mesh().vertexCount()==0)putEmptyResident(tile,current);
                else pendingSceneUploads.put(key,tile);
            }else if(tile==null){
                byte ef=preparedScene.emptyMap().get(key);
                if(ef!=0&&emptyResidents.get(key)!=ef)putEmptyKey(key,ef);
            }
        }
    }

    private long retireUnplannedGeometry() {
        if(!geometryRetirementNeeded&&residentBytes<=residentBudgetBytes)return 0;
        long freed=geometryRetirement.drain(residentKeys,geometryTargets,residents::containsKey,key->{
            boolean currentSource=uploadReadyKeys.contains(key);
            var old=removeResident(key);if(old==null)return 0;
            if(currentSource)geometryUnselectedRetiredBytes+=old.bytes();else geometryDetachedRetiredBytes+=old.bytes();
            retire(old);pendingSceneUploads.remove(key);return old.bytes();
        });
        pendingGroupRetirement=geometryRetirement.awaitingReplacement();
        if(freed>0){discardEmptyArenas();budgetReclaims++;}
        return freed;
    }

    private long migrateGeometry(long budget,long deadline) {
        if(pagedGeometry==null||geometryMigrations.isEmpty())return 0;
        // Wait for the coarser cut to fit before copying. If even unique coverage
        // exceeds the target, retrying failed partial allocations every frame
        // cannot make progress and only adds upload/fence work indefinitely.
        if(residentBytes>pagedGeometry.dataCapacityBytes())return 0;
        long moved=0;int attempts=Math.min(128,geometryMigrations.size());
        while(attempts-->0&&!geometryMigrations.isEmpty()&&System.nanoTime()<deadline) {
            var key=geometryMigrations.removeFirst();var old=residents.get(key);
            if(old==null||old.parts().stream().noneMatch(p->pagedGeometry.migrationRequired(p.paged())))continue;
            // Unique sparse coverage can outlive the target cut. It must migrate too,
            // otherwise a handful of protected nodes pins an entire old slab forever.
            if(moved>0&&old.bytes()>budget-moved){geometryMigrations.addFirst(key);break;}
            var parts=new ArrayList<MeshPart>();boolean complete=false;
            try {
                for(var part:old.parts()) {
                    var allocation=pagedGeometry.allocate(part.bytes(),part.layerMask());if(allocation==null)break;
                    var batch=new BatchKey(null,allocation.bank().token(),part.layerMask());
                    parts.add(new MeshPart(null,allocation.range().offset()+part.offset()-part.paged().range().offset(),part.quadCount(),part.bytes(),
                            part.rectangle(),part.detailAttributes(),part.layerMask(),batch,
                            part.centerX(),part.centerY(),part.centerZ(),part.format(),allocation,part.faces(),part.solidMode()));
                }
                if(parts.size()!=old.parts().size()){geometryMigrations.addLast(key);break;}
                for(int i=0;i<parts.size();i++)pagedGeometry.copy(old.parts().get(i).paged(),parts.get(i).paged());
                var replacement=new ResidentMesh(old.tile(),List.copyOf(parts),old.bounds(),old.bytes(),
                        old.texturedQuads(),old.detailQuads(),old.cutoutQuads(),old.translucentQuads(),old.receipt());
                retire(old);putResident(key,replacement);residentBytes+=old.bytes();residentQuads+=old.source().quadCount();
                moved+=old.bytes();migratedGeometryBytes+=old.bytes();complete=true;
            }finally{if(!complete)for(var part:parts)pagedGeometry.cancel(part.paged());}
            if(moved>=budget)break;
        }
        return moved;
    }

    private void adoptCoverage(SceneSet<LodNodeKey> cut) {
        cut.changesFrom(adoptedCut,(key,present)->{
            setActive(key,present&&(residents.containsKey(key)||emptyResidents.contains(key)));
            if(!present&&!geometryTargets.contains(key)&&!preparedScene.containsNode(key)) {
                if(orphanCandidates.remove(key)) {
                    ResidentMesh old=removeResident(key);if(old!=null)retire(old);
                }
                if(emptyOrphanCandidates.remove(key)) {
                    removeEmptyKey(key);
                }
            }
        });
        adoptedCut=cut;
    }

    private void setActive(LodNodeKey key,boolean present) {
        if(activeCut.contains(key)==present)return;
        activeCut=present?activeCut.with(key):activeCut.without(key);activeFingerprintDirty=true;
        int delta = present ? 1 : -1;
        for(var ancestor=key;;ancestor=ancestor.parent()) {
            int next = activeAncestorReferences.addTo(ancestor, delta) + delta;
            if (next <= 0) activeAncestorReferences.removeInt(ancestor);
            if(ancestor.level()==GpuHierarchy.ROOT_LEVEL)break;
        }
    }

    static boolean sameEmptyResidentFlags(RenderTile previous, RenderTile next, boolean previousUnderlay, boolean nextUnderlay) {
        return previous.terminalEmpty() == next.terminalEmpty()
                && previous.lodCode() == next.lodCode()
                && previousUnderlay == nextUnderlay
                && (previous.cacheStamp() != null) == (next.cacheStamp() != null);
    }

    static boolean needsGpuSlotUpdate(long nextBytes, boolean hasGpuSlot) {
        return nextBytes > 0 || hasGpuSlot;
    }

    private void putResident(LodNodeKey key,ResidentMesh mesh) {
        putResident(key, mesh, false);
    }

    private void putResident(LodNodeKey key,ResidentMesh mesh,boolean forceUploadReady) {
        var tile = mesh.tile();
        if (tile.knownEmpty()) {
            var stamp = tile.cacheStamp();
            boolean saved = stamp != null;
            boolean underlay = RefinementService.underlay(key.level(), saved && stamp.derived() >= 1L << 62);
            putEmptyKey(key, PersistentEmptyMap.flags(underlay, saved));
            return;
        }
        removeEmptyKey(key);
        ResidentMesh previous = residents.get(key);
        var stamp = tile.cacheStamp();
        boolean underlay = RefinementService.underlay(key, stamp != null && stamp.derived() >= 1L << 62);
        boolean hasGpuSlot = gpuNodeIndices.containsKey(key);
        boolean wasUnderlay = activeUnderlayKeysEd != null ? activeUnderlayKeysEd.contains(key) : gpuUnderlayKeys.contains(key);
        long packedKey=key.packed();
        if (previous != null && previous.bytes() == 0 && mesh.bytes() == 0 && !hasGpuSlot
                && sameEmptyResidentFlags(previous.tile(), tile, wasUnderlay, underlay)) {
            residents.put(key, mesh);
            if(packedKey!=LodNodeKey.UNPACKED)residentPacked.add(packedKey);
            residentIndex.put(key, mesh);
            if (forceUploadReady) {
                updateUploadReady(key, true);
            } else {
                var source = preparedScene.tileMap().get(key);
                boolean curReady = activeUploadReadyKeysEd != null ? activeUploadReadyKeysEd.contains(key) : uploadReadyKeys.contains(key);
                updateUploadReady(key, source != null ? mesh.sameSource(source.mesh()) : curReady);
            }
            return;
        }
        geometryRetirement.changed();
        if(residents.put(key,mesh)==null)residentRootReferences.addTo(packedKey!=LodNodeKey.UNPACKED?rootOfPacked(packedKey):rootOf(key),1);
        if(packedKey!=LodNodeKey.UNPACKED)residentPacked.add(packedKey);
        residentIndex.put(key,mesh);
        if(activeResidentKeysEd!=null)activeResidentKeysEd.add(key);else residentKeys=residentKeys.with(key);
        if(activeUnderlayKeysEd!=null){if(underlay)activeUnderlayKeysEd.add(key);else activeUnderlayKeysEd.remove(key);}
        else gpuUnderlayKeys=underlay?gpuUnderlayKeys.with(key):gpuUnderlayKeys.without(key);
        if(packedKey!=LodNodeKey.UNPACKED){if(underlay)gpuUnderlayPacked.add(packedKey);else gpuUnderlayPacked.remove(packedKey);}
        // A resource reload can consume a cut before its new GPU residency arrives.
        // Restore that selected key even when the worker coalesces away the empty-ready state.
        if(adoptedCut.contains(key))setActive(key,true);
        residentRevision++;activeFingerprintDirty=true;
        if(needsGpuSlotUpdate(mesh.bytes(),hasGpuSlot)) {
            geometryChanged(key);
        } else {
            dirtyGeometry.remove(key);
            gpuReadyKeys=gpuReadyKeys.with(key);
            if(mesh.receipt()!=null)mesh.receipt().mark(dev.farfield.diagnostics.SourceTimeline.Stage.GPU_READY);
            dev.farfield.diagnostics.TargetTimeline.mark(key,dev.farfield.diagnostics.TargetTimeline.Event.GPU_READY);
            dev.farfield.diagnostics.DisplayTrace.gpuReady(key);
        }
        if(forceUploadReady){
            updateUploadReady(key,true);
            if(!gpuDrivenMode()){
                var source=preparedScene.tileMap().get(key);
                if(source!=null)updateRefinementCost(source);
            }
        }else{
            var source=preparedScene.tileMap().get(key);
            boolean curReady=activeUploadReadyKeysEd!=null?activeUploadReadyKeysEd.contains(key):uploadReadyKeys.contains(key);
            updateUploadReady(key,source!=null?mesh.sameSource(source.mesh()):curReady);
            if(source!=null&&!gpuDrivenMode())updateRefinementCost(source);
        }
        uploadedGeometrySink.accept(tile);
    }
    private void updateUploadReady(LodNodeKey key,boolean ready){
        if(activeUploadReadyKeysEd!=null){
            if(!gpuDrivenMode()&&activeUploadReadyKeysEd.contains(key)!=ready)refinementDirty=true;
            if(ready)activeUploadReadyKeysEd.add(key);else activeUploadReadyKeysEd.remove(key);
            return;
        }
        var next=ready?uploadReadyKeys.with(key):uploadReadyKeys.without(key);
        if(next!=uploadReadyKeys){uploadReadyKeys=next;if(!gpuDrivenMode())refinementDirty=true;}
    }
    private ResidentMesh removeResident(LodNodeKey key) {
        ResidentMesh old=residents.remove(key);
        if(old!=null) {
            geometryRetirement.changed();
            updateUploadReady(key,false);
            if(!gpuDrivenMode()&&!preparedScene.containsNode(key))forgetRefinementCost(key);
            residentIndex.remove(key);
            if(activeResidentKeysEd!=null)activeResidentKeysEd.remove(key);else residentKeys=residentKeys.without(key);
            gpuReadyKeys=gpuReadyKeys.without(key);
            if(activeUnderlayKeysEd!=null)activeUnderlayKeysEd.remove(key);else gpuUnderlayKeys=gpuUnderlayKeys.without(key);
            long packedKey=key.packed();
            if(isMaskedUnderlay(key,packedKey))maskedUnderlayKeys=maskedUnderlayKeys.without(key);
            if(packedKey!=LodNodeKey.UNPACKED){residentPacked.remove(packedKey);gpuUnderlayPacked.remove(packedKey);maskedUnderlayPacked.remove(packedKey);}
            var root=packedKey!=LodNodeKey.UNPACKED?rootOfPacked(packedKey):rootOf(key);
            if(residentRootReferences.addTo(root,-1)<=1)residentRootReferences.removeInt(root);
            tileReadinessMasks.remove(old.tile());rawTileReadinessMasks.remove(old.tile());
            updateSkyExitMask(key,0);
            setActive(key,false);geometryChanged(key);
            evictedGeometrySink.accept(key);
        }
        return old;
    }

    private void putEmptyKey(LodNodeKey key, byte flags) {
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) putEmptyOverflow(key, flags);
        else putEmptyPacked(packed, flags);
    }

    private void putEmptyPacked(long packed, byte flags) {
        byte prev = emptyResidents.putPacked(packed, flags);
        if (prev == flags) return;
        if (prev == 0) {
            long rootPacked = rootPackedOf(packed);
            it.unimi.dsi.fastutil.longs.LongOpenHashSet rootSet;
            if (rootPacked != LodNodeKey.UNPACKED && rootPacked == lastEmptyRootPacked && lastEmptyRootSet != null) {
                rootSet = lastEmptyRootSet;
            } else {
                LodNodeKey root = rootOfPacked(packed);
                rootSet = emptyRootKeys.computeIfAbsent(root, unused -> new it.unimi.dsi.fastutil.longs.LongOpenHashSet(64));
                if (rootPacked != LodNodeKey.UNPACKED) {
                    lastEmptyRootPacked = rootPacked;
                    lastEmptyRootSet = rootSet;
                }
            }
            rootSet.add(packed);
            boolean needKey = residentPacked.contains(packed) || !pendingSceneUploads.isEmpty() || !materialDeferredUploads.isEmpty() || !adoptedCut.isEmpty();
            if (needKey) {
                LodNodeKey key = LodNodeKey.unpack(packed);
                if (residentPacked.contains(packed)) {
                    ResidentMesh stale = removeResident(key);
                    if (stale != null) retire(stale);
                }
                if (!pendingSceneUploads.isEmpty()) pendingSceneUploads.remove(key);
                if (!materialDeferredUploads.isEmpty()) materialDeferredUploads.remove(key);
                if (!adoptedCut.isEmpty() && adoptedCut.contains(key)) setActive(key, true);
            }
            if (!gpuDrivenMode()) refinementDirty = true;
        }
        residentRevision++;
        activeFingerprintDirty = true;
    }

    private void putEmptyOverflow(LodNodeKey key, byte flags) {
        byte prev = emptyResidents.put(key, flags);
        if (prev == flags) return;
        if (prev == 0) {
            if (emptyOverflowRootKeys == null) emptyOverflowRootKeys = new HashMap<>(4);
            emptyOverflowRootKeys.computeIfAbsent(rootOf(key), unused -> new HashSet<>(4)).add(key);
            ResidentMesh stale = removeResident(key);
            if (stale != null) retire(stale);
            pendingSceneUploads.remove(key);
            materialDeferredUploads.remove(key);
            if (!gpuDrivenMode()) refinementDirty = true;
            if (!adoptedCut.isEmpty() && adoptedCut.contains(key)) setActive(key, true);
        }
        residentRevision++;
        activeFingerprintDirty = true;
    }

    private boolean removeEmptyKey(LodNodeKey key) {
        long packed = key.packed();
        if (packed == LodNodeKey.UNPACKED) {
            byte prev = emptyResidents.remove(key);
            if (prev == 0) return false;
            if (emptyOverflowRootKeys != null) {
                LodNodeKey root = rootOf(key);
                Set<LodNodeKey> set = emptyOverflowRootKeys.get(root);
                if (set != null) { set.remove(key); if (set.isEmpty()) emptyOverflowRootKeys.remove(root); }
            }
            afterEmptyRemoved(key);
            return true;
        }
        return removeEmptyPacked(packed, key);
    }

    private boolean removeEmptyPacked(long packed, LodNodeKey key) {
        byte prev = emptyResidents.removePacked(packed);
        if (prev == 0) return false;
        LodNodeKey root = rootOf(key);
        var set = emptyRootKeys.get(root);
        if (set != null) {
            set.remove(packed);
            if (set.isEmpty()) {
                emptyRootKeys.remove(root);
                if (lastEmptyRootSet == set) { lastEmptyRootPacked = LodNodeKey.UNPACKED; lastEmptyRootSet = null; }
            }
        }
        afterEmptyRemoved(key);
        return true;
    }

    private void afterEmptyRemoved(LodNodeKey key) {
        if (!gpuDrivenMode()) {
            refinementDirty = true;
            if (!preparedScene.containsNode(key)) forgetRefinementCost(key);
        }
        if (!adoptedCut.isEmpty()) setActive(key, false);
        residentRevision++;
        activeFingerprintDirty = true;
    }

    private static Set<LodNodeKey> combineReadyKeys(Set<LodNodeKey> nonEmpty, PersistentEmptyMap empty) {
        if (empty.isEmpty()) return nonEmpty;
        var combined = new HashSet<LodNodeKey>(nonEmpty.size() + empty.size());
        combined.addAll(nonEmpty);
        empty.forEachKey(combined::add);
        return Set.copyOf(combined);
    }

    private synchronized void applyInvalidations() {
        long before=residentBytes;
        invalidations.drain((key,inputVersion)->{
            var current=residents.get(key);var source=preparedScene.tileMap().get(key);
            if(preparedScene.inputVersion()>=inputVersion){
                if(source!=null&&current!=null&&current.sameSource(source.mesh()))return;
                if(source==null&&preparedScene.emptyMap().contains(key)&&emptyResidents.contains(key))return;
            }
            invalidatedSources.merge(key,inputVersion,Math::max);
            pendingSceneUploads.remove(key);
            ResidentMesh stale=removeResident(key);
            if(stale!=null)retire(stale);
            removeEmptyKey(key);
        });
        if(residentBytes<before)discardEmptyArenas();
    }

    private void removeResidentRoot(LodNodeKey root,boolean requeue) {
        var victims=new ArrayList<LodNodeKey>();residentIndex.under(root,(key,mesh)->victims.add(key));
        for(var key:victims) {
            ResidentMesh old=removeResident(key);if(old!=null)retire(old);
            RenderTile tile=input.tileMap().get(key);
            if(requeue&&tile!=null){
                if(tile.mesh().vertexCount()==0&&!debugEvicted.contains(key))putEmptyResident(tile,null);
                else pendingSceneUploads.put(key,tile);
            }
        }
        var emptyPacked = emptyRootKeys.remove(root);
        if (emptyPacked != null && emptyPacked == lastEmptyRootSet) { lastEmptyRootPacked = LodNodeKey.UNPACKED; lastEmptyRootSet = null; }
        if (emptyPacked != null && !emptyPacked.isEmpty()) {
            boolean gpuDriven = gpuDrivenMode();
            boolean needKey = !gpuDriven || !adoptedCut.isEmpty() || (requeue && !debugEvicted.isEmpty());
            for (var it = emptyPacked.iterator(); it.hasNext(); ) {
                long pk = it.nextLong();
                if (emptyResidents.removePacked(pk) == 0) continue;
                if (needKey) {
                    LodNodeKey key = LodNodeKey.unpack(pk);
                    afterEmptyRemoved(key);
                    if (requeue && !debugEvicted.contains(key)) {
                        byte ef = input.emptyMap().getPacked(pk);
                        if (ef != 0) putEmptyPacked(pk, ef);
                    }
                } else {
                    residentRevision++;
                    activeFingerprintDirty = true;
                    if (requeue) {
                        byte ef = input.emptyMap().getPacked(pk);
                        if (ef != 0) putEmptyPacked(pk, ef);
                    }
                }
            }
        }
        if (emptyOverflowRootKeys != null) {
            var emptyOverflow = emptyOverflowRootKeys.remove(root);
            if (emptyOverflow != null) {
                for (var key : emptyOverflow) {
                    if (emptyResidents.remove(key) == 0) continue;
                    afterEmptyRemoved(key);
                    if (requeue && !debugEvicted.contains(key)) {
                        byte ef = input.emptyMap().get(key);
                        if (ef != 0) putEmptyOverflow(key, ef);
                    }
                }
            }
        }
    }

    /** Only obsolete groups may be reclaimed; an admitted group is never split for another upload. */
    private boolean reclaimGeometry(LodNodeKey requested,long bytes) {
        if(gpuDrivenMode())return reclaimGpuDriven(requested,bytes);
        if(geometryColdOrder.isEmpty())refinementService.requestRetirement();
        long freed=geometryRetirement.drain(residentKeys,geometryDemandTargets,residents::containsKey,key->{
            var old=removeResident(key);if(old==null)return 0;
            retire(old);pendingSceneUploads.remove(key);geometryPressureRetiredBytes+=old.bytes();return old.bytes();
        },geometryColdOrder,bytes);
        pendingGroupRetirement=geometryRetirement.awaitingReplacement();
        if(freed>0){discardEmptyArenas();budgetReclaims++;}
        return freed>=bytes;
    }

    /** Order GPU-resident keys for pressure eviction: non-drawn before drawn, finer level and farther distance first. */
    static List<LodNodeKey> gpuEvictionCandidates(Collection<LodNodeKey> keys,LodNodeKey requested,Set<LodNodeKey> recentlyDrawn,
                                                  double camX,double camY,double camZ) {
        var candidates=new ArrayList<LodNodeKey>(keys.size());
        for(var key:keys)if(!key.equals(requested))candidates.add(key);
        candidates.sort((a,b)->{
            int c=Boolean.compare(recentlyDrawn.contains(a),recentlyDrawn.contains(b));
            if(c!=0)return c;
            c=Integer.compare(a.level(),b.level());
            if(c!=0)return c;
            c=Double.compare(b.distanceSquaredTo(camX,camY,camZ),a.distanceSquaredTo(camX,camY,camZ));
            if(c!=0)return c;
            c=Integer.compare(a.x(),b.x());if(c!=0)return c;
            c=Integer.compare(a.y(),b.y());if(c!=0)return c;
            return Integer.compare(a.z(),b.z());
        });
        return candidates;
    }

    private static long gpuEvictionScore(LodNodeKey key, boolean drawn, double camX, double camY, double camZ, int idx) {
        long drawnBit = drawn ? (1L << 62) : 0L;
        long levelBits = ((long) (key.level() & 15)) << 58;
        double distSq = Math.max(0.0, key.distanceSquaredTo(camX, camY, camZ));
        long invDist34 = 0x3ffffffffL - ((Double.doubleToRawLongBits(distSq) >>> 29) & 0x3ffffffffL);
        return drawnBit | levelBits | (invDist34 << 24) | (idx & 0xffffffL);
    }

    private boolean reclaimGpuDriven(LodNodeKey requested,long bytes) {
        var drawn=gpuVisibility!=null?gpuVisibility.recentlyDrawn():directlyDrawnGeometry;
        long targetBytes=Math.max(bytes,Math.min(8L*1024L*1024L,Math.max(bytes,residentBudgetBytes>>>7)));
        int totalKeys=residentKeys.size();
        if(totalKeys>=(1<<24)){
            var order=gpuEvictionCandidates(residentKeys,requested,drawn,lastCameraX,lastCameraY,lastCameraZ);
            long freed=0;
            for(var key:order){
                if(freed>=targetBytes)break;
                var current=residents.get(key);
                if(current==null||current.bytes()<=0)continue;
                var old=removeResident(key);if(old==null)continue;
                retire(old);pendingSceneUploads.remove(key);geometryPressureRetiredBytes+=old.bytes();freed+=old.bytes();
            }
            if(freed>0){discardEmptyArenas();budgetReclaims++;}
            return freed>=bytes;
        }
        if(evictionScratchKeys.length<totalKeys){
            int cap=Math.max(256,Integer.highestOneBit(Math.max(1,totalKeys-1))<<1);
            evictionScratchKeys=new LodNodeKey[cap];
            evictionScratchScores=new long[cap];
        }
        int count=0;
        long nonDrawnBytes=0L;
        for(var key:residentKeys){
            if(key.equals(requested)||drawn.contains(key))continue;
            var current=residents.get(key);
            if(current==null||current.bytes()<=0)continue;
            evictionScratchKeys[count]=key;
            evictionScratchScores[count]=gpuEvictionScore(key,false,lastCameraX,lastCameraY,lastCameraZ,count);
            count++;
            nonDrawnBytes+=current.bytes();
        }
        if(nonDrawnBytes<targetBytes){
            for(var key:residentKeys){
                if(key.equals(requested)||!drawn.contains(key))continue;
                var current=residents.get(key);
                if(current==null||current.bytes()<=0)continue;
                evictionScratchKeys[count]=key;
                evictionScratchScores[count]=gpuEvictionScore(key,true,lastCameraX,lastCameraY,lastCameraZ,count);
                count++;
            }
        }
        Arrays.sort(evictionScratchScores,0,count);
        long freed=0;
        for(int i=0;i<count&&freed<targetBytes;i++){
            var key=evictionScratchKeys[(int)(evictionScratchScores[i]&0xffffffL)];
            var old=removeResident(key);if(old==null)continue;
            retire(old);pendingSceneUploads.remove(key);geometryPressureRetiredBytes+=old.bytes();freed+=old.bytes();
        }
        Arrays.fill(evictionScratchKeys,0,count,null);
        if(freed>0){discardEmptyArenas();budgetReclaims++;}
        return freed>=bytes;
    }

    private void forgetRefinementCost(LodNodeKey key){
        refinementService.update(key,-1);refinementService.estimate(key,false);
        refinementStates.remove(key);refinementDirty=true;
    }

    private void retire(ResidentMesh resident) {
        for(MeshPart part:resident.parts()) {if(part.paged()!=null)pagedGeometry.retire(part.paged());else part.arena().free(part.offset(),part.bytes());}
        residentBytes-=resident.bytes();residentQuads-=resident.source().quadCount();
        residentRevision++;geometryChanged(resident.tile().key());activeFingerprintDirty=true;
    }

    private void putEmptyResident(RenderTile tile,ResidentMesh current) {
        if(current!=null)retire(current);
        putResident(tile.key(),new ResidentMesh(tile,List.of(),null,0,0,0,0,0));
        updateSkyExitMask(tile.key(),0);
        pendingSceneUploads.remove(tile.key());
        materialDeferredUploads.remove(tile.key());
    }

    static int promoteSubterraneanSolidMode(int solidMode) {
        return switch (solidMode) {
            case VulkanVisibility.SOLID_SUBTERRANEAN -> VulkanVisibility.SOLID_ALWAYS;
            case VulkanVisibility.SOLID_SUBTERRANEAN_CUTOUT -> VulkanVisibility.SOLID_COMPACT_CUTOUT;
            case VulkanVisibility.SOLID_SUBTERRANEAN_TRANSLUCENT -> VulkanVisibility.SOLID_COMPACT_TRANSLUCENT;
            default -> solidMode;
        };
    }

    private static final int[] SKY_PORTAL_DX = {-1, 1, 0, 0, 0, 0};
    private static final int[] SKY_PORTAL_DY = {0, 0, -1, 1, 0, 0};
    private static final int[] SKY_PORTAL_DZ = {0, 0, 0, 0, -1, 1};

    static void forEachSkyPortalTarget(LodNodeKey owner, int skyExitMask, java.util.function.LongConsumer consumer) {
        int mask = skyExitMask & 63;
        if (owner == null || mask == 0) return;
        int lv = owner.level();
        int step = lv == 0 ? 2 : 1;
        for (int f = 0; f < 6; f++) {
            if ((mask & (1 << f)) == 0) continue;
            int nx = owner.x() + SKY_PORTAL_DX[f] * step;
            int ny = owner.y() + SKY_PORTAL_DY[f] * step;
            int nz = owner.z() + SKY_PORTAL_DZ[f] * step;
            long pk = LodNodeKey.pack(lv, nx, ny, nz);
            if (pk != LodNodeKey.UNPACKED) consumer.accept(pk);
            if (lv == 0) {
                long up = LodNodeKey.pack(1, Math.floorDiv(nx, 2), Math.floorDiv(ny, 2), Math.floorDiv(nz, 2));
                if (up != LodNodeKey.UNPACKED) consumer.accept(up);
            } else if (lv == 1) {
                long down = LodNodeKey.pack(0, nx << 1, ny << 1, nz << 1);
                if (down != LodNodeKey.UNPACKED) consumer.accept(down);
            }
            if (f == 2) {
                int ny2 = ny - step;
                long pk2 = LodNodeKey.pack(lv, nx, ny2, nz);
                if (pk2 != LodNodeKey.UNPACKED) consumer.accept(pk2);
                if (lv == 0) {
                    long up2 = LodNodeKey.pack(1, Math.floorDiv(nx, 2), Math.floorDiv(ny2, 2), Math.floorDiv(nz, 2));
                    if (up2 != LodNodeKey.UNPACKED) consumer.accept(up2);
                } else if (lv == 1) {
                    long down2 = LodNodeKey.pack(0, nx << 1, ny2 << 1, nz << 1);
                    if (down2 != LodNodeKey.UNPACKED) consumer.accept(down2);
                }
            }
        }
    }

    private static boolean hasSubterraneanPart(List<MeshPart> parts) {
        for (int i = 0; i < parts.size(); i++) {
            int mode = parts.get(i).solidMode();
            if (promoteSubterraneanSolidMode(mode) != mode) return true;
        }
        return false;
    }

    private List<MeshPart> effectiveParts(LodNodeKey key, ResidentMesh mesh) {
        if (mesh == null || mesh.bytes() == 0) return List.of();
        List<MeshPart> parts = mesh.parts();
        if (skyPortalRefCount.isEmpty() || !hasSubterraneanPart(parts)) return parts;
        long pk = key.packed();
        if (pk == LodNodeKey.UNPACKED || skyPortalRefCount.get(pk) <= 0) return parts;
        List<MeshPart> promoted = new ArrayList<>(parts.size());
        for (int i = 0; i < parts.size(); i++) {
            MeshPart p = parts.get(i);
            int mode = promoteSubterraneanSolidMode(p.solidMode());
            promoted.add(mode == p.solidMode() ? p : new MeshPart(
                    p.arena(), p.offset(), p.quadCount(), p.bytes(), p.rectangle(), p.detailAttributes(),
                    p.layerMask(), p.batchKey(), p.centerX(), p.centerY(), p.centerZ(), p.format(), p.paged(), p.faces(), mode));
        }
        return promoted;
    }

    private void updateSkyExitMask(LodNodeKey owner, int newMask) {
        int next = newMask & 63;
        long ownerPk = owner == null ? LodNodeKey.UNPACKED : owner.packed();
        if (ownerPk == LodNodeKey.UNPACKED) return;
        int prev = skyExitMaskByOwner.get(ownerPk) & 63;
        if (prev == next) return;
        int removed = prev & ~next;
        int added = next & ~prev;
        if (removed != 0) {
            forEachSkyPortalTarget(owner, removed, targetPk -> {
                if (skyPortalRefCount.addTo(targetPk, -1) <= 1) {
                    skyPortalRefCount.remove(targetPk);
                    notifySkyPortalChanged(targetPk);
                }
            });
        }
        if (next != 0) skyExitMaskByOwner.put(ownerPk, (byte) next);
        else skyExitMaskByOwner.remove(ownerPk);
        if (added != 0) {
            forEachSkyPortalTarget(owner, added, targetPk -> {
                if (skyPortalRefCount.addTo(targetPk, 1) == 0) {
                    notifySkyPortalChanged(targetPk);
                }
            });
        }
    }

    private void notifySkyPortalChanged(long targetPacked) {
        LodNodeKey targetKey = LodNodeKey.unpack(targetPacked);
        ResidentMesh cur = residents.get(targetKey);
        if (cur != null && cur.bytes() > 0 && hasSubterraneanPart(cur.parts())) {
            geometryChanged(targetKey);
        }
    }

    /** Used only for loading/reset; normal input changes enqueue their explicit keys. */
    private void invalidateUploadQueue() {
        for(var tile:input.tiles()) {
            ResidentMesh current=residents.get(tile.key());
            if(current!=null&&current.sameSource(tile.mesh()))continue;
            if(tile.mesh().vertexCount()==0&&!debugEvicted.contains(tile.key()))putEmptyResident(tile,current);
            else pendingSceneUploads.put(tile.key(),tile);
        }
        if(!input.emptyMap().isEmpty()){
            boolean gpuDriven=gpuDrivenMode();
            input.emptyMap().forEachPacked(
                    (pk,flags)->{
                        LodNodeKey k=!gpuDriven||!debugEvicted.isEmpty()?LodNodeKey.unpack(pk):null;
                        if(k!=null&&(debugEvicted.contains(k)||(!gpuDriven&&!geometryDemandTargets.contains(k))))return;
                        putEmptyPacked(pk,flags);
                    },
                    (k,flags)->{
                        if(!debugEvicted.contains(k)&&(gpuDriven||geometryDemandTargets.contains(k)))putEmptyOverflow(k,flags);
                    });
        }
        pendingUploads=!pendingSceneUploads.isEmpty();
    }

    private void geometryChanged(LodNodeKey key) {
        ResidentMesh current=residents.get(key);
        // Empty nodes without an allocated GPU slot only touch gpuReadyKeys/terminalEmpty
        // and must not churn geometryRevision or dirtyGeometry / updateGpuLayout().
        if(!needsGpuSlotUpdate(current==null?0L:current.bytes(),gpuNodeIndices.containsKey(key))) {
            dirtyGeometry.remove(key);
            return;
        }
        geometryRevision++;
        dirtyGeometry.add(key);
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
        transitionUploads.clear();transitionUploadNanos=0;
        geometryMigrations.clear();uploadDebtNanos=uploadOverruns=migratedGeometryBytes=0;
        if(pagedGeometry!=null){pagedGeometry.close();pagedGeometry=null;}
        activeResidentKeysEd=null;activeUnderlayKeysEd=null;activeUploadReadyKeysEd=null;gpuInstallBatchDepth=0;
        opaqueBankBatchKeys.clear();transBankBatchKeys.clear();
        RenderSystem.assertOnRenderThread();
        if (gpuVisibility != null) { gpuVisibility.close(); gpuVisibility = null; }
        gpuVisibilityAttempted = false;
        if (bakeKernel != null) { bakeKernel.close(); bakeKernel = null; }
        bakeKernelAttempted = false;
        if (idMesher != null) { idMesher.close(); idMesher = null; }
        idMesherAttempted = false;
        staleGpuInvalidations.clear();
        if (ssao != null) { ssao.close(); ssao = null; }
        if (disabledAo != null) { disabledAo.close(); disabledAo = null; }
        if (distantFrameUniform != null) { distantFrameUniform.close(); distantFrameUniform = null; }
        closeDistantFrameRing();
        ssaoAttempted = false; ssaoFailure = "";
        for (GeometryArena arena : arenas) {
            arena.close();
        }
        arenas.clear();
        materials.close();
        geometryPlans.clear();
        clearEncodedResults();
        prepackedGeometry.clear();
        hotPackedBytes=0;
        pendingHotTopology=null;
        bulkUpload = null;
        packedUsedTiles=packedLayerRemapTiles=packedLayerRemapQuads=0;
        geometryPageLimitChecked = false;
        geometryPageBytes = GEOMETRY_MODE.pageBytes;
        geometryPlans.setPageBytes(geometryPageBytes);
        residents.clear();residentPacked.clear();
        skyExitMaskByOwner.clear();skyPortalRefCount.clear();
        emptyResidents.clear();emptyRootKeys.clear();lastEmptyRootPacked = LodNodeKey.UNPACKED;lastEmptyRootSet = null;canonicalRoots.clear();if(emptyOverflowRootKeys!=null)emptyOverflowRootKeys.clear();emptyOrphanCandidates.clear();
        residentIndex.clear();residentKeys=SceneSet.empty();uploadReadyKeys=SceneSet.empty();gpuReadyKeys=SceneSet.empty();gpuUnderlayKeys=SceneSet.empty();gpuUnderlayPacked.clear();gpuUnderlayPacked.trim(256);maskedUnderlayKeys=SceneSet.empty();maskedUnderlayPacked.clear();maskedUnderlayPacked.trim(256);descendantMasks.clear();cpuReadyCoverage.clear();
        refinementService.clear();refinementStates.clear();geometryTargets=geometryDemandTargets=Set.of();refinementSubmittedReady=Set.of();geometryCachedNodes=0;geometryCachedBytes=geometryUnselectedRetiredBytes=geometryDetachedRetiredBytes=0;refinementDirty=true;lastRefinementPlan=0;refinementAppliedRevision=-1;
        refinementSourceRequests=refinementSourceGaps=Set.of();
        directlyDrawnGeometry=Set.of();
        geometryRetirement.clear();geometryUploadCursor.clear();uploadPlanView=null;
        geometryColdOrder=List.of();geometryRetirementNeeded=false;geometryRetainedActualBytes=geometryPressureRetiredBytes=0;
        pendingGroupRetirement=false;refinementApplyNanos=0;
        residencyView=null;residencyViewEpoch++;refinementGroups=refinementDeferredGroups=geometryBudgetWaiting=0;
        recentDraws.clear();recentGeometry=Set.of();lastUseSample=0;lastZoomNanos=0L;
        shadowUseSample.clear();lastShadowUseSample=0;shadowUseChecked=false;sampleShadowUse=false;
        refinementPlannedBytes=refinementPlanNanos=refinementCoverageBytes=0;
        refinementStatus=dev.farfield.lod.selection.RefinementPlanner.Status.EMPTY;
        residentRootReferences.clear();residentRootReferences.trim(256);activeAncestorReferences.clear();activeAncestorReferences.trim(256);
        sceneInputs.ready(SceneSet.empty(),sceneInputs.latest().inputVersion());preparedScene=SceneInputService.State.empty(-1);
        pendingSceneUploads.clear();materialDeferredUploads.clear();orphanCandidates.clear();adoptedCut=SceneSet.empty();
        sceneBackpressured=false;
        catchUpBurstActive=false;
        scenePublicationBacklog=0;
        stableSlots=null;previousSceneParts=SceneList.empty();previousSceneBuckets=SceneList.empty();
        stableFrameNodes=SceneList.empty();stableInstances=SceneList.empty();readinessIndex.clear();
        liveFrameNodes=new FrameNode[0];liveFrameNodeCount=0;liveInstances=new LayoutPart[0];liveInstanceCount=0;
        liveOrder=new LodNodeKey[0];liveOrderCount=0;liveResidentOrder=new ResidentMesh[0];liveResidentOrderCount=0;
        lastGpuViewValid=false;lastGpuViewZoom=1.0f;lastResidencyViewUpdateNanos=0L;
        maskAllocator.clear();nearMaskNodes.clear();nearMaskNodes.trim(1024);nextNearMaskNodes.clear();nextNearMaskNodes.trim(1024);
        readinessPatchLog.clear();readinessColumnPatches=readinessColumnSkips=texelPatchesApplied=underlayTexelPatches=0;
        allReadinessDirty=true;
        gpuOrder = List.of(); gpuResidentOrder = List.of(); gpuLayout = List.of();
        gpuBatches = List.of(); gpuCandidates = List.of();
        gpuNodeIndices.clear(); gpuNodeIndices.trim(256); gpuNodeIndexByPacked.clear(); gpuNodeIndexByPacked.trim(256); dirtyGeometry.clear(); dirtyGeometry.trim(256); dirtyFrameNodes.clear(); dirtyFrameNodes.trim(256);
        gpuLayoutBuilds = gpuLayoutPatches = gpuPatchedNodes = gpuTemplateBuilds = gpuTemplatePatches = 0;
        gpuInstanceRevision = 0;
        gpuPartCount = gpuCoveredChunks = 0;
        gpuOrderRevision = -1; residentRevision = geometryRevision = 0;
        candidateKeys = desiredRoots = Set.of(); pendingUploads = true; hotRestoreUploads=false; externalHotRestore=false;
        debugEvicted.clear(); streamingFeedback.clear();
        activeCut = SceneSet.empty();
        if (frameStream != null) {
            frameStream.close();
            frameStream = null;
        }
        if (readinessStream != null) {
            readinessStream.close();
            readinessStream = null;
        }
        gpuFramePayloads.clear();
        shadowPlans.clear();
        cachedSodiumReadiness = null;
        geometryAddressIndex.clear();indexedAddressParts=SceneList.empty();
        freePayloadImage();
        if (uploadScratch != null) {
            MemoryUtil.memFree(uploadScratch);
            uploadScratch = null;
        }
        VulkanPassHooks.clear();
        cameraMotion.reset();
        cameraMotionActive = false;
        terrainMotionActive = false;
        lastAlphaSortNanos = 0L;
        lastReadinessApplyNanos = 0L;
        lastStreamingDrainNanos = 0L;
        evictionScratchKeys = new LodNodeKey[0];
        evictionScratchScores = new long[0];
        frameGapStage = 0;
        activeFrameGapStage = 0;
        if (renderThreadSampler != null) {
            renderThreadSampler.stop();
            renderThreadSampler = null;
        }
        translucentPlan = null;
        alphaOrder=new SparseDepthOrder();indexedAlphaLayout=List.of();sparseAlphaValid=false;legacyAlphaLayout=null;legacyAlphaCut=null;
        previousTransparencyView = null;
        gpuTranslucencyPlan = null;
        gpuShadowPlan = null;
        cachedReadinessPages = null;
        clippedReadinessPages = null;
        tileReadinessMasks.clear();
        rawTileReadinessMasks.clear();
        rawReadinessEpoch = 0;
        cachedGpuFramePreparation = null;
        cachedGpuFrameTemplate = null;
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
        var list = new ArrayList<RenderTile>(activeCut.size());
        for (var key : activeCut) {
            var r = residents.get(key);
            if (r != null) list.add(r.tile());
            else if (emptyResidents.contains(key)) list.add(RenderTile.empty(key));
        }
        activeFingerprint = fingerprint(list);
        activeFingerprintDirty = false;
    }

    private static String fingerprint(Collection<RenderTile> tiles) {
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
    private static boolean sameTileKeys(List<RenderTile> left, List<RenderTile> right) {
        if (left == right) return true;
        if (left.size() != right.size()) return false;
        for (int i = 0; i < left.size(); i++) if (!left.get(i).key().equals(right.get(i).key())) return false;
        return true;
    }
    private record Snapshot(long generation, long revision, long membershipRevision, ClientLevel level,
                            Collection<RenderTile> tiles, Set<LodNodeKey> desiredKeys, Set<LodNodeKey> knownDiskKeys,
                            SceneInputService.State scene) {}
    private record PreparedFrame(long generation, long revision, GpuBuffer stream, int commandBytes, int instanceBytes,
                                 GpuBufferSlice transform, GpuBuffer readiness, GpuBuffer materials, int tileCount, int coarseCount, int coveredChunks,
                                 long texturedQuads, long detailQuads, long cutoutQuads, long translucentQuads, int cornerAttributeTiles,
                                 List<Batch> batches, List<LayoutBatch> layout, List<LayoutPart> instances, List<FrameNode> frameNodes, Matrix4f view,
                                 Matrix4f projection, Set<LodNodeKey> activeCut,
                                 double cameraX, double cameraY, double cameraZ,
                                 VulkanVisibility.Frame gpuFrame) {}
    private record BatchKey(GeometryArena arena, GpuBuffer pageToken,int layerMask) {
        BatchKey(GeometryArena arena,int layerMask){this(arena,null,layerMask);}
        GpuBuffer vertices(){return arena==null?pageToken:arena.buffer;}
    }
    record Batch(GpuBuffer vertices, int first, int count, int layerMask) {}
    private record ShadowPlan(List<LayoutBatch> layout, List<LayoutPart> instances, List<FrameNode> nodes, Set<LodNodeKey> cut,
                              AABB bounds, int commandOffset, boolean[] casterNodes,
                              boolean anyCaster, List<Batch> batches) {
        boolean matches(PreparedFrame frame, AABB requestedBounds, int requestedOffset) {
            // Stable node addresses make readiness-mask edits irrelevant to caster selection.
            return layout == frame.layout() && instances == frame.instances() && cut == frame.activeCut()
                    && commandOffset == requestedOffset
                    && bounds.minX == requestedBounds.minX && bounds.minY == requestedBounds.minY
                    && bounds.minZ == requestedBounds.minZ && bounds.maxX == requestedBounds.maxX
                    && bounds.maxY == requestedBounds.maxY && bounds.maxZ == requestedBounds.maxZ;
        }
    }
    private record ClassicDraw(GpuBuffer vertices, int vertexCount, int firstVertex,
                               int instance, boolean cpuSelected, double depth) {}
    private record TranslucencyPlan(Matrix4f view, double cameraX, double cameraY, double cameraZ,
                                    int[] instances, List<Batch> batches,boolean gpuSorted) {
        boolean matches(PreparedFrame frame) {
            return cameraX == frame.cameraX() && cameraY == frame.cameraY() && cameraZ == frame.cameraZ()
                    && view.equals(frame.view());
        }
    }
    private record AlphaSort(SparseDepthOrder target,List<LayoutBatch> layout,int capacity,double x,double y,double z,SparseDepthOrder.Sorted order) {}
    private record GpuTranslucencyPlan(List<LayoutBatch> layout,byte[] centers,int count,TranslucencyPlan plan) {}
    private Set<LodNodeKey> gpuShadowSourceCut;private int gpuShadowLevel;
    private record GpuShadowPlan(SceneList<LayoutPart> instances,SceneSet<LodNodeKey> cut,SceneList<VulkanSubmission.Caster> casters) {}
    private record FrameNode(ResidentMesh resident, int x, int y, int z,
                             int[] sectionMasks, int maskBase, boolean cpuSelected, boolean hasDescendantBits) {}
    private record GpuFrameTemplate(ClientLevel level, List<LodNodeKey> order, long residentRevision,
                                    long geometryRevision, FrameReadinessCache rawPages, long readinessEpoch,
                                    int renderDistance, int cameraChunkX, int cameraChunkZ,
                                    List<FrameNode> nodes, Set<LodNodeKey> preparedNodes,
                                    int visibleCount, int coarseCount, int maskTexels, int deferredTiles,
                                    long texturedQuads, long detailQuads, long cutoutQuads, long translucentQuads,
                                    int cornerAttributeTiles) {
        boolean matches(ClientLevel level, List<LodNodeKey> order, long residentRevision,
                        long geometryRevision, FrameReadinessCache rawPages, long readinessEpoch,
                        int renderDistance, int cameraChunkX, int cameraChunkZ) {
            return this.residentRevision == residentRevision && this.geometryRevision == geometryRevision
                    && sameWindow(level, order, rawPages, readinessEpoch, renderDistance, cameraChunkX, cameraChunkZ);
        }
        boolean sameWindow(ClientLevel level, List<LodNodeKey> order, FrameReadinessCache rawPages,
                           long readinessEpoch, int renderDistance, int cameraChunkX, int cameraChunkZ) {
            return this.level == level && this.order == order && this.rawPages == rawPages
                    && this.readinessEpoch == readinessEpoch && this.renderDistance == renderDistance
                    && this.cameraChunkX == cameraChunkX && this.cameraChunkZ == cameraChunkZ;
        }
    }
    private record GpuFramePayload(GpuBuffer readiness, SceneList<LayoutPart> instances,
                                   SceneList<FrameNode> nodes, int maskTexels, int instanceBytes,long geometryMoves,
                                   GeometryAddressIndex.Snapshot addresses, long maskPatchSeq) {}
    private record CachedFramePreparation(long inputRevision, long residentRevision, long geometryRevision,
                                          ClientLevel level, VulkanVisibility visibility,
                                          SodiumBridge.ReadinessSnapshot sodium, Set<LodNodeKey> activeCut,
                                          int renderDistance, double cameraX, double cameraY, double cameraZ,
                                          Matrix4f view, Matrix4f projection, List<FrameNode> nodes,
                                          Set<LodNodeKey> preparedNodes, int visibleCount, int coarseCount,
                                          int maskTexels, int deferredTiles, long texturedQuads,
                                          long detailQuads, long cutoutQuads, long translucentQuads, int cornerAttributeTiles) {
        boolean matches(Snapshot snapshot, long residentRevision, long geometryRevision,
                        VulkanVisibility visibility, SodiumBridge.ReadinessSnapshot sodium,
                        Set<LodNodeKey> activeCut, int renderDistance, CameraRenderState camera) {
            return inputRevision == snapshot.revision() && matchesScene(snapshot,residentRevision,geometryRevision,visibility,sodium,activeCut,renderDistance,camera);
        }
        boolean matchesScene(Snapshot snapshot,long residentRevision,long geometryRevision,
                        VulkanVisibility visibility,SodiumBridge.ReadinessSnapshot sodium,
                        Set<LodNodeKey> activeCut,int renderDistance,CameraRenderState camera){
            return this.activeCut==activeCut&&matchesGpuScene(snapshot,residentRevision,geometryRevision,visibility,sodium,activeCut,renderDistance,camera);
        }
        boolean matchesGpuScene(Snapshot snapshot,long residentRevision,long geometryRevision,
                        VulkanVisibility visibility,SodiumBridge.ReadinessSnapshot sodium,
                        Set<LodNodeKey> activeCut,int renderDistance,CameraRenderState camera){
            return this.residentRevision == residentRevision
                    && this.geometryRevision == geometryRevision && level == snapshot.level()
                    && this.visibility == visibility && this.sodium == sodium
                    && this.renderDistance == renderDistance
                    && Double.doubleToRawLongBits(cameraX) == Double.doubleToRawLongBits(camera.pos.x)
                    && Double.doubleToRawLongBits(cameraY) == Double.doubleToRawLongBits(camera.pos.y)
                    && Double.doubleToRawLongBits(cameraZ) == Double.doubleToRawLongBits(camera.pos.z)
                    && view.equals(camera.viewRotationMatrix) && projection.equals(camera.projectionMatrix);
        }
    }
    static float computeZoomFactor(CameraRenderState camera) {
        if (camera == null || camera.projectionMatrix == null) return 1.0f;
        int viewH = Math.max(1, Minecraft.getInstance().gameRenderer.mainRenderTarget().height);
        int fovOpt = Math.clamp(Minecraft.getInstance().options.fov().get(), 30, 110);
        float baseFocalPx = (float) (viewH * 0.5 / Math.tan(Math.toRadians(fovOpt) * 0.5));
        float curFocalPx = Math.abs(camera.projectionMatrix.m11()) * viewH * 0.5f;
        return baseFocalPx > 1.0f ? Math.clamp(curFocalPx / baseFocalPx, 1.0f, 64.0f) : 1.0f;
    }

    private record LayoutPart(int nodeIndex, MeshPart part, int firstVertex, int vertexCount, int instanceFlags) {}
    private record LayoutBatch(BatchKey key, List<LayoutPart> parts) {}
    private record Allocation(GeometryArena arena, int offset) {}
    private record MeshPart(GeometryArena arena, int offset, int quadCount, int bytes,
                            boolean rectangle, boolean detailAttributes, int layerMask, BatchKey batchKey,
                            float centerX,float centerY,float centerZ,int format,PagedGeometryStore.Allocation paged,
                            OpaqueFaceGroups faces,int solidMode) {
        MeshPart(GeometryArena arena,int offset,int quadCount,int bytes,boolean rectangle,boolean detailAttributes,int layerMask,
                 BatchKey batchKey,float x,float y,float z,int format,PagedGeometryStore.Allocation paged,OpaqueFaceGroups faces){
            this(arena,offset,quadCount,bytes,rectangle,detailAttributes,layerMask,batchKey,x,y,z,format,paged,faces,VulkanVisibility.SOLID_DISCARD);
        }
        MeshPart(GeometryArena arena,int offset,int quadCount,int bytes,boolean rectangle,boolean detailAttributes,int layerMask,
                 BatchKey batchKey,float x,float y,float z,int format,PagedGeometryStore.Allocation paged){
            this(arena,offset,quadCount,bytes,rectangle,detailAttributes,layerMask,batchKey,x,y,z,format,paged,null,VulkanVisibility.SOLID_DISCARD);
        }
        MeshPart(GeometryArena arena,int offset,int quadCount,int bytes,boolean rectangle,boolean detailAttributes,
                 int layerMask,BatchKey batchKey,float x,float y,float z) {
            this(arena,offset,quadCount,bytes,rectangle,detailAttributes,layerMask,batchKey,x,y,z,rectangle?1:detailAttributes?3:0,null,null,VulkanVisibility.SOLID_DISCARD);
        }
    }
    private record UploadResult(ResidentMesh resident, boolean reused) {}
    private record ResidentMesh(ResidentGeometry geometry, List<MeshPart> parts, AABB bounds, long bytes,
                                int texturedQuads, int detailQuads, int cutoutQuads, int translucentQuads,
                                dev.farfield.diagnostics.SourceTimeline.Receipt receipt) {
        ResidentMesh(RenderTile tile,List<MeshPart> parts,AABB bounds,long bytes,int textured,int detail,int cutout,int translucent){
            this(new ResidentGeometry(tile),parts,bounds,bytes,textured,detail,cutout,translucent,sourceReceipt(tile));
        }
        ResidentMesh(RenderTile tile,List<MeshPart> parts,AABB bounds,long bytes,int textured,int detail,int cutout,int translucent,
                     dev.farfield.diagnostics.SourceTimeline.Receipt receipt){
            this(new ResidentGeometry(tile),parts,bounds,bytes,textured,detail,cutout,translucent,receipt);
        }
        RenderTile tile(){return geometry.tile();}
        QuadMesh source() { return tile().mesh(); }
        boolean sameSource(QuadMesh mesh){return geometry.sameSource(mesh);}
        boolean hasCornerAttributes() {
            if (detailQuads > 0) return true;
            for (int i = 0; i < parts.size(); i++) {
                MeshPart p = parts.get(i);
                if ((p.layerMask() & 1) == 0) continue;
                int fmt = p.format() & 127;
                if (p.detailAttributes() || (fmt & 3) == PagedGeometryCodec.LEGACY_DETAIL
                        || (fmt & (PagedGeometryCodec.COLORS | PagedGeometryCodec.LIGHTS)) != 0) return true;
            }
            return false;
        }
    }
}
