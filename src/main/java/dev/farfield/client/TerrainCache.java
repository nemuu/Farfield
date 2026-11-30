package dev.farfield.client;

import dev.farfield.FarField;
import dev.farfield.api.remote.RemoteFactsBatch;
import dev.farfield.api.remote.RemoteCommitResult;
import dev.farfield.lod.facts.RemoteFactsCommitter;
import dev.farfield.client.cache.RemoteAuthority;
import dev.farfield.diagnostics.PerformanceMetrics;
import dev.farfield.client.render.LodRenderer;
import dev.farfield.client.render.RenderTile;
import dev.farfield.client.render.PackedGeometry;
import dev.farfield.client.render.HotGpuTopology;
import dev.farfield.lod.selection.StreamingWindow;
import dev.farfield.lod.selection.WindowScan;
import dev.farfield.lod.selection.SnapshotBudget;
import dev.farfield.lod.selection.SnapshotLease;
import dev.farfield.lod.selection.ResidentBudget;
import dev.farfield.lod.selection.RebuildQueue;
import dev.farfield.lod.selection.TickWorkBudget;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import dev.farfield.client.importer.LocalWorldImporter;
import dev.farfield.client.importer.ImportSource;
import dev.farfield.client.importer.ImportPaths;
import dev.farfield.client.cache.CacheWriterLease;
import dev.farfield.client.cache.CacheRetention;
import dev.farfield.client.cache.DerivedCacheState;
import dev.farfield.client.cache.HotTerrainSnapshot;
import dev.farfield.client.cache.GeometryPageStore;
import dev.farfield.client.facts.CapturedTerrain;
import dev.farfield.client.facts.TerrainFactsCapture;
import dev.farfield.client.facts.TerrainRebaker;
import dev.farfield.client.material.MaterialResolver;
import dev.farfield.client.material.NativeDetailCapture;
import dev.farfield.lod.facts.WorldSectionFacts;
import dev.farfield.lod.facts.WorldFactsStorage;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import dev.farfield.lod.TileMesher;
import dev.farfield.lod.QuadMesh;
import dev.farfield.lod.VoxelTile;
import dev.farfield.lod.VoxelMemory;
import dev.farfield.lod.hierarchy.HierarchyStorage;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.HierarchySelector;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;

import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.*;
import java.util.concurrent.*;

/** Client snapshots; one serial disk owner; bounded parallel pure-CPU meshing. */
final class TerrainCache {
    private static final int MAX_LEVEL = HierarchyStorage.DEFAULT_MAX_LEVEL;
    // Empty bricks carry no mesh bytes but still prove coverage to the GPU tree.
    // A 64-chunk view can contain more than 8192 air bricks; evicting them as
    // captures arrive repeatedly rebuilds the cut and defeats the cache.
    private static final boolean CACHE_REPLAY = Boolean.getBoolean("farfield.cacheReplay");
    private static final boolean TRACE_FRAME_EVENTS = Boolean.getBoolean("farfield.traceFrameEvents");
    private static boolean zoomAwareStreaming(){return !"false".equalsIgnoreCase(System.getProperty("farfield.zoomAwareStreaming"));}
    /** Rebuild live captures from committed cores held in memory instead of reading them back (default off). */
    static final boolean LIVE_REBUILD = dev.farfield.client.ExecutionDefaults.enabled("farfield.liveRebuild");
    // Cores held in memory for live rebuilds (farfield.liveWindowMiB). 64 MiB held ~20k sections, a few seconds of
    // remote coverage: views whose neighbours were evicted fell back to reading 27 cores from storage on the owner.
    /**
     * farfield.liveDebounceMillis (default 8000, was 3000): how long a live view with missing neighbours waits before a
     * stored partial bake. During intake cores wait seconds in the capture buffer, so at 3 s many views were baked
     * partial and again when the neighbour arrived. Complete neighbourhoods are still decided at
     * once and on-screen views still get their eager preview.
     */
    private static final long LIVE_WINDOW_BYTES=Math.max(16,Long.getLong("farfield.liveWindowMiB",192L))*1024*1024,LIVE_DEBOUNCE_NANOS=Math.max(100L,Long.getLong("farfield.liveDebounceMillis",8000L))*1_000_000L;
    /**
     * farfield.liveHoldPartialMillis (default 60000, 0 disables): a timed-out live view whose
     * missing neighbours are simply not captured yet keeps waiting up to this long instead of a stored partial bake
     * that is redone when they arrive. On-screen views keep their eager preview meanwhile. Partial live bakes fell from
     * about 131k to 37k per fill, all bakes by about 15%, and the current view completed about 8 s earlier.
     */
    private static final long LIVE_HOLD_PARTIAL_NANOS=Math.max(0L,Long.getLong("farfield.liveHoldPartialMillis",60_000L))*1_000_000L;
    /** Coalesce rebuilds of a recently built view for one debounce period (farfield.liveCooldown, default off). */
    private static final boolean LIVE_COOLDOWN=Boolean.getBoolean("farfield.liveCooldown");
    private final AtomicInteger liveInFlight=new AtomicInteger();
    private final AtomicLong liveComplete=new AtomicLong(),livePartial=new AtomicLong(),liveFallback=new AtomicLong(),
            liveDropped=new AtomicLong(),liveDispatched=new AtomicLong(),liveStale=new AtomicLong();
    private volatile long liveTick;
    private volatile int liveCameraX,liveCameraY,liveCameraZ,liveNativeDistance;
    private volatile dev.farfield.lod.selection.ScreenSpaceView liveScreen;
    private volatile Map<Long,Integer> surfaceHints=Map.of();
    private final java.util.concurrent.atomic.AtomicLong coalescedRebuildAdmissions=new java.util.concurrent.atomic.AtomicLong();
    // Preserve an explicit old edgeCoarse policy unless the new policy is explicitly selected.
    private static final boolean RENDERED_NATIVE_PRIORITY=System.getProperty("farfield.renderedNativePriority")!=null
            ?dev.farfield.client.ExecutionDefaults.enabled("farfield.renderedNativePriority"):System.getProperty("farfield.edgeCoarse")==null;
    private static final boolean LIVE_SURFACE_PRIORITY=dev.farfield.client.ExecutionDefaults.enabled("farfield.liveSurfacePriority");
    private static final boolean SURFACE_PRIORITY=dev.farfield.client.ExecutionDefaults.enabled("farfield.surfacePriority");
    private volatile dev.farfield.lod.selection.NativeCoverage liveNativeCoverage=dev.farfield.lod.selection.NativeCoverage.empty();
    private final AtomicLong liveNativeDeferred=new AtomicLong();
    private final AtomicLong liveUrgent=new AtomicLong();
    private long frameStartTraceCalls,frameStartTraceNanos,tickTraceCalls,tickTraceNanos;
    /** Render-thread CPU, always on: frame start, tick, and the tick's capture/preload/evict+select (calls, nanos). */
    private final long[] renderThreadNanos=new long[5];private long renderThreadTicks,renderThreadFrames;
    private static final String[] RENDER_THREAD_STEPS={"frameStart","tick","tickCapture","tickPreload","tickSelect"};
    private static final String[] TICK_WORK_STEPS={"drain","window","priorities","captureWarm","workingSet","streaming","preloadEvictSelect"};
    private final long[] tickWorkNanos=new long[TICK_WORK_STEPS.length];
    private long tickWorkStep(int index,long started){long now=System.nanoTime();tickWorkNanos[index]+=now-started;return now;}
    private static final String[] TICK_WINDOW_STEPS={"hotMats","warmPublish","refreshWindow","windowCatchUp","factsIndex"};
    private final long[] tickWindowNanos=new long[TICK_WINDOW_STEPS.length];
    private volatile FarFieldConfig config;
    private final AtomicLong seedPreviewEpoch=new AtomicLong();
    private boolean previewClearRequested,previewClearing;

    private final LodRenderer renderer;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), runnable -> {
                var thread = new Thread(runnable, "FarField terrain worker");
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY - 2);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private final ConcurrentLinkedQueue<Session> retiredSessions=new ConcurrentLinkedQueue<>();
    private final AtomicInteger retiringSessions=new AtomicInteger();
    private final ScheduledExecutorService retentionWorker=Executors.newSingleThreadScheduledExecutor(r->{
        var thread=new Thread(r,"FarField cache retention");thread.setDaemon(true);thread.setPriority(Thread.MIN_PRIORITY);return thread;
    });
    private volatile CacheRetention.Result diskUsage=new CacheRetention.Result(0,0,0,false);
    private volatile boolean shuttingDown;
    private boolean retentionStarted,maintenanceQueued;
    private static final long DISK_BUDGET_BYTES=Math.clamp(Long.getLong("farfield.diskBudgetMiB",16384L),64L,1048576L)*1024*1024;
    private static final long RETENTION_MILLIS=Math.clamp(Long.getLong("farfield.cacheRetentionDays",30L),1L,3650L)*86400000L;
    private final ConcurrentLinkedQueue<Runnable> completions = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Runnable> backgroundCompletions = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Runnable> priorityCompletions = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Runnable> essentialIo = new ConcurrentLinkedQueue<>();
    // Accepted geometry loads (512 keys) and source rebuilds (16 keys) share fair read turns.
    private final ConcurrentLinkedQueue<Runnable> readContinuations = new ConcurrentLinkedQueue<>();
    private final dev.farfield.client.cache.VisibleReadQueue visibleReads=new dev.farfield.client.cache.VisibleReadQueue(1024,32);
    private final dev.farfield.client.cache.RemoteCommitQueue remoteIo=new dev.farfield.client.cache.RemoteCommitQueue();
    private final dev.farfield.client.cache.ColumnRecovery.DemandCursor sourceDemand=new dev.farfield.client.cache.ColumnRecovery.DemandCursor();
    private long visibleSourceRebuildHints;
    private long visibleExistingGeometryDiscoveries;
    private long visibleGeometryLoadHints;
    private int sourceDemandX=Integer.MIN_VALUE,sourceDemandZ=Integer.MIN_VALUE;
    /** Accepted capture/source snapshots and live dispatch (each live build reserves its cores plus 4 MiB); farfield.captureBudgetMiB (default 192; 64 held live dispatch to about 13 builds at a time). */
    private final SnapshotBudget captureBytes=new SnapshotBudget(Math.clamp(Long.getLong("farfield.captureBudgetMiB",192L),64L,1024L)*1024*1024,TerrainWorkExecutor.memoryBudget()),meshBytes=new SnapshotBudget(Math.max(96L*1024*1024,TerrainWorkExecutor.memoryBudget().limit()*3/7),TerrainWorkExecutor.memoryBudget());
    // Both scale with farfield.workMemoryMiB: at its 224 MiB default they stay 192 MiB (bakes and pending commits)
    // and 96 MiB (meshes); a larger work budget lets fast live dispatch bake off-thread instead of on the client.
    private final SnapshotBudget rebuildBytes=new SnapshotBudget(TerrainWorkExecutor.memoryBudget().limit()*6/7,TerrainWorkExecutor.memoryBudget());
    private final SnapshotBudget nativeAssemblyBytes=new SnapshotBudget(96L*1024*1024,TerrainWorkExecutor.memoryBudget());
    private final dev.farfield.lod.facts.SharedFactBudget sharedFacts=new dev.farfield.lod.facts.SharedFactBudget(TerrainWorkExecutor.memoryBudget(),64L*1024*1024);
    private final dev.farfield.lod.selection.MotionPrefetch motionPrefetch=new dev.farfield.lod.selection.MotionPrefetch();
    private Set<LodNodeKey> prefetchKeys=Set.of();
    private final Set<LodNodeKey> prefetchedResident=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<>();
    private long prefetchRequested,prefetchUsed,prefetchCancelled;
    private final SnapshotBudget prefetchBytes=new SnapshotBudget(8L*1024*1024,TerrainWorkExecutor.memoryBudget());
    private final SnapshotBudget geometryCacheBytes=new SnapshotBudget(64L*1024*1024,TerrainWorkExecutor.memoryBudget());
    private final java.util.concurrent.atomic.AtomicLong geometrySaveNoBudget=new java.util.concurrent.atomic.AtomicLong(),geometrySaveLaneFull=new java.util.concurrent.atomic.AtomicLong(),
            geometrySaveZeroFace=new java.util.concurrent.atomic.AtomicLong();
    private final dev.farfield.client.cache.GeometryWriteback geometryWriteback=new dev.farfield.client.cache.GeometryWriteback(
            error->FarField.LOGGER.warn("Cannot complete rebuildable geometry writeback",error));
    private final dev.farfield.client.cache.CheckpointWriteback checkpointWrites=new dev.farfield.client.cache.CheckpointWriteback(
            error->FarField.LOGGER.warn("Cannot save FarField working set directory",error));
    private long nextCheckpointTick,sessionStartTick;
    private long lastCheckpointIndexRevision=-1L,lastCheckpointMembershipRevision=-1L,lastCheckpointIdInserts=-1L,lastCheckpointTick=Long.MIN_VALUE;
    private StreamingWindow lastCheckpointWindow;
    private boolean checkpointQueued;
    /** Size and window of the working set this session restored; a partial reload must not replace it. */
    private int restoredCheckpointNodes;private StreamingWindow restoredCheckpointWindow;
    private final dev.farfield.client.render.CheckpointIndex checkpointIndex=new dev.farfield.client.render.CheckpointIndex();
    private final SnapshotBudget checkpointBytes=new SnapshotBudget(128L*1024*1024,TerrainWorkExecutor.memoryBudget());
    private final it.unimi.dsi.fastutil.longs.LongSet loaded = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private final dev.farfield.lod.selection.NativeSectionQueue captures = new dev.farfield.lod.selection.NativeSectionQueue();
    private long nativeUnaccepted;
    private final dev.farfield.lod.hierarchy.PackedNodeStateTable nodeStates=new dev.farfield.lod.hierarchy.PackedNodeStateTable(KNOWN_NODES*2);
    private final dev.farfield.lod.hierarchy.PackedRequestQueue gpuRequests=new dev.farfield.lod.hierarchy.PackedRequestQueue(nodeStates);
    private long admissionViewEpoch=-1;
    private final Set<LodNodeKey> budgetDeferred=nodeStates.flaggedSet(dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_BUDGET_DEFERRED,64);
    private final dev.farfield.lod.selection.ResidentCostHints residentCostHints=new dev.farfield.lod.selection.ResidentCostHints(StreamingWindow.MAX_KNOWN_NODES);
    private long admissionHintChecks,admissionHintDeferrals;
    private LodNodeKey admissionCamera;
    private long budgetDeferrals;
    private final Set<LodNodeKey> debugAwaitingFeedback=nodeStates.flaggedSet(dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_AWAITING_FEEDBACK,64);
    private Set<LodNodeKey> visibleRoots = Set.of();
    private final Set<LodNodeKey> dirtyDiskAdded=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<>(),dirtyDiskRemoved=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<>();
    private ArrayDeque<LodNodeKey> pendingWarmCoarseKeys=new ArrayDeque<>();
    private ArrayDeque<LodNodeKey> pendingWarmL0DiskKeys=new ArrayDeque<>();
    private ArrayDeque<LodNodeKey> pendingWarmSourceKeys=new ArrayDeque<>();
    private ArrayDeque<LodNodeKey> pendingWarmEmptyCoarse=new ArrayDeque<>();
    private ArrayDeque<LodNodeKey> pendingWarmEmptyL0Owners=new ArrayDeque<>();
    private ArrayDeque<LodNodeKey> pendingWarmEmptyL0=new ArrayDeque<>();
    private long pendingWarmEmptyVersion;
    private long diskRevision, visibleDiskRevision = -1, gpuRequestsReceived, gpuRequestsAlreadyResident,
            gpuRequestsOutsideDesired, preloadNoWorkSkips;
    private final Set<LodNodeKey> pendingJobs=nodeStates.flaggedSet(dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_PENDING_JOB,PENDING_LOADS);
    private int pendingL0Jobs,pendingCoarseJobs;
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet preloadSeenPacked=new it.unimi.dsi.fastutil.longs.LongOpenHashSet(256);
    private final ArrayList<LodNodeKey> warmBatchScratch=new ArrayList<>(1024);
    private final ArrayList<LodNodeKey> preloadCoarseScratch=new ArrayList<>(256);
    private final ArrayList<LodNodeKey> preloadDetailScratch=new ArrayList<>(256);
    private final ArrayList<LodNodeKey> preloadAdmittedScratch=new ArrayList<>(256);
    private final ArrayList<LodNodeKey> savedRetryScratch=new ArrayList<>(64);
    private final it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap preloadRanksPacked=new it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap(256);
    { preloadRanksPacked.defaultReturnValue(Double.NaN); }
    private it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap<LodNodeKey> preloadRanksOverflow;
    private void clearPendingJobs(){pendingJobs.clear();pendingL0Jobs=0;pendingCoarseJobs=0;}
    private void addPendingJobs(Collection<LodNodeKey> keys){for(var key:keys)if(pendingJobs.add(key)){if(key.level()==0)pendingL0Jobs++;else pendingCoarseJobs++;}}
    private void removePendingJobs(Collection<LodNodeKey> keys){for(var key:keys)if(pendingJobs.remove(key)){if(key.level()==0)pendingL0Jobs--;else pendingCoarseJobs--;}}
    private void removePendingJob(LodNodeKey key){if(pendingJobs.remove(key)){if(key.level()==0)pendingL0Jobs--;else pendingCoarseJobs--;}}
    private final it.unimi.dsi.fastutil.longs.LongSet pendingColumns = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    // Tables keyed by known nodes are sized for StreamingWindow.MAX_KNOWN_NODES once: each doubling while a
    // large world loaded rehashed 100k+ keys on the render thread (77-89 ms frames).
    private static final int KNOWN_NODES = StreamingWindow.MAX_KNOWN_NODES;
    private final Map<LodNodeKey, RenderTile> resident = new dev.farfield.lod.hierarchy.PackedKeyMap<>(32768);
    private final dev.farfield.client.cache.EmptyResidentTable emptyResidents = new dev.farfield.client.cache.EmptyResidentTable();
    private final ResidentBudget residentBudget = new ResidentBudget(MAX_LEVEL, KNOWN_NODES);
    private Set<LodNodeKey> recentlyRendered=Set.of();
    private Set<LodNodeKey> geometryWorkingSet=Set.of();
    /** GPU descriptors satisfy demand without occupying CPU payload/node budgets. */
    private final Set<LodNodeKey> gpuOnlyResidentKeys=nodeStates.flaggedSet(dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_GPU_ONLY,1024);
    private static final boolean CHECK_PRESENCE=Boolean.getBoolean("farfield.checkPresence");
    private boolean residentContains(LodNodeKey key){return nodeStates.has(key,dev.farfield.lod.hierarchy.PackedNodeStateTable.RESIDENT_MASK);}
    private boolean emptyResidentContains(LodNodeKey key){return nodeStates.has(key,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT);}
    private RenderTile residentPut(LodNodeKey key,RenderTile tile){nodeStates.setBit(key,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_RESIDENT);return resident.put(key,tile);}
    private RenderTile residentRemove(LodNodeKey key){nodeStates.clearBit(key,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_RESIDENT);return resident.remove(key);}
    private boolean present(LodNodeKey key){
        boolean present=nodeStates.has(key,dev.farfield.lod.hierarchy.PackedNodeStateTable.PRESENT_MASK);
        if(CHECK_PRESENCE&&present!=(resident.containsKey(key)||emptyResidents.contains(key)||gpuOnlyResidentKeys.contains(key)))
            throw new IllegalStateException("Resident presence index diverged at "+key);
        return present;
    }
    private final Map<LodNodeKey,Object> cpuReleaseChecks=new HashMap<>();
    private long cpuGeometryReleasedNodes,cpuGeometryReleasedBytes,cpuGeometryReloadRequests;
    private static final boolean GPU_ONLY_RESIDENCY=!Boolean.getBoolean("farfield.disableGpuOnlyResidency");
    /** Last valid CPU meshes remain drawable while their new source revision is baking. */
    private final Set<LodNodeKey> refreshingResidents=nodeStates.flaggedSet(dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING,256);
    private final Set<LodNodeKey> diskKeys=nodeStates.flaggedSet(dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_DISK_KNOWN,KNOWN_NODES);
    private final Set<LodNodeKey> failedLoads=nodeStates.flaggedSet(dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_FAILED,64);
    private final Set<LodNodeKey> missingDerived=nodeStates.flaggedSet(dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_MISSING_DERIVED,64);
    private final dev.farfield.lod.selection.LoadRetry loadRetries=new dev.farfield.lod.selection.LoadRetry();
    private Set<LodNodeKey> desiredKeys = Set.of();
    private Set<LodNodeKey> streamingKeys = Set.of();
    private Set<LodNodeKey> selectedKeys = Set.of();
    private volatile Session session;
    private StreamingWindow window;
    private dev.farfield.lod.selection.PackedNodePriorityHeap diskPriority;
    private boolean diskPriorityDirty;
    private final dev.farfield.lod.selection.NodeWindowBounds diskBounds=new dev.farfield.lod.selection.NodeWindowBounds();
    private long windowEpoch,metadataOmitted,indexRegions,indexTotalRegions,indexFailedRegions;
    private long monitorEpoch;
    private String indexLastError="";
    private final Map<Long,Boolean> importColumnKnown=new LinkedHashMap<>(128,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<Long,Boolean> e){return size()>512;}
    };
    private final it.unimi.dsi.fastutil.longs.LongSet pendingColumnChecks = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private long ticks;
    private volatile boolean hotLoading;
    private final dev.farfield.client.cache.SavedReadCursor savedReads=new dev.farfield.client.cache.SavedReadCursor(dev.farfield.client.cache.WorkingSetCheckpoint.MAX_NODES);
    private long nextFastSavedReadNanos;
    private long hotLoadingUntilTick;
    private long hotBackgroundResumeTick;
    private long hotRestoreDeadlineTick;
    private final ArrayDeque<String> pendingHotMaterials=new ArrayDeque<>();
    private String menuPrewarmSignature;
    private long menuPrewarmReloads=-1;
    private record PreloadedHot(HotTerrainSnapshot.Recent recent,HotTerrainSnapshot.Data data,
                                HotGpuTopology topology,long readNanos,long topologyNanos) {}
    private PreloadedHot preloadedHot;
    private String hotSnapshotRoute = "pending";
    private int hotSnapshotMissing;
    private boolean enabled;
    private int submittedNodes;
    /** Sections covered by the selected cut; only the status command reads it, so it is not summed every selection. */
    private int coveredBricks(){return (int)Math.min(Integer.MAX_VALUE,selectedKeys.stream().mapToLong(LodNodeKey::volumeSections).sum());}
    private boolean indexQueued;
    private boolean indexReady;
    private boolean indexScanComplete;
    private long nextIndexTick;
    private int indexFailures;
    private HierarchySelector.Index diskIndex, residentIndex;
    private final dev.farfield.lod.selection.DesiredResidency<LodNodeKey> desiredResidency=new dev.farfield.lod.selection.DesiredResidency<>();
    private final PreloadService preloadService=new PreloadService(MAX_LEVEL);
    private final dev.farfield.lod.selection.LoadCursor preloadCursor=new dev.farfield.lod.selection.LoadCursor();
    private HierarchySelector.View lastPreloadView;
    private long lastPreloadTick=Long.MIN_VALUE;
    private long preloadAppliedRevision,preloadRequestedViewEpoch=-1,preloadScanned;
    private HierarchySelector.View preloadAppliedView;
    private dev.farfield.lod.selection.ScreenSpaceView preloadAppliedScreen;
    private Set<LodNodeKey> preloadBootstrap = Set.of();
    private HierarchySelector.Index lastSelectedIndex;
    private HierarchySelector.View lastSelectedView;
    private long lastSelectedDiskRevision = -1, lastSelectedResidentRevision = -1;
    private long residentContentRevision, lastSelectedContentRevision = -1;
    private final Set<LodNodeKey> dirtyRenderNodes = new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<>();
    private final it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet dirtyEmptyNodes = new it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet();
    private Set<LodNodeKey> dirtyOverflowEmpty;
    private long nextIncrementalPublication,incrementalPublications,incrementalPublishedNodes;
    private static final class RootBucket {
        final it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<LodNodeKey> nonEmpty = new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<>();
        it.unimi.dsi.fastutil.longs.LongOpenHashSet emptyPacked;
        it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<LodNodeKey> emptyOverflow;
        boolean isEmpty() {
            return nonEmpty.isEmpty()
                    && (emptyPacked == null || emptyPacked.isEmpty())
                    && (emptyOverflow == null || emptyOverflow.isEmpty());
        }
        boolean containsEmpty(LodNodeKey key) {
            long pk = key.packed();
            if (pk == LodNodeKey.UNPACKED) return emptyOverflow != null && emptyOverflow.contains(key);
            return emptyPacked != null && emptyPacked.contains(pk);
        }
        boolean containsEmptyPacked(long pk) {
            return emptyPacked != null && emptyPacked.contains(pk);
        }
        void addEmpty(LodNodeKey key) {
            long pk = key.packed();
            if (pk == LodNodeKey.UNPACKED) {
                if (emptyOverflow == null) emptyOverflow = new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<>(4);
                emptyOverflow.add(key);
                return;
            }
            addEmptyPacked(pk);
        }
        void addEmptyPacked(long pk) {
            if (emptyPacked == null) emptyPacked = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(16);
            emptyPacked.add(pk);
        }
        boolean removeEmpty(LodNodeKey key) {
            long pk = key.packed();
            if (pk == LodNodeKey.UNPACKED) return emptyOverflow != null && emptyOverflow.remove(key);
            return removeEmptyPacked(pk);
        }
        boolean removeEmptyPacked(long pk) {
            return emptyPacked != null && emptyPacked.remove(pk);
        }
    }
    private final Map<LodNodeKey,RootBucket> renderRoots = new it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap<>();
    private final Map<LodNodeKey,RootBucket> publishedRenderRoots = new it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap<>();
    private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<LodNodeKey> canonicalRoots = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(256);
    private long lastRenderRootPacked = LodNodeKey.UNPACKED;
    private RootBucket lastRenderRootBucket;
    private boolean renderScenePublished;
    private HierarchySelector.Index lastResidentCutIndex;
    private HierarchySelector.View lastResidentCutView;
    private long lastResidentCutRevision = -1;
    private ResidentCut residentCut = new ResidentCut(Set.of());
    private LocalWorldImporter importer;
    private LocalWorldImporter.State reportedImportState;
    private long residentBytes;
    private final dev.farfield.client.render.ResidentPayloadStats residentPayloads=new dev.farfield.client.render.ResidentPayloadStats();
    private final JvmMemoryPressure memoryPressure;
    private int residentNonEmpty;
    private long completedCaptures;
    /** Successful CPU admissions this terrain session, including empty nodes and repeated revisions. */
    private long completedNodeLoads;
    private boolean settingsRequested;
    private long nextSessionTick;
    private int sessionOpenFailures;
    private ClientLevel openingLevel;
    private String openingResourceSignature;
    private final dev.farfield.lod.selection.RebuildQueue rebakeKeys=new dev.farfield.lod.selection.RebuildQueue();
    private long rebuildPriorityView=-1,nextRebuildPriorityTick,lastRebuildPriorityTick=Long.MIN_VALUE/2;
    private final Map<LodNodeKey,Double> rebuildGroupPriorities=new HashMap<>();
    private Set<LodNodeKey> rebuildDemandGroups=Set.of(),rebuildDemandNodes=Set.of();
    private final Set<LodNodeKey> rebuildSourceChecks=new HashSet<>();
    private final LinkedHashMap<LodNodeKey,Long> rebuildSourceCheckAfter=new LinkedHashMap<>();
    private long rebuildSourceMissSkips,rebuildSourceProbeHits,rebuildSourceProbeMisses;
    private SodiumBridge.ReadinessSnapshot rebuildNativeReadiness;
    private final Set<LodNodeKey> pendingRebakes=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<>();
    /** Saved-source rebuilds in flight; farfield.storageInFlight raises it (default 16). */
    /**
     * farfield.rebakeCommitBatch (default 32, was 8): ready rebuilds committed (encoded and stored) together. Derived
     * commits run one batch at a time, so the batch size set the commit rate; at 8 it held back the post-intake
     * rebuilds and live results were dropped for lack of commit room.
     * farfield.storageInFlight (default 192, was 64): saved rebuilds reading or baking at once; with the commit
     * batch at 32 this became the post-intake limit. Capture-memory leases still bound them.
     */
    private static final int REBAKE_BATCH_SIZE=Math.clamp(Integer.getInteger("farfield.rebakeCommitBatch",32),1,256),REBAKE_PREFETCH_LIMIT=Math.clamp(Integer.getInteger("farfield.storageInFlight",192),16,256);
    private final TickWorkBudget clientWorkBudget=new TickWorkBudget(4_000_000L);
    private int bakesStartedThisTick;
    /** Known-air rebuilds skip baking; with this switch they stop using sectionsPerTick slots (default off). */
    private static final boolean AIR_OUTSIDE_TICK_CAP=Boolean.getBoolean("farfield.airOutsideTickCap");
    private static final int AIR_PER_TICK=256;
    private int airStartedThisTick;private long airOutsideCap;
    /** Why the last bake-start pass of a tick stopped; counted once per tick (diagnostic only). */
    private enum BakeStop { NOT_RUN, EMPTY, TICK_CAP, BUDGET, MEMORY, SLOTS, MODELS }
    private BakeStop bakeStop=BakeStop.NOT_RUN;
    private final AtomicLong offthreadScanFallbacks=new AtomicLong();
    /** Bake assembled neighborhoods on the assembling worker when the published resources cover them (default off). */
    private static final boolean DIRECT_BAKE=dev.farfield.client.ExecutionDefaults.enabled("farfield.directBake");
    /**
     * farfield.directBakeWindow (default on): a pure core neighbourhood is not assembled into pages before its bake; the
     * bake reads its 18-cube window and biome plane straight from the cores, and the pages are assembled only if
     * something else reads them. Output is unchanged (DirectBakeWindowTest; farfield.bakeDiff in game).
     */
    private static final boolean DIRECT_BAKE_WINDOW=dev.farfield.client.ExecutionDefaults.enabled("farfield.directBakeWindow");
    /** Known-air results go from the assembling worker straight to commit, outside sectionsPerTick (default off). */
    private static final boolean DIRECT_AIR=dev.farfield.client.ExecutionDefaults.enabled("farfield.directAir");
    /**
     * Two-stage live rebuilding (default off): each newly captured section first gets a cheap preview without native
     * model detail, built from whatever neighbors are captured, meshed and shown from memory only (never stored,
     * cached or checkpointed); the full bake replaces it. Needs liveRebuild and directBake.
     */
    private static final boolean FAST_PREVIEW=Boolean.getBoolean("farfield.fastPreview");
    /** Diagnostic: preview every captured section instead of only urgent ones. */
    private static final boolean PREVIEW_ALL=Boolean.getBoolean("farfield.previewAll");
    /** Resolve the block states and biomes of each committed core for bake workers right away (default off). */
    private static final boolean RESOURCE_WARMUP=dev.farfield.client.ExecutionDefaults.enabled("farfield.resourceWarmup");
    /**
     * Native model detail only within this horizontal chunk distance of the camera (0: everywhere, the default).
     * Farther leaves bake as full-cell proxies, which is all their coarse parents use; a proxy leaf is rebaked once
     * with detail when the camera comes within range.
     */
    private static final int DETAIL_RADIUS=Math.max(0,Integer.getInteger("farfield.detailRadiusChunks",0));
    /**
     * farfield.nativeDetail=false: no leaf captures native model detail (no model scan, no per-cell model quads).
     * Every LOD node is beyond vanilla's render distance, where full-cell voxels are what the distance needs.
     */
    private static final boolean NATIVE_DETAIL=Boolean.parseBoolean(System.getProperty("farfield.nativeDetail","true"));
    private final AtomicLong detailSkipped=new AtomicLong(),detailUpgrades=new AtomicLong();
    /** Client thread: resident leaves without detail, and those already queued for a detail rebake this session. */
    private final HashSet<LodNodeKey> proxyLeaves=new HashSet<>(),detailRequested=new HashSet<>(),detailForced=new HashSet<>();
    private final AtomicLong warmResolved=new AtomicLong(),warmCalls=new AtomicLong();
    private static final int PREVIEW_ATTEMPTS=20,PREVIEW_RETRY_TICKS=4,PREVIEW_WARMUP_LIMIT=32;
    private final AtomicInteger previewInFlight=new AtomicInteger();
    private final AtomicLong previewDispatched=new AtomicLong(),previewBuilt=new AtomicLong(),previewMisses=new AtomicLong(),
            previewAir=new AtomicLong(),previewSuperseded=new AtomicLong(),previewInstalled=new AtomicLong(),previewWarmed=new AtomicLong();
    /** Client thread: resident tiles that are previews, and whether putResident is installing one. */
    private final HashSet<LodNodeKey> previewResident=new HashSet<>();
    private boolean installingPreview;
    private record PreviewRequest(LodNodeKey key,long priority,int attempt,long notBefore) {}
    /** Live on-screen priority uses 3D section distance, matching vanilla's spherical section range (default off). */
    private static final boolean URGENT_3D=Boolean.getBoolean("farfield.urgent3d");
    private final AtomicLong directAir=new AtomicLong();
    /** Client nanoseconds per frame-start step (diagnostic): drain, publish, facts index, bakes, saved rebuilds, fast preload. */
    private final long[] frameStepNanos=new long[6];
    private final AtomicLong directBakes=new AtomicLong(),directMisses=new AtomicLong(),directMemoryFallbacks=new AtomicLong();
    /** Diagnostic rows per bake: reserved, fact bytes, estimated work, estimated quads, allocated during bake, tile bytes, direct. */
    private static final int BAKE_MEMORY_ROWS=16384;
    private final long[][] bakeMemory=new long[BAKE_MEMORY_ROWS][];private int bakeMemoryCount;
    private static final com.sun.management.ThreadMXBean THREADS=(com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();
    private synchronized void recordBakeMemory(long[] row){if(bakeMemoryCount<BAKE_MEMORY_ROWS)bakeMemory[bakeMemoryCount++]=row;}
    private synchronized Map<String,Object> bakeMemoryStats(){
        var result=new LinkedHashMap<String,Object>();result.put("count",bakeMemoryCount);
        String[] names={"reserved","factBytes","estimatedWork","estimatedQuads","allocated","tileBytes"};
        for(int column=0;column<names.length;column++){
            var values=new long[bakeMemoryCount];for(int i=0;i<bakeMemoryCount;i++)values[i]=bakeMemory[i][column];java.util.Arrays.sort(values);
            var q=new LinkedHashMap<String,Long>();
            if(values.length>0)for(double p:new double[]{.1,.5,.9,.99,1})q.put("p"+(int)Math.round(p*100),values[Math.min(values.length-1,(int)(values.length*p))]);
            result.put(names[column],q);
        }
        // Per-bake ratios, x100: reservation over retained result, and estimated work over bytes allocated while baking.
        String[] ratios={"reservedOverRetainedX100","estimatedWorkOverAllocatedX100"};
        for(int r=0;r<2;r++){
            var values=new long[bakeMemoryCount];
            for(int i=0;i<bakeMemoryCount;i++){var row=bakeMemory[i];
                values[i]=r==0?row[0]*100/Math.max(1,row[1]+row[5]):row[2]*100/Math.max(1,row[4]);}
            java.util.Arrays.sort(values);var q=new LinkedHashMap<String,Long>();
            if(values.length>0)for(double p:new double[]{.1,.5,.9,.99,1})q.put("p"+(int)Math.round(p*100),values[Math.min(values.length-1,(int)(values.length*p))]);
            result.put(ratios[r],q);
        }
        long direct=0;for(int i=0;i<bakeMemoryCount;i++)direct+=bakeMemory[i][6];result.put("direct",direct);
        return result;
    }
    private final long[] bakeStopTicks=new long[BakeStop.values().length];
    private long bakeStarvedTicks,bakePrepareCalls,bakePrepareNanos,bakeStartedTotal;
    private long loadOverflowBatches;
    private boolean captureFirst=true;
    private final ArrayDeque<TerrainTask> readyBakes=new ArrayDeque<>();
    private final ArrayDeque<ReadyRebuild> readyRebuilds=new ArrayDeque<>();
    private TerrainTask activeBake;
    private static final long BAKE_WORK_BYTES=16L*1024*1024;
    private long unchangedCaptures,backgroundBakes,compatibilityBakes,earlyUnchangedCaptures,knownAirRebuilds,emptyFastPublications,emptyMeshPublications;
    private final dev.farfield.lod.selection.SourceKeyIndex knownFactKeys=new dev.farfield.lod.selection.SourceKeyIndex(StreamingWindow.MAX_KNOWN_NODES);
    private final it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<LodNodeKey> rebakeAfter=new it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<>();
    private final dev.farfield.lod.selection.RefreshWindow<LodNodeKey> refreshRebuilds=new dev.farfield.lod.selection.RefreshWindow<>(16384,2,10);
    private final it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<LodNodeKey> captureAfter=new it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap<>();
    private boolean factsIndexReady,factsIndexQueued,factsRecheckNeeded,factsPriorityRescan;
    private int rebuildNativeDistance=-1;
    private long rebakedSections,nextFactsIndexTick;
    private int factsIndexTurns;

    TerrainCache(FarFieldConfig config, LodRenderer renderer) {
        this.config = config;
        this.renderer = renderer;
        this.rebakeAfter.defaultReturnValue(-1L);
        this.captureAfter.defaultReturnValue(0L);
        memoryPressure=new JvmMemoryPressure(config.maxCpuMemoryMiB()*1048576L);
        renderer.setResolvedGeometrySink(this::retainResolvedGeometry);
        renderer.setCpuGeometrySinks(this::uploadedCpuGeometry,this::requestCpuGeometry,this::gpuGeometryEvicted);
        renderer.setRenderDistanceBlocks(config.effectiveVisibleDistanceChunks(0) * 16);
        renderer.setSsao(config.ssaoEnabled(), config.ssaoStrength());
        renderer.setGpuBudgetMiB(config.gpuBudgetMiB());
        renderer.setLodPixels(config.lodPixels());
        enabled = config.enabled();
    }

    void register(IEventBus bus) {
        bus.addListener(this::tick);
        bus.addListener(this::frameStart);
        bus.addListener(this::loaded);
        bus.addListener(this::unloaded);
        bus.addListener(this::commands);
        bus.addListener((net.neoforged.neoforge.client.event.lifecycle.ClientStoppingEvent event)->shutdown());
    }

    static final class FrameStallBackoff {
        static final long SLOW_FRAME_NS = 33_000_000L;
        static final long FAST_FRAME_NS = 20_000_000L;
        static final long MAX_SAMPLE_GAP_NS = 2_000_000_000L;
        static final int HOLD_TICKS = 20;

        private long lastFrameNs;
        private int consecutiveSlow;
        private int holdTicks;

        void onFrame(long nowNs) {
            long prev = lastFrameNs;
            lastFrameNs = nowNs;
            if (prev == 0L) return;
            long interval = nowNs - prev;
            if (interval <= 0L || interval > MAX_SAMPLE_GAP_NS) {
                consecutiveSlow = 0;
                return;
            }
            if (interval >= SLOW_FRAME_NS) {
                if (++consecutiveSlow >= 2) holdTicks = HOLD_TICKS;
            } else if (interval < FAST_FRAME_NS) {
                consecutiveSlow = 0;
            }
        }

        void onTick() {
            if (holdTicks > 0) holdTicks--;
        }

        boolean active() {
            return holdTicks > 0;
        }

        void reset() {
            lastFrameNs = 0L;
            consecutiveSlow = 0;
            holdTicks = 0;
        }
    }

    private final FrameStallBackoff frameStallBackoff = new FrameStallBackoff();

    static final class MotionPacer {
        static final int WINDOW_TICKS = 5;
        static final double FAST_WINDOW_MOVE_SQ = 16.0;
        static final double FAST_STEP_MOVE_SQ = 4.0;
        static final int HOLD_TICKS = 45;

        private final double[] xs = new double[WINDOW_TICKS];
        private final double[] ys = new double[WINDOW_TICKS];
        private final double[] zs = new double[WINDOW_TICKS];
        private int count;
        private int cursor;
        private int holdTicks;

        boolean onTick(double x, double y, double z) {
            if (count == 0) {
                xs[0] = x; ys[0] = y; zs[0] = z;
                count = 1;
                cursor = 1;
                return false;
            }
            int prev = (cursor - 1 + WINDOW_TICKS) % WINDOW_TICKS;
            double dxStep = x - xs[prev], dyStep = y - ys[prev], dzStep = z - zs[prev];
            double stepSq = dxStep * dxStep + dyStep * dyStep + dzStep * dzStep;
            int oldest = count < WINDOW_TICKS ? 0 : cursor;
            double dxWin = x - xs[oldest], dyWin = y - ys[oldest], dzWin = z - zs[oldest];
            double windowSq = dxWin * dxWin + dyWin * dyWin + dzWin * dzWin;
            xs[cursor] = x; ys[cursor] = y; zs[cursor] = z;
            cursor = (cursor + 1) % WINDOW_TICKS;
            if (count < WINDOW_TICKS) count++;
            if (stepSq >= FAST_STEP_MOVE_SQ || windowSq >= FAST_WINDOW_MOVE_SQ) {
                holdTicks = HOLD_TICKS;
            } else if (holdTicks > 0) {
                holdTicks--;
            }
            return holdTicks > 0;
        }

        boolean active() {
            return holdTicks > 0;
        }

        void reset() {
            count = 0;
            cursor = 0;
            holdTicks = 0;
        }
    }

    private static final boolean MOTION_PACING = !Boolean.getBoolean("farfield.disableMotionPacing");
    private static final int MOTION_REMOTE_COOLDOWN_TICKS = Math.clamp(Integer.getInteger("farfield.motionRemoteCooldownTicks", 60), 0, 200);
    private final MotionPacer motionPacer = new MotionPacer();
    private long nextMotionRemoteAdmitTick;
    private long lastRemotePumpTick = -1L;
    private long motionFastTicks, motionRemoteDeferred;

    private int totalNonEmptyResidentCount() {
        return residentNonEmpty + gpuOnlyResidentKeys.size();
    }

    private boolean motionPacingActive() {
        return MOTION_PACING && (motionPacer.active() || renderer.isCameraMotionActive())
                && !hotLoading && renderScenePublished && totalNonEmptyResidentCount() >= 256;
    }

    static boolean allowMotionRemoteCoreIntake(int nativePending, int idLanePending, int idMeshInFlight,
                                               long currentTick, long nextAllowedTick) {
        return allowMotionRemoteCoreIntake(nativePending, idLanePending, idMeshInFlight, 0, currentTick, nextAllowedTick);
    }

    static boolean allowMotionRemoteCoreIntake(int nativePending, int idLanePending, int idMeshInFlight,
                                               int sodiumBusy, long currentTick, long nextAllowedTick) {
        return sodiumBusy <= 0
                && currentTick >= nextAllowedTick
                && nativePending < 64
                && idLanePending < 64
                && idMeshInFlight < 16;
    }

    private int lastRenderDistanceBlocks = -1;

    /** Open a prewarmed world before its first draw, then publish completed reads. */
    private void frameStart(RenderFrameEvent.Pre event) {
        long started=System.nanoTime();
        try {frameStartWork(event,started);}
        finally {long elapsed=System.nanoTime()-started;renderer.chargeClientFrameWork(elapsed);renderThreadNanos[0]+=elapsed;renderThreadFrames++;
            if(TRACE_FRAME_EVENTS){frameStartTraceCalls++;frameStartTraceNanos+=elapsed;}}
    }

    private long frameStep(int index,long started){long now=System.nanoTime();frameStepNanos[index]+=now-started;return now;}
    /**
     * farfield.debugSpin (measurement only): turns the player by farfield.spinDegreesPerSecond (read every frame, so a
     * probe can start and stop it) to sweep every view direction.
     */
    private static final boolean DEBUG_SPIN=Boolean.getBoolean("farfield.debugSpin");
    private long lastSpin;
    private void debugSpin(){
        long now=System.nanoTime();long last=lastSpin;lastSpin=now;
        double rate;try{rate=Double.parseDouble(System.getProperty("farfield.spinDegreesPerSecond","0"));}catch(NumberFormatException bad){return;}
        var player=Minecraft.getInstance().player;if(rate==0||player==null||last==0)return;
        float yaw=player.getYRot()+(float)(rate*(now-last)/1e9);player.setYRot(yaw);player.setYHeadRot(yaw);player.yRotO=yaw;
    }
    private boolean gpuDrivenActive() {
        return dev.farfield.client.ExecutionDefaults.GPU_DRIVEN && renderer.gpuDrivenMode();
    }
    private int gpuRequestLimit() {
        return gpuDrivenActive() ? 4096 : 1024;
    }
    private boolean streamingBurstActive() {
        return !renderScenePublished
                || totalNonEmptyResidentCount() < 256
                || !pendingWarmCoarseKeys.isEmpty()
                || !pendingWarmL0DiskKeys.isEmpty()
                || gpuRequests.size() >= 16
                || renderer.streamingFeedbackSize() >= 16;
    }
    private boolean catchUpBurstActive() {
        return enabled && !hotLoading && !motionPacingActive() && !serverOverloaded
                && !frameStallBackoff.active()
                && (!pendingWarmCoarseKeys.isEmpty()
                        || !pendingWarmL0DiskKeys.isEmpty()
                        || gpuRequests.size() >= 64
                        || renderer.streamingFeedbackSize() >= 64
                        || pendingJobs.size() >= 64);
    }
    private long lastGpuPublishTick=-1L;
    private boolean gpuPublishDue() {
        long minInterval;
        if (motionPacingActive()) {
            minInterval = hasDirtyRenderNodes() ? 2L
                    : ((!dirtyDiskRemoved.isEmpty() || dirtyDiskAdded.size() >= 512) ? 4L : 10L);
        } else if (!pendingWarmCoarseKeys.isEmpty() || !pendingWarmL0DiskKeys.isEmpty() || pendingJobs.size() >= 64) {
            minInterval = 1L;
        } else {
            minInterval = (!hasDirtyRenderNodes() && dirtyDiskRemoved.isEmpty()
                    && dirtyDiskAdded.size() < 128 && gpuRequests.isEmpty()) ? 8L : 4L;
        }
        return !renderScenePublished || totalNonEmptyResidentCount() < 64
                || lastGpuPublishTick < 0 || ticks < lastGpuPublishTick || ticks - lastGpuPublishTick >= minInterval;
    }

    private static final long FRAME_DRAIN_INTERVAL_NANOS=8_000_000L;
    private long nextFrameDrainNanos;

    static boolean shouldRunFrameDrain(
            boolean hotLoading,
            boolean renderScenePublished,
            boolean fastSavedReads,
            boolean hotMats,
            boolean urgentPipeline,
            boolean canPublishFrame,
            boolean periodicFrameDrain,
            boolean hasPriorityCompletions,
            boolean hasNormalCompletions) {
        if (!hasPriorityCompletions && !hasNormalCompletions) return false;
        return hotLoading || !renderScenePublished || fastSavedReads || hotMats || urgentPipeline || canPublishFrame || periodicFrameDrain;
    }

    private void frameStartWork(RenderFrameEvent.Pre event,long frameStartedNs) {
        if(DEBUG_SPIN)debugSpin();
        if(shuttingDown)return;
        if(dormant())return;
        var mc=Minecraft.getInstance();
        if(mc.level==null||mc.player==null)return;
        int distBlocks = config.effectiveVisibleDistanceChunks(mc.options.getEffectiveRenderDistance()) * 16;
        if (distBlocks != lastRenderDistanceBlocks) {
            lastRenderDistanceBlocks = distBlocks;
            renderer.setRenderDistanceBlocks(distBlocks);
        }
        if((session==null||session.level!=mc.level)&&!ensureSession(mc))return;
        if(session==null||session.level!=mc.level)return;
        if(!mc.isPaused()&&renderScenePublished)frameStallBackoff.onFrame(frameStartedNs);
        else frameStallBackoff.reset();
        boolean catchUpBurst = !mc.isPaused() && catchUpBurstActive();
        renderer.setCatchUpBurstActive(catchUpBurst);
        boolean liveSteady = !hotLoading && !catchUpBurst && renderScenePublished && totalNonEmptyResidentCount() >= 256;
        boolean motionActive = MOTION_PACING && motionPacer.active() && liveSteady;
        boolean gpuPublish=!gpuDrivenActive()||gpuPublishDue();
        boolean hotMats=(!pendingHotMaterials.isEmpty()&&(dev.farfield.client.material.MaterialResolver.needsPump()||dev.farfield.client.material.MaterialResolver.pendingCount()<dev.farfield.client.material.MaterialResolver.maxPendingSlots()))||dev.farfield.client.material.MaterialResolver.needsPump();
        boolean hasFastPreloadWork=!savedReads.isEmpty()||(!motionActive&&streamingBurstActive());
        boolean fastSavedReads=hasFastPreloadWork&&enabled&&!mc.isPaused()
                &&!frameStallBackoff.active()
                &&pendingJobs.size()<PENDING_LOADS&&gpuDrivenActive()&&frameStartedNs>=nextFastSavedReadNanos
                &&memoryPressure.optionalAllowed()&&!renderer.sceneBackpressured();
        boolean canPublishFrame=enabled&&!mc.isPaused()&&gpuPublish&&!(gpuDrivenActive()&&liveSteady)&&frameStartedNs>=nextIncrementalPublication;
        boolean urgentPipeline=activeBake!=null||!readyBakes.isEmpty()||!readyRebuilds.isEmpty();
        boolean hasPrio=!priorityCompletions.isEmpty(),hasNorm=!completions.isEmpty();
        boolean periodicDrain=frameStartedNs>=nextFrameDrainNanos;
        boolean drainFrame=shouldRunFrameDrain(hotLoading,renderScenePublished,fastSavedReads,hotMats,urgentPipeline,
                canPublishFrame,periodicDrain,hasPrio,hasNorm);
        boolean microDrain=drainFrame&&!(hotLoading||!renderScenePublished||fastSavedReads||hotMats||urgentPipeline||canPublishFrame);
        boolean dirtyToPublish=canPublishFrame&&(!gpuDrivenActive()?hasDirtyRenderNodes()
                :(hasDirtyRenderNodes()||!dirtyDiskAdded.isEmpty()||!dirtyDiskRemoved.isEmpty()||!renderScenePublished));
        boolean warmPalette=RESOURCE_WARMUP&&!mc.isPaused()&&session.idWarmFactsRestored
                &&(!session.initialWarmPaletteWarmed||!session.urgentWarmStates.isEmpty());
        if(!fastSavedReads&&!hotMats&&!warmPalette&&!drainFrame&&!urgentPipeline&&!dirtyToPublish)return;
        long step=System.nanoTime();
        if(drainFrame){
            long drainInterval = motionActive ? 32_000_000L : (catchUpBurst ? 4_000_000L : (liveSteady ? 16_000_000L : FRAME_DRAIN_INTERVAL_NANOS));
            nextFrameDrainNanos=frameStartedNs+drainInterval;
            drainCompletions(true,microDrain);
        }
        else if(!readyRebuilds.isEmpty())flushReadyRebuilds();
        step=frameStep(0,step);
        if(hotMats&&!mc.isPaused())pumpHotMaterials();
        if(warmPalette)warmInitialPaletteFrame(session);
        if(enabled&&!mc.isPaused()&&!(gpuDrivenActive()&&liveSteady)&&(!gpuDrivenActive()||gpuPublishDue())){
            if(gpuDrivenActive()&&(hasDirtyRenderNodes()||!dirtyDiskAdded.isEmpty()||!dirtyDiskRemoved.isEmpty()||!renderScenePublished))lastGpuPublishTick=ticks;
            publishReadyGeometry(mc);
        }step=frameStep(1,step);
        if(fastSavedReads&&!renderer.sceneBackpressured()){
            if(renderer.hasStreamingFeedback())pumpGpuStreamingFeedback(mc,renderer.residencyView());
            int jobsBefore=pendingJobs.size();
            preload(mc,motionActive?350_000L:(catchUpBurst?2_000_000L:1_000_000L));
            // Bound between-tick saved-read polling so deferred or filtered leftovers do not spin every render frame.
            long fastInterval=motionActive?80_000_000L:(catchUpBurst?8_000_000L:(liveSteady?50_000_000L:(pendingJobs.size()>jobsBefore?16_000_000L:25_000_000L)));
            if(frameStallBackoff.active())fastInterval=Math.max(fastInterval,25_000_000L);
            nextFastSavedReadNanos=System.nanoTime()+fastInterval;
        }step=frameStep(5,step);
        // A worker can release its bake reservation between ticks. Continue with
        // this tick's unused allowance instead of leaving the pipeline idle for
        // up to 50 ms. Frame callbacks never mint a new allowance or task quota.
        if(!mc.isPaused()&&!hotLoading&&window!=null&&!session.diagnosticPaused&&renderer.canPrepareClientFrameWork()
                &&!(liveSteady&&factsIndexReady&&!factsPriorityRescan&&!factsRecheckNeeded
                        &&readyBakes.isEmpty()&&pendingRebakes.isEmpty()&&rebakeKeys.isEmpty())){
            pumpFactsIndex();step=frameStep(2,step);
            processReadyBakes();step=frameStep(3,step);
            if(enabled&&!CACHE_REPLAY)rebakeSavedTerrain(true);frameStep(4,step);
        }
    }

    private void tick(ClientTickEvent.Post event) {
        long started=System.nanoTime();
        try {tickWork(event);}
        finally {long elapsed=System.nanoTime()-started;renderThreadNanos[1]+=elapsed;renderThreadTicks++;
            if(TRACE_FRAME_EVENTS){tickTraceCalls++;tickTraceNanos+=elapsed;}}
    }

    private boolean serverOverloaded;
    private static final long TICK_SOFT_BUDGET_NANOS=(long)(Double.parseDouble(System.getProperty("farfield.tickSoftBudgetMs","8"))*1e6);
    private long nextCaptureRefreshTick;

    static int warmupReserve(boolean singleplayer,long age,int sodiumBusy,boolean frameStall,boolean serverOverloaded){
        int stallReserve=frameStall?3:serverOverloaded?1:0;
        if(!singleplayer)return stallReserve;
        int warmup=age<200?4:age<400?(int)(4-(age-200)/50):(sodiumBusy>0?1:0);
        return Math.max(warmup,stallReserve);
    }

    static int warmupReserve(boolean singleplayer,long age,int sodiumBusy,boolean frameStall,boolean serverOverloaded,boolean fastMotion){
        int base=warmupReserve(singleplayer,age,sodiumBusy,frameStall,serverOverloaded);
        if(!fastMotion)return base;
        int cpus=Runtime.getRuntime().availableProcessors();
        int motionReserve=singleplayer
                ?((sodiumBusy==0&&!frameStall&&!serverOverloaded)?Math.max(5,cpus/3):Math.max(5,cpus/2))
                :3;
        return Math.max(base,motionReserve);
    }

    private int cpuWarmupReserve(boolean singleplayer, int sodiumBusy) {
        if (session == null) return 0;
        return warmupReserve(singleplayer, ticks - sessionStartTick, sodiumBusy, frameStallBackoff.active(), serverOverloaded);
    }

    private void updateServerOverload(Minecraft mc) {
        var server = mc.getSingleplayerServer();
        if (server == null) {
            serverOverloaded = false;
            return;
        }
        long mspt = server.getAverageTickTimeNanos();
        if (mspt > 45_000_000L) serverOverloaded = true;
        else if (mspt < 35_000_000L) serverOverloaded = false;
    }

    private void tickWork(ClientTickEvent.Post event) {
        if(shuttingDown)return;
        var mc = Minecraft.getInstance();
        if (settingsRequested) {
            settingsRequested = false;
            mc.gui.setScreen(new FarFieldSettingsScreen(mc.gui.screen() instanceof ChatScreen ? null : mc.gui.screen()));
        }
        if (mc.level == null) {
            if (session != null) reset(null);
            else {
                frameStallBackoff.reset(); motionPacer.reset(); motionUnloadCaptureTick = -1L; motionUnloadCapturesThisTick = 0; nextMotionRemoteAdmitTick = 0L; lastRemotePumpTick = -1L; serverOverloaded = false; renderer.setTerrainMotionActive(false);
                if (retiringSessions.get() != 0 && worker.getQueue().isEmpty()) submit(() -> {});
            }
            remoteSession=null;remoteLevel=null;
            WorldCachePath.forgetLevel();
            nextSessionTick = 0;
            sessionOpenFailures = 0;
            openingLevel = null;
            openingResourceSignature = null;
            drainCompletions();
            if (retiringSessions.get() != 0 && worker.getQueue().isEmpty()) submit(() -> {});
            maybeMenuPrewarm(mc);
            if(!pendingHotMaterials.isEmpty()||dev.farfield.client.material.MaterialResolver.needsPump())pumpHotMaterials();
            return;
        }
        ticks++;
        frameStallBackoff.onTick();
        factsIndexTurns=4;
        if(remoteLevel!=null&&remoteLevel!=mc.level){remoteSession=null;remoteLevel=null;}
        rebakeKeys.tick(ticks);
        clearPreviewIfRequested();
        if(dormant()){
            renderer.setTerrainMotionActive(false);
            if(session!=null&&session.level!=mc.level)reset(null);
            drainCompletions();
            if(session!=null&&session.nativeCapture.stats().pending()>0)pumpNativeFacts(session);
            return;
        }
        var previousMemory=memoryPressure.snapshot();
        boolean singleplayer=mc.getSingleplayerServer()!=null;
        updateServerOverload(mc);
        if(mc.player!=null&&!mc.isPaused())motionPacer.onTick(mc.player.getX(),mc.player.getY(),mc.player.getZ());
        boolean motionActive=motionPacingActive();
        renderer.setTerrainMotionActive(motionActive);
        renderer.setCatchUpBurstActive(catchUpBurstActive());
        if(motionActive)motionFastTicks++;
        memoryPressure.update(System.nanoTime(),config.maxCpuMemoryMiB()*1048576L,singleplayer,residentBytes,checkpointIndex.bytes());
        int sodiumBusy=SodiumBridge.busyBuilderThreads();
        int reserve=session==null?0:warmupReserve(singleplayer,ticks-sessionStartTick,sodiumBusy,frameStallBackoff.active(),serverOverloaded,motionActive);
        TerrainWorkExecutor.setSodiumBusyThreads(sodiumBusy,reserve);
        var nextMemory=memoryPressure.snapshot();
        if(previousMemory.effective()!=nextMemory.effective()||!previousMemory.reason().equals(nextMemory.reason()))
            FarField.LOGGER.info("FarField memory admission: reason={}, heapMaxMiB={}, requestedMiB={}, effectiveMiB={}, afterGcMiB={}",
                    nextMemory.reason(),nextMemory.heapMax()/1048576,nextMemory.requested()/1048576,nextMemory.effective()/1048576,
                    nextMemory.afterGc()<0?-1:nextMemory.afterGc()/1048576);
        if (!ensureSession(mc)) { drainCompletions(); return; }
        boolean tickPressured=frameStallBackoff.active()||serverOverloaded;
        long tickStep=System.nanoTime();
        long tickBudget=tickPressured?Math.max(2_000_000L,TICK_SOFT_BUDGET_NANOS/2):(motionActive?Math.min(3_000_000L,TICK_SOFT_BUDGET_NANOS):TICK_SOFT_BUDGET_NANOS);
        long tickDeadline=tickStep+tickBudget;
        refreshCompatibleResources();
        drainCompletions();
        tickStep=tickWorkStep(0,tickStep);
        if(!pendingHotMaterials.isEmpty()||dev.farfield.client.material.MaterialResolver.needsPump()){long hm=System.nanoTime();pumpHotMaterials();tickWindowNanos[0]+=System.nanoTime()-hm;}
        if(hotRestoreDeadlineTick>0&&(ticks>=hotRestoreDeadlineTick||(savedReads.isEmpty()&&pendingJobs.isEmpty()&&priorityCompletions.isEmpty()))){
            renderer.setHotRestoreActive(false);hotRestoreDeadlineTick=0;hotLoading=false;nextIndexTick=ticks;nextFactsIndexTick=ticks;
        }
        if(hotLoading&&hotRestoreDeadlineTick==0&&ticks>=hotBackgroundResumeTick
                &&(renderer.initialUploadComplete()||ticks>=hotLoadingUntilTick))hotLoading=false;
        if(!hotLoading&&(!pendingWarmCoarseKeys.isEmpty()||!pendingWarmL0DiskKeys.isEmpty()||!pendingWarmSourceKeys.isEmpty()
                ||!pendingWarmEmptyCoarse.isEmpty()||!pendingWarmEmptyL0Owners.isEmpty()||!pendingWarmEmptyL0.isEmpty())&&window!=null){
            long wm=System.nanoTime();
            if(!session.initialWarmPaletteWarmed&&(warmResourcesReady(session)||(ticks-sessionStartTick)>=80))session.initialWarmPaletteWarmed=true;
            long warmSlack=tickDeadline-System.nanoTime();
            if(warmSlack>250_000L){
                boolean warmDiskReady=warmDiskReadyFor(session);
                boolean warmEmptyReady=warmDiskReady&&(residentNonEmpty>0||!gpuOnlyResidentKeys.isEmpty()
                        ||(pendingWarmCoarseKeys.isEmpty()&&pendingWarmL0DiskKeys.isEmpty()));
                boolean hasDisk=warmDiskReady&&(!pendingWarmCoarseKeys.isEmpty()||!pendingWarmL0DiskKeys.isEmpty());
                long warmCapNs=motionActive?1_000_000L:(!tickPressured?(hasDisk?4_500_000L:2_000_000L):(hasDisk?2_500_000L:1_500_000L));
                long warmDeadline=System.nanoTime()+Math.min(warmCapNs,warmSlack);
                var warmBatch=warmBatchScratch;warmBatch.clear();
                int diskPublished=0;final int maxWarmDiskPerTick=motionActive?2048:(tickPressured?1024:4096);
                int emptyPublished=0;final int maxWarmEmptyPerTick=motionActive?1024:(tickPressured?512:2048);
                final int maxPendingDirtyDisk=motionActive?4096:(tickPressured?2048:8192);
                final int maxPendingDirtyEmpty=motionActive?2048:(tickPressured?1024:4096);
                boolean cWas=!pendingWarmCoarseKeys.isEmpty(),lWas=!pendingWarmL0DiskKeys.isEmpty(),sWas=!pendingWarmSourceKeys.isEmpty(),
                        ecWas=!pendingWarmEmptyCoarse.isEmpty(),eoWas=!pendingWarmEmptyL0Owners.isEmpty(),elWas=!pendingWarmEmptyL0.isEmpty();
                boolean progress;
                do{
                    progress=false;
                    if(warmDiskReady&&dirtyDiskAdded.size()<maxPendingDirtyDisk&&diskPublished<maxWarmDiskPerTick&&!pendingWarmCoarseKeys.isEmpty()&&System.nanoTime()<warmDeadline){
                        warmBatch.clear();
                        int limit=Math.min(1024,maxWarmDiskPerTick-diskPublished),scanned=0;
                        while(warmBatch.size()<limit&&scanned<16384&&!pendingWarmCoarseKeys.isEmpty()){
                            var k=pendingWarmCoarseKeys.pollFirst();scanned++;
                            if(isUnpublishedWarmDiskKey(k))warmBatch.add(k);
                        }
                        if(scanned>0)progress=true;
                        if(!warmBatch.isEmpty()){addWarmDiskKeys(warmBatch);diskPublished+=warmBatch.size();}
                    }
                    if(warmDiskReady&&dirtyDiskAdded.size()<maxPendingDirtyDisk&&diskPublished<maxWarmDiskPerTick&&!pendingWarmL0DiskKeys.isEmpty()
                            &&(pendingWarmCoarseKeys.isEmpty()||pendingWarmCoarseKeys.peekFirst().level()<=2)
                            &&System.nanoTime()<warmDeadline){
                        warmBatch.clear();
                        int limit=Math.min(1024,maxWarmDiskPerTick-diskPublished),scanned=0;
                        while(warmBatch.size()<limit&&scanned<16384&&!pendingWarmL0DiskKeys.isEmpty()){
                            var k=pendingWarmL0DiskKeys.pollFirst();scanned++;
                            if(isUnpublishedWarmDiskKey(k))warmBatch.add(k);
                        }
                        if(scanned>0)progress=true;
                        if(!warmBatch.isEmpty()){addWarmDiskKeys(warmBatch);diskPublished+=warmBatch.size();}
                    }
                    int cBatch=0,cScan=0;
                    while(warmEmptyReady&&cBatch<512&&cScan<4096&&emptyPublished<maxWarmEmptyPerTick&&dirtyEmptyNodes.size()<maxPendingDirtyEmpty&&!pendingWarmEmptyCoarse.isEmpty()&&System.nanoTime()<warmDeadline){
                        var k=pendingWarmEmptyCoarse.pollFirst();cScan++;progress=true;
                        if(wanted(session,k)&&!emptyResidentContains(k)){cBatch++;if(!gpuDrivenActive())addDiskKey(k);putEmptyResidentNow(k,0L,pendingWarmEmptyVersion,true);emptyMeshPublications++;emptyPublished++;}
                    }
                    int oBatch=0,oScan=0;
                    while(warmEmptyReady&&oBatch<1024&&oScan<4096&&emptyPublished<maxWarmEmptyPerTick&&dirtyEmptyNodes.size()<maxPendingDirtyEmpty&&!pendingWarmEmptyL0Owners.isEmpty()&&System.nanoTime()<warmDeadline){
                        var owner=pendingWarmEmptyL0Owners.pollFirst();oScan++;progress=true;
                        long op=owner.packed();
                        if(op!=LodNodeKey.UNPACKED){
                            if(nodeStates.hasPacked(op,dev.farfield.lod.hierarchy.PackedNodeStateTable.PRESENT_MASK
                                    |dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING))continue;
                        }else if(emptyResidentContains(owner))continue;
                        if(!wanted(session,owner))continue;
                        oBatch++;
                        if(publishDirectGroupFullEmpty(session,owner,0L,pendingWarmEmptyVersion,true)){emptyMeshPublications++;emptyPublished++;}
                    }
                    int lBatch=0,lScan=0;
                    while(warmEmptyReady&&lBatch<512&&lScan<4096&&emptyPublished<maxWarmEmptyPerTick&&dirtyEmptyNodes.size()<maxPendingDirtyEmpty&&!pendingWarmEmptyL0.isEmpty()&&System.nanoTime()<warmDeadline){
                        var k=pendingWarmEmptyL0.pollFirst();lScan++;progress=true;
                        if(OWNER_ONLY_L0&&k.level()==0){
                            int ox=k.x()&~1,oy=k.y()&~1,oz=k.z()&~1;
                            long op=LodNodeKey.pack(0,ox,oy,oz);
                            if(op!=LodNodeKey.UNPACKED&&nodeStates.hasPacked(op,dev.farfield.lod.hierarchy.PackedNodeStateTable.PRESENT_MASK
                                    |dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING))continue;
                        }
                        var owner=OWNER_ONLY_L0?dev.farfield.lod.MeshGroups.owner(k):k;
                        if(wanted(session,owner)&&!emptyResidentContains(owner)){
                            lBatch++;
                            publishDirectGroupEmpty(session,k,0L,pendingWarmEmptyVersion);
                            if(emptyResidentContains(owner)){emptyMeshPublications++;emptyPublished++;}
                        }
                    }
                    if(!motionActive&&pendingWarmCoarseKeys.isEmpty()&&pendingWarmL0DiskKeys.isEmpty()&&!pendingWarmSourceKeys.isEmpty()&&System.nanoTime()<warmDeadline){
                        warmBatch.clear();
                        int scanned=0;
                        while(warmBatch.size()<1024&&scanned<4096&&!pendingWarmSourceKeys.isEmpty()){
                            var k=pendingWarmSourceKeys.pollFirst();scanned++;
                            if(window.includes(k)&&!knownFactKeys.contains(k))warmBatch.add(k);
                        }
                        if(scanned>0)progress=true;
                        if(!warmBatch.isEmpty())addSourceKeys(warmBatch);
                    }
                }while(progress&&System.nanoTime()<warmDeadline);
                warmBatch.clear();
                if(cWas&&pendingWarmCoarseKeys.isEmpty())pendingWarmCoarseKeys=new ArrayDeque<>();
                if(lWas&&pendingWarmL0DiskKeys.isEmpty())pendingWarmL0DiskKeys=new ArrayDeque<>();
                if(sWas&&pendingWarmSourceKeys.isEmpty())pendingWarmSourceKeys=new ArrayDeque<>();
                if(ecWas&&pendingWarmEmptyCoarse.isEmpty())pendingWarmEmptyCoarse=new ArrayDeque<>();
                if(eoWas&&pendingWarmEmptyL0Owners.isEmpty())pendingWarmEmptyL0Owners=new ArrayDeque<>();
                if(elWas&&pendingWarmEmptyL0.isEmpty())pendingWarmEmptyL0=new ArrayDeque<>();
            }
            tickWindowNanos[1]+=System.nanoTime()-wm;
        }
        if(!hotLoading&&indexReady&&renderer.initialUploadComplete())pendingHotMaterials.clear();
        if(session.diagnosticPaused)return;
        if (importer != null) {
            importer.tick();
            var progress = importer.progress();
            if (progress.state() != reportedImportState) {
                reportedImportState = progress.state();
                if (reportedImportState != LocalWorldImporter.State.RUNNING && mc.player != null) {
                    mc.gui.hud.getChat().addClientSystemMessage(Component.literal(importStatus(progress)));
                }
            }
        }
        if (mc.player != null) {
            long rw=System.nanoTime();
            refreshWindow(mc);
            long cu=System.nanoTime();
            tickWindowNanos[2]+=cu-rw;
            long catchUpBudget=motionActive
                    ?Math.min(250_000L,Math.max(100_000L,tickDeadline-cu))
                    :Math.min(CATCH_UP_BUDGET_NANOS,Math.max(300_000L,tickDeadline-cu));
            windowCatchUp(spreadWindowCatchUp(),catchUpBudget);
            tickWindowNanos[3]+=System.nanoTime()-cu;
        }
        for(var key:loadRetries.due(ticks)){
            failedLoads.remove(key);
            renderer.streamingSourceAvailable(List.of(key),true);
            if((window==null||window.includes(key))&&gpuRequests.size()<gpuRequestLimit())gpuRequests.add(key);
        }
        if (!indexQueued && !indexScanComplete && hotRestoreDeadlineTick == 0 && ticks >= nextIndexTick) queueIndex();
        if (mc.player == null) return;
        liveTick=ticks;liveCameraX=mc.player.getBlockX()>>4;liveCameraY=mc.player.getBlockY()>>4;liveCameraZ=mc.player.getBlockZ()>>4;
        if(LIVE_REBUILD){liveScreen=renderer.residencyView();liveNativeDistance=mc.options.getEffectiveRenderDistance();}
        if(LIVE_REBUILD&&session!=null&&(!idCoarseOnDemandActive(session)||!session.idDirty.isEmpty()||!session.idFill.isEmpty()||(ticks%20==0)))submit(()->{}); // wake when needed instead of 20x/sec when idle
        // Discovery holds only keys. Do not serialize it behind the much larger bake payloads.
        int nativeDistance=mc.options.getEffectiveRenderDistance();
        if(nativeDistance!=rebuildNativeDistance){
            if(rebuildNativeDistance>=0&&nativeDistance<rebuildNativeDistance){
                factsPriorityRescan=true;
                // The native window can change without moving the streaming-window centre.
                // Reopen discovery of missing intermediates as well as known saved leaves.
                failedLoads.retainAll(diskKeys);debugAwaitingFeedback.retainAll(diskKeys);
                renderer.resetStreamingSources();renderer.streamingSourceAvailable(failedLoads,false);
            }
            budgetDeferred.clear();sourceDemand.clear();renderer.nativeViewChanged();
            rebuildNativeDistance=nativeDistance;nextRebuildPriorityTick=0;
        }
        long fi=System.nanoTime();
        pumpFactsIndex();
        long afterFi=System.nanoTime();
        tickWindowNanos[4]+=afterFi-fi;
        tickStep=tickWorkStep(1,tickStep);
        // Refresh even with no queued bakes: native-covered live work was deliberately
        // deferred, so losing native coverage must be able to create the first repair.
        refreshRebuildPriorities();
        if (ticks % 20 == 0) pruneUnloaded(mc.level);
        if (!motionActive && config.captureEnabled() && !CACHE_REPLAY && ticks >= nextCaptureRefreshTick && System.nanoTime() + 400_000L < tickDeadline) {
            nextCaptureRefreshTick = ticks + (tickPressured ? 40L : 20L);
            long refreshAgeTicks = (idFactsLiteActive(session) && dev.farfield.lod.ids.IdSource.DIRECT_L0)
                    ? Math.max(config.refreshSeconds()*20L, 2400L)
                    : config.refreshSeconds()*20L;
            for (long key : loaded) {
                captures.refreshColumn(ChunkPos.getX(key),ChunkPos.getZ(key),ticks,refreshAgeTicks);
            }
        }
        tickStep=tickWorkStep(2,tickStep);
        bakeStopTicks[bakeStop.ordinal()]++;bakeStartedTotal+=bakesStartedThisTick;
        if(bakeStop==BakeStop.BUDGET&&bakesStartedThisTick==0)bakeStarvedTicks++;
        bakeStop=BakeStop.NOT_RUN;
        clientWorkBudget.nextTick();
        bakesStartedThisTick=0;airStartedThisTick=0;
        restoreNativeSources(session);pumpNativeFacts(session);
        if(!mc.isPaused()){
            warmResourceKeys();
            if(!session.initialWarmPaletteWarmed&&(warmResourcesReady(session)||(ticks-sessionStartTick)>=80))session.initialWarmPaletteWarmed=true;
            // Rotate only when work is allowed: tick parity can lock to an overrun's recovery period.
            boolean liveFirst=captureFirst;
            if(clientWorkBudget.canStart())captureFirst=!captureFirst;
            long captureStarted=System.nanoTime();
            if(liveFirst&&config.captureEnabled()&&!CACHE_REPLAY)capture(mc.level,tickDeadline);
            renderThreadNanos[2]+=System.nanoTime()-captureStarted;
            if(!hotLoading&&(!tickPressured||System.nanoTime()<tickDeadline)){warmPreviewResources();processReadyBakes();}
            if(!hotLoading&&enabled&&!CACHE_REPLAY&&(!tickPressured||System.nanoTime()<tickDeadline))rebakeSavedTerrain(false);
            captureStarted=System.nanoTime();
            if(!liveFirst&&config.captureEnabled()&&!CACHE_REPLAY)capture(mc.level,tickDeadline);
            renderThreadNanos[2]+=System.nanoTime()-captureStarted;
        }
        if(ticks%20==0&&!maintenanceQueued)queueMaintenance();
        pumpGpuDrivenL0Refreshes();
        if(ticks>=nextCheckpointTick&&!checkpointQueued&&!CACHE_REPLAY&&geometryCacheActive(session)){
            if((ticks-sessionStartTick)<900&&session!=null&&!session.idWarmRestored
                    &&(session.nativeCapture.stats().pending()>0||session.idLanePending.get()>0||!pendingRebakes.isEmpty())){
                nextCheckpointTick=ticks+100;
            }else if(frameStallBackoff.active()||serverOverloaded){
                nextCheckpointTick=ticks+100;
            }else if(shouldSkipPeriodicCheckpoint(session)){
                nextCheckpointTick=ticks+600;
            }else{
                nextCheckpointTick=ticks+600;
                queueWorkingSetCheckpoint(session,false);
            }
        }else if(ticks>=nextCheckpointTick&&!CACHE_REPLAY&&idWarmManaged(session)){
            long curInserts=session.idWorld==null?0L:session.idWorld.insertCount();
            boolean idStreamBusy=session.nativeCapture.stats().pending()>0
                    ||session.idLanePending.get()>0
                    ||!session.idDirty.isEmpty()
                    ||!session.idFill.isEmpty()
                    ||curInserts!=session.lastWarmIdleCheckInserts;
            session.lastWarmIdleCheckInserts=curInserts;
            if(frameStallBackoff.active()||serverOverloaded||streamingBurstActive()||!pendingJobs.isEmpty()||idStreamBusy){
                nextCheckpointTick=ticks+100;
            }else{
                nextCheckpointTick=ticks+600;
                saveIdWorldWarm(session,false);
            }
        }
        if(session!=null&&session.idWarmRestored&&!session.idDeltaScanned
                &&!streamingBurstActive()&&pendingJobs.isEmpty()
                &&(ticks-sessionStartTick)>=300){
            scheduleWarmDeltaScan(session);
        }
        if (!enabled) {tickWorkStep(3,tickStep);if(!gpuDrivenActive()&&ticks%20==0)preloadService.maintain();return;}
        tickStep=tickWorkStep(3,tickStep);
        var cameraSection=new LodNodeKey(0,mc.player.getBlockX()>>4,mc.player.getBlockY()>>4,mc.player.getBlockZ()>>4);
        boolean cameraSectionChanged=!cameraSection.equals(admissionCamera);
        long viewEpoch=renderer.residencyViewEpoch();
        recentlyRendered=renderer.recentGeometryUse();
        if(ticks%40==0)requestDetailUpgrades();
        if(ticks%100==0&&session!=null){
            var current=session;
            if(geometryCacheActive(current)){
                var recent=recentlyRendered;
                submitEssential(()->{if(!current.cancelled)current.geometry.workingSet(recent);});
            }
            if(!current.cancelled&&(current.idWorld!=null||current.idStore!=null)
                    &&current.idIdleMaintenanceQueued.compareAndSet(false,true)){
                submitEssential(()->{
                    try{
                        if(current.cancelled)return;
                        if(current.idWorld!=null)current.idWorld.demoteIdleHot(10_000_000_000L,256);
                        if(current.idStore!=null)current.idStore.trimIdleReadCache(15_000_000_000L,32L<<20);
                    }finally{
                        current.idIdleMaintenanceQueued.set(false);
                    }
                });
            }
        }
        if(!gpuDrivenActive())geometryWorkingSet=renderer.geometryWorkingSet();
        var screen=renderer.residencyView();
        boolean viewChanged=cameraSectionChanged||admissionViewEpoch!=viewEpoch;
        if(viewChanged){
            admissionCamera=cameraSection;admissionViewEpoch=viewEpoch;budgetDeferred.clear();
            residentBudget.screen(screen);
        }
        residentBudget.recent(recentlyRendered);
        if(viewChanged&&screen!=null)gpuRequests.removeIf(key->{
            boolean vis=key.level()<MAX_LEVEL
                    ?screen.visible(key.level()+1,key.x()>>1,key.y()>>1,key.z()>>1)
                    :screen.visible(key);
            if(vis)return false;
            refreshingResidents.remove(key);return true;
        });
        tickStep=tickWorkStep(4,tickStep);
        // Hot restoration delays new capture/rebake work, not demand for saved detail.
        // GPU feedback must overlap the initial uploads; otherwise a partial hot
        // working set waits for an unrelated one-second recovery timer before reading.
        pumpGpuStreamingFeedback(mc,screen);
        tickStep=tickWorkStep(5,tickStep);
        if (gpuDrivenActive()) {
            boolean skipMotionPreload = motionActive && savedReads.isEmpty()
                    && dev.farfield.client.render.VulkanIdMesher.totalInFlight() >= 384;
            if (!skipMotionPreload && (!gpuRequests.isEmpty() || !savedReads.isEmpty() || !hotLoading && !renderer.indirectActive() && !diskKeys.isEmpty())) {
                long preloadCap=motionActive?1_000_000L:(!tickPressured&&catchUpBurstActive()?2_500_000L:1_500_000L);
                long preloadFloor=motionActive?250_000L:(tickPressured?200_000L:400_000L);
                long preloadBudget=Math.min(preloadCap,Math.max(preloadFloor,tickDeadline-System.nanoTime()));
                long preloadStarted=System.nanoTime();preload(mc,preloadBudget);renderThreadNanos[3]+=System.nanoTime()-preloadStarted;
            }
            if (ticks % 10 == 0 || !withinCpuBudget()) {
                long evictStarted=System.nanoTime();evict(mc);renderThreadNanos[4]+=System.nanoTime()-evictStarted;
            }
            boolean hasSceneDelta = hasDirtyRenderNodes() || !dirtyDiskAdded.isEmpty() || !dirtyDiskRemoved.isEmpty();
            if (!renderScenePublished || (!motionActive && cameraSectionChanged)
                    || ((hasSceneDelta || cameraSectionChanged) && gpuPublishDue())) {
                long selectStarted=System.nanoTime();select(mc);renderThreadNanos[4]+=System.nanoTime()-selectStarted;
            }
        } else {
            boolean needsRequiredCut=!diskKeys.isEmpty()&&!desiredKeys.isEmpty()&&!allDesiredResident();
            boolean replayNeedsFastLoad=!hotLoading&&CACHE_REPLAY
                    &&(!indexReady||desiredKeys.isEmpty()||needsRequiredCut);
            var preloadPlan=preloadService.latest();
            boolean needsVisibleRefinements=preloadPlan!=null&&!preloadPlan.candidates().isEmpty();
            if (needsRequiredCut || needsVisibleRefinements || !gpuRequests.isEmpty() || !hotLoading&&(replayNeedsFastLoad || ticks % 10 == 0)) {
                long preloadStarted=System.nanoTime();preload(mc);renderThreadNanos[3]+=System.nanoTime()-preloadStarted;
            }
            if (ticks % 10 == 0 || cameraSectionChanged) {
                long selectStarted=System.nanoTime();evict(mc); select(mc);renderThreadNanos[4]+=System.nanoTime()-selectStarted;
            }
        }
        tickWorkStep(6,tickStep);
    }

    private void pumpGpuStreamingFeedback(Minecraft mc, dev.farfield.lod.selection.ScreenSpaceView screen) {
        int requestLimit=gpuRequestLimit();
        int detailQuota=gpuDrivenActive()?(catchUpBurstActive()?4096:1024):requestLimit;
        var feedback=renderer.drainStreamingRequests(failedLoads,gpuRequests,Math.max(0,detailQuota-gpuRequests.size()));
        if(feedback.isEmpty())return;
        var currentView=view(mc);
        boolean doZoomPrefetch=zoomAwareStreaming()&&screen!=null&&screen.isZoomed();
        int zoomPrefetchCount=0;final int zoomPrefetchLimit=24;
        for(var key:feedback) {
            int flags=nodeStates.flags(key);
            // A completed resident already satisfies this GPU request. Do
            // not promote duplicate readback into a fresh preload tick.
            if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)==0&&cpuLoadSatisfied(key,flags)) {
                gpuRequests.remove(key);if(!debugAwaitingFeedback.isEmpty())debugAwaitingFeedback.remove(key);gpuRequestsAlreadyResident++;continue;
            }
            // Actual screen demand can refine beyond the distance-based bootstrap cut.
            // Screen-space planning also discovers children omitted by the startup
            // distance shells. Their exact records can be loaded without a full rescan.
            if ((flags&(dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_FAILED|dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_BUDGET_DEFERRED))!=0
                    || gpuDrivenActive() && (flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_PENDING_JOB)!=0 || !inViewRoot(key,currentView)) continue;
            if(!debugAwaitingFeedback.isEmpty())debugAwaitingFeedback.remove(key);
            if ((key.level() > 0 || gpuRequests.size() < requestLimit) && gpuRequests.add(key)) {gpuRequestsReceived++;dev.farfield.diagnostics.TargetTimeline.mark(key,dev.farfield.diagnostics.TargetTimeline.Event.GPU_REQUESTED);}
            if (doZoomPrefetch&&zoomPrefetchCount<zoomPrefetchLimit&&key.level()>=2
                    &&screen.boxCrosshairDistanceSq(key)<=0.16&&screen.targetLevel(key)<key.level()-1) {
                zoomPrefetchCount+=prefetchZoomChildren(key,screen,currentView,requestLimit,zoomPrefetchLimit-zoomPrefetchCount);
            }
        }
    }

    private boolean hasDirtyRenderNodes() {
        return !dirtyRenderNodes.isEmpty() || !dirtyEmptyNodes.isEmpty()
                || (dirtyOverflowEmpty != null && !dirtyOverflowEmpty.isEmpty());
    }

    private void markEmptyDirty(LodNodeKey key) {
        long pk = key.packed();
        if (pk == LodNodeKey.UNPACKED) {
            if (dirtyOverflowEmpty == null) dirtyOverflowEmpty = new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<>(4);
            dirtyOverflowEmpty.add(key);
            return;
        }
        dirtyEmptyNodes.add(pk);
    }

    private void clearDirtyEmptyNodes() {
        dirtyEmptyNodes.clear();
        if (dirtyOverflowEmpty != null) dirtyOverflowEmpty.clear();
    }

    private String recoveryStage(LodNodeKey key){
        if(emptyResidentContains(key))return "READY";
        var tile=resident.get(key);
        if(tile!=null)return tile.mesh().quadCount()==0||renderer.geometryReady(tile)?"READY":"UPLOAD";
        if(budgetDeferred.contains(key))return "CPU_BUDGET";
        if(failedLoads.contains(key))return "READ_ERROR";
        if(pendingJobs.contains(key))return session.loadStages.getOrDefault(key,"QUEUED_IO");
        if(pendingRebakes.contains(key)||rebakeKeys.contains(key))return "SOURCE_REBUILD";
        if(missingDerived.contains(key))return "DERIVED_ABSENT";
        return "ADMISSION";
    }

    private void complete(Runnable action) {
        enqueueCompletion(completions,action);
    }
    private void completeBackground(Runnable action) {
        enqueueCompletion(backgroundCompletions,action);
    }
    private void completePriority(Runnable action) {
        enqueueCompletion(priorityCompletions,action);
    }
    private void completeHot(Runnable action) {
        enqueueCompletion(hotLoading?priorityCompletions:completions,action);
    }
    private static void enqueueCompletion(ConcurrentLinkedQueue<Runnable> queue,Runnable action) {
        if(!PerformanceMetrics.enabled()){queue.add(action);return;}
        long submitted=System.nanoTime();
        queue.add(()->{PerformanceMetrics.end(PerformanceMetrics.Stage.COMPLETION_WAIT,submitted);action.run();});
    }
    /** Diagnostics: completion drains stopped by [count, deadline], completions run, drains. */
    private final long[] drainStops=new long[4];
    private boolean inDrainSweep;
    static long frameTotalBudgetNanos(boolean hotLoading,boolean renderScenePublished){
        return (hotLoading||!renderScenePublished)?2_500_000L:1_000_000L;
    }
    static long frameTotalBudgetNanos(boolean hotLoading,boolean renderScenePublished,boolean fastMotion){
        return (fastMotion&&!hotLoading&&renderScenePublished)?350_000L:frameTotalBudgetNanos(hotLoading,renderScenePublished);
    }
    static long tickTotalBudgetNanos(boolean hotLoading,boolean renderScenePublished,boolean backlog){
        return (hotLoading||!renderScenePublished)?6_000_000L:(backlog?4_500_000L:2_500_000L);
    }
    static long tickTotalBudgetNanos(boolean hotLoading,boolean renderScenePublished,boolean backlog,boolean fastMotion){
        return (fastMotion&&!hotLoading&&renderScenePublished)?1_200_000L:tickTotalBudgetNanos(hotLoading,renderScenePublished,backlog);
    }
    private static boolean hasAtLeast(Queue<?> queue,int limit){
        int seen=0;for(var it=queue.iterator();it.hasNext();){it.next();if(++seen>=limit)return true;}return false;
    }
    static long frameNormalBudgetNanos(boolean hotLoading,boolean backlog){
        if(hotLoading)return backlog?1_500_000L:1_000_000L;
        return backlog?500_000L:250_000L;
    }
    static int frameNormalLimit(boolean hotLoading,boolean backlog){
        if(hotLoading)return backlog?64:32;
        return backlog?16:8;
    }
    private void drainCompletions() { drainCompletions(false,false); }
    private void drainCompletions(boolean inFrame) { drainCompletions(inFrame,false); }
    private void drainCompletions(boolean inFrame,boolean microDrain) {
        int count=0;
        boolean hasPriorityOrNormal=!priorityCompletions.isEmpty()||!completions.isEmpty();
        boolean hasBackground=!inFrame&&!backgroundCompletions.isEmpty();
        if(hasPriorityOrNormal||hasBackground){
            if(hasPriorityOrNormal){
                var mc=Minecraft.getInstance();
                if(mc.player!=null)residentBudget.view(mc.player.getX(),mc.player.getY(),mc.player.getZ());
            }
            boolean motionActive=motionPacingActive();
            boolean catchUpBurst=catchUpBurstActive()&&!motionActive;
            boolean urgentDrain=hotLoading||!renderScenePublished;
            boolean backlog=!savedReads.isEmpty()||hasAtLeast(priorityCompletions,257)||hasAtLeast(completions,257);
            long totalBudget=catchUpBurst
                    ?(inFrame?2_500_000L:6_000_000L)
                    :(inFrame?(microDrain?(motionActive?250_000L:400_000L):frameTotalBudgetNanos(hotLoading,renderScenePublished,motionActive))
                            :tickTotalBudgetNanos(hotLoading,renderScenePublished,backlog,motionActive));
            int priorityLimit=catchUpBurst
                    ?(inFrame?256:1024)
                    :(inFrame?(microDrain?32:(urgentDrain?128:64)):512);
            if(inFrame&&motionActive)priorityLimit=Math.min(priorityLimit,24);
            long started=System.nanoTime();
            long deadline=started+totalBudget;
            Runnable completion;
            inDrainSweep=true;
            try{
                while ((completion = priorityCompletions.poll()) != null) {
                    completion.run();
                    if(++count>=priorityLimit){drainStops[0]++;break;}
                    if((inFrame||(count&3)==0)&&System.nanoTime()>=deadline){drainStops[1]++;break;}
                }
                long now=System.nanoTime();
                if (now < deadline) {
                    long normalBudget=catchUpBurst
                            ?(inFrame?1_500_000L:4_000_000L)
                            :(inFrame?(microDrain?200_000L:frameNormalBudgetNanos(hotLoading,backlog)):(backlog?3_500_000L:1_800_000L));
                    if(inFrame&&motionActive)normalBudget=Math.min(normalBudget,150_000L);
                    long normalDeadline=Math.min(deadline,now+normalBudget);
                    int limit=catchUpBurst
                            ?(inFrame?128:512)
                            :(inFrame?(microDrain?8:frameNormalLimit(hotLoading,backlog)):(backlog?256:128));
                    if(inFrame&&motionActive)limit=Math.min(limit,8);
                    int normalCount=0;
                    while ((completion = completions.poll()) != null) {
                        completion.run();count++;
                        if(++normalCount>=limit){drainStops[0]++;break;}
                        if((inFrame||(normalCount&3)==0)&&System.nanoTime()>=normalDeadline){drainStops[1]++;break;}
                    }
                    if(!inFrame&&System.nanoTime()<deadline&&!backgroundCompletions.isEmpty()){
                        int bgCount=0;
                        while((completion=backgroundCompletions.poll())!=null){
                            completion.run();count++;
                            if(++bgCount>=512){drainStops[0]++;break;}
                            if((bgCount&3)==0&&System.nanoTime()>=deadline){drainStops[1]++;break;}
                        }
                    }
                }
            }finally{inDrainSweep=false;}
        }
        drainStops[2]+=count;drainStops[3]++;
        if(!readyRebuilds.isEmpty())flushReadyRebuilds();
        // Several loads may complete in one tick. Release checks, deferred disk trimming and eviction
        // run once per tick on the client tick thread, without stalling every render frame.
        if (!inFrame) {
            flushPendingCpuReleaseChecks(false);
            if(diskKeys.size()>StreamingWindow.MAX_DISK_KNOWN_NODES&&(windowCatchUp&CATCH_UP_DISK)==0)enforceDiskKeyLimit(true);
            if (session != null && !withinCpuBudget()) evict(Minecraft.getInstance());
        }
        if (retiringSessions.get() != 0 && worker.getQueue().isEmpty()) submit(() -> {});
    }

    private boolean currentSession(Minecraft mc) {
        return session != null && session.level == mc.level && session.resourceSignature.equals(ResourceCacheIdentity.current());
    }

    private dev.farfield.api.remote.RemoteSession remoteSession;
    private ClientLevel remoteLevel;
    private boolean remoteUsesLocalCache;
    private final AtomicLong remoteCommitEpoch=new AtomicLong();

    dev.farfield.api.remote.RemoteSession openRemote(dev.farfield.api.remote.RemoteWorldIdentity identity) {
        var mc=Minecraft.getInstance();
        if(!mc.isSameThread())throw new IllegalStateException("Remote API requires the client thread");
        Objects.requireNonNull(identity);
        if(mc.level==null||!identity.dimension().equals(mc.level.dimension().identifier().toString())
                ||identity.minY()!=mc.level.getMinY()||identity.height()!=mc.level.getHeight()
                ||identity.biomeZoomSeed()!=((dev.farfield.mixin.BiomeManagerAccessor)mc.level.getBiomeManager()).farfield$biomeZoomSeed())
            throw new IllegalArgumentException("Remote identity does not match the active world");
        if(shuttingDown)throw new IllegalStateException("Terrain cache is shutting down");
        remoteCommitEpoch.incrementAndGet();
        remoteSession=new dev.farfield.api.remote.RemoteSession(UUID.randomUUID(),identity);remoteLevel=mc.level;
        remoteUsesLocalCache=mc.getSingleplayerServer()!=null;
        // The integrated server describes the very same save that native capture
        // already uses. Changing its cache root at handshake discarded explored
        // local terrain and a just-restored hot working set.
        if(!remoteUsesLocalCache){reset(null);WorldCachePath.remoteSource(mc.level,identity.sourceKey());nextSessionTick=0;}
        return remoteSession;
    }

    void closeRemote(dev.farfield.api.remote.RemoteSession token) {
        var mc=Minecraft.getInstance();
        if(!mc.isSameThread())throw new IllegalStateException("Remote API requires the client thread");
        if(remoteSession==null||!remoteSession.equals(token))return;
        remoteCommitEpoch.incrementAndGet();
        boolean keepLocal=remoteUsesLocalCache&&remoteLevel==mc.level&&mc.getSingleplayerServer()!=null;
        seedPreviewEpoch.incrementAndGet();previewClearRequested=true;
        remoteSession=null;remoteLevel=null;remoteUsesLocalCache=false;
        if(!keepLocal){reset(null);WorldCachePath.forgetLevel();nextSessionTick=0;}
    }

    int cachedRemoteColumnState(dev.farfield.api.remote.RemoteSession token,int x,int z){
        var mc=Minecraft.getInstance();
        if(!mc.isSameThread())throw new IllegalStateException("Remote API requires the client thread");
        if(shuttingDown||remoteSession==null||!remoteSession.equals(token)||remoteLevel!=mc.level
                ||session==null||!indexReady||!factsIndexReady||factsIndexQueued)return -1;
        long column=ChunkPos.pack(x,z);
        if(loaded.contains(column)||pendingColumns.contains(column))return 0;
        int minSy = session.minY >> 4, maxSy = (session.minY + session.height) >> 4;
        return (knownFactKeys.containsColumn(x, z, minSy, maxSy)
                || session.nativeCapture.anyPendingInColumn(x, z, minSy, maxSy)) ? 0 : 1;
    }

    long remoteColumnEpoch(dev.farfield.api.remote.RemoteSession token,int x,int z){
        var mc=Minecraft.getInstance();
        if(!mc.isSameThread())throw new IllegalStateException("Remote API requires the client thread");
        if(shuttingDown||remoteSession==null||!remoteSession.equals(token)||remoteLevel!=mc.level||session==null||session.level!=mc.level)return 0;
        long column=ChunkPos.pack(x,z);
        if(loaded.contains(column)||pendingColumns.contains(column))return 0;
        if(session.nativeCapture.anyPendingInColumn(x,z,session.minY>>4,(session.minY+session.height)>>4))return 0;
        return session.remoteAuthority.columnEpoch(x,z);
    }

    int[] missingRemoteColumnSections(dev.farfield.api.remote.RemoteSession token,int x,int z){
        return missingRemoteColumnSections(token,x,z,false);
    }
    int[] missingRemoteDetailColumnSections(dev.farfield.api.remote.RemoteSession token,int x,int z){
        return missingRemoteColumnSections(token,x,z,true);
    }
    private int[] missingRemoteColumnSections(dev.farfield.api.remote.RemoteSession token,int x,int z,boolean detail){
        var mc=Minecraft.getInstance();
        if(!mc.isSameThread())throw new IllegalStateException("Remote API requires the client thread");
        if(shuttingDown||remoteSession==null||!remoteSession.equals(token)||remoteLevel!=mc.level
                ||session==null||!detail&&(!indexReady||!factsIndexReady||factsIndexQueued))return null;
        long column=ChunkPos.pack(x,z);
        if(loaded.contains(column)||pendingColumns.contains(column))return new int[0];
        if(session.nativeCapture.anyPendingInColumn(x,z,session.minY>>4,(session.minY+session.height)>>4))return new int[0];
        return dev.farfield.client.cache.ColumnRecovery.missing(x,z,session.minY,session.height,knownFactKeys::contains);
    }
    List<LodNodeKey> remoteDetailSections(dev.farfield.api.remote.RemoteSession token){
        var mc=Minecraft.getInstance();
        if(!mc.isSameThread())throw new IllegalStateException("Remote API requires the client thread");
        if(shuttingDown||remoteSession==null||!remoteSession.equals(token)||remoteLevel!=mc.level
                ||session==null||mc.player==null)return List.of();
        int x=mc.player.chunkPosition().x(),z=mc.player.chunkPosition().z(),radius=config.distanceChunks();
        if(sourceDemandX!=x||sourceDemandZ!=z){sourceDemand.clear();sourceDemandX=x;sourceDemandZ=z;}
        var screen=renderer.residencyView();
        java.util.function.ToDoubleFunction<LodNodeKey> order=screen==null?key->key.distanceSquaredTo(mc.player.getX(),mc.player.getY(),mc.player.getZ()):screen::sourcePriority;
        // Index pages are hints, not a prerequisite for demand. Missing-only
        // commits recheck authoritative storage before accepting duplicate facts.
        var local=new HashSet<LodNodeKey>();var cached=new HashSet<LodNodeKey>();
        var missing=sourceDemand.demanded(renderer.refinementSourceGaps(),session.minY,session.height,
                key->key.originChunkX()<=x+radius&&(long)key.originChunkX()+(1<<key.level())>x-radius
                        &&key.originChunkZ()<=z+radius&&(long)key.originChunkZ()+(1<<key.level())>z-radius,knownFactKeys::contains,order,
                key->{if(diskKeys.contains(key)){if(needsVisibleGeometry(key))cached.add(key);}
                    else if(!pendingRebakes.contains(key)&&!rebakeKeys.contains(key))local.add(key);});
        // Missing metadata is not proof that source is missing. Visible source
        // already on disk needs an explicit rebuild, including beyond discovery shells.
        for(var key:dev.farfield.lod.selection.LoadCandidates.select(local,128,MAX_LEVEL,k->0,this::rebuildPriority)){
            offerRankedRepair(key,16384);if(rebakeKeys.contains(key))visibleSourceRebuildHints++;
        }
        for(var key:dev.farfield.lod.selection.LoadCandidates.select(cached,128,MAX_LEVEL,k->0,this::rebuildPriority))offerVisibleGeometry(key);
        return missing;
    }
    private boolean needsVisibleGeometry(LodNodeKey key){
        if(cpuLoadSatisfied(key)||liveNativeCoverage.ready(key))return false;
        var screen=renderer.residencyView();return screen!=null&&screen.visible(key)&&screen.refine(key.parent());
    }
    private void offerVisibleGeometry(LodNodeKey key){
        if(!needsVisibleGeometry(key)||gpuRequests.size()>=1024)return;
        if(gpuRequests.add(key))visibleGeometryLoadHints++;
    }

    java.util.concurrent.CompletableFuture<dev.farfield.api.remote.RemoteCommitResult> offerRemote(
            dev.farfield.api.remote.RemoteSession token,dev.farfield.api.remote.RemoteFactsBatch batch) {
        return offerRemote(token,batch,false);
    }
    java.util.concurrent.CompletableFuture<dev.farfield.api.remote.RemoteCommitResult> offerRemote(
            dev.farfield.api.remote.RemoteSession token,dev.farfield.api.remote.RemoteFactsBatch batch,boolean missingOnly) {
        var mc=Minecraft.getInstance();
        if(!mc.isSameThread())throw new IllegalStateException("Remote API requires the client thread");
        Objects.requireNonNull(batch);
        var result=new java.util.concurrent.CompletableFuture<dev.farfield.api.remote.RemoteCommitResult>();
        if(shuttingDown||remoteSession==null||!remoteSession.equals(token)||remoteLevel!=mc.level){
            result.complete(dev.farfield.api.remote.RemoteCommitResult.of(dev.farfield.api.remote.RemoteCommitResult.Status.STALE_SESSION));return result;
        }
        if(dormant()||!ensureSession(mc)||!indexReady||diskUsage.overBudget()){
            result.complete(dev.farfield.api.remote.RemoteCommitResult.of(dev.farfield.api.remote.RemoteCommitResult.Status.RETRY));return result;
        }
        for(var section:batch.sections()){
            var fact=section.facts();
            if(fact.dimensionMinY()!=session.minY||fact.dimensionHeight()!=session.height||fact.hasSky()!=mc.level.dimensionType().hasSkyLight())
                throw new IllegalArgumentException("Remote facts dimension mismatch");
            // Only this section's manifest is replaced. Content-addressed immutable halo pages
            // cannot overwrite a neighbor's native facts; excluding neighbors leaves a visible ring.
            long column=ChunkPos.pack(fact.key().x(),fact.key().z());
            if(loaded.contains(column)||pendingColumns.contains(column)||hasNativePending(fact.key())){
                result.complete(dev.farfield.api.remote.RemoteCommitResult.of(dev.farfield.api.remote.RemoteCommitResult.Status.LOCAL_PRIORITY));return result;
            }
        }
        long bytes=Math.addExact(Math.multiplyExact(batch.estimatedBytes(),3),2L*1024*1024);
        if(!captureBytes.tryAcquire(bytes)){
            result.complete(dev.farfield.api.remote.RemoteCommitResult.of(dev.farfield.api.remote.RemoteCommitResult.Status.RETRY));return result;
        }
        var current=session;long remoteEpoch=remoteCommitEpoch.get();
        var authority=current.remoteAuthority.track(batch.sections().stream().map(section->section.facts().key()).toList());
        if(authority==null){captureBytes.release(bytes);result.complete(dev.farfield.api.remote.RemoteCommitResult.of(dev.farfield.api.remote.RemoteCommitResult.Status.RETRY));return result;}
        String receiptScope=remoteUsesLocalCache?token.identity().sourceKey():null;
        current.inFlight.incrementAndGet();
        var offer=new RemoteFactsOffer(current,remoteEpoch,receiptScope,batch,missingOnly,authority,bytes,result,PerformanceMetrics.start());
        if(!submitRemote(new RemoteFactsJob(offer))){
            authority.close();captureBytes.release(bytes);current.inFlight.decrementAndGet();
            result.complete(dev.farfield.api.remote.RemoteCommitResult.of(dev.farfield.api.remote.RemoteCommitResult.Status.RETRY));
        }
        return result;
    }

    /**
     * A remote column's native sections enter the same intake as the client's own native copies: encoded cores,
     * one database write, then LOD built from cores and neighbours like any captured section. This replaces
     * assembling halo fact pages per section for ordinary remote coverage.
     */
    dev.farfield.api.remote.RemoteCommitResult.Status offerRemoteCores(dev.farfield.api.remote.RemoteSession token,int x,int z,
                                                                        List<dev.farfield.client.facts.NativeSectionSnapshot> cores){
        var mc=Minecraft.getInstance();
        if(!mc.isSameThread())throw new IllegalStateException("Remote API requires the client thread");
        if(shuttingDown||remoteSession==null||!remoteSession.equals(token)||remoteLevel!=mc.level)
            return dev.farfield.api.remote.RemoteCommitResult.Status.STALE_SESSION;
        if(dormant()||!ensureSession(mc)||!session.nativeRestoreReady||diskUsage.overBudget())return dev.farfield.api.remote.RemoteCommitResult.Status.RETRY;
        long column=ChunkPos.pack(x,z);
        // The client's own copy of a loaded column is newer than anything in flight from the server.
        if(loaded.contains(column)||pendingColumns.contains(column))return dev.farfield.api.remote.RemoteCommitResult.Status.LOCAL_PRIORITY;
        for(var core:cores){
            if(core.key().x()!=x||core.key().z()!=z||core.minY()!=session.minY||core.height()!=session.height||core.hasSky()!=mc.level.dimensionType().hasSkyLight())
                throw new IllegalArgumentException("Remote native section does not match this dimension");
        }
        if(!session.nativeCapture.offerBatch(cores)){
            pumpNativeFacts(session);return dev.farfield.api.remote.RemoteCommitResult.Status.RETRY;
        }
        for(int i=0,n=cores.size();i<n;i++)dev.farfield.diagnostics.DisplayTrace.offer(cores.get(i).key());
        remoteCoreColumns++;remoteCoreSections+=cores.size();
        if (motionPacingActive() && nextMotionRemoteAdmitTick <= ticks) {
            nextMotionRemoteAdmitTick = ticks + MOTION_REMOTE_COOLDOWN_TICKS;
        }
        if (lastRemotePumpTick != ticks && session.nativeJobs.get() < NATIVE_JOBS) {
            lastRemotePumpTick = ticks;
            pumpNativeFacts(session);
        }
        return dev.farfield.api.remote.RemoteCommitResult.Status.COMMITTED;
    }
    private long remoteCoreColumns,remoteCoreSections;
    // Optional pause of remote columns while this client's own build backlog is deep (default off: no limit).
    // Unlimited intake filled a new world's 64-chunk window in ~5 min instead of ~7-10, at the cost of ~50-60 FPS
    // during minutes 3-5 while the backlog drains (V2AC copy, 2026-11-06). Limits such as remoteIntakeLive=4096 and
    // remoteIntakeCapture=3072 keep FPS highest but fill the far area roughly half as fast.
    private static final int REMOTE_INTAKE_REBUILDS=Math.max(1,Integer.getInteger("farfield.remoteIntakeRebuilds",Integer.MAX_VALUE)),
            REMOTE_INTAKE_LIVE=Math.max(1,Integer.getInteger("farfield.remoteIntakeLive",Integer.MAX_VALUE)),
            REMOTE_INTAKE_CAPTURE=Math.max(1,Integer.getInteger("farfield.remoteIntakeCapture",Integer.MAX_VALUE));
    private long remoteIntakePaused;
    /** Client thread: whether remote native columns may be offered now. */
    /**
     * LOD work not yet finished for a remote session: queued and in-flight native captures, live builds, saved rebuilds and
     * results waiting to be stored (sizes read without locks; a gauge, not an exact count). -1 for another session.
     */
    /**
     * Unfinished work that the current view shows: on-screen L0 sections still in the saved rebuild queue or in flight
     * (counted here), waiting in the live scheduler, queued as live builds or drawn only as previews (counted by the owner
     * every 250 ms), plus captures not yet committed. Client thread; -1 for another session.
     */
    long remoteViewWork(dev.farfield.api.remote.RemoteSession token){
        var current=session;
        if(current==null||remoteSession==null||!remoteSession.equals(token))return -1;
        var screen=renderer.residencyView();long count=current.viewWorkOwner+current.nativeCapture.stats().pending();
        if(screen==null)return count+rebakeKeys.size()+pendingRebakes.size();
        int queued=0,inFlight=0;
        for(var key:rebakeKeys)if(key.level()==0&&screen.visible(key))queued++;
        for(var key:pendingRebakes)if(key.level()==0&&screen.visible(key))inFlight++;
        viewWorkClientParts="rebakeQueued="+queued+" rebakeInFlight="+inFlight+" captures="+current.nativeCapture.stats().pending();
        return count+queued+inFlight;
    }
    private volatile String viewWorkClientParts="";
    long remoteOutstandingWork(dev.farfield.api.remote.RemoteSession token){
        var current=session;
        if(current==null||remoteSession==null||!remoteSession.equals(token))return -1;
        // Views the live scheduler holds are not counted: during a view gate many wait for neighbours that are not sent yet.
        return (long)rebakeKeys.size()+pendingRebakes.size()+current.liveReady.size()+liveInFlight.get()
                +current.nativeCapture.stats().pending()+awaitingCommit.get();
    }
    boolean remoteCoreIntakeReady(dev.farfield.api.remote.RemoteSession token){
        var current=session;
        if(current==null||remoteSession==null||!remoteSession.equals(token))return false;
        if(motionPacingActive()&&!allowMotionRemoteCoreIntake(
                current.nativeCapture.stats().pending(),
                current.idLanePending.get(),
                dev.farfield.client.render.VulkanIdMesher.totalInFlight(),
                SodiumBridge.busyBuilderThreads(),
                ticks,
                nextMotionRemoteAdmitTick)){
            motionRemoteDeferred++;
            remoteIntakePaused++;
            return false;
        }
        boolean ready=rebakeKeys.size()<REMOTE_INTAKE_REBUILDS&&current.liveReady.size()<REMOTE_INTAKE_LIVE
                &&current.nativeCapture.stats().pending()<REMOTE_INTAKE_CAPTURE;
        if(!ready)remoteIntakePaused++;
        else if(motionPacingActive()) nextMotionRemoteAdmitTick = ticks + MOTION_REMOTE_COOLDOWN_TICKS;
        return ready;
    }
    private record RemoteFactsOffer(Session current,long epoch,String scope,RemoteFactsBatch batch,boolean missingOnly,RemoteAuthority.Ticket authority,
                                    long bytes,java.util.concurrent.CompletableFuture<RemoteCommitResult> result,long queued) {}
    /** All merges and all storage mutations run on the existing serial I/O owner. */
    private final class RemoteFactsJob implements dev.farfield.client.cache.RemoteCommitQueue.Group {
        private final List<RemoteFactsOffer> offers=new ArrayList<>();
        RemoteFactsJob(RemoteFactsOffer offer){offers.add(offer);}
        @Override public boolean merge(Runnable next){
            if(!(next instanceof TerrainCache.RemoteFactsJob other)||offers.size()+other.offers.size()>4)return false;
            var first=offers.getFirst();var keys=new HashSet<LodNodeKey>();long bytes=0;
            for(var group:List.of(offers,other.offers))for(var offer:group){
                if(offer.current!=first.current||offer.epoch!=first.epoch||offer.missingOnly!=first.missingOnly||!Objects.equals(offer.scope,first.scope))return false;
                bytes+=offer.batch.estimatedBytes();
                for(var section:offer.batch.sections())if(!keys.add(section.facts().key()))return false;
            }
            if(keys.size()>RemoteFactsCommitter.MAX_GROUP_SECTIONS||bytes>RemoteFactsBatch.MAX_BYTES)return false;
            offers.addAll(other.offers);return true;
        }
        @Override public void run(){
            long started=PerformanceMetrics.start();var accepted=new ArrayList<RemoteFactsOffer>();
            try{
                for(var offer:offers){
                    PerformanceMetrics.end(PerformanceMetrics.Stage.REMOTE_QUEUE_WAIT,offer.queued);
                    if(offer.current.cancelled||remoteCommitEpoch.get()!=offer.epoch)offer.result.complete(RemoteCommitResult.of(RemoteCommitResult.Status.STALE_SESSION));
                    else if(!offer.authority.valid())offer.result.complete(RemoteCommitResult.of(RemoteCommitResult.Status.LOCAL_PRIORITY));
                    else accepted.add(offer);
                }
                if(accepted.isEmpty())return;
                var first=accepted.getFirst();var current=first.current;
                var commits=RemoteFactsCommitter.commitGroup(current.facts,accepted.stream().map(RemoteFactsOffer::batch).toList(),first.scope,first.missingOnly);
                current.remoteGroups++;current.remoteMerged+=accepted.size()-1;
                var changed=new HashSet<LodNodeKey>();var keys=new HashSet<LodNodeKey>();var deferred=new HashSet<LodNodeKey>();
                for(int i=0;i<commits.size();i++){
                    var commit=commits.get(i);changed.addAll(commit.changed());keys.addAll(commit.result().sections().keySet());
                    if(accepted.get(i).batch.deferredRefresh())deferred.addAll(commit.changed());
                }
                long invalidationStarted=PerformanceMetrics.start();
                current.nativeCapture.invalidate(changed);
                if(SURFACE_PRIORITY)publishSurfaceHints(current,keys);
                var affectedViews=current.facts.affectedSourceKeys(changed);
                current.sourceWrites+=changed.size();current.activeRebuilds.invalidate(affectedViews);current.storage.invalidateSourceChanges(affectedViews);
                if(PerformanceMetrics.enabled())for(int i=0;i<commits.size();i++)for(var key:commits.get(i).changed())
                    current.sourceTimeline.accepted(key,current.facts.nodeStamp(key),accepted.get(i).queued);
                var invalidated=filterOnDemandSourceInvalidations(current,current.storage.drainInvalidations());invalidateVersions(current,invalidated);recordStorageStats(current);
                PerformanceMetrics.end(PerformanceMetrics.Stage.REMOTE_INVALIDATE,invalidationStarted);
                var emptyKeys=new LinkedHashSet<LodNodeKey>();
                for(int i=0;i<accepted.size();i++)for(var section:accepted.get(i).batch.sections())
                    if(commits.get(i).result().sections().get(section.facts().key())==dev.farfield.api.remote.RemoteCommitResult.SectionStatus.STORED
                            &&section.facts().hasKnownAirCore())emptyKeys.add(section.facts().key());
                for(var key:affectedViews)if(current.facts.hasKnownAirProof(key))emptyKeys.add(key);
                var empty=prepareEmptyPublications(current,emptyKeys);
                publishRemoteFacts(current,keys,affectedViews,deferred,invalidated,empty);
                for(int i=0;i<accepted.size();i++){
                    var offer=accepted.get(i);
                    offer.result.complete(current.cancelled||remoteCommitEpoch.get()!=offer.epoch?RemoteCommitResult.of(RemoteCommitResult.Status.STALE_SESSION)
                            :!offer.authority.valid()?RemoteCommitResult.of(RemoteCommitResult.Status.LOCAL_PRIORITY):commits.get(i).result());
                }
            }catch(IOException|RuntimeException error){for(var offer:offers)offer.result.completeExceptionally(error);}
            finally{
                PerformanceMetrics.end(PerformanceMetrics.Stage.REMOTE_APPLY,started);
                for(var offer:offers){offer.authority.close();captureBytes.release(offer.bytes);offer.current.inFlight.decrementAndGet();}
            }
        }
    }

    private record EmptyPublication(long sourceStamp,long derivedVersion,long version,boolean rebuilt) {}
    /** Serial owner: source proof is supplied by the just-accepted immutable source or a center-only read. */
    private Map<LodNodeKey,EmptyPublication> prepareEmptyPublications(Session current,Collection<LodNodeKey> keys)throws IOException{
        if(current.cancelled||diskUsage.overBudget())return Map.of();
        var tiles=new LinkedHashMap<LodNodeKey,VoxelTile>();var result=new LinkedHashMap<LodNodeKey,EmptyPublication>();
        for(var key:keys)if(wanted(current,key)){
            if(dev.farfield.lod.ids.IdSource.DIRECT_L0&&key.level()==0){
                long version=current.sequence.incrementAndGet();current.versions.put(key,version);
                result.put(key,new EmptyPublication(current.facts.nodeStamp(key),derivedVersion(current,key),version,true));
            }else tiles.put(key,VoxelTile.emptyBrick(key.x(),key.z(),key.originBlockY(),1));
        }
        if(!tiles.isEmpty()){
            var changed=current.storage.updateEmptyBricks(tiles.values());
            for(var key:tiles.keySet()){
                long version=current.sequence.incrementAndGet();current.versions.put(key,version);
                result.put(key,new EmptyPublication(current.facts.nodeStamp(key),derivedVersion(current,key),version,changed.containsKey(key)));
            }
        }
        return result.isEmpty()?Map.of():Map.copyOf(result);
    }
    private void publishEmptyPublications(Session current,Map<LodNodeKey,EmptyPublication> values){
        publishEmptyPublications(current,values,true);
    }
    /** Client owner: invalidate old data first, then publish the current certificate without a mesh task. */
    private void publishEmptyPublications(Session current,Map<LodNodeKey,EmptyPublication> values,boolean addSources){
        if(values.isEmpty())return;
        if(session==current){
            if(addSources)addSourceKeys(values.keySet());
            if(dev.farfield.lod.ids.IdSource.DIRECT_L0&&dev.farfield.lod.MeshGroups.ENABLED){
                for(var k:values.keySet())if(!dev.farfield.lod.MeshGroups.grouped(k)||dev.farfield.lod.MeshGroups.isOwner(k))addDiskKey(k);
            }else addDiskKeys(values.keySet());
        }
        boolean ownerOnly=OWNER_ONLY_L0&&dev.farfield.lod.MeshGroups.ENABLED&&dev.farfield.lod.ids.IdSource.DIRECT_L0;
        for(var entry:values.entrySet()){
            var key=entry.getKey();var value=entry.getValue();
            try{
                if(session!=current||current.materialGeneration!=MaterialResolver.generation()||!wanted(current,key)
                        ||hasNativePending(key)||!Objects.equals(current.versions.get(key),value.version()))continue;
                if(!rebakeKeys.isEmpty()){rebakeKeys.remove(key);rebakeKeys.wake(key);}
                if(!rebakeAfter.isEmpty())rebakeAfter.removeLong(key);
                if(refreshRebuilds.size()>0)refreshRebuilds.remove(key);
                if(ownerOnly&&key.level()==0&&!dev.farfield.lod.MeshGroups.isOwner(key)){
                    publishDirectGroupEmpty(current,key,value.sourceStamp(),value.derivedVersion());
                    if(!failedLoads.isEmpty())failedLoads.remove(key);
                }else if(emptyResidents.matchesStamp(key,value.sourceStamp(),value.derivedVersion())){
                    clearPendingResidentMetadata(key);
                    if(!failedLoads.isEmpty()&&failedLoads.remove(key))renderer.streamingSourceAvailable(List.of(key),true);
                    if(!budgetDeferred.isEmpty())budgetDeferred.remove(key);
                    if(!gpuRequests.isEmpty())gpuRequests.remove(key);
                    if(!refreshingResidents.isEmpty())refreshingResidents.remove(key);
                }else{
                    putEmptyResident(key,value.sourceStamp(),value.derivedVersion());
                    if(!failedLoads.isEmpty())failedLoads.remove(key);
                }
                emptyFastPublications++;if(value.rebuilt()){knownAirRebuilds++;rebakedSections++;}
                dev.farfield.diagnostics.TargetTimeline.mark(key,dev.farfield.diagnostics.TargetTimeline.Event.COMMITTED);
            }finally{current.versions.remove(key,value.version());}
        }
    }

    private void publishRemoteFacts(Session current,Set<LodNodeKey> keys,Set<LodNodeKey> changed,
                                    Set<LodNodeKey> deferred,HierarchyStorage.Invalidations invalidated,Map<LodNodeKey,EmptyPublication> empty){
        complete(()->{
            if(session!=current)return;
            deferred.removeIf(key->!diskKeys.contains(key)&&!residentContains(key));
            invalidateNodes(invalidated);addSourceKeys(keys);publishEmptyPublications(current,empty,false);
            for(var key:changed){
                if(!keys.contains(key)&&!knownFactKeys.contains(key))continue;
                if(deferred.contains(key))deferRebuild(key,refreshRebuilds.changed(key,ticks));
                else{wakeRebuild(key);refreshRebuilds.remove(key);}
            }
            for(var key:changed)if(!empty.containsKey(key)&&(keys.contains(key)||knownFactKeys.contains(key))){
                if(!offerReadyRepair(key,16384))factsRecheckNeeded=true;
            }
            for(var key:keys)if(!empty.containsKey(key)&&!diskKeys.contains(key)&&!offerReadyRepair(key,16384))factsRecheckNeeded=true;
        });
    }

    private static final boolean REJECT_REMOTE_COARSE=Boolean.getBoolean("farfield.rejectRemoteCoarse");
    java.util.concurrent.CompletableFuture<dev.farfield.api.remote.RemoteCommitResult> offerRemoteCoarse(
            dev.farfield.api.remote.RemoteSession token,dev.farfield.api.remote.RemoteCoarseBatch batch){
        return offerRemoteDisplay(token,batch,false);
    }
    java.util.concurrent.CompletableFuture<dev.farfield.api.remote.RemoteCommitResult> offerRemotePreview(
            dev.farfield.api.remote.RemoteSession token,dev.farfield.api.remote.RemoteCoarseBatch batch){
        return offerRemoteDisplay(token,batch,true);
    }
    private java.util.concurrent.CompletableFuture<dev.farfield.api.remote.RemoteCommitResult> offerRemoteDisplay(
            dev.farfield.api.remote.RemoteSession token,dev.farfield.api.remote.RemoteCoarseBatch batch,boolean preview){
        var mc=Minecraft.getInstance();if(!mc.isSameThread())throw new IllegalStateException("Remote API requires the client thread");
        Objects.requireNonNull(batch);var result=new java.util.concurrent.CompletableFuture<dev.farfield.api.remote.RemoteCommitResult>();
        var stale=dev.farfield.api.remote.RemoteCommitResult.of(dev.farfield.api.remote.RemoteCommitResult.Status.STALE_SESSION);
        var retry=dev.farfield.api.remote.RemoteCommitResult.of(dev.farfield.api.remote.RemoteCommitResult.Status.RETRY);
        var local=dev.farfield.api.remote.RemoteCommitResult.of(dev.farfield.api.remote.RemoteCommitResult.Status.LOCAL_PRIORITY);
        // Diagnostic (farfield.rejectRemoteCoarse, default off): every coarse parent is merged locally, so local coarse
        // rules (farfield.idCoarse or the merge) can be compared over the whole window.
        if(!preview&&REJECT_REMOTE_COARSE){result.complete(local);return result;}
        if(preview&&(!config.seedPreview()||previewClearRequested)){result.complete(dev.farfield.api.remote.RemoteCommitResult.of(
                dev.farfield.api.remote.RemoteCommitResult.Status.UNAVAILABLE));return result;}
        if(shuttingDown||remoteSession==null||!remoteSession.equals(token)||remoteLevel!=mc.level){result.complete(stale);return result;}
        if(dormant()||!ensureSession(mc)||!indexReady||diskUsage.overBudget()
                ||!batch.resource().equals(ResourceCacheIdentity.current())||!batch.resource().equals(session.resourceSignature)){result.complete(retry);return result;}
        var nativeReady=RENDERED_NATIVE_PRIORITY?SodiumBridge.readinessSnapshot(mc.level):null;
        boolean onDemandIdCoarse=idCoarseOnDemandActive(session);
        boolean allLocal=true;
        for(var key:batch.tiles().keySet()){
            if(session.storage.exterior(key))throw new IllegalArgumentException("Remote coarse node outside dimension");
            if(onDemandIdCoarse&&session.idAdvertised.contains(key))continue;
            int inside=0;
            for(long column:loaded)if(Math.floorDiv(ChunkPos.getX(column),1<<key.level())==key.x()&&Math.floorDiv(ChunkPos.getZ(column),1<<key.level())==key.z()){
                if(RENDERED_NATIVE_PRIORITY){
                    if(dev.farfield.lod.selection.NativeCoverage.anySection(nativeReady.readySectionMasks(ChunkPos.getX(column),ChunkPos.getZ(column),key.originSectionY()),1<<key.level())){
                        inside++;
                    }
                }else if(!EDGE_COARSE){inside=1<<2*key.level();break;}
                else inside++;
            }
            if(inside<1<<2*key.level())allLocal=false;
        }
        if(allLocal){result.complete(local);return result;}
        long bytes=batch.estimatedBytes()*3+2L*1024*1024;
        if(!captureBytes.tryAcquire(bytes)){result.complete(retry);return result;}
        var current=session;long epoch=remoteCommitEpoch.get(),previewEpoch=seedPreviewEpoch.get();var authority=current.remoteAuthority.track(batch.tiles().keySet());
        if(authority==null){captureBytes.release(bytes);result.complete(retry);return result;}
        current.inFlight.incrementAndGet();
        if(!submitRemote(()->{
            try{
                if(current.cancelled||remoteCommitEpoch.get()!=epoch||preview&&seedPreviewEpoch.get()!=previewEpoch){result.complete(stale);return;}
                if(!authority.valid()){result.complete(EDGE_COARSE||RENDERED_NATIVE_PRIORITY?retry:local);return;}
                var statuses=preview?current.storage.importPreview(token.identity().sourceKey(),batch):current.storage.importRemote(token.identity().sourceKey(),batch);
                current.storage.flush();
                var changed=new HashSet<LodNodeKey>();statuses.forEach((key,status)->{if(status==dev.farfield.api.remote.RemoteCommitResult.SectionStatus.STORED)changed.add(key);});
                var removed=current.storage.drainInvalidations();changed.addAll(removed.keys());
                var invalidated=new HierarchyStorage.Invalidations(changed,removed.discarded(),removed.previews());invalidateVersions(current,invalidated);recordStorageStats(current);
                int previewCount=current.storage.previewNodes();
                var accepted=new HashSet<LodNodeKey>();statuses.forEach((key,status)->{if(status!=dev.farfield.api.remote.RemoteCommitResult.SectionStatus.STALE)accepted.add(key);});
                var emptyStamps=!preview&&!accepted.isEmpty()?new ArrayList<EmptyCoarseResult>():List.<EmptyCoarseResult>of();
                if(!preview&&!accepted.isEmpty()){
                    var withExt=current.storage.withExteriorChildren(accepted);
                    for(var k:withExt){
                        var tile=batch.tiles().get(k);
                        if(current.storage.exterior(k)||(tile!=null&&tile.isKnownEmpty())){
                            emptyStamps.add(new EmptyCoarseResult(k,0L,sourceStampForCache(current,k),derivedVersion(current,k)));
                        }
                    }
                }
                complete(()->{if(session==current){
                    current.seedPreviewNodes=previewCount;invalidateNodes(invalidated);addDiskKeys(accepted);
                    for(var e:emptyStamps)if(wanted(current,e.key())&&!residentContains(e.key())&&!current.idAdvertised.contains(e.key())){
                        putEmptyResident(e.key(),e.sourceStamp(),e.derivedVer());failedLoads.remove(e.key());emptyMeshPublications++;
                    }
                }});
                result.complete(current.cancelled||remoteCommitEpoch.get()!=epoch?stale:!authority.valid()?local:
                        new dev.farfield.api.remote.RemoteCommitResult(dev.farfield.api.remote.RemoteCommitResult.Status.COMMITTED,statuses));
            }catch(IOException|RuntimeException error){result.completeExceptionally(error);}
            finally{authority.close();captureBytes.release(bytes);current.inFlight.decrementAndGet();if(current.cancelled)submitEssential(()->{});}
        })){authority.close();captureBytes.release(bytes);current.inFlight.decrementAndGet();result.complete(retry);}
        return result;
    }
    int seedPreviewNodes(){var current=session;return current==null?0:current.seedPreviewNodes;}
    private void clearPreviewIfRequested(){
        var current=session;if(!previewClearRequested||previewClearing||current==null)return;
        long epoch=seedPreviewEpoch.get();previewClearing=true;
        if(!submit(()->{
            try{current.storage.clearPreviews();var invalidated=current.storage.drainInvalidations();invalidateVersions(current,invalidated);
                complete(()->{previewClearing=false;if(session==current){current.seedPreviewNodes=0;invalidateNodes(invalidated);if(epoch==seedPreviewEpoch.get())previewClearRequested=false;}});
            }catch(IOException error){FarField.LOGGER.warn("Cannot clear seed preview",error);complete(()->previewClearing=false);}
        }))previewClearing=false;
    }
    private boolean dormant() { return !enabled && !config.captureEnabled() && importer == null; }

    private long compatibleGeometryReuses;
    /** A new atlas still needs fresh GPU material bindings; its unchanged local geometry does not need encoding again. */
    private void refreshCompatibleResources() {
        var current=session;long next=MaterialResolver.generation();
        if(current==null||current.materialGeneration==next||!current.resourceSignature.equals(ResourceCacheIdentity.current()))return;
        current.materialGeneration=next;current.rebaker.cancelPreparation();
        var packed=new HashMap<LodNodeKey,PackedGeometry>();var keys=new HashSet<String>();
        for(var entry:resident.entrySet()) {
            var tile=compatibleArtifact(entry.getValue(),next);entry.setValue(tile);
            if(tile.artifact()!=null){packed.put(tile.key(),tile.artifact().geometry());compatibleGeometryReuses++;}
            for(String key:tile.mesh().materialKeys())if(!key.isEmpty())keys.add(key);
            dirtyRenderNodes.add(tile.key());
        }
        emptyResidents.forEachPacked(dirtyEmptyNodes::add);
        emptyResidents.forEachKey(k->{if(k.packed()==LodNodeKey.UNPACKED)markEmptyDirty(k);});
        var emptySnapshot=snapshotEmptyResidents();
        residentContentRevision++;resetRenderPublication();
        pendingHotMaterials.clear();pendingHotMaterials.addAll(keys);
        renderer.prioritizeInitialUpload(resident,packed,emptySnapshot,null);
        renderer.restoreGeometryWorkingSet(gpuDrivenActive()?renderer.geometryWorkingSet():geometryWorkingSet,recentlyRendered);
        FarField.LOGGER.info("FarField unchanged resource geometry reused: {} packed meshes",packed.size());
    }
    private static RenderTile compatibleArtifact(RenderTile tile,long generation) {
        var artifact=tile.artifact();
        if(artifact==null||artifact.resourceGeneration()==generation)return tile;
        return new RenderTile(tile.key(),tile.minY(),tile.mesh(),artifact.forCompatibleResources(generation),tile.lodError(),tile.cacheStamp(),tile.knownEmpty());
    }

    private boolean ensureSession(Minecraft mc) {
        if(currentSession(mc))return true;
        if(session!=null)reset(null);
        String signature=ResourceCacheIdentity.current();
        if(openingLevel!=mc.level||!Objects.equals(openingResourceSignature,signature)){
            openingLevel=mc.level;openingResourceSignature=signature;
            nextSessionTick=0;sessionOpenFailures=0;
        }
        if(retiringSessions.get()!=0){
            if(worker.getQueue().isEmpty())submit(()->{});
            return false;
        }
        if(ticks>=nextSessionTick){
            try{begin(mc,WorldCachePath.resolve(mc));}
            catch(IOException error){
                // An unverified identity must never fall back to an older namespace.
                long delay=Math.min(1200,100L<<Math.min(4,sessionOpenFailures));
                nextSessionTick=ticks+delay;
                if(sessionOpenFailures++==0&&mc.player!=null)
                    mc.gui.hud.getChat().addClientSystemMessage(Component.translatable("farfield.cache.open_failed"));
                FarField.LOGGER.warn("Cannot open FarField world cache; retrying in {} seconds",delay/20,error);
            }
        }
        return session!=null;
    }

    private void begin(Minecraft mc, Path resourceDirectory) throws IOException {
        Path generation=resourceDirectory.getParent();
        var worldLease=CacheWriterLease.acquire(generation);
        CacheWriterLease lease=null;WorldFactsStorage facts=null;
        try{
            facts=new WorldFactsStorage(generation,mc.level.getMinY(),mc.level.getHeight());
            var derived=DerivedCacheState.open(resourceDirectory,facts.revision());
            Path directory=derived.directory();lease=CacheWriterLease.acquire(directory);
            reset(new Session(mc.level, directory, new HierarchyStorage(facts.database(),resourceDirectory.getFileName().toString(),mc.level.getMinY(),mc.level.getHeight()),
                    mc.level.getMinY(), mc.level.getHeight(), ResourceCacheIdentity.current(),lease,worldLease,facts,derived));
        }catch(IOException|RuntimeException failure){
            try{if(lease!=null)lease.close();}catch(IOException cleanup){failure.addSuppressed(cleanup);}
            try{if(facts!=null)facts.close();}catch(IOException cleanup){failure.addSuppressed(cleanup);}
            try{worldLease.close();}catch(IOException cleanup){failure.addSuppressed(cleanup);}
            throw failure;
        }
        if(!retentionStarted&&!CACHE_REPLAY){
            retentionStarted=true;Path cacheRoot=mc.gameDirectory.toPath().resolve("farfield-cache");
            retentionWorker.scheduleWithFixedDelay(()->{
                try{
                    var result=CacheRetention.maintain(cacheRoot,DISK_BUDGET_BYTES,RETENTION_MILLIS);
                    if(result.overBudget()!=diskUsage.overBudget())FarField.LOGGER.info("FarField disk cache {} ({} MiB / {} MiB)",
                            result.overBudget()?"writes paused: quota reached":"writes resumed",result.bytes()/1048576,DISK_BUDGET_BYTES/1048576);
                    if(result.reclaimedBytes()>0)FarField.LOGGER.info("Reclaimed {} MiB from {} inactive FarField caches",result.reclaimedBytes()/1048576,result.reclaimedNamespaces());
                    diskUsage=result;
                }catch(IOException error){if(!shuttingDown)FarField.LOGGER.warn("Cannot maintain FarField disk cache",error);}
            },0,30,TimeUnit.SECONDS);
        }
        nextSessionTick = 0;
        sessionOpenFailures = 0;
        int radius = mc.options.getEffectiveRenderDistance() + 3;
        if (mc.player != null) {
            int cx = mc.player.chunkPosition().x(), cz = mc.player.chunkPosition().z();
            for (int z = cz - radius; z <= cz + radius; z++) {
                for (int x = cx - radius; x <= cx + radius; x++) {
                    if (mc.level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false) != null) {
                        long key = ChunkPos.pack(x, z);
                        loaded.add(key);
                        if (config.captureEnabled() && !CACHE_REPLAY) enqueueColumn(key, false);
                    }
                }
            }
            SodiumBridge.reconcileBuiltFromSodium(mc.level, cx, cz, radius);
        }
        if(mc.player!=null){refreshWindow(mc);windowCatchUp(false);}
        PreloadedHot preloaded=preloadedHot;
        preloadedHot=null;
        Set<String> transitionMaterials=Set.of();
        boolean samePreloadedWorld=preloaded!=null&&session.directory.toAbsolutePath().normalize().equals(preloaded.recent().bakedDirectory());
        FarField.LOGGER.info("FarField menu terrain candidate: {}",preloaded==null?"not-preloaded":samePreloadedWorld?"matching-world":"different-world");
        if(samePreloadedWorld && window!=null
                && window.equals(preloaded.data().window())
                && Long.parseLong(session.facts.revision())==preloaded.recent().sourceRevision()
                && session.storage.revision()==preloaded.recent().derivedRevision()) {
            var completed=new CompletedHot(preloaded.data(),preloaded.topology());
            transitionMaterials=materialKeys(completed.data());
            prewarmMaterials(transitionMaterials,"transition",System.nanoTime());
            applyHotSnapshot(session,windowEpoch,completed.data(),completed.topology(),
                    preloaded.readNanos(),preloaded.topologyNanos(),"menu memory");
        } else {
            queueHotSnapshot(samePreloadedWorld?preloaded:null);
        }
        if(window!=null&&transitionMaterials.isEmpty()) {
            var current=session;var requested=window;
            submit(()->{
                try{
                    var keys=HotTerrainSnapshot.readMaterials(current.directory,Long.parseLong(current.facts.revision()),current.storage.revision(),requested);
                    complete(()->{if(session==current&&!keys.isEmpty())prewarmMaterials(keys,"world",System.nanoTime());});
                }catch(IOException|RuntimeException error){FarField.LOGGER.warn("Ignoring invalid FarField hot material manifest",error);}
            });
        }
    }

    private record CompletedHot(HotTerrainSnapshot.Data data,HotGpuTopology topology) {}

    private static Set<String> materialKeys(HotTerrainSnapshot.Data data) {
        var keys=new HashSet<String>();
        for(var tile:data.tiles().values())for(String key:tile.mesh().materialKeys())if(!key.isEmpty())keys.add(key);
        return keys;
    }

    private void maybeMenuPrewarm(Minecraft mc) {
        if(ResourceCacheIdentity.reloads()==0)return;
        String signature=ResourceCacheIdentity.current();
        long reloads=ResourceCacheIdentity.reloads();
        if(reloads==menuPrewarmReloads&&signature.equals(menuPrewarmSignature))return;
        menuPrewarmSignature=signature;menuPrewarmReloads=reloads;
        try {
            Path cacheRoot=mc.gameDirectory.toPath().resolve("farfield-cache");
            var keys=HotTerrainSnapshot.readGlobalMaterials(cacheRoot,signature);
            prewarmMaterials(keys,"menu",System.nanoTime());
            var recent=dev.farfield.lod.MeshGroups.ENABLED?null:HotTerrainSnapshot.readRecent(cacheRoot,signature);
            if(recent!=null) {
                worker.execute(()->{
                    HotTerrainSnapshot.Data data=null;HotGpuTopology topology=null;
                    long started=System.nanoTime(),readNanos=0,topologyNanos=0;
                    try {
                        if(!GeometryPageStore.enabled()||!java.nio.file.Files.isRegularFile(dev.farfield.client.cache.WorkingSetCheckpoint.path(recent.bakedDirectory())))
                            data=HotTerrainSnapshot.readDetailed(recent.bakedDirectory(),recent.sourceRevision(),recent.derivedRevision(),recent.window(),null,TerrainWorkExecutor.memoryBudget()).data();
                        readNanos=System.nanoTime()-started;
                        if(data!=null)topology=buildHotTopology(data);
                        topologyNanos=System.nanoTime()-started-readNanos;
                    } catch(IOException|RuntimeException error) {
                        FarField.LOGGER.warn("Cannot preload recent FarField terrain",error);
                    }
                    var ready=data;var prepared=topology;long read=readNanos,build=topologyNanos;
                    complete(()->{
                        if(!shuttingDown&&ready!=null&&signature.equals(ResourceCacheIdentity.current())) {
                            preloadedHot=new PreloadedHot(recent,ready,prepared,read,build);
                            FarField.LOGGER.info("FarField recent terrain preloaded at menu: {} meshes, {} ms read, {} ms topology",
                                    ready.tiles().size(),read/1e6,build/1e6);
                        }
                    });
                });
            }
        } catch(IOException|RuntimeException error) {
            FarField.LOGGER.warn("Ignoring invalid FarField global material manifest",error);
        }
    }

    private void prewarmMaterials(Set<String> keys,String source,long started) {
        pendingHotMaterials.clear();
        pendingHotMaterials.addAll(keys);
        if(!keys.isEmpty())FarField.LOGGER.info("FarField {} materials queued: {} keys in {} ms",
                source,keys.size(),(System.nanoTime()-started)/1e6);
    }

    private void pumpHotMaterials() {
        if(dev.farfield.client.material.MaterialResolver.needsPump())dev.farfield.client.material.MaterialResolver.pumpHot();
        if(pendingHotMaterials.isEmpty()||dev.farfield.client.material.MaterialResolver.pendingCount()>=32)return;
        long deadline=System.nanoTime()+4_000_000L;
        int attempts=Math.min(256,pendingHotMaterials.size());
        for(int index=0;index<attempts;index++) {
            String key=pendingHotMaterials.removeFirst();
            try {
                if(!MaterialResolver.prepare(key)){
                    pendingHotMaterials.addLast(key);
                    if(dev.farfield.client.material.MaterialResolver.pendingCount()>=32)break;
                }
            }
            catch(RuntimeException invalid){FarField.LOGGER.warn("Cannot prewarm FarField material {}",key,invalid);}
            if(System.nanoTime()>=deadline)break;
        }
    }

    boolean canResetCache() { return !CACHE_REPLAY && Minecraft.getInstance().level != null; }

    /** Commit the new generation before invalidating runtime state; old jobs retain their old storage. */
    void resetCache() throws IOException {
        var mc = Minecraft.getInstance();
        if (!mc.isSameThread()) throw new IllegalStateException("Cache reset requires the client thread");
        if (!canResetCache()) throw new IOException(CACHE_REPLAY ? "Cache replay is read-only" : "Enter a world before resetting its cache");
        Path directory = WorldCachePath.reset(mc);
        begin(mc, directory);
        FarField.LOGGER.info("FarField cache reset for {}: {} (capture={})", mc.level.dimension().identifier(), directory, config.captureEnabled());
    }

    Path cacheDirectory() { return currentSession(Minecraft.getInstance()) ? session.directory : null; }
    Path factsDirectory() { return currentSession(Minecraft.getInstance()) ? session.facts.directory() : null; }

    @FunctionalInterface private interface StorageQuery<T>{T read(Session current)throws IOException;}
    private <T> CompletableFuture<T> queryStorage(StorageQuery<T> query){
        var result=new CompletableFuture<T>();var current=session;
        if(current==null||current.cancelled){result.completeExceptionally(new IOException("No active world database"));return result;}
        if(!submit(()->{
            try{
                if(current.cancelled)throw new IOException("World database session changed");
                result.complete(query.read(current));
            }catch(Exception failure){result.completeExceptionally(failure);}
        }))result.completeExceptionally(new IOException("World database queue is full"));
        return result;
    }
    CompletableFuture<Optional<VoxelTile>> debugLoadTile(LodNodeKey key){return queryStorage(current->current.storage.load(key));}
    CompletableFuture<Map<LodNodeKey,VoxelTile>> debugLoadTiles(Collection<LodNodeKey> keys){
        var requested=List.copyOf(keys);
        return queryStorage(current->{
            var tiles=new LinkedHashMap<LodNodeKey,VoxelTile>();
            for(var key:requested)current.storage.load(key).ifPresent(tile->tiles.put(key,tile));
            return Map.copyOf(tiles);
        });
    }
    CompletableFuture<Void> debugSeedTiles(Map<LodNodeKey,VoxelTile> tiles){
        var requested=Map.copyOf(tiles);
        return queryStorage(current->{
            for(var entry:requested.entrySet())current.storage.save(entry.getKey(),entry.getValue());
            current.storage.flush();recordStorageStatsNow(current);
            complete(()->{if(session==current)addDiskKeys(requested.keySet());});
            return null;
        });
    }
    CompletableFuture<String> debugFactsRevision(){return queryStorage(current->current.facts.revision());}
    /** Stationary render diagnostic only: stop terrain work without clearing the current renderer input. */
    void debugFreezeTerrain(){
        if(!(Boolean.getBoolean("farfield.smoke.profileTransparency")
                || Boolean.getBoolean("farfield.smoke.profileSecondPass")
                || Boolean.getBoolean("farfield.smoke.profileFramePayload")
                || Boolean.getBoolean("farfield.smoke.profileNonShader"))
                || !Minecraft.getInstance().isSameThread() || session==null)
            throw new IllegalStateException("Terrain freeze requires a stationary render diagnostic");
        session.diagnosticPaused=true;
    }
    /** Development probe only: leave source facts intact, pause this session until it is reopened. */
    CompletableFuture<Void> debugClearDerived(){
        var result=new CompletableFuture<Void>();var current=session;
        if(!Minecraft.getInstance().isSameThread()||current==null||config.captureEnabled()||!debugTerrainIdle()){
            result.completeExceptionally(new IOException("Clearing derived data requires an idle client session with capture paused"));return result;
        }
        current.diagnosticPaused=true;
        if(!submit(()->{
            try{
                if(current.cancelled)throw new IOException("World database session changed");
                current.storage.clearResource();current.versions.clear();
                complete(()->{
                    if(session==current){
                        for(var k:resident.keySet())nodeStates.clearBit(k,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_RESIDENT);
                        emptyResidents.forEachKey(k->nodeStates.clearBit(k,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT));
                        resident.clear();emptyResidents.clear();gpuOnlyResidentKeys.clear();activeL0WatchedKeys.clear();activeL0WatchColumns.clear();current.directGroupEmptyBits.clear();if(current.directGroupEmptyOverflow!=null)current.directGroupEmptyOverflow.clear();residentPayloads.clear();checkpointIndex.clear();residentBudget.clear();renderRoots.clear();canonicalRoots.clear();lastRenderRootPacked=LodNodeKey.UNPACKED;lastRenderRootBucket=null;dirtyRenderNodes.clear();clearDirtyEmptyNodes();refreshingResidents.clear();residentBytes=0;residentNonEmpty=0;residentIndex=null;
                        diskKeys.clear();diskBounds.clear();diskBoundsValid=true;if(diskPriority!=null)diskPriority.clear();diskPriorityDirty=false;windowCatchUp&=~(CATCH_UP_DISK|CATCH_UP_PRIORITY);staleDiskScanning=false;staleDiskScanCursor=staleDiskScanEnd=staleDiskCleanupStep=0;diskChanged();preloadService.clear();preloadCursor.clear();preloadAppliedRevision=0;
                        selectedKeys=desiredKeys=streamingKeys=Set.of();desiredResidency.clear();gpuRequests.clear();renderer.clear();resetRenderPublication();
                    }
                    result.complete(null);
                });
            }catch(Exception failure){current.diagnosticPaused=false;result.completeExceptionally(failure);}
        })){current.diagnosticPaused=false;result.completeExceptionally(new IOException("World database queue is full"));}
        return result;
    }

    private void refreshWindow(Minecraft mc) {
        var next=StreamingWindow.of(view(mc),session.minY,session.height);
        if(next.equals(window))return;
        long refreshStarted=System.nanoTime();
        if(spreadWindowCatchUp()){
            windowCatchUp&=~(CATCH_UP_PENDING|CATCH_UP_DISK|CATCH_UP_PRIORITY|CATCH_UP_FACTS);
            resetPendingCleanup();staleDiskScanning=false;staleDiskScanCursor=staleDiskScanEnd=staleDiskCleanupStep=0;factsReordering=false;
        }
        windowCatchUp(false);
        try{refreshWindowTo(mc,next);}
        finally{long d=System.nanoTime()-refreshStarted;windowRefreshes++;windowRefreshNanos+=d;windowRefreshMaxNanos=Math.max(windowRefreshMaxNanos,d);}
    }
    // Diagnostic: synchronous cost of recentring the streaming window on the client thread.
    private long windowRefreshes,windowRefreshNanos,windowRefreshMaxNanos;
    private void refreshWindowTo(Minecraft mc,StreamingWindow next) {
        hotLoading=false;
        savedReads.clear();
        nextFastSavedReadNanos=0L;
        StreamingWindow prevWindow=window;
        window=next;windowEpoch++;session.window=next;session.epoch=windowEpoch;budgetDeferred.clear();
        if(session!=null){
            StreamingWindow cw=session.idWarmCoarseWindow;
            if(cw!=null&&(prevWindow==null||!cw.equals(prevWindow)||prevWindow.distanceChunks()!=next.distanceChunks()||prevWindow.maxLevel()!=next.maxLevel())){
                session.idWarmCoarseWindow=null;
            }
            StreamingWindow lw=session.idWarmL0Window;
            if(lw!=null&&(prevWindow==null||!lw.equals(prevWindow)||prevWindow.distanceChunks()!=next.distanceChunks()||prevWindow.maxLevel()!=next.maxLevel())){
                session.idWarmL0Window=null;
            }
        }
        long pass=System.nanoTime();
        // Cost hints are a bounded LRU keyed by node; out-of-window entries are only memory, so a crossing
        // does not walk them (a 30+ ms linked-map removeIf) unless farfield.windowRetainHints=true.
        if(RETAIN_HINTS_ON_CROSSING)residentCostHints.retain(next);pass=windowPass(0,pass);
        if(diskPriority==null){diskPriority=new dev.farfield.lod.selection.PackedNodePriorityHeap(next,KNOWN_NODES);diskPriorityDirty=false;}
        captures.setView(next.x(),next.y(),next.z());
        indexReady=false;indexScanComplete=false;nextIndexTick=ticks;indexFailures=0;indexFailedRegions=0;indexLastError="";
        factsIndexReady=false;nextFactsIndexTick=Long.MAX_VALUE;
        windowCatchUp=CATCH_UP_PENDING|CATCH_UP_DISK|CATCH_UP_PRIORITY|CATCH_UP_FACTS;windowCatchUpAfter=ticks;
        diskPriorityDirty=true;diskPriority.markDirty();
        resetPendingCleanup();staleDiskScanning=false;staleDiskScanCursor=staleDiskScanEnd=staleDiskCleanupStep=0;factsReordering=false;
        loadRetries.retain(next::includes);
        pass=windowPass(5,pass);
        // Keep resident coarse coverage while the new window is indexed; only evict truly out-of-view geometry.
        var view=view(mc);
        // The root index already owns this partition. A window crossing must
        // not allocate up to seven ancestor keys for every cached resident.
        for(var root:List.copyOf(renderRoots.keySet()))if(!inViewRoot(root,view))evictRootBucket(root);
        windowPass(6,pass);
    }
    /**
     * Catalogue passes of a crossing, each over up to {@link StreamingWindow#MAX_KNOWN_NODES} keys (15-35 ms when
     * run whole). Later ticks advance them in order within a small budget, against the current window; a later
     * crossing or any non-tick refresh completes them at once. farfield.windowCatchUp=false keeps the old
     * all-in-the-crossing-tick behaviour; farfield.windowCatchUpMs sets the per-tick budget.
     */
    private static final int CATCH_UP_PENDING=1,CATCH_UP_DISK=2,CATCH_UP_PRIORITY=4,CATCH_UP_FACTS=8;
    private static boolean spreadWindowCatchUp(){return !"false".equals(System.getProperty("farfield.windowCatchUp"));}
    private static final long CATCH_UP_BUDGET_NANOS=(long)(Double.parseDouble(System.getProperty("farfield.windowCatchUpMs","3"))*1e6);
    private static final int STALE_DISK_SCAN_SLICE=512,PENDING_CLEANUP_SLICE=512;
    private int windowCatchUp;
    private long windowCatchUpAfter;
    private final long[] staleDiskSlice=new long[STALE_DISK_SCAN_SLICE];
    private int pendingCleanupStep,pendingCleanupCursor,staleDiskScanCursor,staleDiskScanEnd,staleDiskCleanupStep;
    private Object[] pendingCleanupObjects;
    private long[] pendingCleanupPacked;
    private boolean staleDiskScanning,diskBoundsValid=true,factsReordering;
    private void resetPendingCleanup(){
        pendingCleanupStep=0;pendingCleanupCursor=0;pendingCleanupObjects=null;pendingCleanupPacked=null;
    }
    private boolean sliceRemoveKeys(int size,Runnable smallPass,java.util.function.Supplier<Object[]> snapshot,
            java.util.function.Consumer<LodNodeKey> removeKey,long deadline){
        if(pendingCleanupObjects==null){
            if(size<=1024){smallPass.run();return true;}
            pendingCleanupObjects=snapshot.get();pendingCleanupCursor=0;
        }
        while(pendingCleanupCursor<pendingCleanupObjects.length){
            int end=Math.min(pendingCleanupObjects.length,pendingCleanupCursor+PENDING_CLEANUP_SLICE);
            while(pendingCleanupCursor<end){
                if(pendingCleanupObjects[pendingCleanupCursor++] instanceof LodNodeKey key&&!window.includes(key))
                    removeKey.accept(key);
            }
            if(pendingCleanupCursor<pendingCleanupObjects.length&&System.nanoTime()>=deadline)return false;
        }
        pendingCleanupObjects=null;pendingCleanupCursor=0;return true;
    }
    private boolean sliceRemoveMissingDerived(long deadline){
        if(pendingCleanupPacked==null){
            if(missingDerived.size()<=1024){
                dev.farfield.lod.hierarchy.PackedNodeStateTable.removePackedIf(missingDerived,
                        pk->!window.includes(LodNodeKey.unpackLevel(pk),LodNodeKey.unpackX(pk),LodNodeKey.unpackY(pk),LodNodeKey.unpackZ(pk)),
                        key->!window.includes(key));
                return true;
            }
            dev.farfield.lod.hierarchy.PackedNodeStateTable.removeOverflowIf(missingDerived,key->!window.includes(key));
            pendingCleanupPacked=dev.farfield.lod.hierarchy.PackedNodeStateTable.snapshotPacked(missingDerived);
            pendingCleanupCursor=0;
        }
        while(pendingCleanupCursor<pendingCleanupPacked.length){
            int end=Math.min(pendingCleanupPacked.length,pendingCleanupCursor+PENDING_CLEANUP_SLICE);
            while(pendingCleanupCursor<end){
                long pk=pendingCleanupPacked[pendingCleanupCursor++];
                if(!window.includes(LodNodeKey.unpackLevel(pk),LodNodeKey.unpackX(pk),LodNodeKey.unpackY(pk),LodNodeKey.unpackZ(pk)))
                    dev.farfield.lod.hierarchy.PackedNodeStateTable.removePacked(missingDerived,pk);
            }
            if(pendingCleanupCursor<pendingCleanupPacked.length&&System.nanoTime()>=deadline)return false;
        }
        pendingCleanupPacked=null;pendingCleanupCursor=0;return true;
    }
    private boolean sliceRemoveDirectGroupEmpty(long deadline){
        if(session==null)return true;
        if(pendingCleanupPacked==null){
            if(session.directGroupEmptyOverflow!=null&&!session.directGroupEmptyOverflow.isEmpty())
                session.directGroupEmptyOverflow.keySet().removeIf(k->!window.includes(k));
            if(session.directGroupEmptyBits.size()<=1024){
                for(var it=session.directGroupEmptyBits.keySet().longIterator();it.hasNext();){
                    long pk=it.nextLong();
                    if(!window.includes(LodNodeKey.unpackLevel(pk),LodNodeKey.unpackX(pk),LodNodeKey.unpackY(pk),LodNodeKey.unpackZ(pk)))
                        it.remove();
                }
                return true;
            }
            pendingCleanupPacked=session.directGroupEmptyBits.keySet().toLongArray();
            pendingCleanupCursor=0;
        }
        while(pendingCleanupCursor<pendingCleanupPacked.length){
            int end=Math.min(pendingCleanupPacked.length,pendingCleanupCursor+PENDING_CLEANUP_SLICE);
            while(pendingCleanupCursor<end){
                long pk=pendingCleanupPacked[pendingCleanupCursor++];
                if(!window.includes(LodNodeKey.unpackLevel(pk),LodNodeKey.unpackX(pk),LodNodeKey.unpackY(pk),LodNodeKey.unpackZ(pk)))
                    session.directGroupEmptyBits.remove(pk);
            }
            if(pendingCleanupCursor<pendingCleanupPacked.length&&System.nanoTime()>=deadline)return false;
        }
        pendingCleanupPacked=null;pendingCleanupCursor=0;return true;
    }
    /** Advances pending crossing passes: within {@code budgetNanos} when {@code spread}, otherwise to completion. */
    private void windowCatchUp(boolean spread){
        windowCatchUp(spread,CATCH_UP_BUDGET_NANOS);
    }
    private void windowCatchUp(boolean spread,long budgetNanos){
        if(window==null||diskPriority==null){
            windowCatchUp=0;resetPendingCleanup();staleDiskScanning=false;staleDiskScanCursor=staleDiskScanEnd=staleDiskCleanupStep=0;factsReordering=false;return;
        }
        if(windowCatchUp==0||spread&&ticks<=windowCatchUpAfter)return;
        long started=System.nanoTime(),deadline=spread?started+Math.max(1L,budgetNanos):Long.MAX_VALUE;
        while(windowCatchUp!=0){
            int next=Integer.lowestOneBit(windowCatchUp);
            if(!catchUp(next,deadline))break;
            windowCatchUp&=~next;
            if(System.nanoTime()>=deadline)break;
        }
        long spent=System.nanoTime()-started;windowCatchUpMaxNanos=Math.max(windowCatchUpMaxNanos,spent);windowCatchUpTicks++;
    }
    private long windowCatchUpMaxNanos,windowCatchUpTicks;
    /** One pass toward {@code deadline}; true once it is complete. */
    private boolean catchUp(int pass,long deadline){
        long started=System.nanoTime();
        if(pass==CATCH_UP_PENDING){
            while(pendingCleanupStep<5){
                boolean stepDone=switch(pendingCleanupStep){
                    case 0 -> sliceRemoveKeys(rebakeKeys.size(),()->rebakeKeys.removeIf(key->!window.includes(key)),
                            rebakeKeys::toArray,rebakeKeys::remove,deadline);
                    case 1 -> sliceRemoveMissingDerived(deadline);
                    case 2 -> rebakeAfter.isEmpty()||sliceRemoveKeys(rebakeAfter.size(),
                            ()->rebakeAfter.keySet().removeIf(key->!window.includes(key)),
                            ()->rebakeAfter.keySet().toArray(),rebakeAfter::removeLong,deadline);
                    case 3 -> sliceRemoveKeys(refreshRebuilds.size(),()->refreshRebuilds.removeIf(key->!window.includes(key)),
                            refreshRebuilds::keysArray,refreshRebuilds::remove,deadline);
                    default -> sliceRemoveDirectGroupEmpty(deadline);
                };
                if(!stepDone){windowPass(5,started);return false;}
                pendingCleanupStep++;
                if(pendingCleanupStep<5&&System.nanoTime()>=deadline){windowPass(5,started);return false;}
            }
            pendingCleanupStep=0;windowPass(5,started);return true;
        }
        if(pass==CATCH_UP_DISK){
            if(staleDiskCleanupStep==0){
                if(!staleDiskScanning){
                    if(diskBoundsValid&&diskBounds.allIncluded(window)){windowPass(1,started);return true;}
                    diskBoundsValid=false;diskBounds.clear();
                    staleDiskScanCursor=0;staleDiskScanEnd=diskPriority.slotLimit();staleDiskScanning=true;
                }
                while(staleDiskScanCursor<staleDiskScanEnd){
                    int end=Math.min(staleDiskScanEnd,Math.min(diskPriority.slotLimit(),staleDiskScanCursor+STALE_DISK_SCAN_SLICE));
                    int found=diskPriority.collectOutsideRange(window,diskBounds,staleDiskScanCursor,end,staleDiskSlice);
                    staleDiskScanCursor=end;
                    for(int i=0;i<found;i++)removeDiskKey(diskPriority.keyOfToken(staleDiskSlice[i]));
                    if(staleDiskScanCursor<staleDiskScanEnd&&System.nanoTime()>=deadline){windowPass(1,started);return false;}
                }
                staleDiskScanning=false;diskBoundsValid=true;diskRevision++;staleDiskCleanupStep=1;
                if(System.nanoTime()>=deadline){windowPass(1,started);return false;}
            }
            while(staleDiskCleanupStep>0&&staleDiskCleanupStep<6){
                switch(staleDiskCleanupStep){
                    case 1 -> { if(!failedLoads.isEmpty())failedLoads.retainAll(diskKeys); staleDiskCleanupStep=2; }
                    case 2 -> { if(!debugAwaitingFeedback.isEmpty())debugAwaitingFeedback.retainAll(diskKeys); staleDiskCleanupStep=3; }
                    case 3 -> { if(!gpuRequests.isEmpty())gpuRequests.retainAll(diskKeys); staleDiskCleanupStep=4; }
                    case 4 -> { if(!refreshingResidents.isEmpty())refreshingResidents.retainAll(diskKeys); staleDiskCleanupStep=5; }
                    case 5 -> { renderer.resetStreamingSources();renderer.streamingSourceAvailable(failedLoads,false); staleDiskCleanupStep=6; }
                }
                if(staleDiskCleanupStep<6&&System.nanoTime()>=deadline){windowPass(1,started);return false;}
            }
            staleDiskCleanupStep=0;windowPass(1,started);return true;
        }
        if(pass==CATCH_UP_PRIORITY){
            // Preserve the member index across partition crossings and defer the O(N) heapify
            // until disk-key eviction actually needs current-window priority ordering.
            diskPriorityDirty=true;
            diskPriority.markDirty();
            diskChanged();windowPass(2,started);return true;
        }
        if(!factsReordering){knownFactKeys.beginWindow(window);factsReordering=true;}
        boolean done=knownFactKeys.continueWindow(deadline);windowPass(4,started);
        // The facts index scan fills the hints, so it starts once they follow the new window.
        if(done){factsReordering=false;nextFactsIndexTick=ticks;}
        return done;
    }
    private static final boolean RETAIN_HINTS_ON_CROSSING=Boolean.getBoolean("farfield.windowRetainHints");
    /**
     * Diagnostic maxima per window pass: 0 hints, 1 disk keys and request sets (per catch-up slice), 2 priority,
     * 3 unused, 4 facts index (per slice), 5 pending sets, 6 residents.
     */
    private final long[] windowPassMaxNanos=new long[7];
    private long windowPass(int index,long started){long now=System.nanoTime();windowPassMaxNanos[index]=Math.max(windowPassMaxNanos[index],now-started);return now;}
    private void queueIndex() {
        var current=session;var requested=window;long epoch=windowEpoch;
        if(current==null||requested==null)return;
        indexQueued=submit(()->{
            try{
                if(session!=current||current.epoch!=epoch){if(current.cancelled&&current.scan!=null)current.scan.close();completeBackground(()->{if(session==current)indexQueued=false;});return;}
                if(current.scanEpoch!=epoch){if(current.scan!=null)current.scan.close();current.scan=current.storage.scanWindow(requested);current.scanEpoch=epoch;}
                boolean done=current.scan.advance(4096);
                boolean enumerated=current.scan.enumerationComplete();
                var keys=current.scan.batchKeys();long omitted=current.scan.omittedNodes();
                long failures=current.scan.failedRegions();String lastError=current.scan.lastError();
                int scanned=current.scan.scannedRegions(),total=current.scan.totalRegions();
                var invalidated=current.storage.drainInvalidations();
                invalidateVersions(current,invalidated);
                complete(()->{
                    if(session!=current)return;indexQueued=false;
                    invalidateNodes(invalidated);
                    if(windowEpoch!=epoch)return;
                    // Imports need the stored catalogue, not an empty repair queue.
                    // New live leaves can keep adding upper repairs indefinitely.
                    addDiskKeys(keys);indexReady=enumerated;indexScanComplete=done;
                    metadataOmitted=omitted;indexRegions=scanned;indexTotalRegions=total;
                    if(failures>indexFailedRegions)FarField.LOGGER.warn("Skipped {} unreadable FarField regions in current window: {}",failures,lastError);
                    indexFailedRegions=failures;indexLastError=lastError;
                    indexFailures=0;nextIndexTick=ticks+1;
                });
            }catch(IOException|RuntimeException error){
                FarField.LOGGER.warn("Cannot index FarField window; retrying with backoff",error);
                current.scanEpoch=-1;
                completeBackground(()->{if(session==current){indexQueued=false;if(windowEpoch==epoch)nextIndexTick=ticks+Math.min(1200,20L<<Math.min(6,indexFailures++));}});
            }
        });
    }
    /** farfield.batchedStampChecks (default on, read per check): checkpoint stamp checks prefetch their reads in batches. */
    private static boolean batchedStampChecks(){return !"false".equals(System.getProperty("farfield.batchedStampChecks"));}
    private static void prefetchStamps(Session current,List<dev.farfield.client.cache.WorkingSetCheckpoint.Entry> entries)throws IOException{
        if(!dev.farfield.lod.ids.IdSource.DIRECT_L0){
            current.storage.prefetchStamps(entries.stream().map(dev.farfield.client.cache.WorkingSetCheckpoint.Entry::key).toList());
            return;
        }
        var coarse=new ArrayList<LodNodeKey>();var leafKeys=new ArrayList<LodNodeKey>(entries.size());
        for(var entry:entries){
            var key=entry.key();
            if(key.level()==0)leafKeys.add(key);else coarse.add(key);
        }
        if(!coarse.isEmpty())current.storage.prefetchStamps(coarse);
        if(!leafKeys.isEmpty())prefetchL0Checks(current,leafKeys);
    }
    private static void prefetchL0Checks(Session current,Collection<LodNodeKey> keys)throws IOException{
        prefetchL0Checks(current,keys,true);
    }
    private static void prefetchL0Checks(Session current,Collection<LodNodeKey> keys,boolean includeFactsMeta)throws IOException{
        if(keys.isEmpty())return;
        if(includeFactsMeta)current.facts.prefetchMetadataFor(keys);
        if(!dev.farfield.lod.ids.IdSource.DIRECT_L0||!ID_STORE)return;
        ensureIdStore(current);
        var store=current.idStore;
        if(store==null||current.idStoreFailed)return;
        var needIdStore=new ArrayList<LodNodeKey>(keys.size());
        for(var key:keys){
            if(key.level()!=0)continue;
            if(dev.farfield.lod.MeshGroups.ENABLED&&dev.farfield.lod.MeshGroups.isOwner(key)){
                for(var member:dev.farfield.lod.MeshGroups.members(key)){
                    boolean airKnown=includeFactsMeta?current.facts.hasKnownAirProof(member):current.facts.hasInMemoryKnownAirProof(member);
                    if(!airKnown&&(current.idWorld==null||!current.idWorld.hasSection(member)))needIdStore.add(member);
                }
                continue;
            }
            boolean airKnown=includeFactsMeta?current.facts.hasKnownAirProof(key):current.facts.hasInMemoryKnownAirProof(key);
            if(!airKnown&&(current.idWorld==null||!current.idWorld.hasSection(key)))
                needIdStore.add(key);
        }
        if(!needIdStore.isEmpty())store.prefetchContains(needIdStore);
    }
    private static RenderTile.CacheStamp cacheStamp(Session current,LodNodeKey key)throws IOException {
        if(dev.farfield.lod.ids.IdSource.DIRECT_L0&&key.level()==0){
            if(current.storage.exterior(key))return new RenderTile.CacheStamp(current.facts.nodeStamp(key),derivedVersion(current,key));
            if(current.facts.revisionOf(key)==0)return null;
            boolean ready=current.facts.hasKnownAirProof(key)||(current.idWorld!=null&&current.idWorld.hasSection(key))||idStoreContains(current,key);
            return ready?new RenderTile.CacheStamp(current.facts.nodeStamp(key),derivedVersion(current,key)):null;
        }
        if(idCoarseOnDemandMode()&&key.level()>0){
            if(current.storage.exterior(key))return new RenderTile.CacheStamp(current.facts.nodeStamp(key),derivedVersion(current,key));
            if(current.storage.contains(key))return new RenderTile.CacheStamp(current.facts.nodeStamp(key),derivedVersion(current,key));
            long stamp=current.facts.nodeStamp(key);
            if(stamp>0)return new RenderTile.CacheStamp(stamp,derivedVersion(current,key));
            if(ID_FACTS_LITE&&(Long.parseLong(current.facts.revision())>0||current.idWorld!=null&&current.idWorld.complete(key,current.minY,current.height)))
                return new RenderTile.CacheStamp(0L,derivedVersion(current,key));
            return null;
        }
        if(!current.storage.contains(key))return null;
        return new RenderTile.CacheStamp(current.facts.nodeStamp(key),current.storage.contentVersion(key));
    }
    /** Diagnostics must not pin the decoded checkpoint after CPU admission or eviction. */
    private record HotReadStatus(String reason,int storedTiles,int staleTiles,int outsideTiles) {
        static HotReadStatus of(HotTerrainSnapshot.ReadResult result) {
            return new HotReadStatus(result.reason(),result.storedTiles(),result.staleTiles(),result.outsideTiles());
        }
    }
    private static HotTerrainSnapshot.ReadResult readHotSnapshot(Session current,StreamingWindow requested)throws IOException {
        var result=HotTerrainSnapshot.readDetailed(current.directory,Long.parseLong(current.facts.revision()),
                current.storage.revision(),requested,key->cacheStamp(current,key),TerrainWorkExecutor.memoryBudget());
        current.hotRead=HotReadStatus.of(result);return result;
    }
    private void queueHotSnapshot(PreloadedHot preloaded) {
        var current=session;var requested=window;long epoch=windowEpoch;long queued=System.nanoTime();
        if(current==null||requested==null)return;
        indexQueued=submit(()->{
            HotTerrainSnapshot.Data hot=null;long started=System.nanoTime();
            try {
                tryRestoreIdFactsWarm(current);
                var sessionWindow=current.window;
                var targetWindow=(sessionWindow!=null&&sessionWindow.minY()==requested.minY()
                        &&sessionWindow.height()==requested.height()&&sessionWindow.maxLevel()==requested.maxLevel())
                        ?sessionWindow:requested;
                if(geometryCacheActive(current)){
                    var directory=skipWorkingSet()?null:dev.farfield.client.cache.WorkingSetCheckpoint.read(current.directory,targetWindow);
                    if(directory!=null&&!directory.entries().isEmpty()){
                        var admittedEntries=directory.entries().stream().filter(dev.farfield.client.cache.WorkingSetCheckpoint.Entry::admitted).toList();
                        int[] checked={0};
                        var admitted=dev.farfield.client.cache.WorkingSetCheckpoint.validatedAdmission(directory,entry->{
                            // A stamp check makes about seven metadata point reads; one at a time on a cold database they
                            // cost ~0.3 ms each, so a 20k-node checkpoint held the restore for 30 s. Batch them per 512.
                            if(batchedStampChecks()&&checked[0]%512==0)prefetchStamps(current,admittedEntries.subList(checked[0],Math.min(admittedEntries.size(),checked[0]+512)));
                            checked[0]++;
                            return entry.stamp().equals(cacheStamp(current,entry.key()));
                        });
                        var directoryKeys=directory.entries().stream().map(dev.farfield.client.cache.WorkingSetCheckpoint.Entry::key).toList();
                        HotGpuTopology prebuilt=null;
                        if(!admitted.isEmpty())try{prebuilt=HotGpuTopology.build(Set.of(),Set.copyOf(directoryKeys));}
                        catch(RuntimeException error){FarField.LOGGER.warn("Cannot prebuild FarField GPU hierarchy",error);}
                        var preparedTopology=prebuilt;
                        completePriority(()->{
                            if(session!=current||current.cancelled)return;
                            indexQueued=false;
                            var activeWindow=window;
                            if(activeWindow==null){queueIndex();return;}
                            boolean windowShifted=windowEpoch!=epoch;
                            var effectiveDirectory=windowShifted
                                    ?dev.farfield.client.cache.WorkingSetCheckpoint.filterWindow(directory,activeWindow)
                                    :directory;
                            if(effectiveDirectory==null||effectiveDirectory.entries().isEmpty()){
                                hotSnapshotRoute="miss";queueIndex();return;
                            }
                            var usableDirectoryKeys=windowShifted
                                    ?effectiveDirectory.entries().stream().map(dev.farfield.client.cache.WorkingSetCheckpoint.Entry::key).toList()
                                    :directoryKeys;
                            var usableAdmitted=windowShifted
                                    ?usableDirectoryKeys.stream().filter(admitted::contains).collect(java.util.stream.Collectors.toUnmodifiableSet())
                                    :admitted;
                            hotSnapshotRoute="paged-directory";
                            addDiskKeys(usableDirectoryKeys);
                            prewarmMaterials(directory.materials(),"working set",System.nanoTime());
                            if(!windowShifted&&preparedTopology!=null)renderer.primeHotTopology(preparedTopology);
                            if(!usableAdmitted.isEmpty()){
                                renderer.restoreGeometryWorkingSet(usableAdmitted,Set.of());
                                renderer.setHotRestoreActive(true);
                                hotRestoreDeadlineTick=ticks+300;
                                hotLoading=true;hotBackgroundResumeTick=ticks+20;hotLoadingUntilTick=ticks+300;
                            }
                            restoredCheckpointNodes=usableDirectoryKeys.size();restoredCheckpointWindow=activeWindow;
                            savedReads.reset(usableDirectoryKeys.stream().filter(usableAdmitted::contains).toList());
                            // These are demand hints, not air proofs. Each page rechecks current source/derived versions.
                            preload(Minecraft.getInstance());select(Minecraft.getInstance());
                            if(windowShifted||usableAdmitted.isEmpty())queueIndex();
                            FarField.LOGGER.info("FarField working set directory restored: {} nodes, {} validated admission hints, waitedMs={}, readMs={}, shifted={}; geometry continues in bounded batches",
                                    usableDirectoryKeys.size(),usableAdmitted.size(),(started-queued)/1_000_000,(System.nanoTime()-started)/1_000_000,windowShifted);
                        });
                        return;
                    }
                }
                if(preloaded==null)hot=skipWorkingSet()||dev.farfield.lod.MeshGroups.ENABLED||idWarmManaged(current)?null:readHotSnapshot(current,targetWindow).data();
                else {
                    boolean same=Long.parseLong(current.facts.revision())==preloaded.recent().sourceRevision()
                            &&current.storage.revision()==preloaded.recent().derivedRevision();
                    var checked=HotTerrainSnapshot.verify(preloaded.data(),targetWindow,key->cacheStamp(current,key),same);
                    current.hotRead=HotReadStatus.of(checked);
                    hot=checked.data();if(hot.tiles().isEmpty())hot=null;
                }
            } catch(IOException|RuntimeException error){current.hotRead=new HotReadStatus("invalid-file",0,0,0);
                FarField.LOGGER.warn("Ignoring invalid FarField hot terrain snapshot",error);}
            long readElapsed=System.nanoTime()-started;
            HotGpuTopology prebuilt=null;
            if(hot!=null)try{prebuilt=buildHotTopology(hot);}
            catch(RuntimeException error){FarField.LOGGER.warn("Cannot prebuild FarField GPU hierarchy",error);}
            var restored=hot;var preparedTopology=prebuilt;long topologyElapsed=System.nanoTime()-started-readElapsed;
            completePriority(()->applyHotSnapshot(current,epoch,restored,preparedTopology,
                    readElapsed,topologyElapsed,"world I/O"));
        });
    }

    private static HotGpuTopology buildHotTopology(HotTerrainSnapshot.Data data) {
        var nonEmpty = new HashSet<LodNodeKey>();
        var empty = new dev.farfield.client.render.PersistentEmptyMap.Mutable();
        for (var entry : data.tiles().entrySet()) {
            var tile = entry.getValue();
            if (tile.knownEmpty()) {
                var stamp = tile.cacheStamp();
                long source = stamp == null ? -1L : stamp.source();
                long derived = stamp == null ? -1L : stamp.derived();
                empty.put(tile.key(), dev.farfield.client.cache.EmptyResidentTable.renderFlags(tile.key().level(), source, derived));
            } else {
                nonEmpty.add(entry.getKey());
            }
        }
        return HotGpuTopology.build(nonEmpty, empty.snapshot(), data.known());
    }

    private dev.farfield.client.render.PersistentEmptyMap snapshotEmptyResidents() {
        if (emptyResidents.isEmpty()) return dev.farfield.client.render.PersistentEmptyMap.EMPTY;
        var map = new dev.farfield.client.render.PersistentEmptyMap.Mutable();
        emptyResidents.forEachPacked(pk -> map.putPacked(pk, emptyResidents.renderFlagsPacked(pk)));
        emptyResidents.forEachKey(k -> {
            if (k.packed() == LodNodeKey.UNPACKED) map.put(k, emptyResidents.renderFlags(k));
        });
        return map.snapshot();
    }

    private void applyHotSnapshot(Session current,long epoch,HotTerrainSnapshot.Data restored,
                                  HotGpuTopology preparedTopology,long readNanos,long topologyNanos,String source) {
        if(session!=current)return;
        indexQueued=false;
        var activeWindow=window;
        boolean windowShifted=windowEpoch!=epoch;
        if(restored!=null&&windowShifted){
            restored=activeWindow==null?null:HotTerrainSnapshot.filterWindow(restored,activeWindow);
            preparedTopology=null;
            if(restored!=null&&restored.tiles().isEmpty())restored=null;
        }
        if(restored==null){
            if(current.idWarmFactsRestored){
                hotSnapshotRoute="hot-id-warm";
                FarField.LOGGER.info("FarField ID warm restore active (skipping legacy hot terrain snapshot)");
                queueIndex();return;
            }
            hotSnapshotRoute="miss";
            FarField.LOGGER.info("FarField hot terrain miss: reason={}, path={}",current.hotRead==null?"unknown":current.hotRead.reason(),HotTerrainSnapshot.path(current.directory));
            queueIndex();return;
        }
        var admitted=HotTerrainSnapshot.residentView(restored,Math.max(0,cpuBudget()-gpuOnlyStateBytes()),config.residentNodeLimit(),Integer.MAX_VALUE,current.materialGeneration);
        if(admitted.tiles().size()!=restored.tiles().size())preparedTopology=null;
        restored=admitted;
        if(OWNER_ONLY_L0){
            var normalizedKnown=new ArrayList<LodNodeKey>(restored.known().size());
            for(var k:restored.known())normalizedKnown.add(k.level()==0?dev.farfield.lod.MeshGroups.owner(k):k);
            addDiskKeys(normalizedKnown);
        }else{
            addDiskKeys(restored.known());
        }
        residentIndex=null;
        residentBytes=0;residentNonEmpty=0;residentPayloads.clear();
        var nonEmptyTiles=new HashMap<LodNodeKey,RenderTile>();
        var restoredEmpty=new dev.farfield.client.render.PersistentEmptyMap.Mutable();
        for(var tile:restored.tiles().values()){
            var key=tile.key();
            if(OWNER_ONLY_L0&&key.level()==0&&!dev.farfield.lod.MeshGroups.isOwner(key))continue;
            if(tile.knownEmpty()){
                var stamp=tile.cacheStamp();
                long src=stamp==null?-1L:stamp.source();
                long drv=stamp==null?-1L:stamp.derived();
                emptyResidents.put(key,src,drv);
                nodeStates.setBit(key,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT);
                restoredEmpty.put(key,dev.farfield.client.cache.EmptyResidentTable.renderFlags(key.level(),src,drv));
                markEmptyDirty(key);
                renderRoots.computeIfAbsent(rootOf(key),unused->new RootBucket()).addEmpty(key);
                if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.resident(key,tile.lodCode(),0L);
                continue;
            }
            nonEmptyTiles.put(key,tile);
            residentPut(key,tile);syncActiveL0Watch(key);
            dirtyRenderNodes.add(key);
            renderRoots.computeIfAbsent(rootOf(key),unused->new RootBucket()).nonEmpty.add(key);
            long cost=residentTileBytes(tile);residentPayloads.replace(null,tile,0L,cost);
            checkpointIndex.put(tile);
            updateResidentBytes();
            residentBudget.put(key,cost,tile.mesh().quadCount()==0,tile.lodCode(),dev.farfield.client.render.CpuResidentCost.retainedAfterEviction(tile));
            if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.resident(key,tile.lodCode(),cost);
            if(tile.mesh().quadCount()>0)residentNonEmpty++;
        }
        completedNodeLoads+=restored.tiles().size();
        indexReady=restored.indexComplete();indexScanComplete=indexReady;indexRegions=indexTotalRegions=restored.known().size();
        // Publish the known cut now; a partial checkpoint still queues discovery
        // and cannot claim that the world's target set is complete.
        if(!gpuDrivenActive()){
            desiredKeys=HierarchySelector.selectSet(diskIndex(),view(Minecraft.getInstance()));
            desiredResidency.clear();desiredResidency.desire(desiredKeys,this::present);
        }
        if(source.equals("derived transition")) {
            hotSnapshotMissing=(int)desiredKeys.stream().filter(key->!residentContains(key)).count();
            hotSnapshotRoute="derived-prepared";
        } else if(!source.equals("menu memory")) {
            hotSnapshotMissing=(int)desiredKeys.stream().filter(key->!residentContains(key)).count();
            hotSnapshotRoute=hotSnapshotMissing==0&&restored.indexComplete()?"hot-full":"hot-partial";
        }
        nextFactsIndexTick=ticks+20;
        renderer.prioritizeInitialUpload(nonEmptyTiles,restored.packed(),restoredEmpty.snapshot(),preparedTopology);
        hotLoading=true;hotBackgroundResumeTick=ticks+20;hotLoadingUntilTick=ticks+100;
        FarField.LOGGER.info("FarField hot terrain restored from {}: {} known nodes, {} meshes, {} ms read, {} ms GPU topology, completeIndex={}, shifted={}, validation={}",
                source,restored.known().size(),restored.tiles().size(),readNanos/1e6,topologyNanos/1e6,restored.indexComplete(),windowShifted,
                current.hotRead==null?"matched-menu":current.hotRead.reason()+", stale="+current.hotRead.staleTiles()+", outside="+current.hotRead.outsideTiles());
        select(Minecraft.getInstance());
        if(windowShifted)queueIndex();
        if((source.equals("menu memory")||source.endsWith("transition"))&&!nonEmptyTiles.isEmpty())renderer.preloadHotGeometry(nonEmptyTiles.values(),
                config.effectiveDistanceChunks(Minecraft.getInstance().options.getEffectiveRenderDistance()) * 16);
    }
    private static Set<LodNodeKey> recoveryKeys(Session current)throws IOException {
        if(current.window==null)return Set.of();
        try(var scan=current.storage.scanWindow(current.window)){while(!scan.advance(256)){}return scan.keys();}
    }

    private void reset(Session next) {
        if (renderThreadFrames > 0L) {
            double fsMs = renderThreadNanos[0] / 1_000_000.0;
            double tkMs = renderThreadNanos[1] / 1_000_000.0;
            FarField.LOGGER.info(
                    "FarField session TerrainCache CPU summary: frames={} frameStartMs={} ({} ms/frame), ticks={} tickMs={} ({} ms/tick), captureMs={}, preloadMs={}, selectEvictMs={}, frameStepsMs=[drain={}, publish={}, facts={}, readyBakes={}, rebake={}, preload={}], tickStepsMs=[drain={}, window={}, priorities={}, captureWarm={}, workingSet={}, streaming={}, preloadEvictSelect={}], tickWinMs=[hotMats={}, warmPublish={}, refreshWindow={}, windowCatchUp={}, factsIndex={}]",
                    renderThreadFrames,
                    String.format(java.util.Locale.ROOT, "%.1f", fsMs),
                    String.format(java.util.Locale.ROOT, "%.3f", fsMs / renderThreadFrames),
                    renderThreadTicks,
                    String.format(java.util.Locale.ROOT, "%.1f", tkMs),
                    String.format(java.util.Locale.ROOT, "%.3f", renderThreadTicks > 0 ? tkMs / renderThreadTicks : 0.0),
                    String.format(java.util.Locale.ROOT, "%.1f", renderThreadNanos[2] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", renderThreadNanos[3] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", renderThreadNanos[4] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", frameStepNanos[0] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", frameStepNanos[1] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", frameStepNanos[2] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", frameStepNanos[3] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", frameStepNanos[4] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", frameStepNanos[5] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", tickWorkNanos[0] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", tickWorkNanos[1] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", tickWorkNanos[2] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", tickWorkNanos[3] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", tickWorkNanos[4] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", tickWorkNanos[5] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", tickWorkNanos[6] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", tickWindowNanos[0] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", tickWindowNanos[1] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", tickWindowNanos[2] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", tickWindowNanos[3] / 1_000_000.0),
                    String.format(java.util.Locale.ROOT, "%.1f", tickWindowNanos[4] / 1_000_000.0));
        }
        renderThreadFrames = 0L;
        renderThreadTicks = 0L;
        Arrays.fill(renderThreadNanos, 0L);
        Arrays.fill(frameStepNanos, 0L);
        Arrays.fill(tickWorkNanos, 0L);
        Arrays.fill(tickWindowNanos, 0L);
        lastRenderDistanceBlocks = -1;
        savedReads.clear();
        pendingWarmCoarseKeys=new ArrayDeque<>();
        pendingWarmL0DiskKeys=new ArrayDeque<>();
        pendingWarmSourceKeys=new ArrayDeque<>();
        pendingWarmEmptyCoarse=new ArrayDeque<>();
        pendingWarmEmptyL0Owners=new ArrayDeque<>();
        pendingWarmEmptyL0=new ArrayDeque<>();
        pendingWarmEmptyVersion=0L;
        seedPreviewEpoch.incrementAndGet();previewClearRequested=previewClearing=false;
        monitorEpoch++;
        if (importer != null) { importer.close(); importer = null; }
        reportedImportState = null;
        if(session!=null){
            if(!CACHE_REPLAY&&geometryCacheActive(session))queueWorkingSetCheckpoint(session,true);
            var previous=session;previous.cancelled=true;previous.nativeCapture.retire();
            if(previous.idCoarse!=null)dev.farfield.lod.hierarchy.RegionPyramid.clearIdCoarse(previous.idCoarse);
            // A group owner's mesh depends on seven other leaves its stamp does not cover: no hot snapshot with mesh groups.
            if(!geometryCacheActive(session)&&!idWarmManaged(session)&&!dev.farfield.lod.MeshGroups.ENABLED&&window!=null&&(!resident.isEmpty()||!emptyResidents.isEmpty())) {
                var completed=new HashMap<LodNodeKey,RenderTile>();
                for(var entry:resident.entrySet())if(entry.getValue().cacheStamp()!=null)completed.put(entry.getKey(),entry.getValue());
                emptyResidents.forEachStamped((key,stamp)->completed.put(key,new RenderTile(key,key.originBlockY(),dev.farfield.lod.QuadMesh.empty(),null,0,stamp,true)));
                if(!completed.isEmpty()) {
                    // Keep only mesh-owned versions; the I/O owner validates again after accepted facts finish saving.
                    // The key set is a working set, never a claim that discovery of this world is complete.
                    previous.hotData=HotTerrainSnapshot.bounded(new HotTerrainSnapshot.Data(window,completed.keySet(),completed,
                            renderer.resolvedHotGeometry(completed),false),renderer.recentGeometryUse());
                }
                FarField.LOGGER.info("FarField hot terrain save queued: meshes={}, unstamped={}, missingTargets={}, inFlight={}, capture={}, rebuild={}, load={}, refreshing={}, indexComplete={}",
                        previous.hotData==null?0:previous.hotData.tiles().size(),(resident.size()+emptyResidents.size())-completed.size(),requiredNodesMissing(),
                        previous.inFlight.get(),previous.nativeCapture.stats().active(),pendingRebakes.size(),pendingJobs.size(),refreshingResidents.size(),indexReady);
            } else if(!geometryCacheActive(session)&&!idWarmManaged(session))FarField.LOGGER.info("FarField hot terrain save skipped: reason={}",window==null?"no-window":"no-resident-meshes");
            previous.rebaker.cancelPreparation();
            // Cleanup is queued onto the same I/O owner; if its queue is full the next accepted session job drains it.
            retiringSessions.incrementAndGet();
            retiredSessions.add(previous);
        }
        session = next;recentlyRendered=Set.of();geometryWorkingSet=Set.of();
        memoryPressure.reset();frameStallBackoff.reset();motionPacer.reset();motionUnloadCaptureTick=-1L;motionUnloadCapturesThisTick=0;nextMotionRemoteAdmitTick=0L;lastRemotePumpTick=-1L;serverOverloaded=false;renderer.setTerrainMotionActive(false);TerrainWorkExecutor.resetSodiumYield();sourceDemand.clear();rebuildSourceMissSkips=rebuildSourceProbeHits=rebuildSourceProbeMisses=0;
        rebuildSourceChecks.clear();rebuildSourceCheckAfter.clear();rebuildDemandNodes=Set.of();
        sessionStartTick=ticks;nextCheckpointTick=ticks+600;checkpointQueued=false;
        lastCheckpointIndexRevision=-1L;lastCheckpointMembershipRevision=-1L;lastCheckpointIdInserts=-1L;lastCheckpointTick=Long.MIN_VALUE;lastCheckpointWindow=null;
        idL0Dirty.clear();idL0LastRefreshed.clear();
        window=null;diskPriority=null;diskPriorityDirty=false;nextFastSavedReadNanos=0L;nextFrameDrainNanos=0L;nextWarmPaletteFrameNanos=0L;windowEpoch++;windowCatchUp=0;resetPendingCleanup();staleDiskScanning=false;staleDiskScanCursor=staleDiskScanEnd=staleDiskCleanupStep=0;diskBoundsValid=true;factsReordering=false;metadataOmitted=indexRegions=indexTotalRegions=0;
        hotSnapshotRoute="pending";hotSnapshotMissing=0;restoredCheckpointNodes=0;restoredCheckpointWindow=null;
        hotLoading=false;hotLoadingUntilTick=hotBackgroundResumeTick=hotRestoreDeadlineTick=0;
        pendingHotMaterials.clear();
        importColumnKnown.clear();pendingColumnChecks.clear();budgetDeferred.clear();admissionCamera=null;budgetDeferrals=0;
        residentCostHints.clear();admissionHintChecks=admissionHintDeferrals=0;
        loaded.clear(); captures.clear(); clearPendingJobs(); pendingColumns.clear();
        nativeUnaccepted=0;if(next!=null)captures.dimension(next.minY>>4,next.height>>4);
        clientWorkBudget.reset();bakesStartedThisTick=0;captureFirst=true;nextCaptureRefreshTick=0L;
        rebuildPriorityView=-1;nextRebuildPriorityTick=0;
        rebuildGroupPriorities.clear();rebuildDemandGroups=Set.of();rebuildNativeReadiness=null;surfaceHints=Map.of();liveNativeCoverage=dev.farfield.lod.selection.NativeCoverage.empty();
        while(!readyBakes.isEmpty())retireTask(readyBakes.removeFirst());
        // These derived results already own persisted facts. They must release their
        // session leases even when shutdown prevents the next tick from flushing them.
        while(!readyRebuilds.isEmpty())retireTask(readyRebuilds.removeFirst().task());
        if(activeBake!=null){retireTask(activeBake);activeBake=null;}
        rebakeKeys.clear();rebakeAfter.clear();refreshRebuilds.clear();captureAfter.clear();pendingRebakes.clear();knownFactKeys.clear();factsIndexReady=factsIndexQueued=factsRecheckNeeded=factsPriorityRescan=false;rebuildNativeDistance=-1;rebakedSections=0;nextFactsIndexTick=ticks;
        missingDerived.clear();loadRetries.clear();groupTiles.clear();heldMembers.clear();
        gpuRequests.clear(); debugAwaitingFeedback.clear(); visibleRoots = Set.of();
        diskRevision = 0; visibleDiskRevision = -1;
        gpuRequestsReceived = gpuRequestsAlreadyResident = gpuRequestsOutsideDesired = preloadNoWorkSkips = 0;
        completedCaptures = 0;
        completedNodeLoads = 0;
        unchangedCaptures=earlyUnchangedCaptures=backgroundBakes=compatibilityBakes=knownAirRebuilds=emptyFastPublications=emptyMeshPublications=0;
        nextIncrementalPublication=incrementalPublications=incrementalPublishedNodes=0;
        if(!pendingCpuReleaseChecks.isEmpty()){
            if(pendingCpuReleaseSession!=null)pendingCpuReleaseSession.inFlight.addAndGet(-pendingCpuReleaseChecks.size());
            pendingCpuReleaseChecks.clear();pendingCpuReleaseSession=null;
        }
        cpuReleaseChecks.clear();
        gpuOnlyResidentKeys.clear();activeL0WatchedKeys.clear();activeL0WatchColumns.clear();
        resident.clear();emptyResidents.clear();groupEmptyOwners.clear();residentPayloads.clear();checkpointIndex.clear();residentBudget.clear();renderRoots.clear();canonicalRoots.clear();lastRenderRootPacked=LodNodeKey.UNPACKED;lastRenderRootBucket=null;dirtyRenderNodes.clear();clearDirtyEmptyNodes(); refreshingResidents.clear(); diskKeys.clear();diskBounds.clear();diskBoundsValid=true;windowCatchUp=0;pendingCleanupStep=0;staleDiskScanning=false;staleDiskScanCursor=staleDiskScanEnd=staleDiskCleanupStep=0;factsReordering=false; failedLoads.clear();
        nodeStates.clearAll();
        residentBytes = 0; residentNonEmpty = 0;
        desiredKeys = Set.of(); streamingKeys = Set.of();
        selectedKeys = Set.of();
        submittedNodes = 0;
        indexQueued = false;
        indexReady = false; indexScanComplete = false; nextIndexTick = 0; indexFailures = 0;
        diskIndex = residentIndex = lastSelectedIndex = null;
        desiredResidency.clear();
        if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.clear();
        preloadCursor.clear();lastPreloadView=null;lastPreloadTick=Long.MIN_VALUE;
        preloadAppliedRevision=preloadScanned=0;preloadRequestedViewEpoch=-1;preloadAppliedView=null;preloadAppliedScreen=null;
        preloadBootstrap=Set.of();prefetchKeys=Set.of();prefetchedResident.clear();motionPrefetch.reset();prefetchRequested=prefetchUsed=prefetchCancelled=0;
        lastSelectedView = null;
        lastSelectedDiskRevision = lastSelectedResidentRevision = -1;
        residentContentRevision = 0; lastSelectedContentRevision = -1;
        resetRenderPublication();
        lastResidentCutIndex = null; lastResidentCutView = null; lastResidentCutRevision = -1;
        residentCut = new ResidentCut(Set.of());
        renderer.clear();renderer.setSessionActive(next!=null);resetRenderPublication();
        if(Minecraft.getInstance().isSameThread()){
            Runnable staleCompletion;
            while((staleCompletion=priorityCompletions.poll())!=null)staleCompletion.run();
            while((staleCompletion=completions.poll())!=null)staleCompletion.run();
            while((staleCompletion=backgroundCompletions.poll())!=null)staleCompletion.run();
        }
        if(!retiredSessions.isEmpty())submit(()->{});
    }

    private void loaded(ChunkEvent.Load event) {
        if (!(event.getLevel() instanceof ClientLevel level)) return;
        // Events can precede the first client tick; begin() scans those chunks.
        if (session == null || session.level != level) return;
        long key = event.getChunk().getPos().pack();
        session.remoteAuthority.columnChanged(ChunkPos.getX(key),ChunkPos.getZ(key));
        loaded.add(key);
        if (config.captureEnabled() && !CACHE_REPLAY) {
            enqueueColumn(key,false);
            var pos=ChunkPos.unpack(key);chunkRangeChanged(level,pos.x()-1,pos.z()-1,pos.x()+1,pos.z()+1);
        }
    }

    private void unloaded(ChunkEvent.Unload event) {
        if (session == null || event.getLevel() != session.level) return;
        long key = event.getChunk().getPos().pack();
        loaded.remove(key); var pos = ChunkPos.unpack(key); nativeUnaccepted+=captures.removeColumn(pos.x(), pos.z());
        // Accepted immutable sources outlive vanilla storage. Unload is not a content change.
    }

    private void pruneUnloaded(ClientLevel level) {
        captureAfter.object2LongEntrySet().removeIf(entry -> entry.getLongValue() <= ticks
                || !loaded.contains(ChunkPos.pack(entry.getKey().x(), entry.getKey().z())));
        // A view-distance shrink can replace ClientChunkCache storage without Unload events.
        var iterator = loaded.iterator();
        while (iterator.hasNext()) {
            long packed = iterator.next();
            var pos = ChunkPos.unpack(packed);
            if (level.getChunkSource().getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false) == null) {
                iterator.remove(); nativeUnaccepted+=captures.removeColumn(pos.x(), pos.z());
            }
        }
    }

    private void enqueueColumn(long packed, boolean dirty) {
        var pos = ChunkPos.unpack(packed);
        session.remoteAuthority.columnChanged(pos.x(),pos.z());
        captures.enqueueColumn(pos.x(),pos.z(),ticks,dirty);
    }

    void blockChanged(ClientLevel level, BlockPos pos) {
        enqueueChangedSection(level,new LodNodeKey(0,pos.getX()>>4,pos.getY()>>4,pos.getZ()>>4));
    }
    void sectionChanged(ClientLevel level, int x, int y, int z) {
        enqueueChangedSection(level,new LodNodeKey(0,x,y,z));
    }
    void sectionRangeChanged(ClientLevel level,int minX,int minY,int minZ,int maxX,int maxY,int maxZ){
        if (CACHE_REPLAY || !config.captureEnabled() || session == null || session.level != level) return;
        int low=Math.max(minY,session.minY>>4),high=Math.min(maxY,((session.minY+session.height)>>4)-1);
        if (low > high) return;
        long width=(long)maxX-minX+1,depth=(long)maxZ-minZ+1;
        if(width>0&&width<=64&&depth>0&&depth<=64){
            for(int dz=0;dz<depth;dz++)for(int dx=0;dx<width;dx++){
                int x=minX+dx,z=minZ+dz;
                if(loaded.contains(ChunkPos.pack(x,z))){
                    for(int y=low;y<=high;y++)enqueueChangedSection(level,new LodNodeKey(0,x,y,z));
                }
            }
            return;
        }
        for(long packed:loaded){int x=ChunkPos.getX(packed),z=ChunkPos.getZ(packed);if(x<minX||x>maxX||z<minZ||z>maxZ)continue;
            for(int y=low;y<=high;y++)enqueueChangedSection(level,new LodNodeKey(0,x,y,z));}
    }
    private void enqueueChangedSection(ClientLevel level,LodNodeKey key) {
        if (CACHE_REPLAY || !config.captureEnabled() || session == null || session.level != level) return;
        if (!loaded.contains(ChunkPos.pack(key.x(),key.z())) || key.y() < session.minY >> 4 || key.y() >= (session.minY + session.height) >> 4) return;
        session.remoteAuthority.sectionChanged(key);
        captures.enqueue(key,ticks,true);
    }
    void chunkChanged(ClientLevel level, int x, int z) {
        if (CACHE_REPLAY || !config.captureEnabled() || session == null || session.level != level) return;
        long packed = ChunkPos.pack(x,z); if (loaded.contains(packed)) enqueueColumn(packed, true);
    }
    void chunkRangeChanged(ClientLevel level, int minX, int minZ, int maxX, int maxZ) {
        if (CACHE_REPLAY || !config.captureEnabled() || session == null || session.level != level) return;
        long width=(long)maxX-minX+1,depth=(long)maxZ-minZ+1;
        if(width>0&&width<=64&&depth>0&&depth<=64){
            // Most calls are a newly loaded column's 3x3 neighborhood. Do not scan all loaded columns for each arrival.
            for(int dz=0;dz<depth;dz++)for(int dx=0;dx<width;dx++){
                long key=ChunkPos.pack(minX+dx,minZ+dz);if(loaded.contains(key))enqueueColumn(key,true);
            }
            return;
        }
        for (long packed : loaded) {
            var pos = ChunkPos.unpack(packed);
            if (pos.x() >= minX && pos.x() <= maxX && pos.z() >= minZ && pos.z() <= maxZ) enqueueColumn(packed, true);
        }
    }

    private boolean hasNativePending(LodNodeKey key){
        return session!=null&&session.nativeCapture.pending(key);
    }
    private static final int CAPTURE_REFRESH_PER_TICK=Math.max(1,Integer.getInteger("farfield.captureRefreshPerTick",8));
    // Re-captures per client tick (edits and periodic refreshes). Light updates around every arriving chunk mark its
    // neighbours dirty, and most of those copies turn out unchanged; they must not crowd the frame while moving.
    private static final int CAPTURE_PER_TICK=Math.max(1,Integer.getInteger("farfield.captureSectionsPerTick",16));
    // First observations per client tick: a loaded section with no copy yet has no LOD at all, and is lost for good if
    // its column unloads first. Flying at 24 blocks/s brings ~1300 such sections per second; the 2 ms tick allowance
    // still bounds the copy time.
    private static final int CAPTURE_FIRST_PER_TICK=Math.max(1,Integer.getInteger("farfield.captureFirstPerTick",96));
    /** Periodic re-captures of already-observed live sections wait at least this long to coalesce stationary churn. */
    private static final int EDIT_RECAPTURE_COOLDOWN_TICKS=Math.clamp(Integer.getInteger("farfield.editRecaptureCooldownTicks",20),0,1200);
    private static final int UNCHANGED_RECAPTURE_COOLDOWN_TICKS=Math.clamp(Integer.getInteger("farfield.unchangedRecaptureCooldownTicks",80),0,1200);
    private long captureRefreshTick=-1;private final int[] captureLaneLeft=new int[3];private int captureLeft;
    private void capture(ClientLevel level){
        long cap=frameStallBackoff.active()?500_000L:2_000_000L;
        capture(level,key->true,Math.min(cap,clientWorkBudget.remainingNanos()));
    }
    private void capture(ClientLevel level,long tickDeadline){
        if(motionPacingActive()&&(SodiumBridge.busyBuilderThreads()>=2||session.nativeCapture.stats().pending()>=128))return;
        long cap=motionPacingActive()?150_000L:(frameStallBackoff.active()?500_000L:2_000_000L);
        long slack=Math.max(0L,tickDeadline-System.nanoTime());
        long allowance=Math.min(cap,Math.min(clientWorkBudget.remainingNanos(),slack));
        if(allowance>0L)capture(level,key->true,allowance);
    }
    private long motionUnloadCaptureTick = -1L;
    private int motionUnloadCapturesThisTick;
    /** Called before native storage is replaced/dropped; never drains a whole ring in one frame. */
    void beforeNativeUnload(ClientLevel level,int x,int z){
        if(session==null||session.level!=level||!config.captureEnabled()||CACHE_REPLAY||!clientWorkBudget.canStart())return;
        if(motionPacingActive()){
            if(SodiumBridge.busyBuilderThreads()>=4)return;
            int minSy = session.minY >> 4, maxSy = (session.minY + session.height) >> 4;
            if(knownFactKeys.containsColumn(x,z,minSy,maxSy))return;
            if(motionUnloadCaptureTick!=ticks){motionUnloadCaptureTick=ticks;motionUnloadCapturesThisTick=0;}
            if(motionUnloadCapturesThisTick>=1)return;
            motionUnloadCapturesThisTick++;
            if(session.nativeCapture.stats().pending()>=128)return;
            capture(level,key->key.x()==x&&key.z()==z,Math.min(200_000L,clientWorkBudget.remainingNanos()),captures.column(x,z),true);
            return;
        }
        capture(level,key->key.x()==x&&key.z()==z,Math.min(1_000_000L,clientWorkBudget.remainingNanos()),captures.column(x,z),true);
    }
    void beforeNativeDistance(ClientLevel level,int radius){
        if(session==null||session.level!=level||!config.captureEnabled()||CACHE_REPLAY||!clientWorkBudget.canStart())return;
        var player=Minecraft.getInstance().player;if(player==null)return;
        int cx=player.blockPosition().getX()>>4,cz=player.blockPosition().getZ()>>4;
        capture(level,key->Math.abs((long)key.x()-cx)>radius+3L||Math.abs((long)key.z()-cz)>radius+3L,
                Math.min(2_000_000L,clientWorkBudget.remainingNanos()),null,true);
    }
    private void capture(ClientLevel level,java.util.function.Predicate<LodNodeKey> wanted,long allowance){
        capture(level,wanted,allowance,null,false);
    }
    private void capture(ClientLevel level,java.util.function.Predicate<LodNodeKey> wanted,long allowance,List<LodNodeKey> direct,boolean ignoreCooldown){
        if(!session.nativeRestoreReady||diskUsage.overBudget()||allowance<=0||!clientWorkBudget.canStart())return;
        var player=Minecraft.getInstance().player;if(player==null)return;
        long started=System.nanoTime(),deadline=started+allowance;
        boolean suppressChurn=!ignoreCooldown&&idFactsLiteActive(session)&&dev.farfield.lod.ids.IdSource.DIRECT_L0;
        try(var snapshots=TerrainFactsCapture.newBatch(level,session.nativeNames)){
            // Bound admission time; one indivisible section copy may finish after the deadline and incurs tick debt.
            int maximum=Math.min(2048,config.sectionsPerTick()*64),considered=0;
            boolean full=false;
            // Periodic refreshes of unchanged sections are a safety net. Cheap section copies must not turn the time
            // budget into a flood of redundant refreshes (and the encode/compare/build work behind them).
            if(captureRefreshTick!=ticks){captureRefreshTick=ticks;
                boolean motionActive=motionPacingActive();
                boolean frameStall=frameStallBackoff.active();
                if(motionActive){
                    captureLaneLeft[0]=Math.min(CAPTURE_FIRST_PER_TICK,8);
                    captureLaneLeft[1]=Math.min(CAPTURE_PER_TICK,8);
                    captureLaneLeft[2]=0;
                    captureLeft=16;
                }else{
                    captureLaneLeft[0]=CAPTURE_FIRST_PER_TICK;captureLaneLeft[1]=CAPTURE_PER_TICK;
                    captureLaneLeft[2]=(frameStall||serverOverloaded)?0:Math.min(CAPTURE_REFRESH_PER_TICK,CAPTURE_PER_TICK);
                    captureLeft=CAPTURE_FIRST_PER_TICK+(frameStall?CAPTURE_PER_TICK/2:CAPTURE_PER_TICK);
                }
            }
            maximum=Math.min(maximum,captureLeft);
            if(direct!=null&&direct.size()>maximum)direct=direct.subList(0,Math.max(0,maximum));
            do{
                var candidates=direct!=null?direct:captures.select(player.getX(),player.getY(),player.getZ(),Math.min(64,maximum-considered),ticks,
                        key->wanted.test(key)&&loaded.contains(ChunkPos.pack(key.x(),key.z()))
                                &&(ignoreCooldown||!captures.wasCaptured(key)||ticks>=captureAfter.getLong(key))&&snapshots.loadedChunk(key.x(),key.z())!=null,
                        ()->System.nanoTime()<deadline,captureLaneLeft);
                if(candidates.isEmpty())break;considered+=candidates.size();captureLeft-=candidates.size();
                for(var key:candidates){
                    if(System.nanoTime()>=deadline)break;
                    var chunk=snapshots.loadedChunk(key.x(),key.z());if(chunk==null)continue;
                    long measured=PerformanceMetrics.start();
                    try{
                        boolean wasCaptured=suppressChurn&&captures.wasCaptured(key);
                        long revision=captures.revision(key);
                        var core=snapshots.core(chunk,key.y());
                        var result=session.nativeCapture.offer(core);
                        if(result==dev.farfield.client.facts.NativeCaptureBuffer.Offer.FULL){full=true;break;}
                        dev.farfield.diagnostics.DisplayTrace.offer(key);
                        captures.complete(key,revision,ticks);
                        if(wasCaptured){
                            int cooldown=result==dev.farfield.client.facts.NativeCaptureBuffer.Offer.UNCHANGED
                                    ?UNCHANGED_RECAPTURE_COOLDOWN_TICKS:EDIT_RECAPTURE_COOLDOWN_TICKS;
                            if(cooldown>0)captureAfter.put(key,ticks+cooldown);
                        }
                    }catch(RuntimeException error){captureAfter.put(key,ticks+100);FarField.LOGGER.warn("Cannot copy native terrain {}",key,error);}
                    finally{PerformanceMetrics.end(PerformanceMetrics.Stage.FACTS_CAPTURE,measured);PerformanceMetrics.end(PerformanceMetrics.Stage.CAPTURE,measured);}
                }
            }while(direct==null&&!full&&considered<maximum&&System.nanoTime()<deadline);
        }finally{clientWorkBudget.charge(System.nanoTime()-started);}
        pumpNativeFacts(session);
    }
    /**
     * Accepted native cores are encoded in up to farfield.nativeJobs batches at once (each up to farfield.nativeBatch
     * sections) and committed by the owner; together they bound sections in flight between the capture buffer and storage.
     */
    private static final int NATIVE_JOBS=Math.clamp(Integer.getInteger("farfield.nativeJobs",2),1,16),
            NATIVE_BATCH=Math.clamp(Integer.getInteger("farfield.nativeBatch",128),16,1024);
    /** May run on either owner; buffer metadata and byte leases are synchronized, world access is absent. */
    private void pumpNativeFacts(Session current){
        if(current==null||current.cancelled||!current.nativeRestoreReady)return;
        boolean motion=motionPacingActive();
        if(motion&&SodiumBridge.busyBuilderThreads()>=4)return;
        int maxJobs=motion?1:NATIVE_JOBS;
        for(;;){
            int jobs=current.nativeJobs.get();if(jobs>=maxJobs||TerrainWorkExecutor.remainingCapacity()<1)return;
            if(!current.nativeJobs.compareAndSet(jobs,jobs+1))continue;
            var batch=current.nativeCapture.claim(NATIVE_BATCH);
            if(batch==null){current.nativeJobs.decrementAndGet();return;}
            long reservation=batch.workingBytes();
            var lease=reservation>nativeAssemblyBytes.limit()?null:SnapshotLease.tryAcquire(nativeAssemblyBytes,reservation);
            if(lease==null){batch.close();current.nativeJobs.decrementAndGet();return;}
            current.inFlight.incrementAndGet();
            if(!TerrainWorkExecutor.tryExecuteCapture(()->{
                long started=PerformanceMetrics.start();
                try{
                    var facts=batch.encodeCores(idFactsLiteActive(current));
                    if(dev.farfield.diagnostics.DisplayTrace.ENABLED)for(var ticket:batch.tickets())dev.farfield.diagnostics.DisplayTrace.mark(ticket.key(),dev.farfield.diagnostics.DisplayTrace.Stage.ENCODED);
                    submitEssential(()->commitNativeCores(current,batch,facts,lease));
                }catch(Throwable failure){
                    batch.finish(Set.of(),true);lease.close();current.nativeJobs.decrementAndGet();current.inFlight.decrementAndGet();
                    FarField.LOGGER.warn("Cannot encode accepted native cores",failure);submitEssential(()->{});
                }finally{PerformanceMetrics.end(PerformanceMetrics.Stage.CORE_ENCODE,started);}
            })){
                batch.close();lease.close();current.nativeJobs.decrementAndGet();current.inFlight.decrementAndGet();return;
            }
        }
    }
    /**
     * farfield.idPath (default on): every committed core is also converted to an ID
     * section and inserted into the session's ID pyramid. {@code -Dfarfield.idPath=false} turns the whole direct path
     * off (eager merges of stored children, no ID world memory).
     */
    private static final boolean ID_PATH=defaultOn("farfield.idPath");
    /** farfield.idCoarse (needs idPath, default on): coarse bricks come from the ID pyramid instead of merged children. */
    private static final boolean ID_COARSE=ID_PATH&&defaultOn("farfield.idCoarse");
    private static boolean defaultOn(String property){return !"false".equalsIgnoreCase(System.getProperty(property,"true").trim());}
    /**
     * farfield.idCoarseDirect (needs idCoarse, default on): coarse nodes are built from the ID pyramid as its ancestors
     * change, not by merging stored children. Each changed ancestor waits until it has been quiet for
     * farfield.idCoarseQuietMillis (coalescing the many sections that stream into one node), then batches of up to
     * farfield.idCoarseBatch are built on an encode thread and stored on the owner (HierarchyStorage.commitCoarse).
     * Leaf commits stop touching ancestors.
     */
    static final boolean ID_COARSE_DIRECT=ID_COARSE&&defaultOn("farfield.idCoarseDirect");
    /** farfield.idCoarseOnDemand (default on): with gpuDriven + idDirectL0 + idCoarseDirect, skip eager coarse brick builds and HierarchyStorage coarse writes; advertise complete ancestors from IdWorld and mesh requested coarse nodes on demand. */
    static final boolean ID_COARSE_ON_DEMAND=dev.farfield.PipelineOptions.enabledByDefault("farfield.idCoarseOnDemand");
    private static boolean idCoarseOnDemandMode(){
        return ID_COARSE_ON_DEMAND&&ID_COARSE_DIRECT&&dev.farfield.lod.ids.IdSource.DIRECT_L0&&dev.farfield.client.ExecutionDefaults.GPU_DRIVEN;
    }
    private boolean idCoarseOnDemandActive(Session current){
        return idCoarseOnDemandMode()&&renderer.gpuDrivenMode()&&current!=null&&current.idWorld!=null;
    }
    /** farfield.idFactsLite (default on): skip CoreSourceCodec Zstd payload encoding and ancestor RocksDB nodeStamps on new sections. */
    static final boolean ID_FACTS_LITE=dev.farfield.PipelineOptions.enabledByDefault("farfield.idFactsLite");
    private boolean idFactsLiteActive(Session current){return ID_FACTS_LITE&&idCoarseOnDemandActive(current);}
    private static final boolean FORCE_GEOMETRY_CACHE=Boolean.getBoolean("farfield.forceGeometryCache");
    private boolean idWarmManaged(Session current){return current!=null&&dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage()&&dev.farfield.lod.ids.IdSource.DIRECT_L0&&idCoarseOnDemandActive(current);}
    private boolean geometryCacheActive(Session current){return GeometryPageStore.enabled()&&(FORCE_GEOMETRY_CACHE||!idWarmManaged(current));}
    private boolean canReleaseCpuGeometry(Session current){return GPU_ONLY_RESIDENCY&&(GeometryPageStore.enabled()||idWarmManaged(current));}
    private long sourceStampForCache(Session current,LodNodeKey key)throws IOException{return geometryCacheActive(current)?current.facts.nodeStamp(key):0L;}
    private static final long ID_COARSE_QUIET_NANOS=Long.getLong("farfield.idCoarseQuietMillis",1500L)*1_000_000L;
    /** A node that keeps changing (sections near the player) is rebuilt at most this long after it was first marked. */
    private static final long ID_COARSE_MAX_DELAY_NANOS=Long.getLong("farfield.idCoarseMaxDelayMillis",10_000L)*1_000_000L;
    private static final int ID_COARSE_BATCH=Math.clamp(Integer.getInteger("farfield.idCoarseBatch",32),1,512);
    private static final int ID_COARSE_IN_FLIGHT=Math.clamp(Integer.getInteger("farfield.idCoarseInFlight",4),1,64);
    /** Owner: moves changed ancestors into the quiet queue and starts one build batch when none is running. */
    private void pumpIdCoarse(Session current){
        if(!ID_COARSE_DIRECT||current.idWorld==null||current.cancelled)return;
        if(idCoarseOnDemandActive(current)){pumpIdCoarseOnDemand(current);return;}
        long now=System.nanoTime();
        // Kept in first-change order; a further change only moves its last-change time (see ID_COARSE_MAX_DELAY_NANOS).
        for(var key:current.idWorld.drainChanged()){var times=current.idDirty.get(key);if(times==null)current.idDirty.put(key,new long[]{now,now});else times[1]=now;}
        if(now-current.idCoarseLogged>10_000_000_000L&&(current.idCoarseBatches>0||!current.idDirty.isEmpty())){
            current.idCoarseLogged=now;
            FarField.LOGGER.info("FarField ID coarse: batches={} stored={} incomplete={} dirty={} inFlight={} storedByLevel={} incompleteByLevel={} filled={} fillPending={} fillFailures={} evicted={} fillRepaired={} onDemand={} {} {}",current.idCoarseBatches,
                    current.idCoarseStored,current.idCoarseIncomplete,current.idDirty.size(),current.idCoarseBuilding,java.util.Arrays.toString(current.idStoredByLevel),
                    java.util.Arrays.toString(current.idIncompleteByLevel),current.idFilled,current.idFill.size(),current.idFillFailures,current.idEvicted,current.idFillRepaired,current.idOnDemand,current.idWorld.stats(),TerrainRebaker.idCoarseStats());
        }
        if(current.idCoarseBuilding>=ID_COARSE_IN_FLIGHT||current.idDirty.isEmpty())return;
        var keys=new ArrayList<LodNodeKey>();
        for(var iterator=current.idDirty.entrySet().iterator();iterator.hasNext()&&keys.size()<ID_COARSE_BATCH;){
            var entry=iterator.next();long[] times=entry.getValue();
            if(now-times[0]<ID_COARSE_QUIET_NANOS)break; // later entries were first marked even more recently
            if(now-times[1]<ID_COARSE_QUIET_NANOS&&now-times[0]<ID_COARSE_MAX_DELAY_NANOS)continue;
            keys.add(entry.getKey());iterator.remove();
        }
        if(keys.isEmpty())return;
        current.idCoarseBuilding++;current.inFlight.incrementAndGet();
        Runnable build=()->{
            var tiles=new LinkedHashMap<LodNodeKey,VoxelTile>();var incomplete=new ArrayList<LodNodeKey>();
            try{
                for(var key:keys){
                    if(current.cancelled)break;
                    if(current.storage.exterior(key))continue;
                    var tile=current.idCoarse.apply(key);
                    if(tile==null)incomplete.add(key);else tiles.put(key,tile);
                }
            }catch(Throwable failure){FarField.LOGGER.warn("Cannot build coarse terrain from IDs",failure);}
            submitEssential(()->{
                current.idCoarseBuilding--;current.inFlight.decrementAndGet();
                if(current.cancelled)return;
                current.idCoarseBatches++;current.idCoarseIncomplete+=incomplete.size();
                for(var key:incomplete)current.idIncompleteByLevel[key.level()]++;
                try{for(var key:current.storage.commitCoarse(tiles)){current.idCoarseStored++;current.idStoredByLevel[key.level()]++;}}
                catch(IOException error){FarField.LOGGER.warn("Cannot store coarse terrain built from IDs",error);}
                pumpIdCoarse(current);
            });
        };
        if(!TerrainWorkExecutor.tryExecuteEncoding(build)){
            // Queue full: put the keys back (oldest first) and retry on a later owner turn.
            var retry=new LinkedHashMap<LodNodeKey,long[]>();for(var key:keys)retry.put(key,new long[]{now-ID_COARSE_MAX_DELAY_NANOS,now-ID_COARSE_QUIET_NANOS});retry.putAll(current.idDirty);
            current.idDirty.clear();current.idDirty.putAll(retry);current.idCoarseBuilding--;current.inFlight.decrementAndGet();
        }else pumpIdCoarse(current);
    }
    /**
     * Sections the ID world keeps (farfield.idPathLevelZeroMiB, default 0): inserts come from the core store, which already
     * compared each core, so no retained copy is needed. Hot ancestors kept as plain arrays: farfield.idHotNodes (512).
     */
    /**
     * Owner: fills the ID world from stored sections the facts scan found in the window (a restart, or terrain coming
     * back into range), silently: their coarse nodes are already stored. Bounded per owner turn. Sections and ancestors
     * outside the window are dropped when the window moves, so memory follows the window, not the explored world.
     */
    private static final int ID_FILL_DISPATCH_BATCH=256,ID_FILL_IN_FLIGHT=2048;
    static double idRetainHysteresisBlocks(StreamingWindow window) {
        return Math.max(512.0, window.radiusBlocks(window.maxLevel()) / 8.0);
    }

    static boolean shouldRetainIdWorld(StreamingWindow prev, StreamingWindow next) {
        if (prev == null || prev.distanceChunks() != next.distanceChunks() || prev.maxLevel() != next.maxLevel()) {
            return true;
        }
        double threshold = idRetainHysteresisBlocks(prev);
        return Math.max(Math.abs(next.x() - prev.x()),
                Math.max(Math.abs(next.y() - prev.y()), Math.abs(next.z() - prev.z()))) >= threshold;
    }

    private void pumpIdFill(Session current){
        if(!ID_COARSE_DIRECT||current.idWorld==null||current.cancelled)return;
        var window=current.window;
        if(window!=null&&window!=current.idPrunedWindow){
            current.idPrunedWindow=window;
            current.idFill.removeIf(key->!window.includes(key));
            current.idFillAdvertised.removeIf(key->!window.includes(key));
            current.idDirty.keySet().removeIf(key->!window.includes(key));
        }
        if(window!=null&&shouldRetainIdWorld(current.idRetainedWindow,window)){
            current.idRetainedWindow=window;
            double margin=idRetainHysteresisBlocks(window);
            int removed=current.idWorld.retain(pk->window.includesPackedWithMargin(pk,margin),key->window.includesWithMargin(key,margin));
            current.idEvicted+=removed;
            current.idAdvertised.removeIfPacked(pk->!window.includesPackedWithMargin(pk,margin),key->!window.includesWithMargin(key,margin));
        }
        if(current.idFill.isEmpty()){
            maybeFlushIdFillMissing(current);
            return;
        }
        if(dev.farfield.lod.ids.IdSource.ENABLED)ensureIdStore(current);
        var palette=current.idWorld.palette();
        while(!current.idFill.isEmpty()&&current.idFillInFlight.get()<ID_FILL_IN_FLIGHT){
            var batch=new ArrayList<LodNodeKey>(Math.min(ID_FILL_DISPATCH_BATCH,current.idFill.size()));
            while(!current.idFill.isEmpty()&&batch.size()<ID_FILL_DISPATCH_BATCH){
                var key=current.idFill.pollFirst();
                if(current.idWorld.hasSection(key)||(window!=null&&!window.includes(key)))continue;
                batch.add(key);
            }
            if(batch.isEmpty())break;
            List<Map.Entry<LodNodeKey,dev.farfield.lod.facts.CoreSectionSource>> preloaded=null;
            if(!dev.farfield.lod.ids.IdSource.ENABLED){
                preloaded=new ArrayList<>(batch.size());
                for(var key:batch){
                    if(current.cancelled)break;
                    try{
                        var core=current.facts.loadCore(key);
                        if(core.isPresent())preloaded.add(Map.entry(key,core.get()));
                    }catch(IOException|RuntimeException error){
                        current.idFillFailures++;
                    }
                }
                if(current.cancelled)break;
                if(preloaded.isEmpty())continue;
            }
            int batchSize=batch.size();
            var cores=preloaded;
            current.idFillInFlight.addAndGet(batchSize);
            current.inFlight.incrementAndGet();
            ID_PREP_POOL.execute(()->processIdFillBatch(current,batch,cores,batchSize,palette));
        }
    }

    private void finishIdFillBatch(Session current,List<LodNodeKey> filledKeys,int batchSize,long failCount){
        current.idFillInFlight.addAndGet(-batchSize);
        if(!current.cancelled){
            submitEssential(()->{
                try{completeIdFillBatch(current,filledKeys,failCount);}
                finally{current.inFlight.decrementAndGet();if(current.cancelled)submitEssential(()->{});}
            });
        }else{
            current.inFlight.decrementAndGet();
            submitEssential(()->{});
        }
    }

    private void processIdFillBatch(Session current,List<LodNodeKey> batch,List<Map.Entry<LodNodeKey,dev.farfield.lod.facts.CoreSectionSource>> preloaded,int batchSize,dev.farfield.lod.ids.IdPalette palette){
        var filledKeys=new ArrayList<LodNodeKey>(batchSize);
        var entries=new ArrayList<dev.farfield.lod.ids.IdWorld.BatchEntry>();
        var noiseKeys=new ArrayList<LodNodeKey>();
        var noiseArrays=new ArrayList<int[]>();
        long failures=0L;
        boolean deferredToLane=false;
        try{
            if(!current.cancelled){
                if(dev.farfield.lod.ids.IdSource.ENABLED){
                    var store=current.idStore;
                    if(store!=null){
                        var loaded=store.getBatchBypassReadCache(batch);
                        if(!loaded.isEmpty()){
                            var keys=new ArrayList<LodNodeKey>(loaded.size());
                            var values=new ArrayList<dev.farfield.lod.ids.IdSectionStore.Stored>(loaded.size());
                            for(var k:batch){
                                var s=loaded.get(k);
                                if(s!=null){keys.add(k);values.add(s);}
                            }
                            if(!keys.isEmpty()){
                                boolean[] ancComplete=current.idWorld.ancestorsComplete(keys,current.minY,current.height);
                                for(int i=0;i<keys.size();i++){
                                    var k=keys.get(i);var s=values.get(i);
                                    filledKeys.add(k);
                                    if(ancComplete[i]){
                                        noiseKeys.add(k);
                                        noiseArrays.add(s.noise());
                                    }else{
                                        var node=s.node();
                                        boolean uniform=node.uniformValue();
                                        int[] cells=uniform?null:node.cells();
                                        long contentHash=dev.farfield.lod.ids.IdWorld.computeEntryHash(node,cells);
                                        boolean hasUnknown=node.hasUnknown(),lightSame=node.lightSame();
                                        int stateMask=node.stateMask(palette);
                                        var l1=uniform?null:dev.farfield.lod.ids.IdWorld.reduceLevelOne(node,cells,stateMask,false,hasUnknown,lightSame,palette);
                                        entries.add(new dev.farfield.lod.ids.IdWorld.BatchEntry(k,node,cells,s.noise(),preparedSection(node),false,
                                                !hasUnknown,stateMask,lightSame,node.firstLight(),contentHash,l1));
                                    }
                                }
                            }
                        }
                    }
                }else if(preloaded!=null){
                    for(var entry:preloaded){
                        if(current.cancelled)break;
                        var key=entry.getKey();
                        var source=entry.getValue();
                        if(!current.idSeedKnown){current.idSeed=source.biomeSeed();current.idSeedKnown=true;}
                        var prepared=source.toPreparedNode(palette);var node=prepared.node();
                        int[] cells=prepared.cells();
                        long contentHash=dev.farfield.lod.ids.IdWorld.computeEntryHash(node,cells);
                        var l1=dev.farfield.lod.ids.IdWorld.reduceLevelOne(node,cells,prepared.stateMask(),node.uniformValue(),false,prepared.lightSame(),palette);
                        filledKeys.add(key);
                        entries.add(new dev.farfield.lod.ids.IdWorld.BatchEntry(key,node,cells,source.compactNoiseBiomeIds(palette),preparedSection(node),false,
                                true,prepared.stateMask(),prepared.lightSame(),prepared.firstLight(),contentHash,l1));
                    }
                }
                if(!noiseKeys.isEmpty()&&!current.cancelled){
                    current.idWorld.restoreNoiseBatch(noiseKeys,noiseArrays);
                }
                if(!entries.isEmpty()&&!current.cancelled){
                    if(ID_INSERT_LANE){
                        deferredToLane=true;
                        long failCount=failures;
                        current.idInsertQueue.add(new IdInsertBatch(null,null,entries,true,()->finishIdFillBatch(current,filledKeys,batchSize,failCount)));
                        scheduleIdDrain(current);
                        if(current.cancelled)drainCancelledIdInsertQueue(current);
                    }else{
                        current.idWorld.insertBatch(entries,true);
                    }
                }
            }
        }catch(IOException|RuntimeException error){failures++;}
        finally{if(!deferredToLane)finishIdFillBatch(current,filledKeys,batchSize,failures);}
    }

    private void completeIdFillBatch(Session current,List<LodNodeKey> filledKeys,long failures){
        if(session!=current||current.cancelled)return;
        current.idFilled+=filledKeys.size();
        current.idFillFailures+=failures;
        for(var key:filledKeys){
            try{
                var ancestor=key;
                for(int level=1;level<=dev.farfield.lod.ids.IdWorld.TOP;level++){
                    ancestor=ancestor.parent();if(!current.idFillChecked.add(ancestor))break;
                    if(!current.storage.exterior(ancestor)&&(idCoarseOnDemandActive(current)||!current.storage.contains(ancestor)))current.idFillMissing.add(ancestor);
                }
            }catch(IOException|RuntimeException error){current.idFillFailures++;}
        }
        maybeFlushIdFillMissing(current);
        if(!current.idFill.isEmpty()&&current.idFillInFlight.get()<ID_FILL_IN_FLIGHT)pumpIdFill(current);
    }

    private void maybeFlushIdFillMissing(Session current){
        if(current.idFill.isEmpty()&&current.idFillInFlight.get()==0&&!current.idFillMissing.isEmpty()){
            if(idCoarseOnDemandActive(current)){
                var nonExterior=new ArrayList<LodNodeKey>(current.idFillMissing.size());
                for(var key:current.idFillMissing)if(key.level()>0&&!current.storage.exterior(key))nonExterior.add(key);
                if(!nonExterior.isEmpty()){
                    var ready=current.idWorld.filterComplete(nonExterior,current.minY,current.height);
                    current.idAdvertised.addAll(ready);
                    if(idFactsLiteActive(current))current.idFillAdvertised.addAll(ready);
                    if(!ready.isEmpty())publishIdCoarseKeys(current,ready,false,true);
                }
            }else{
                long now=System.nanoTime();
                for(var ancestor:current.idFillMissing)current.idDirty.putIfAbsent(ancestor,new long[]{now-ID_COARSE_MAX_DELAY_NANOS,now-ID_COARSE_QUIET_NANOS});
                current.idFillRepaired+=current.idFillMissing.size();
            }
            current.idFillMissing.clear();current.idFillChecked.clear();
        }
    }
    /** Owner helper: advertise newly complete ID ancestors immediately and coalesce repeat updates via idDirty before invalidating residents. */
    private void pumpIdCoarseOnDemand(Session current){
        long now=System.nanoTime();boolean lite=idFactsLiteActive(current);
        var stampBumps=lite?new LinkedHashSet<LodNodeKey>():null;
        var changed=current.idWorld.drainChanged();
        var firstReady=new ArrayList<LodNodeKey>();
        var settled=new ArrayList<LodNodeKey>();
        if(!changed.isEmpty()){
            var checkNew=new ArrayList<LodNodeKey>(changed.size());
            for(var key:changed){
                if(key.level()<=0||current.storage.exterior(key))continue;
                if(current.idAdvertised.contains(key)){
                    var times=current.idDirty.get(key);
                    if(times==null)current.idDirty.put(key,new long[]{now,now});
                    else times[1]=now;
                }else{
                    checkNew.add(key);
                }
            }
            if(!checkNew.isEmpty()){
                var ready=current.idWorld.filterComplete(checkNew,current.minY,current.height);
                current.idCoarseOnDemandSkipped+=(checkNew.size()-ready.size());
                if(!ready.isEmpty()){
                    var boundaryRefresh=lite&&!current.idFillAdvertised.isEmpty()?new LinkedHashSet<LodNodeKey>():null;
                    for(var key:ready){
                        if(current.idAdvertised.add(key)){
                            firstReady.add(key);
                            if(boundaryRefresh!=null)collectFilledFaceNeighbors(current.idFillAdvertised,key,boundaryRefresh);
                        }
                    }
                    if(boundaryRefresh!=null&&!boundaryRefresh.isEmpty()){stampBumps.addAll(boundaryRefresh);settled.addAll(boundaryRefresh);}
                }
            }
        }
        if(!current.idDirty.isEmpty()){
            for(var it=current.idDirty.entrySet().iterator();it.hasNext()&&settled.size()<256;){
                var entry=it.next();long[] times=entry.getValue();
                if(now-times[0]<ID_COARSE_QUIET_NANOS)break;
                int lvl=Math.max(1,entry.getKey().level());
                long quiet=lvl==1?ID_COARSE_QUIET_NANOS:Math.max(ID_COARSE_QUIET_NANOS,ID_COARSE_QUIET_NANOS*lvl);
                long maxDelay=Math.max(ID_COARSE_MAX_DELAY_NANOS,quiet);
                if(now-times[1]<quiet&&now-times[0]<maxDelay)continue;
                it.remove();
                settled.add(entry.getKey());
            }
        }
        if(lite&&!settled.isEmpty())stampBumps.addAll(settled);
        if(lite&&geometryCacheActive(current)&&stampBumps!=null&&!stampBumps.isEmpty()){
            try{current.facts.bumpNodeStamps(stampBumps);current.idCoarseStamps+=stampBumps.size();}
            catch(IOException error){FarField.LOGGER.warn("Cannot bump ID coarse stamps",error);}
        }
        if(!firstReady.isEmpty())publishIdCoarseKeys(current,firstReady,false,false);
        if(!settled.isEmpty())publishIdCoarseKeys(current,settled,true,false);
        if(now-current.idCoarseLogged>10_000_000_000L&&(current.idCoarseOnDemandAds>0||current.idCoarseOnDemandSkipped>0
                ||!current.idDirty.isEmpty()||idCoarseOnDemandLoads.get()>0||idCoarseOnDemandEmpty.get()>0||idCoarseOnDemandEnclosed.get()>0)){
            current.idCoarseLogged=now;
            FarField.LOGGER.info("FarField ID coarse (on-demand): advertised={} incompleteSkipped={} refreshDirty={} loads={} empty={} enclosed={} pending={} filled={} fillPending={} fillFailures={} evicted={} fillRepaired={} {} {}",
                    current.idCoarseOnDemandAds,current.idCoarseOnDemandSkipped,current.idDirty.size(),idCoarseOnDemandLoads.get(),idCoarseOnDemandEmpty.get(),idCoarseOnDemandEnclosed.get(),idCoarseOnDemandPending.get(),
                    current.idFilled,current.idFill.size(),current.idFillFailures,current.idEvicted,current.idFillRepaired,current.idWorld.stats(),TerrainRebaker.idCoarseStats());
        }
    }
    private HierarchyStorage.Invalidations filterOnDemandSourceInvalidations(Session current,HierarchyStorage.Invalidations invalidated){
        if(!idCoarseOnDemandActive(current)||invalidated.isEmpty())return invalidated;
        var keys=new HashSet<LodNodeKey>();
        for(var key:invalidated.keys()){
            if(key.level()==0||invalidated.discarded().contains(key)||invalidated.previews().contains(key))keys.add(key);
        }
        return new HierarchyStorage.Invalidations(keys,invalidated.discarded(),invalidated.previews());
    }
    private void publishIdCoarseKeys(Session current,List<LodNodeKey> ready,boolean refreshExisting,boolean fromFill){
        if(fromFill)current.idFillRepaired+=ready.size();
        else current.idCoarseOnDemandAds+=ready.size();
        if(refreshExisting)for(var key:ready)current.versions.remove(key);
        try{
            current.storage.retireCoveredPreviews(ready);
        }catch(IOException error){FarField.LOGGER.warn("Cannot retire covered previews",error);}
        var previewInvalidated=current.storage.drainInvalidations();
        if(!previewInvalidated.isEmpty())invalidateVersions(current,previewInvalidated);
        int previewCount=current.storage.previewNodes();
        var world=current.idWorld;
        Set<LodNodeKey> emptyComplete=null;
        if(world!=null){
            for(var key:ready){
                if(world.isEmptyComplete(key,current.minY,current.height)){
                    if(emptyComplete==null)emptyComplete=new HashSet<>();
                    emptyComplete.add(key);
                }
            }
        }
        final Set<LodNodeKey> emptySet=emptyComplete==null?Set.of():emptyComplete;
        final long drvVer=current.idStoreGeneration;
        complete(()->{
            if(session!=current||current.cancelled)return;
            current.seedPreviewNodes=previewCount;
            if(!previewInvalidated.isEmpty())invalidateNodes(previewInvalidated);
            var refresh=new ArrayList<LodNodeKey>();
            var gpuOnlyRefresh=new ArrayList<LodNodeKey>();
            var missed=new ArrayList<LodNodeKey>();
            for(var key:ready){
                boolean isEmpty=emptySet.contains(key);
                if(refreshExisting&&!isEmpty&&emptyResidentContains(key))removeEmptyResident(key);
                if(refreshExisting&&(residentContains(key)||diskKeys.contains(key)))refresh.add(key);
                else if(refreshExisting&&gpuOnlyResidentKeys.contains(key))gpuOnlyRefresh.add(key);
                else if(missingDerived.contains(key)||failedLoads.contains(key))missed.add(key);
            }
            // Invalidate BEFORE addDiskKeys so invalidateNodes's removeDiskKey(key) never drops re-advertised ID nodes.
            if(!refresh.isEmpty())invalidateNodes(new HierarchyStorage.Invalidations(Set.copyOf(refresh),Set.of()));
            if(gpuDrivenActive()&&!emptySet.isEmpty()){
                var diskReady=new ArrayList<LodNodeKey>(Math.max(0,ready.size()-emptySet.size()));
                for(var key:ready)if(!emptySet.contains(key))diskReady.add(key);
                if(!diskReady.isEmpty())addDiskKeys(diskReady);
            }else{
                addDiskKeys(ready);
            }
            if(!emptySet.isEmpty()){
                for(var key:emptySet){
                    if(wanted(current,key)){
                        if(!emptyResidentContains(key)){
                            putEmptyResidentNow(key,0L,drvVer);
                            emptyMeshPublications++;
                            idCoarseOnDemandEmpty.incrementAndGet();
                        }
                        failedLoads.remove(key);
                    }
                }
            }
            if(!gpuOnlyRefresh.isEmpty()){
                int limit=gpuRequestLimit();
                for(var key:gpuOnlyRefresh){
                    if(emptySet.contains(key))continue;
                    refreshingResidents.add(key);
                    if(gpuRequests.size()<limit)gpuRequests.add(key);
                }
            }
            if(!missed.isEmpty()){
                var missedSet=Set.copyOf(missed);
                missingDerived.removeAll(missedSet);failedLoads.removeAll(missedSet);
                missed.forEach(loadRetries::forget);
                renderer.streamingSourceAvailable(missed,true);
            }
        });
    }
    /** The zoomed biome (palette ID, negative unknown) of a block in an ID world: vanilla's quart choice over its noise biomes. */
    static int zoomedBiomeId(dev.farfield.lod.ids.IdWorld world,long seed,int minY,int height,int x,int y,int z){
        int qx=(x-2)>>2,qy=(y-2)>>2,qz=(z-2)>>2;
        int index=new dev.farfield.lod.facts.BiomeZoomSampler(seed,qx,qy,qz,2).index(x,y,z);
        int sx=qx+index%2,sz=qz+index/2%2,sy=Math.clamp(qy+index/4,minY>>2,(int)(((long)minY+height-1)>>2));
        return world.noiseBiome(new LodNodeKey(0,sx>>2,sy>>2,sz>>2),(sx&3)+(sz&3)*4+(sy&3)*16);
    }
    /**
     * {@link #zoomedBiomeId} of every position x0..x1, z0..z1 at height y into out[(x-x0)+(z-z0)*(x1-x0+1)]: the quarts
     * around the window are read under one lock, and a window whose quarts all hold one biome skips the zoom.
     */
    static boolean zoomedBiomeIds(dev.farfield.lod.ids.IdWorld world,long seed,int minY,int height,int x0,int x1,int y,int z0,int z1,int[] out){
        int qx0=(x0-2)>>2,qz0=(z0-2)>>2,qy=(y-2)>>2,nx=((x1-2)>>2)+2-qx0,nz=((z1-2)>>2)+2-qz0;
        int low=minY>>2,high=(int)(((long)minY+height-1)>>2);
        int[] qys={Math.clamp(qy,low,high),Math.clamp(qy+1,low,high)};
        int[] quarts=new int[nx*nz*2];world.noiseBiomes(qx0,qz0,qys,nx,nz,quarts);
        int width=x1-x0+1,cells=width*(z1-z0+1);
        boolean uniform=quarts[0]>=0;for(int i=1;uniform&&i<quarts.length;i++)uniform=quarts[i]==quarts[0];
        if(uniform){java.util.Arrays.fill(out,0,cells,quarts[0]);return true;}
        // The zoom's chosen corner, from per-thread cached quart offsets (same selection as a BiomeZoomSampler here).
        for(int z=z0;z<=z1;z++)for(int x=x0;x<=x1;x++){
            int corner=dev.farfield.lod.facts.BiomeZoomSampler.corner(seed,x,y,z);
            int dx=((x-2)>>2)+(corner>>2&1)-qx0,dz=((z-2)>>2)+(corner&1)-qz0,dy=((y-2)>>2)+(corner>>1&1)-qy;
            out[(x-x0)+(z-z0)*width]=quarts[dx+dz*nx+dy*nx*nz];
        }
        return true;
    }
    private static final long ID_FILL_BUDGET_NANOS=Long.getLong("farfield.idFillBudgetMicros",4000L)*1000L;
    private static final long ID_PATH_LEVEL_ZERO_BYTES=Long.getLong("farfield.idPathLevelZeroMiB",0L)*1024*1024;
    private static final int DEFAULT_ID_HOT_NODES=Runtime.getRuntime().maxMemory()>=(6L<<30)?4096:1024;
    private static final int ID_HOT_NODES=Math.max(8,Integer.getInteger("farfield.idHotNodes",DEFAULT_ID_HOT_NODES));
    /**
     * ID world inserts run on one lane thread in commit order, so the owner (the intake's serial stage) only queues them
     * (farfield.idInsertLane, default on). Up to ID_LANE_LIMIT sections wait; past that the owner inserts directly, which
     * bounds the retained sources. Coarse nodes follow through drainChanged as before, once the lane has applied them.
     */
    private static final boolean ID_INSERT_LANE=!"false".equalsIgnoreCase(System.getProperty("farfield.idInsertLane"));
    private static final int ID_LANE_LIMIT=Math.max(64,Integer.getInteger("farfield.idLaneLimit",16384));
    private static final int ID_BATCH_COALESCE=Math.clamp(Integer.getInteger("farfield.idBatchCoalesce",2048),16,8192);
    private static final boolean ID_STORE_WINDOW_PROBE=Boolean.getBoolean("farfield.idStoreWindowProbe");
    private static final int ID_PREP_THREADS=Math.clamp(Integer.getInteger("farfield.idPrepThreads",
            Math.max(2,Math.min(4,Runtime.getRuntime().availableProcessors()/2))),1,8);
    private static final java.util.concurrent.ThreadPoolExecutor ID_PREP_POOL=idPrepExecutor();
    private static java.util.concurrent.ThreadPoolExecutor idPrepExecutor(){
        var pool=new java.util.concurrent.ThreadPoolExecutor(ID_PREP_THREADS,ID_PREP_THREADS,15L,TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(),new ThreadFactory(){
            private int next;
            @Override public Thread newThread(Runnable task){var t=new Thread(task,"FarField ID prep-"+(++next));t.setDaemon(true);t.setPriority(Thread.NORM_PRIORITY-1);return t;}
        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    private static final java.util.concurrent.ExecutorService ID_LANE=java.util.concurrent.Executors.newSingleThreadExecutor(r->{
        var thread=new Thread(r,"FarField ID world");thread.setDaemon(true);thread.setPriority(Thread.NORM_PRIORITY-1);return thread;});
    private static void addIdStorePending(Session current,LodNodeKey key){
        current.idStorePending.merge(key,1,Integer::sum);
        long pk=key.packed();
        if(pk!=LodNodeKey.UNPACKED&&key.level()==0){
            long ap=pk;
            for(int lvl=1;lvl<=6;lvl++){
                ap=LodNodeKey.parentPacked(ap);
                if(ap==LodNodeKey.UNPACKED)break;
                current.idStorePendingAncestors.merge(ap,1,Integer::sum);
            }
        }else{
            current.idStorePendingUnpacked.incrementAndGet();
        }
    }
    private static void removeIdStorePending(Session current,LodNodeKey key){
        current.idStorePending.computeIfPresent(key,(k,n)->n>1?n-1:null);
        long pk=key.packed();
        if(pk!=LodNodeKey.UNPACKED&&key.level()==0){
            long ap=pk;
            for(int lvl=1;lvl<=6;lvl++){
                ap=LodNodeKey.parentPacked(ap);
                if(ap==LodNodeKey.UNPACKED)break;
                current.idStorePendingAncestors.computeIfPresent(ap,(ak,n)->n>1?n-1:null);
            }
        }else{
            current.idStorePendingUnpacked.decrementAndGet();
        }
    }
    private record PreparedIdBatch(List<dev.farfield.lod.ids.IdSectionStore.PreparedPut> puts,boolean[] worldUnchanged){}
    private record IdInsertBatch(List<dev.farfield.lod.ids.IdSectionStore.PreparedPut> puts,List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> batch,
                                 List<dev.farfield.lod.ids.IdWorld.BatchEntry> fillEntries,boolean silent,Runnable onDone){
        int count(){return fillEntries!=null?fillEntries.size():(puts!=null?puts.size():batch.size());}
    }
    private void publishUnchangedGpuDiskKeys(Session current,List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> unchangedCores){
        if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN||current.cancelled||current.idStoreFailed||unchangedCores.isEmpty())return;
        boolean skipMemberAirDisk=dev.farfield.lod.ids.IdSource.DIRECT_L0&&dev.farfield.lod.MeshGroups.ENABLED;
        var missingDisk=new ArrayList<LodNodeKey>();
        var airL0=OWNER_ONLY_L0?new ArrayList<LodNodeKey>():null;
        for(var core:unchangedCores){
            var k=core.key();
            boolean air=core.source().hasKnownAirCore();
            if(OWNER_ONLY_L0&&k.level()==0){
                if(!air){
                    var owner=dev.farfield.lod.MeshGroups.owner(k);
                    if(!diskKeys.contains(owner))missingDisk.add(owner);
                }else if(airL0!=null)airL0.add(k);
            }else if(!air||!skipMemberAirDisk||!dev.farfield.lod.MeshGroups.grouped(k)||dev.farfield.lod.MeshGroups.isOwner(k)){
                if(!diskKeys.contains(k))missingDisk.add(k);
            }
        }
        if(missingDisk.isEmpty()&&(airL0==null||airL0.isEmpty()))return;
        complete(()->{
            if(session!=current)return;
            if(!missingDisk.isEmpty())addDiskKeys(missingDisk);
            if(airL0!=null&&!airL0.isEmpty()){
                long drvVer=current.idStoreGeneration;
                for(var ak:airL0){
                    var owner=dev.farfield.lod.MeshGroups.owner(ak);
                    if(!emptyResidentContains(owner))publishDirectGroupEmpty(current,ak,0L,drvVer);
                }
            }
        });
    }
    private void insertIdSections(Session current,List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> cores,Set<LodNodeKey> changed){
        if(current.idWorld!=null)current.idWorld.setReportOnlyChangedAncestors(idFactsLiteActive(current));
        var batch=new ArrayList<dev.farfield.lod.facts.CoreSourceCodec.Encoded>();
        if(ID_STORE){
            // The ID store must hold every section facts holds (ID-only reads use only the store): unchanged cores the store
            // lacks (facts stored before the store existed) are written on the lane, without touching the pyramid.
            var existingStore=current.idStore;
            var unchanged=new ArrayList<dev.farfield.lod.facts.CoreSourceCodec.Encoded>();
            for(var core:cores){
                if(!changed.contains(core.key())&&!current.idWorld.hasSection(core.key())
                        &&(existingStore==null||!existingStore.isKnownPresentCached(core.key()))){
                    unchanged.add(core);
                }
            }
            if(!unchanged.isEmpty())synchronized(current.idPrepLock){current.idStoreTail=current.idStoreTail.thenRunAsync(()->{if(!current.cancelled)storeAbsentSections(current,unchanged);},ID_STORE_LANE);}
        }
        for(var core:cores){
            // The core store compared each core with the stored one; only changed sections update the pyramid.
            if(!changed.contains(core.key()))continue;
            if(!current.idSeedKnown){current.idSeed=core.source().biomeSeed();current.idSeedKnown=true;}
            batch.add(core);
        }
        if(!batch.isEmpty()){
            if(ID_STORE){
                // Owner, before these revisions can be scheduled: their store records are older until the store lane
                // writes them. Conversion & node encoding run in parallel ahead of the ordered DB writer lane.
                for(var core:batch)addIdStorePending(current,core.key());
                var palette=current.idWorld.palette();
                var prepFuture=java.util.concurrent.CompletableFuture.supplyAsync(()->{
                    if(current.cancelled)return (PreparedIdBatch)null;
                    var puts=new ArrayList<dev.farfield.lod.ids.IdSectionStore.PreparedPut>(batch.size());
                    boolean checkWorld=current.idWarmRestored&&current.idWorld!=null;
                    boolean[] worldUnchanged=checkWorld?new boolean[batch.size()]:null;
                    for(int i=0;i<batch.size();i++){
                        var core=batch.get(i);
                        var put=dev.farfield.lod.ids.IdSectionStore.prepare(core.key(),core.source(),palette);
                        puts.add(put);
                        if(checkWorld){
                            worldUnchanged[i]=current.idWorld.isUnchangedL0(put.key(),put.contentHash(),put.node(),put.cells(),put.noise());
                        }
                    }
                    return new PreparedIdBatch(puts,worldUnchanged);
                },ID_PREP_POOL).exceptionally(failure->{FarField.LOGGER.warn("FarField ID prep failed",failure);return null;});
                synchronized(current.idPrepLock){
                    current.idStoreTail=current.idStoreTail.thenAcceptBothAsync(prepFuture,(ignored,prep)->{
                        var changedPuts=prep!=null?new ArrayList<dev.farfield.lod.ids.IdSectionStore.PreparedPut>(prep.puts().size()):null;
                        var changedBatch=new ArrayList<dev.farfield.lod.facts.CoreSourceCodec.Encoded>(batch.size());
                        var unchangedCores=new ArrayList<dev.farfield.lod.facts.CoreSourceCodec.Encoded>();
                        try{
                            if(!current.cancelled&&prep!=null){
                                ensureIdStore(current);
                                var store=current.idStore;
                                boolean[] worldUnchanged=prep.worldUnchanged();
                                if(worldUnchanged!=null&&store!=null){
                                    List<LodNodeKey> toPrefetch=null;
                                    for(int i=0;i<worldUnchanged.length;i++){
                                        if(worldUnchanged[i]&&!store.isKnownPresentCached(prep.puts().get(i).key())){
                                            if(toPrefetch==null)toPrefetch=new ArrayList<>();
                                            toPrefetch.add(prep.puts().get(i).key());
                                        }
                                    }
                                    if(toPrefetch!=null)store.prefetchContains(toPrefetch);
                                }
                                for(int i=0;i<prep.puts().size();i++){
                                    var put=prep.puts().get(i);
                                    var core=batch.get(i);
                                    if(worldUnchanged!=null&&worldUnchanged[i]&&store!=null&&store.contains(put.key())){
                                        unchangedCores.add(core);
                                    }else{
                                        changedPuts.add(put);
                                        changedBatch.add(core);
                                    }
                                }
                                if(!changedPuts.isEmpty())storePreparedSections(current,changedPuts);
                            }else if(!current.cancelled){
                                changedBatch.addAll(batch);
                            }
                        }catch(IOException|RuntimeException failure){
                            FarField.LOGGER.warn("FarField ID store write failed",failure);
                            changedPuts=null;
                            changedBatch.clear();
                            changedBatch.addAll(batch);
                            unchangedCores.clear();
                        }finally{
                            storeWritten(current,batch);
                            if(!unchangedCores.isEmpty()){
                                if(current.idWorld!=null)current.idWorld.recordExternalUnchanged(unchangedCores.size());
                                publishUnchangedGpuDiskKeys(current,unchangedCores);
                            }
                            if(!changedBatch.isEmpty()){
                                publishGpuDrivenIdWrites(current,changedBatch);
                                if(!current.cancelled)queueConvertedIdInsert(current,changedPuts,changedBatch);
                            }
                        }
                    },ID_STORE_LANE);
                }
            }else if(ID_INSERT_LANE&&current.idLanePending.get()+batch.size()<=ID_LANE_LIMIT){
                queueConvertedIdInsert(current,null,batch);
            }else insertIdNow(current,batch);
        }
        if(!ID_STORE&&!ID_INSERT_LANE)pumpIdCoarse(current);
    }
    /**
     * farfield.idStore (default off): every changed section inserted into the ID world is also written to
     * the persistent ID section store (IdSectionStore) on the same lane, and every 16th batch times one 18³ window read
     * from it. Nothing reads the store yet: it measures what the arrival path costs once ID sections replace facts.
     */
    static final boolean ID_STORE=Boolean.getBoolean("farfield.idStore")||dev.farfield.lod.ids.IdSource.ENABLED;
    private static final long DEFAULT_ID_STORE_CACHE_MIB=
            (Boolean.getBoolean("farfield.idBake")||dev.farfield.lod.ids.IdSource.ENABLED)
                    ?(Runtime.getRuntime().maxMemory()>=(4L<<30)?256L:192L)
                    :64L;
    private static final long ID_STORE_CACHE_BYTES=Math.max(8,Long.getLong("farfield.idStoreCacheMiB",DEFAULT_ID_STORE_CACHE_MIB))<<20;
    private static final ThreadLocal<int[]> ID_STORE_WINDOW=ThreadLocal.withInitial(()->new int[18*18*18]);
    /** The lane is done with these sections (stored, or failed): their store records no longer lag facts. */
    private static void storeWritten(Session current,List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> batch){
        if(ID_STORE)for(var core:batch)removeIdStorePending(current,core.key());
    }
    private static final boolean OWNER_ONLY_L0=dev.farfield.client.render.LodRenderer.ownerOnlyL0();
    private void publishGpuDrivenIdWrites(Session current,List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> batch){
        if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN||current.cancelled||current.idStoreFailed||batch.isEmpty())return;
        boolean skipMemberAirDisk=dev.farfield.lod.ids.IdSource.DIRECT_L0&&dev.farfield.lod.MeshGroups.ENABLED;
        var diskAdd=new ArrayList<LodNodeKey>(batch.size());
        var watchKeys=new ArrayList<LodNodeKey>(batch.size());
        var solid=new ArrayList<LodNodeKey>(batch.size());
        var airL0=OWNER_ONLY_L0?new ArrayList<LodNodeKey>(batch.size()):null;
        for(var core:batch){
            var k=core.key();
            boolean air=core.source().hasKnownAirCore();
            if(OWNER_ONLY_L0&&k.level()==0){
                if(!air)diskAdd.add(dev.farfield.lod.MeshGroups.owner(k));
                else if(airL0!=null)airL0.add(k);
            }else if(!air||!skipMemberAirDisk||!dev.farfield.lod.MeshGroups.grouped(k)||dev.farfield.lod.MeshGroups.isOwner(k)){
                diskAdd.add(k);
            }
            if(!air){solid.add(k);watchKeys.add(k);}
            else if(OWNER_ONLY_L0||!core.source().hasDefaultAirLight(current.nativeSky))watchKeys.add(k);
        }
        complete(()->{if(session==current){
            if(!diskAdd.isEmpty())addDiskKeys(diskAdd);
            if(airL0!=null&&!airL0.isEmpty()){
                long drvVer=current.idStoreGeneration;
                for(var ak:airL0)publishDirectGroupEmpty(current,ak,0L,drvVer);
            }
            if(!watchKeys.isEmpty()||!solid.isEmpty())refreshGpuDrivenNeighbors(watchKeys,solid);
        }});
    }
    /** Columns within 1 chunk of any level-0 resident or GPU-only non-empty mesh (Render thread). */
    private final Set<LodNodeKey> activeL0WatchedKeys=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<>();
    private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap activeL0WatchColumns=new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
    private void syncActiveL0Watch(LodNodeKey key){
        if(key.level()!=0)return;
        var tile=resident.get(key);
        boolean shouldWatch=(tile!=null&&tile.mesh().quadCount()>0)||gpuOnlyResidentKeys.contains(key);
        if(shouldWatch==activeL0WatchedKeys.contains(key))return;
        if(shouldWatch)activeL0WatchedKeys.add(key);else activeL0WatchedKeys.remove(key);
        int delta=shouldWatch?1:-1;
        int min=-1,max=dev.farfield.lod.MeshGroups.isOwner(key)?2:1;
        for(int dz=min;dz<=max;dz++)for(int dx=min;dx<=max;dx++){
            long col=ChunkPos.pack(key.x()+dx,key.z()+dz);
            int next=activeL0WatchColumns.get(col)+delta;
            if(next<=0)activeL0WatchColumns.remove(col);else activeL0WatchColumns.put(col,next);
        }
    }
    private static final long ID_L0_REFRESH_COOLDOWN_NANOS=Long.getLong("farfield.idL0RefreshCooldownMillis",1500L)*1_000_000L;
    private final Map<LodNodeKey,Long> idL0Dirty=new LinkedHashMap<>();
    private final Map<LodNodeKey,Long> idL0LastRefreshed=new HashMap<>();

    private Set<LodNodeKey> collectWatchedNeighbor(LodNodeKey nb,Set<LodNodeKey> touched){
        var tile=resident.get(nb);
        boolean residentNonEmpty=tile!=null&&tile.mesh().quadCount()>0;
        if(residentNonEmpty||gpuOnlyResidentKeys.contains(nb)){
            if(touched==null)touched=new HashSet<>();
            touched.add(nb);
        }
        return touched;
    }

    private Set<LodNodeKey> collectWatchedPackedOwner(int nx,int ny,int nz,Set<LodNodeKey> touched){
        long np=LodNodeKey.pack(0,nx,ny,nz);
        if(np==LodNodeKey.UNPACKED)return collectWatchedNeighbor(new LodNodeKey(0,nx,ny,nz),touched);
        if(!nodeStates.hasPacked(np,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_RESIDENT|dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_GPU_ONLY))return touched;
        var nb=new LodNodeKey(0,nx,ny,nz);
        var tile=resident.get(nb);
        if((tile!=null&&tile.mesh().quadCount()>0)||nodeStates.hasPacked(np,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_GPU_ONLY)){
            if(touched==null)touched=new HashSet<>();
            touched.add(nb);
        }
        return touched;
    }

    private void refreshGpuDrivenNeighbors(List<LodNodeKey> stored,List<LodNodeKey> solid){
        if(!gpuDrivenActive())return;
        boolean groupedDirect=dev.farfield.lod.MeshGroups.ENABLED&&dev.farfield.lod.ids.IdSource.DIRECT_L0;
        boolean ownerOnlyL0=OWNER_ONLY_L0&&session!=null;
        for(var key:solid){
            if(groupedDirect){
                if(ownerOnlyL0&&key.level()==0){
                    int ox=key.x()&~1,oy=key.y()&~1,oz=key.z()&~1;
                    long op=LodNodeKey.pack(0,ox,oy,oz);
                    if(op!=LodNodeKey.UNPACKED){
                        int curBits=session.directGroupEmptyBits.get(op)&0xff;
                        if(curBits!=0){
                            int nextBits=curBits&~(1<<dev.farfield.lod.MeshGroups.octant(key));
                            if(nextBits==0)session.directGroupEmptyBits.remove(op);
                            else session.directGroupEmptyBits.put(op,(byte)nextBits);
                        }
                        int ownerFlags=nodeStates.flagsPacked(op);
                        if((ownerFlags&(dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT|dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_RESIDENT))==0){
                            continue;
                        }
                        var owner=(ox==key.x()&&oy==key.y()&&oz==key.z())?key:new LodNodeKey(0,ox,oy,oz);
                        if((ownerFlags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT)!=0){
                            removeEmptyResident(owner);
                        }else{
                            var self=resident.get(owner);
                            if(self!=null&&self.mesh().quadCount()==0)removeResident(owner);
                        }
                        continue;
                    }
                }
                var owner=dev.farfield.lod.MeshGroups.owner(key);
                if(ownerOnlyL0){
                    long op=owner.packed();
                    if(op!=LodNodeKey.UNPACKED){
                        int curBits=session.directGroupEmptyBits.get(op)&0xff;
                        if(curBits!=0){
                            int nextBits=curBits&~(1<<dev.farfield.lod.MeshGroups.octant(key));
                            if(nextBits==0)session.directGroupEmptyBits.remove(op);
                            else session.directGroupEmptyBits.put(op,(byte)nextBits);
                        }
                    }else if(session.directGroupEmptyOverflow!=null){
                        Byte prev=session.directGroupEmptyOverflow.get(owner);
                        if(prev!=null){
                            int nextBits=(prev&0xff)&~(1<<dev.farfield.lod.MeshGroups.octant(key));
                            if(nextBits==0)session.directGroupEmptyOverflow.remove(owner);
                            else session.directGroupEmptyOverflow.put(owner,(byte)nextBits);
                        }
                    }
                }
                if(emptyResidentContains(owner)){
                    removeEmptyResident(owner);
                    if(!OWNER_ONLY_L0&&!owner.equals(key)&&emptyResidentContains(key))removeEmptyResident(key);
                }else{
                    var self=resident.get(owner);
                    if(self!=null&&self.mesh().quadCount()==0)removeResident(owner);
                    if(!OWNER_ONLY_L0&&!owner.equals(key)&&emptyResidentContains(key)&&!residentContains(owner)&&!gpuOnlyResidentKeys.contains(owner))
                        removeEmptyResident(key);
                }
            }else{
                if(emptyResidentContains(key))removeEmptyResident(key);
                else{var self=resident.get(key);if(self!=null&&self.mesh().quadCount()==0)removeResident(key);}
            }
        }
        if(activeL0WatchColumns.isEmpty())return;
        Set<LodNodeKey> touched=null;
        boolean sixFaceOnly=dev.farfield.lod.ids.IdSource.DIRECT_L0;
        for(var key:stored){
            if(!activeL0WatchColumns.containsKey(ChunkPos.pack(key.x(),key.z())))continue;
            if(groupedDirect){
                if(key.level()==0){
                    int kx=key.x(),ky=key.y(),kz=key.z();
                    int ox=kx&~1,oy=ky&~1,oz=kz&~1;
                    long selfOp=LodNodeKey.pack(0,ox,oy,oz);
                    if(selfOp!=LodNodeKey.UNPACKED){
                        if(nodeStates.hasPacked(selfOp,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_RESIDENT|dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_GPU_ONLY)){
                            var owner=(ox==kx&&oy==ky&&oz==kz)?key:new LodNodeKey(0,ox,oy,oz);
                            touched=collectWatchedNeighbor(owner,touched);
                        }
                        touched=collectWatchedPackedOwner(ox+((kx&1)==0?-2:2),oy,oz,touched);
                        touched=collectWatchedPackedOwner(ox,oy+((ky&1)==0?-2:2),oz,touched);
                        touched=collectWatchedPackedOwner(ox,oy,oz+((kz&1)==0?-2:2),touched);
                        continue;
                    }
                }
                touched=collectWatchedNeighbor(dev.farfield.lod.MeshGroups.owner(key),touched);
                for(int d=0;d<6;d++){
                    int axis=d>>>1,step=(d&1)==0?-1:1;
                    var nbOwner=dev.farfield.lod.MeshGroups.owner(new LodNodeKey(0,key.x()+(axis==0?step:0),key.y()+(axis==1?step:0),key.z()+(axis==2?step:0)));
                    touched=collectWatchedNeighbor(nbOwner,touched);
                }
            }else if(sixFaceOnly){
                for(int d=-1;d<6;d++){
                    int axis=d<0?0:d>>>1,step=d<0?0:((d&1)==0?-1:1);
                    var nb=d<0?key:new LodNodeKey(0,key.x()+(axis==0?step:0),key.y()+(axis==1?step:0),key.z()+(axis==2?step:0));
                    touched=collectWatchedNeighbor(nb,touched);
                }
            }else{
                for(int dy=-1;dy<=1;dy++)for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++){
                    touched=collectWatchedNeighbor(dx==0&&dy==0&&dz==0?key:new LodNodeKey(0,key.x()+dx,key.y()+dy,key.z()+dz),touched);
                }
            }
        }
        if(touched==null)return;
        long now=System.nanoTime();
        int limit=gpuRequestLimit();
        var screen=renderer.residencyView();
        for(var key:touched){
            if(screen!=null&&!screen.visible(key)){
                idL0Dirty.putIfAbsent(key,now);
                continue;
            }
            Long last=idL0LastRefreshed.get(key);
            if(ID_L0_REFRESH_COOLDOWN_NANOS>0&&last!=null&&now-last<ID_L0_REFRESH_COOLDOWN_NANOS){
                idL0Dirty.putIfAbsent(key,now);
                continue;
            }
            idL0Dirty.remove(key);
            idL0LastRefreshed.put(key,now);
            if(gpuRequests.contains(key)||(gpuRequests.size()<limit&&gpuRequests.add(key))){
                refreshingResidents.add(key);
            }
        }
    }

    private void pumpGpuDrivenL0Refreshes(){
        if(!gpuDrivenActive())return;
        long now=System.nanoTime();
        if(!idL0Dirty.isEmpty()){
            int limit=gpuRequestLimit();
            for(var it=idL0Dirty.entrySet().iterator();it.hasNext();){
                var entry=it.next();
                if(now-entry.getValue()<ID_L0_REFRESH_COOLDOWN_NANOS)break;
                var key=entry.getKey();
                it.remove();
                var tile=resident.get(key);
                boolean residentNonEmpty=tile!=null&&tile.mesh().quadCount()>0;
                if(!residentNonEmpty&&!gpuOnlyResidentKeys.contains(key))continue;
                idL0LastRefreshed.put(key,now);
                if(gpuRequests.contains(key)||(gpuRequests.size()<limit&&gpuRequests.add(key))){
                    refreshingResidents.add(key);
                }
            }
        }
        if(ticks%200==0&&!idL0LastRefreshed.isEmpty()){
            long expiry=Math.max(ID_L0_REFRESH_COOLDOWN_NANOS*2,5_000_000_000L);
            idL0LastRefreshed.values().removeIf(ts->now-ts>=expiry);
        }
    }
    /** farfield.idStore: one thread writing the ID section store, ahead of (and independent of) the ID world insert. */
    private static final java.util.concurrent.ExecutorService ID_STORE_LANE=java.util.concurrent.Executors.newSingleThreadExecutor(r->{
        var thread=new Thread(r,"FarField ID store");thread.setDaemon(true);thread.setPriority(Thread.NORM_PRIORITY-1);return thread;});
    private void storePreparedSections(Session current,List<dev.farfield.lod.ids.IdSectionStore.PreparedPut> puts){
        ensureIdStore(current);
        try{
            if(current.idStore==null)return;
            long started=System.nanoTime();
            current.idStore.putPrepared(puts);
            if(++current.idStoreBatches%16==0&&ID_STORE_WINDOW_PROBE)current.idStore.window(puts.get(0).key(),ID_STORE_WINDOW.get());
            current.idStoreNanos+=System.nanoTime()-started;
        }catch(IOException|RuntimeException failure){
            if(!current.idStoreFailed)FarField.LOGGER.warn("FarField ID section store failed",failure);current.idStoreFailed=true;
        }
    }
    private void queueConvertedIdInsert(Session current,List<dev.farfield.lod.ids.IdSectionStore.PreparedPut> puts,List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> batch){
        if(!ID_INSERT_LANE){
            insertDrainedBatchesNow(current,List.of(new IdInsertBatch(puts,batch,null,false,null)));
            return;
        }
        int count=puts!=null?puts.size():batch.size();
        current.idLanePending.addAndGet(count);
        current.idInsertQueue.add(new IdInsertBatch(puts,batch,null,false,null));
        scheduleIdDrain(current);
    }
    private void scheduleIdDrain(Session current){
        if(!current.cancelled&&current.idInsertActive.compareAndSet(false,true)){
            ID_LANE.execute(()->drainIdInsertQueue(current));
        }
    }
    private static void awaitWarmWorldIfPending(Session current){
        if(current==null||current.cancelled||!current.idWarmFactsRestored||current.idWarmWorldFailed)return;
        java.util.concurrent.CompletableFuture<Void> f;
        synchronized(current.idWarmLock){
            if(current.idWarmRestored)return;
            f=current.idWarmLoadFuture;
        }
        if(f==null)return;
        while(!current.cancelled&&!current.idWarmWorldFailed&&!f.isDone()){
            try{f.get(50L,java.util.concurrent.TimeUnit.MILLISECONDS);}
            catch(java.util.concurrent.TimeoutException ignored){}
            catch(InterruptedException ie){Thread.currentThread().interrupt();break;}
            catch(java.util.concurrent.ExecutionException ignored){break;}
        }
    }
    private void drainIdInsertQueue(Session current){
        awaitWarmWorldIfPending(current);
        try{
            while(!current.cancelled){
                var first=current.idInsertQueue.poll();
                if(first==null)break;
                if(first.fillEntries()!=null){
                    try{current.idWorld.insertBatch(first.fillEntries(),first.silent());}
                    catch(RuntimeException failure){FarField.LOGGER.warn("FarField ID fill insert failed",failure);}
                    finally{if(first.onDone()!=null)first.onDone().run();}
                    continue;
                }
                var drained=new ArrayList<IdInsertBatch>(8);
                drained.add(first);
                int count=first.count();
                while(count<ID_BATCH_COALESCE){
                    var peek=current.idInsertQueue.peek();
                    if(peek==null||peek.fillEntries()!=null)break;
                    var next=current.idInsertQueue.poll();
                    if(next==null)break;
                    drained.add(next);
                    count+=next.count();
                }
                try{insertDrainedBatchesNow(current,drained);}
                catch(RuntimeException failure){FarField.LOGGER.warn("FarField ID insert failed",failure);}
                finally{current.idLanePending.addAndGet(-count);}
            }
        }finally{
            if(current.cancelled)drainCancelledIdInsertQueue(current);
            current.idInsertActive.set(false);
            if(!current.cancelled&&!current.idInsertQueue.isEmpty())scheduleIdDrain(current);
        }
    }
    private static void drainCancelledIdInsertQueue(Session current){
        IdInsertBatch leftover;
        while((leftover=current.idInsertQueue.poll())!=null){
            if(leftover.fillEntries()!=null){if(leftover.onDone()!=null)leftover.onDone().run();}
            else current.idLanePending.addAndGet(-leftover.count());
        }
    }
    private void storeAbsentSections(Session current,List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> cores){
        ensureIdStore(current);var store=current.idStore;if(store==null)return;
        try{
            var probeKeys=new ArrayList<LodNodeKey>(cores.size());
            for(var core:cores)probeKeys.add(core.key());
            store.prefetchContains(probeKeys);
            var puts=new ArrayList<dev.farfield.lod.ids.IdSectionStore.PreparedPut>();var solid=new ArrayList<LodNodeKey>();var diskAdd=new ArrayList<LodNodeKey>();var airL0=OWNER_ONLY_L0&&dev.farfield.client.ExecutionDefaults.GPU_DRIVEN?new ArrayList<LodNodeKey>():null;var palette=current.idWorld.palette();
            for(var core:cores)if(!store.contains(core.key())){
                var key=core.key();
                var source=core.source();puts.add(dev.farfield.lod.ids.IdSectionStore.prepare(key,source,palette));
                boolean air=source.hasKnownAirCore();
                if(!air)solid.add(key);
                if(OWNER_ONLY_L0&&key.level()==0){
                    if(!air)diskAdd.add(dev.farfield.lod.MeshGroups.owner(key));
                    else if(airL0!=null)airL0.add(key);
                }else{
                    diskAdd.add(key);
                }
            }
            if(!puts.isEmpty()){
                store.putPrepared(puts);current.idStoreBackfilled+=puts.size();
                if(dev.farfield.client.ExecutionDefaults.GPU_DRIVEN){
                    var watchKeys=new ArrayList<LodNodeKey>(puts.size());for(var put:puts)watchKeys.add(put.key());
                    complete(()->{if(session==current){
                        if(!diskAdd.isEmpty())addDiskKeys(diskAdd);
                        if(airL0!=null&&!airL0.isEmpty()){
                            long drvVer=current.idStoreGeneration;
                            for(var ak:airL0)publishDirectGroupEmpty(current,ak,0L,drvVer);
                        }
                        refreshGpuDrivenNeighbors(watchKeys,solid);
                    }});
                }
            }
        }catch(IOException|RuntimeException failure){FarField.LOGGER.debug("ID store backfill failed",failure);}
    }
    /**
     * Opens the ID section store and binds its palette before this session's palette assigns its first ID; every path that
     * converts sections to IDs calls this first (on the ID lane or the owner, never both at once for one session).
     */
    private static void ensureIdStore(Session current){
        if(!ID_STORE||current.idStore!=null||current.idStoreFailed||current.idWorld==null)return;
        ensureIdStoreLocked(current);
    }
    private static synchronized void ensureIdStoreLocked(Session current){
        if(!ID_STORE||current.idStore!=null||current.idStoreFailed||current.idWorld==null)return;
        try{
            var directory=current.facts.database().directory().getParent().resolve(dev.farfield.lod.ids.IdSectionStore.DIRECTORY);
            var store=new dev.farfield.lod.ids.IdSectionStore(directory,current.idWorld.palette(),ID_STORE_CACHE_BYTES);
            if(!store.bindPalette())FarField.LOGGER.info("FarField ID section store: palette did not match the stored names; store cleared");
            current.idStoreGeneration=store.generation();
            current.idStore=store;
        }catch(IOException|RuntimeException failure){current.idStoreFailed=true;FarField.LOGGER.warn("FarField ID section store unavailable",failure);}
    }
    private static final java.util.concurrent.ExecutorService ID_WARM_IO=java.util.concurrent.Executors.newSingleThreadExecutor(r->{
        var thread=new Thread(r,"FarField ID warm I/O");thread.setDaemon(true);thread.setPriority(Thread.NORM_PRIORITY);return thread;});
    private static Path idWarmPath(Session current){
        return current.facts.directory().getParent().resolve(dev.farfield.lod.ids.IdWorldWarmSnapshot.FILENAME);
    }
    /** Validates and restores the small facts prefix synchronously (~20-50 ms) and loads IdWorld ancestors off-worker. */
    private boolean tryRestoreIdFactsWarm(Session current){
        if(!ID_COARSE_DIRECT||current.idWorld==null||current.cancelled)return false;
        synchronized(current.idWarmLock){
            if(current.idWarmAttempted)return current.idWarmFactsRestored;
            current.idWarmAttempted=true;
            ensureIdStore(current);
            if(current.idStoreFailed||current.idStore==null)return false;
            try{
                long started=System.nanoTime();
                var pending=dev.farfield.lod.ids.IdWorldWarmSnapshot.beginRestore(idWarmPath(current),current.minY,current.height,
                        current.idStoreGeneration,current.facts.initialDiskEpoch(),current.idWorld.palette());
                if(pending==null)return false;
                boolean savedIdOnly=pending.factsState()!=null;
                if(savedIdOnly&&!dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage())return false;
                if(!savedIdOnly&&dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage()&&current.facts.initialDiskEpoch()==0)return false;
                if(savedIdOnly)current.facts.importWarmState(pending.factsState());
                current.idWarmFactsRestored=true;
                current.inFlight.incrementAndGet();
                current.idWarmLoadFuture=java.util.concurrent.CompletableFuture.runAsync(()->{
                    try{
                        if(current.cancelled)return;
                        var stats=pending.restoreInto(current.idWorld,()->{
                            if(current.cancelled)return;
                            synchronized(current.idWarmLock){current.idWarmRestored=true;}
                            FarField.LOGGER.info("FarField ID warm render data ready: elapsedMs={}",(System.nanoTime()-started)/1_000_000);
                        });
                        if(current.cancelled)return;
                        synchronized(current.idWarmLock){current.idWarmRestored=true;}
                        FarField.LOGGER.info("FarField ID warm snapshot restored: L0={}, solidAncestors={}, fluidAncestors={}, elapsedMs={}",
                                stats.noiseCount(),stats.solidCount(),stats.fluidCount(),(System.nanoTime()-started)/1_000_000);
                    }catch(IOException|RuntimeException failure){
                        current.idWarmWorldFailed=true;
                        FarField.LOGGER.warn("Cannot restore FarField ID warm snapshot",failure);
                    }finally{
                        current.inFlight.decrementAndGet();
                        if(current.cancelled)submitEssential(()->{});
                    }
                },ID_WARM_IO);
                return true;
            }catch(RuntimeException failure){
                FarField.LOGGER.warn("Cannot restore FarField ID warm facts prefix",failure);
                return false;
            }
        }
    }
    private void scheduleWarmDeltaScan(Session current){
        if(!ID_COARSE_DIRECT||current.idWorld==null||current.cancelled||current.idDeltaScanned)return;
        final dev.farfield.lod.ids.IdSectionStore store;
        synchronized(current.idWarmLock){
            if(current.idDeltaScanned||!current.idWarmRestored||current.idStore==null||current.idStoreFailed)return;
            current.idDeltaScanned=true;
            store=current.idStore;
        }
        current.inFlight.incrementAndGet();
        ID_WARM_IO.execute(()->{
            try{
                if(current.cancelled)return;
                var delta=new ArrayList<LodNodeKey>();
                var w=current.window;
                store.forEachPackedKey(pk->{
                    if((w==null||w.includes(0,LodNodeKey.unpackX(pk),LodNodeKey.unpackY(pk),LodNodeKey.unpackZ(pk)))
                            &&!current.idWorld.hasSectionPacked(pk)){
                        delta.add(LodNodeKey.unpack(pk));
                    }
                },k->{
                    if((w==null||w.includes(k))&&!current.idWorld.hasSection(k))delta.add(k);
                },()->current.cancelled);
                if(!delta.isEmpty()&&!current.cancelled){
                    synchronized(current.idWarmDelta){current.idWarmDelta.addAll(delta);}
                    FarField.LOGGER.info("FarField ID warm delta queued: {} sections",delta.size());
                    submitEssential(()->flushWarmDeltaOnOwner(current));
                }
            }catch(IOException|RuntimeException failure){
                FarField.LOGGER.warn("Cannot scan FarField ID warm delta",failure);
            }finally{
                current.inFlight.decrementAndGet();
                if(current.cancelled)submitEssential(()->{});
            }
        });
    }
    private void flushWarmDeltaOnOwner(Session current){
        if(current.cancelled||session!=current)return;
        var w=current.window;
        if(w==null)return;
        var readyDelta=current.drainWarmDelta(w);
        if(readyDelta.isEmpty())return;
        current.idFill.addAll(readyDelta);
        var deltaCoarseDisk=new ArrayList<LodNodeKey>();
        var deltaL0Disk=new ArrayList<LodNodeKey>();
        if(OWNER_ONLY_L0){
            var seenDelta=new LinkedHashSet<LodNodeKey>(readyDelta.size());
            for(var k:readyDelta){
                var d=k.level()==0?dev.farfield.lod.MeshGroups.owner(k):k;
                if(seenDelta.add(d)){
                    if(d.level()>0)deltaCoarseDisk.add(d);else deltaL0Disk.add(d);
                }
            }
        }else{
            for(var k:readyDelta){if(k.level()>0)deltaCoarseDisk.add(k);else deltaL0Disk.add(k);}
        }
        complete(()->{
            if(session!=current)return;
            pendingWarmSourceKeys.addAll(readyDelta);
            if(!deltaCoarseDisk.isEmpty())pendingWarmCoarseKeys.addAll(deltaCoarseDisk);
            if(!deltaL0Disk.isEmpty())pendingWarmL0DiskKeys.addAll(deltaL0Disk);
        });
    }
    private void saveIdWorldWarm(Session current,boolean force){
        if(!ID_COARSE_DIRECT||current.idWorld==null||current.idStore==null||current.idStoreFailed)return;
        if(force){
            java.util.concurrent.CompletableFuture<Void> loadFuture,saveTail;
            synchronized(current.idWarmLock){
                loadFuture=current.idWarmLoadFuture;
                saveTail=current.idWarmSaveTail;
            }
            if(loadFuture!=null)loadFuture.join();
            if(saveTail!=null)saveTail.join();
            writeIdWorldWarmNow(current,true);
            return;
        }
        long inserts=current.idWorld.insertCount();
        if(inserts<=0||inserts==current.idWarmSavedInserts)return;
        if((current.idWarmSavedInserts>0||current.idWarmRestored)&&inserts-current.idWarmSavedInserts<4096)return;
        if(!current.idWarmSaveQueued.compareAndSet(false,true))return;
        current.inFlight.incrementAndGet();
        synchronized(current.idWarmLock){
            current.idWarmSaveTail=current.idWarmSaveTail.thenRunAsync(()->{
                current.idWarmSaveQueued.set(false);
                try{
                    if(!current.cancelled)writeIdWorldWarmNow(current,false);
                }finally{
                    current.inFlight.decrementAndGet();
                    if(current.cancelled)submitEssential(()->{});
                }
            },ID_WARM_IO);
        }
    }
    private static void writeIdWorldWarmNow(Session current,boolean force){
        if(!ID_COARSE_DIRECT||current.idWorld==null||current.idStore==null||current.idStoreFailed)return;
        long inserts=current.idWorld.insertCount();
        if(inserts<=0||inserts==current.idWarmSavedInserts)return;
        if(!force&&(current.idWarmSavedInserts>0||current.idWarmRestored)&&inserts-current.idWarmSavedInserts<4096)return;
        try{
            long started=System.nanoTime();
            var worldData=current.idWorld.snapshotWarmDataFast();
            dev.farfield.lod.facts.WorldFactsStorage.WarmState factsState=null;
            if(dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage()){
                var l0Packed=new it.unimi.dsi.fastutil.longs.LongOpenHashSet(worldData.noiseCount());
                for(long p:worldData.packedNoise().packedKeys())l0Packed.add(p);
                for(var entry:worldData.noiseBiomes()){long p=entry.key().packed();if(p!=LodNodeKey.UNPACKED)l0Packed.add(p);}
                factsState=current.facts.exportWarmState(l0Packed::contains);
            }
            dev.farfield.lod.ids.IdWorldWarmSnapshot.writeAtomic(idWarmPath(current),current.idStoreGeneration,
                    current.facts.initialDiskEpoch(),current.minY,current.height,inserts,current.idWorld.palette(),worldData,factsState);
            current.idWarmSavedInserts=inserts;
            FarField.LOGGER.info("FarField ID warm snapshot saved: L0={}, solid={}, fluid={}, elapsedMs={}",
                    worldData.noiseCount(),worldData.solidCount(),worldData.fluidCount(),
                    (System.nanoTime()-started)/1_000_000);
        }catch(IOException|RuntimeException failure){
            FarField.LOGGER.warn("Cannot save FarField ID warm snapshot",failure);
        }
    }
    private static long derivedVersion(Session current,LodNodeKey key)throws IOException{
        if(dev.farfield.lod.ids.IdSource.DIRECT_L0&&key.level()==0){
            if(current.idStore==null&&!current.idStoreFailed)ensureIdStore(current);
            return current.idStoreGeneration;
        }
        if(idCoarseOnDemandMode()&&key.level()>0){
            if(current.idStore==null&&!current.idStoreFailed)ensureIdStore(current);
            if(dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage()
                    &&dev.farfield.lod.ids.IdSource.DIRECT_L0
                    &&!FORCE_GEOMETRY_CACHE
                    &&(!GeometryPageStore.enabled()||(dev.farfield.client.ExecutionDefaults.GPU_DRIVEN&&current.idWorld!=null))){
                return current.idStoreGeneration;
            }
            long stored=current.storage.existingContentVersion(key);
            return stored>0?stored:current.idStoreGeneration;
        }
        return current.storage.contentVersion(key);
    }
    private boolean derivedEmpty(Session current,LodNodeKey key)throws IOException{
        if(dev.farfield.lod.ids.IdSource.DIRECT_L0&&key.level()==0)return current.facts.hasKnownAirProof(key);
        if(idCoarseOnDemandActive(current)&&key.level()>0&&(current.idAdvertised.contains(key)||current.idWorld.complete(key,current.minY,current.height)))return false;
        return current.storage.isKnownEmpty(key);
    }
    private static boolean idStoreContains(Session current,LodNodeKey key)throws IOException{
        if(current.idStore==null&&!current.idStoreFailed)ensureIdStore(current);
        var store=current.idStore;
        return store!=null&&!current.idStoreFailed&&store.contains(key);
    }
    private static boolean idStoreContainsAndWarm(Session current,LodNodeKey key)throws IOException{
        if(current.idStore==null&&!current.idStoreFailed)ensureIdStore(current);
        var store=current.idStore;
        return store!=null&&!current.idStoreFailed&&store.containsAndWarm(key);
    }
    private static boolean idStoreNeighborhoodPending(Session current,LodNodeKey key){
        if(current.idStorePending.isEmpty())return false;
        if(dev.farfield.lod.ids.IdSource.DIRECT_L0){
            if(current.idStorePending.containsKey(key))return true;
            for(int d=0;d<6;d++){
                int axis=d>>>1,step=(d&1)==0?-1:1;
                if(current.idStorePending.containsKey(new LodNodeKey(0,key.x()+(axis==0?step:0),key.y()+(axis==1?step:0),key.z()+(axis==2?step:0))))return true;
            }
            return false;
        }
        for(int dy=-1;dy<=1;dy++)for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++)
            if(current.idStorePending.containsKey(new LodNodeKey(0,key.x()+dx,key.y()+dy,key.z()+dz)))return true;
        return false;
    }
    private static boolean idStoreGroupNeighborhoodPending(Session current,LodNodeKey owner){
        if(current.idStorePending.isEmpty())return false;
        int ox=owner.x(),oy=owner.y(),oz=owner.z();
        if(current.idStorePending.size()>16&&current.idStorePendingUnpacked.get()==0&&(ox&1)==0&&(oy&1)==0&&(oz&1)==0){
            int gx=ox>>1,gy=oy>>1,gz=oz>>1;
            long centerL1=LodNodeKey.pack(1,gx,gy,gz);
            if(centerL1!=LodNodeKey.UNPACKED){
                if(current.idStorePendingAncestors.containsKey(centerL1))return true;
                long xm=LodNodeKey.pack(1,gx-1,gy,gz),xp=LodNodeKey.pack(1,gx+1,gy,gz),
                     ym=LodNodeKey.pack(1,gx,gy-1,gz),yp=LodNodeKey.pack(1,gx,gy+1,gz),
                     zm=LodNodeKey.pack(1,gx,gy,gz-1),zp=LodNodeKey.pack(1,gx,gy,gz+1);
                if(xm!=LodNodeKey.UNPACKED&&xp!=LodNodeKey.UNPACKED&&ym!=LodNodeKey.UNPACKED
                        &&yp!=LodNodeKey.UNPACKED&&zm!=LodNodeKey.UNPACKED&&zp!=LodNodeKey.UNPACKED){
                    var pend=current.idStorePending;
                    var ans=current.idStorePendingAncestors;
                    if(ans.containsKey(xm))for(int y=oy;y<=oy+1;y++)for(int z=oz;z<=oz+1;z++)if(pend.containsKey(new LodNodeKey(0,ox-1,y,z)))return true;
                    if(ans.containsKey(xp))for(int y=oy;y<=oy+1;y++)for(int z=oz;z<=oz+1;z++)if(pend.containsKey(new LodNodeKey(0,ox+2,y,z)))return true;
                    if(ans.containsKey(ym))for(int x=ox;x<=ox+1;x++)for(int z=oz;z<=oz+1;z++)if(pend.containsKey(new LodNodeKey(0,x,oy-1,z)))return true;
                    if(ans.containsKey(yp))for(int x=ox;x<=ox+1;x++)for(int z=oz;z<=oz+1;z++)if(pend.containsKey(new LodNodeKey(0,x,oy+2,z)))return true;
                    if(ans.containsKey(zm))for(int x=ox;x<=ox+1;x++)for(int y=oy;y<=oy+1;y++)if(pend.containsKey(new LodNodeKey(0,x,y,oz-1)))return true;
                    if(ans.containsKey(zp))for(int x=ox;x<=ox+1;x++)for(int y=oy;y<=oy+1;y++)if(pend.containsKey(new LodNodeKey(0,x,y,oz+2)))return true;
                    return false;
                }
            }
        }
        for(var p:current.idStorePending.keySet()){
            if(p.level()!=0)continue;
            int outX=p.x()<ox?-1:p.x()>ox+1?1:0;
            int outY=p.y()<oy?-1:p.y()>oy+1?1:0;
            int outZ=p.z()<oz?-1:p.z()>oz+1?1:0;
            if(p.x()>=ox-1&&p.x()<=ox+2&&p.y()>=oy-1&&p.y()<=oy+2&&p.z()>=oz-1&&p.z()<=oz+2
                    &&Math.abs(outX)+Math.abs(outY)+Math.abs(outZ)<=1)return true;
        }
        return false;
    }
    private boolean groupNativePending(Session current,LodNodeKey owner){
        int ox=owner.x(),oy=owner.y(),oz=owner.z();
        for(int dy=0;dy<=1;dy++)for(int dz=0;dz<=1;dz++)for(int dx=0;dx<=1;dx++){
            if(current.nativeCapture.pending(new LodNodeKey(0,ox+dx,oy+dy,oz+dz)))return true;
        }
        return false;
    }
    private void insertIdNow(Session current,List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> batch){
        ensureIdStore(current);
        insertDrainedBatchesNow(current,List.of(new IdInsertBatch(null,batch,null,false,null)));
    }
    private void insertDrainedBatchesNow(Session current,List<IdInsertBatch> batches){
        var world=current.idWorld;var palette=world.palette();
        int total=0;for(var item:batches)total+=item.count();
        var entries=new ArrayList<dev.farfield.lod.ids.IdWorld.BatchEntry>(total);
        long convert=0;
        for(var item:batches){
            var puts=item.puts();
            if(puts!=null){
                for(var put:puts){
                    var node=put.node();
                    entries.add(new dev.farfield.lod.ids.IdWorld.BatchEntry(put.key(),node,put.cells(),put.noise(),preparedSection(node),put.contentHash()==0L,
                            true,put.stateMask(),put.lightSame(),put.firstLight(),put.contentHash(),put.l1()));
                }
            }else{
                for(var core:item.batch()){
                    long started=System.nanoTime();
                    var source=core.source();var prepared=source.toPreparedNode(palette);var node=prepared.node();
                    int[] cells=prepared.cells();
                    int[] noise=source.compactNoiseBiomeIds(palette);
                    long contentHash=dev.farfield.lod.ids.IdWorld.computeEntryHash(node,cells);
                    var l1=dev.farfield.lod.ids.IdWorld.reduceLevelOne(node,cells,prepared.stateMask(),node.uniformValue(),false,prepared.lightSame(),palette);
                    convert+=System.nanoTime()-started;
                    entries.add(new dev.farfield.lod.ids.IdWorld.BatchEntry(core.key(),node,cells,noise,preparedSection(node),contentHash==0L,
                            true,prepared.stateMask(),prepared.lightSame(),prepared.firstLight(),contentHash,l1));
                }
            }
        }
        world.insertBatch(entries,false);
        finishIdInserts(current,world,entries.size(),convert);
    }
    private static dev.farfield.lod.ids.IdWorld.Section preparedSection(dev.farfield.lod.ids.IdNode node){
        return new dev.farfield.lod.ids.IdWorld.Section(){
            public int[] cells(){return node.cells();}
            public long bytes(){return node.bytes();}
            public dev.farfield.lod.ids.IdNode node(){return node;}
        };
    }
    private void finishIdInserts(Session current,dev.farfield.lod.ids.IdWorld world,int inserted,long convert){
        long total=current.idConvertNanos.addAndGet(convert);
        long inserts=world.insertCount();
        if(inserted>0&&inserts/5000!=(inserts-inserted)/5000)
            FarField.LOGGER.info("FarField ID path: convertNanos={} lanePending={} {} {} direct=[batches={} stored={} incomplete={} dirty={}]",total,current.idLanePending.get(),
                    world.stats(),TerrainRebaker.idCoarseStats(),current.idCoarseBatches,current.idCoarseStored,current.idCoarseIncomplete,current.idDirty.size());
        if(inserted>0&&!current.cancelled&&world.hasChanged()&&worker.getQueue().isEmpty()&&!worker.isShutdown())submit(()->{});
    }
    private static void collectFilledFaceNeighbors(Set<LodNodeKey> filled,LodNodeKey key,Set<LodNodeKey> out){
        int lvl=key.level(),x=key.x(),y=key.y(),z=key.z();
        for(int d=0;d<6;d++){
            int s=(d&1)==0?-1:1;
            var nb=new LodNodeKey(lvl,x+(d>>1==0?s:0),y+(d>>1==1?s:0),z+(d>>1==2?s:0));
            if(filled.remove(nb))out.add(nb);
        }
    }
    /**
     * Measurement only (farfield.churnProbe): before cores are saved, compare each with the stored one and count what
     * differs (block states, block light, sky light, noise biomes), with the most frequent state changes; logged every 10 s.
     */
    private static final boolean CHURN_PROBE=Boolean.getBoolean("farfield.churnProbe");
    private final Map<String,long[]> churnPairs=new HashMap<>();
    private long churnCompared,churnDiffering,churnStateCells,churnBlockLightCells,churnSkyLightCells,churnBiomes,churnOther,churnLogged;
    private void churnProbe(Session current,List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> cores){
        var player=Minecraft.getInstance().player;
        for(var core:cores){
            try{
                var previous=current.facts.loadCore(core.key()).orElse(null);if(previous==null)continue;
                var next=core.source();churnCompared++;if(previous.same(next))continue;churnDiffering++;
                long states=0,blockLight=0,skyLight=0,biomes=0;
                for(int y=0;y<16;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++){
                    String a=previous.blockState(x,y,z),b=next.blockState(x,y,z);
                    if(!java.util.Objects.equals(a,b)){states++;if(churnPairs.size()<4096)churnPairs.computeIfAbsent(a+" -> "+b,k->new long[1])[0]++;}
                    if(previous.light(x,y,z,false)!=next.light(x,y,z,false))blockLight++;
                    if(previous.light(x,y,z,true)!=next.light(x,y,z,true))skyLight++;
                }
                for(int i=0;i<64;i++)if(!java.util.Objects.equals(previous.noiseBiome(i&3,i>>4,(i>>2)&3),next.noiseBiome(i&3,i>>4,(i>>2)&3)))biomes++;
                churnStateCells+=states;churnBlockLightCells+=blockLight;churnSkyLightCells+=skyLight;churnBiomes+=biomes;
                if(states==0&&blockLight==0&&skyLight==0&&biomes==0)churnOther++;
            }catch(IOException|RuntimeException ignored){}
        }
        long now=System.nanoTime();
        if(now-churnLogged>10_000_000_000L){
            churnLogged=now;
            var top=churnPairs.entrySet().stream().sorted((x,y)->Long.compare(y.getValue()[0],x.getValue()[0])).limit(8).map(e->e.getKey()+"="+e.getValue()[0]).toList();
            FarField.LOGGER.info("FarField churn: compared={} differing={} stateCells={} blockLightCells={} skyLightCells={} biomes={} otherOnly={} topChanges={}",
                    churnCompared,churnDiffering,churnStateCells,churnBlockLightCells,churnSkyLightCells,churnBiomes,churnOther,top);
        }
    }
    private void commitNativeCores(Session current,dev.farfield.client.facts.NativeCaptureBuffer.Batch batch,
                                   List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> facts,SnapshotLease lease){
        try{
            var latest=new ArrayList<dev.farfield.lod.facts.CoreSourceCodec.Encoded>();var keys=new HashSet<LodNodeKey>();
            for(int i=0;i<facts.size();i++)if(current.nativeCapture.current(batch.tickets().get(i))){latest.add(facts.get(i));keys.add(facts.get(i).key());}
            dev.farfield.diagnostics.DisplayTrace.markAll(keys,dev.farfield.diagnostics.DisplayTrace.Stage.COMMIT_START);
            long started=PerformanceMetrics.start();Set<LodNodeKey> changed;long commitStarted=System.nanoTime();
            if(CHURN_PROBE&&!dev.farfield.lod.ids.IdSource.ENABLED)churnProbe(current,latest);
            try{changed=current.facts.saveCores(latest,!idFactsLiteActive(current));}finally{PerformanceMetrics.end(PerformanceMetrics.Stage.CORE_WRITE,started);current.saveCoresNanos+=System.nanoTime()-commitStarted;}
            dev.farfield.diagnostics.DisplayTrace.markAll(keys,dev.farfield.diagnostics.DisplayTrace.Stage.COMMITTED);
            if(current.idWorld!=null)insertIdSections(current,latest,changed);
            if(SURFACE_PRIORITY)publishSurfaceHintsCores(current,latest);
            var views=current.facts.affectedSourceKeys(changed);
            var emptyKeys=new LinkedHashSet<LodNodeKey>();for(var core:latest)if(core.source().hasKnownAirCore())emptyKeys.add(core.key());
            boolean skipEagerLive=dev.farfield.client.ExecutionDefaults.GPU_DRIVEN&&ID_STORE;
            if(RESOURCE_WARMUP){
                boolean checkAll=!current.rebaker.hasCurrentResources();
                if(checkAll||current.idWorld==null||!ID_STORE){
                    for(var core:latest)if(checkAll||changed.contains(core.key()))current.rebaker.collectMissing(core.source(),current.warmStates,current.warmBiomes);
                }
            }
            var liveFallbacks=new ArrayList<LodNodeKey>();
            if(LIVE_REBUILD&&!skipEagerLive){
                for(var core:latest){
                    // farfield.idSource: the ID store holds the content; the window keeps only revision and air proof.
                    if(dev.farfield.lod.ids.IdSource.ENABLED)current.liveWindow.putPresence(core.key(),current.facts.revisionOf(core.key()),core.source().hasKnownAirCore());
                    else current.liveWindow.put(core.key(),current.facts.revisionOf(core.key()),core.source());
                }
                // Only on-screen LOD-drawn sections get a preview; the rest go straight to their full bake.
                var detail=current.window;
                if(FAST_PREVIEW)for(var key:changed)if(!emptyKeys.contains(key)&&key.level()==0&&!leafSkipped(detail,key)&&(PREVIEW_ALL||liveUrgent(key))&&current.previewRequested.add(key))
                    current.previewReady.add(new PreviewRequest(key,livePriority(key),0,0));
                acceptLive(current,liveScheduler(current).touched(views.stream().filter(key->!emptyKeys.contains(key)&&!leafSkipped(detail,key)).toList(),System.nanoTime(),storedRevisions(current),this::liveEager),liveFallbacks);
            }
            if(dev.farfield.diagnostics.LiveRebuildProbe.enabled()){
                var sizes=new ArrayList<long[]>(latest.size());for(var core:latest)sizes.add(new long[]{core.sourceBytes(),core.rawBytes(),core.compressedBytes()});
                dev.farfield.diagnostics.LiveRebuildProbe.committed(current,current.minY,current.height,sizes,keys,views,System.nanoTime());
            }
            current.sourceWrites+=changed.size();current.activeRebuilds.invalidate(views);
            if(idCoarseOnDemandActive(current))current.storage.invalidateSourceLeaves(views);
            else current.storage.invalidateSourceChanges(views);
            var invalidated=filterOnDemandSourceInvalidations(current,current.storage.drainInvalidations());invalidateVersions(current,invalidated);recordStorageStats(current);
            if(PerformanceMetrics.enabled())for(var ticket:batch.tickets())if(changed.contains(ticket.key()))
                current.sourceTimeline.accepted(ticket.key(),current.facts.nodeStamp(ticket.key()),ticket.acceptedAt());
            var empty=prepareEmptyPublications(current,emptyKeys);
            var storedFallbacks=!skipEagerLive&&LIVE_REBUILD?storedFallbacks(current,liveFallbacks):Set.<LodNodeKey>of();
            current.captureBatches++;batch.finish(keys,false);
            current.commitNanos+=System.nanoTime()-commitStarted;current.commitCores+=latest.size();
            complete(()->{
                if(session!=current)return;
                if(!invalidated.isEmpty())invalidateNodes(invalidated);
                addSourceKeys(keys);completedCaptures+=keys.size();publishEmptyPublications(current,empty,false);
                // With live rebuilding the scheduler owns touched views; only its fallbacks use the storage queue.
                if(!skipEagerLive)for(var key:LIVE_REBUILD?liveFallbacks:views){
                    if(empty.containsKey(key)||!keys.contains(key)&&!knownFactKeys.contains(key)&&!storedFallbacks.contains(key))continue;
                    wakeRebuild(key);if(!offerLiveFallback(key))factsRecheckNeeded=true;
                }
            });
            if(current.nativeRestoreReady&&current.nativeCapture.stats().pending()==0&&current.nativeJournal.exists()&&!current.nativeJournalClearing){
                current.nativeJournalClearing=true;current.inFlight.incrementAndGet();
                submitEssential(()->{
                    try{if(!current.cancelled&&current.nativeCapture.stats().pending()==0&&current.nativeJournal.exists()){
                        current.nativeJournalDrains++;current.facts.database().drain();
                        if(current.nativeCapture.stats().pending()==0)current.nativeJournal.clear();
                    }}catch(IOException error){FarField.LOGGER.warn("Cannot retire completed native handoff",error);}
                    finally{current.nativeJournalClearing=false;current.inFlight.decrementAndGet();}
                });
            }
        }catch(IOException|RuntimeException error){batch.finish(Set.of(),true);FarField.LOGGER.warn("Cannot persist accepted native terrain",error);}
        finally{facts.clear();lease.close();current.nativeJobs.decrementAndGet();current.inFlight.decrementAndGet();pumpNativeFacts(current);}
    }

    /**
     * Stored revisions for one scheduler call. Each decided view reads its 27 neighbours and neighbouring views share
     * most of them; nothing is written during the call, so each section's revision is read once.
     */
    private static dev.farfield.client.facts.LiveRebuildScheduler.StoredRevision storedRevisions(Session current){
        var known=new HashMap<LodNodeKey,Long>();
        return key->{var revision=known.get(key);if(revision==null){revision=current.facts.revisionOf(key);known.put(key,revision);}return revision;};
    }
    private dev.farfield.client.facts.LiveRebuildScheduler liveScheduler(Session current){
        if(current.liveScheduler==null){current.liveScheduler=new dev.farfield.client.facts.LiveRebuildScheduler(current.liveWindow,current.minY,current.height,
                LIVE_DEBOUNCE_NANOS,LIVE_COOLDOWN?LIVE_DEBOUNCE_NANOS:0);current.liveScheduler.previewEager(PREVIEW_EAGER);
            // A section arrives only if its column is ingested, which needs the column's whole halo inside the streaming
            // window: the window's outermost ring never is. A view missing only such sections is not held for them.
            current.liveScheduler.holdPartial(LIVE_HOLD_PARTIAL_NANOS,key->{var window=current.window;if(window==null)return true;
                for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++)if(!window.includes(new LodNodeKey(0,key.x()+dx,key.y(),key.z()+dz)))return false;
                return true;});}
        return current.liveScheduler;
    }
    /** I/O owner. Built neighborhoods wait in a distance-ordered queue; the rest fall back or drop. */
    private void acceptLive(Session current,List<dev.farfield.client.facts.LiveRebuildScheduler.Decision> decisions,List<LodNodeKey> fallbacks)throws IOException{
        for(var decision:decisions){
            var key=decision.key();
            switch(decision.kind()){
                case FALLBACK->{fallbacks.add(key);liveFallback.incrementAndGet();}
                case DROP->liveDropped.incrementAndGet();
                default->{
                    long stamp=current.facts.neighborhoodRevisionOf(key);
                    if(stamp==0){fallbacks.add(key);liveFallback.incrementAndGet();continue;}
                    (decision.kind()==dev.farfield.client.facts.LiveRebuildScheduler.Kind.COMPLETE?liveComplete:livePartial).incrementAndGet();
                    if(liveNativeCoverage.ready(key)){
                        current.liveReady.remove(key);fallbacks.add(key);liveNativeDeferred.incrementAndGet();continue;
                    }
                    if(liveUrgent(key))liveUrgent.incrementAndGet();
                    var centre=dev.farfield.lod.ids.IdSource.ENABLED?current.liveWindow.get(key):null;
                    var input=centre!=null&&centre.core()==null?dev.farfield.lod.facts.SourceNeighborhood.ofPresence(key,stamp,decision.cores(),centre.air())
                            :dev.farfield.lod.facts.SourceNeighborhood.ofCores(key,stamp,decision.cores());
                    if(PREVIEW_EAGER&&decision.kind()==dev.farfield.client.facts.LiveRebuildScheduler.Kind.PARTIAL&&liveScheduler(current).eagerPending(key))current.previewOnly.put(key,stamp);
                    else current.previewOnly.remove(key);
                    var displaced=current.liveReady.put(key,input,livePriority(key),System.nanoTime());
                    dev.farfield.diagnostics.DisplayTrace.mark(key,dev.farfield.diagnostics.DisplayTrace.Stage.DECIDED,dev.farfield.diagnostics.DisplayTrace.ENABLED&&liveUrgent(key));
                    if(displaced!=null){fallbacks.add(displaced.key());completeBackground(()->{if(session==current)factsRecheckNeeded=true;});}
                }
            }
        }
    }
    /** On screen and outside the vanilla render distance, where only LOD geometry draws it. */
    private boolean liveUrgent(LodNodeKey key){
        var screen=liveScreen;if(screen==null||liveNativeCoverage.ready(key))return false;
        long dx=key.x()-liveCameraX,dy=URGENT_3D?key.y()-liveCameraY:0,dz=key.z()-liveCameraZ,near=liveNativeDistance;
        return dx*dx+dy*dy+dz*dz>near*near&&screen.visible(key);
    }
    /**
     * Chunks beyond this margin past the native render distance wait for a complete neighbourhood instead of being
     * built from a partial one first (farfield.liveEagerMargin, chunks). Near the native edge a partial build fills a
     * hole at once; far away, where remote coverage arrives ring by ring, each early build was redone as neighbours
     * arrived, and the rebuild backlog left sections stale so their coarse parents could not merge.
     */
    /**
     * farfield.previewEager (default on). An on-screen LOD view is built at once from the neighbours it has, at any
     * distance, and that build is only drawn (a preview resident): it never enters the serial derived commit. The
     * complete build (all 27 neighbours, or the 3 s timeout) is drawn and stored as before. Partial builds used to be
     * limited to the native edge because each one was committed and redone, and that commit backlog left views that
     * were on screen waiting about 25 s in the live queue.
     */
    private static final boolean PREVIEW_EAGER=dev.farfield.client.ExecutionDefaults.enabled("farfield.previewEager");
    private static final int LIVE_EAGER_MARGIN=Math.max(0,Integer.getInteger("farfield.liveEagerMargin",PREVIEW_EAGER?1<<20:4));
    private boolean liveEager(LodNodeKey key){
        if(!liveUrgent(key))return false;
        long dx=key.x()-liveCameraX,dz=key.z()-liveCameraZ,limit=liveNativeDistance+(long)LIVE_EAGER_MARGIN;
        return dx*dx+dz*dz<=limit*limit;
    }
    /** Whether a leaf bakes with native model detail, by its horizontal chunk distance from the camera. */
    private boolean detailWanted(LodNodeKey key){
        if(!NATIVE_DETAIL)return false;
        if(DETAIL_RADIUS<=0||key.level()!=0)return true;
        long dx=key.x()-liveCameraX,dz=key.z()-liveCameraZ;
        return dx*dx+dz*dz<=(long)DETAIL_RADIUS*DETAIL_RADIUS;
    }
    /** Client thread: queue a detail rebake for proxy leaves that are now within the detail radius. */
    private void requestDetailUpgrades(){
        if(DETAIL_RADIUS<=0||proxyLeaves.isEmpty())return;
        for(var key:proxyLeaves){
            if(!detailWanted(key)||!detailRequested.add(key))continue;
            detailForced.add(key);wakeRebuild(key);
            if(offerReadyRepair(key,16384))detailUpgrades.incrementAndGet();else{detailRequested.remove(key);detailForced.remove(key);}
        }
    }
    /** On-screen LOD-drawn views first, each tier nearest first. */
    private long livePriority(LodNodeKey key){
        long dx=key.x()-liveCameraX,dy=key.y()-liveCameraY,dz=key.z()-liveCameraZ;
        boolean urgent=liveUrgent(key);
        long tier=urgent?0:1L<<40;
        if(LIVE_SURFACE_PRIORITY&&urgent&&dev.farfield.lod.selection.SourceSurfaceHints.preferred(surfaceHints,key,liveCameraY))tier=-(1L<<40);
        // A pending preview (owner state) is the first picture of an on-screen view: it goes ahead of all builds.
        var owner=session;if(PREVIEW_EAGER&&urgent&&owner!=null&&owner.previewOnly.containsKey(key))tier=-(1L<<42);
        return tier+dx*dx+dz*dz+dy*dy;
    }
    /** I/O owner: dispatch queued previews ahead of full rebuilds. Returns how many were dispatched. */
    private int dispatchPreviews(Session current){
        // Previews assemble live-window cores, which ID-source mode does not keep.
        if(dev.farfield.lod.ids.IdSource.ENABLED){current.previewReady.clear();return 0;}
        int limit=TerrainWorkExecutor.workers()*4,dispatched=0,scanned=0;var waiting=new ArrayList<PreviewRequest>();
        try{
        while(dispatched<128&&scanned++<1024&&previewInFlight.get()<limit&&!current.previewReady.isEmpty()){
            var next=current.previewReady.peek();var key=next.key();
            if(next.notBefore()>liveTick){waiting.add(current.previewReady.poll());continue;}
            if(current.detailed.contains(key)){current.previewReady.poll();previewSuperseded.incrementAndGet();continue;}
            var center=current.liveWindow.get(key);
            if(center==null){current.previewReady.poll();continue;} // evicted: the full rebuild path owns it
            if(!center.core().hasBlocks()){current.previewReady.poll();previewAir.incrementAndGet();continue;} // nothing to draw
            if(TerrainWorkExecutor.remainingCapacity()<1)break;
            var cores=new HashMap<LodNodeKey,dev.farfield.lod.facts.CoreSectionSource>();
            for(int dy=-1;dy<=1;dy++)for(int dz=-1;dz<=1;dz++)for(int dx=-1;dx<=1;dx++){
                var at=new LodNodeKey(0,key.x()+dx,key.y()+dy,key.z()+dz);var entry=current.liveWindow.get(at);
                if(entry!=null)cores.put(at,entry.core());
            }
            // A preview is never committed, so its stamp only needs to be non-zero.
            var input=dev.farfield.lod.facts.SourceNeighborhood.ofCores(key,1,cores);
            var lease=SnapshotLease.tryAcquire(captureBytes,input.estimatedBytes()+4L*1024*1024);
            if(lease==null)break;
            current.previewReady.poll();previewInFlight.incrementAndGet();
            if(!TerrainWorkExecutor.tryExecute(()->buildPreview(current,next,input,lease))){
                previewInFlight.decrementAndGet();lease.close();current.previewReady.add(next);break;
            }
            previewDispatched.incrementAndGet();dispatched++;
        }
        }finally{current.previewReady.addAll(waiting);}
        return dispatched;
    }
    private static final int WARM_RESOURCE_BATCH=512;
    private static final long WARM_RETRY_BACKOFF_TICKS=2L;
    private long nextWarmPaletteFrameNanos;
    private static boolean warmResourcesReady(Session current){
        if(!RESOURCE_WARMUP||current==null||current.idWorld==null)return true;
        if(!current.rebaker.hasCurrentResources())return false;
        return current.seededPaletteStates>=current.idWorld.palette().states()
                &&current.warmStates.isEmpty()
                &&current.warmRetryStates.isEmpty();
    }
    private static void seedPaletteWarmKeys(Session current,boolean aggressiveRetry,long retryCheckTick){
        if(current.idWorld!=null){
            var palette=current.idWorld.palette();
            int states=palette.states(),biomes=palette.biomes();
            while(current.seededPaletteStates<states){
                String s=palette.stateName(current.seededPaletteStates++);
                if(s!=null&&!s.isEmpty()&&!s.equals("minecraft:air"))current.warmStates.add(s);
            }
            while(current.seededPaletteBiomes<biomes){
                String b=palette.biomeName(current.seededPaletteBiomes++);
                if(b!=null&&!b.isEmpty())current.warmBiomes.add(b);
            }
        }
        if(!current.warmRetryStates.isEmpty()&&(dev.farfield.client.material.MaterialResolver.needsPump()
                ||(aggressiveRetry?dev.farfield.client.material.MaterialResolver.pendingCount()<dev.farfield.client.material.MaterialResolver.maxPendingSlots():retryCheckTick>=current.warmRetryTick))){
            current.warmStates.addAll(current.warmRetryStates);
            current.warmRetryStates.clear();
        }
        if(!current.rebaker.hasCurrentResources()&&current.warmStates.isEmpty()&&current.warmBiomes.isEmpty()&&current.warmRetryStates.isEmpty()){
            current.warmStates.add("minecraft:stone");current.warmBiomes.add("minecraft:plains");
        }
    }
    private boolean warmDiskReadyFor(Session current){
        if(current==null||current.initialWarmPaletteWarmed)return true;
        return current.rebaker.hasCurrentResources()
                &&(warmResolved.get()>=192L||(ticks-sessionStartTick)>=6L);
    }
    /** Warm one bounded batch of queued states and biomes; returns resolved count, or -1 if warmKeys threw. */
    private int warmNextResourceBatch(Session current){
        var seenStates=new java.util.LinkedHashSet<String>(WARM_RESOURCE_BATCH);
        while(seenStates.size()<WARM_RESOURCE_BATCH){
            String urgent=current.urgentWarmStates.pollFirst();
            if(urgent==null)break;
            if(!urgent.isEmpty()&&!urgent.equals("minecraft:air"))seenStates.add(urgent);
        }
        for(var it=current.warmStates.iterator();it.hasNext()&&seenStates.size()<WARM_RESOURCE_BATCH;)seenStates.add(it.next());
        var states=new ArrayList<String>(seenStates);
        var biomes=new ArrayList<String>(WARM_RESOURCE_BATCH);
        for(var it=current.warmBiomes.iterator();it.hasNext()&&biomes.size()<WARM_RESOURCE_BATCH;)biomes.add(it.next());
        try{
            var waiting=current.rebaker.warmKeys(states,biomes);warmCalls.incrementAndGet();
            current.warmStates.removeAll(states);current.warmBiomes.removeAll(biomes);
            int resolvedCount=(states.size()-waiting.size())+biomes.size();
            if(!waiting.isEmpty()){
                current.warmRetryStates.addAll(waiting);
                current.warmRetryTick=ticks+WARM_RETRY_BACKOFF_TICKS;
            }
            if(resolvedCount>0)warmResolved.addAndGet(resolvedCount);
            return resolvedCount;
        }catch(RuntimeException failure){
            current.warmStates.removeAll(states);current.warmBiomes.removeAll(biomes);
            FarField.LOGGER.debug("Cannot warm terrain resources",failure);
            return -1;
        }
    }
    /** Client render frame: keep MaterialResolver's projection queue saturated while warming palette states. */
    private void warmInitialPaletteFrame(Session current){
        if(!RESOURCE_WARMUP||current==null||current.cancelled)return;
        if(current.initialWarmPaletteWarmed&&current.urgentWarmStates.isEmpty())return;
        long now=System.nanoTime();
        if(now<nextWarmPaletteFrameNanos)return;
        boolean earlyDisk=warmDiskReadyFor(current);
        if(dev.farfield.client.material.MaterialResolver.needsPump()){
            if(earlyDisk)dev.farfield.client.material.MaterialResolver.pumpWarmup();
            else dev.farfield.client.material.MaterialResolver.pumpHot();
        }
        seedPaletteWarmKeys(current,true,ticks);
        long deadline=System.nanoTime()+(earlyDisk?1_500_000L:(!current.idWarmRestored?4_000_000L:2_500_000L));
        boolean madeProgress=false;
        while(System.nanoTime()<deadline&&(!current.urgentWarmStates.isEmpty()||!(current.warmStates.isEmpty()&&current.warmBiomes.isEmpty()))){
            int pendingBefore=dev.farfield.client.material.MaterialResolver.pendingCount();
            int resolvedCount=warmNextResourceBatch(current);
            if(resolvedCount<0)continue;
            if(resolvedCount>0)madeProgress=true;
            int pendingAfter=dev.farfield.client.material.MaterialResolver.pendingCount();
            if(pendingAfter!=pendingBefore)madeProgress=true;
            if(!current.warmRetryStates.isEmpty()&&pendingAfter>=dev.farfield.client.material.MaterialResolver.maxPendingSlots())break;
            if(resolvedCount==0&&pendingAfter==pendingBefore){
                if(!madeProgress)nextWarmPaletteFrameNanos=System.nanoTime()+8_000_000L;
                break;
            }
        }
        if(warmResourcesReady(current))current.initialWarmPaletteWarmed=true;
    }
    /** Client thread: resolve queued state and biome keys of committed cores within the tick budget. */
    private void warmResourceKeys(){
        var current=session;
        if(!RESOURCE_WARMUP||current==null||current.cancelled)return;
        seedPaletteWarmKeys(current,!current.initialWarmPaletteWarmed,ticks);
        while(clientWorkBudget.canStart()&&!(current.warmStates.isEmpty()&&current.warmBiomes.isEmpty())){
            long started=System.nanoTime();
            try{
                int resolvedCount=warmNextResourceBatch(current);
                if(resolvedCount==0)return;
            }finally{clientWorkBudget.charge(System.nanoTime()-started);}
        }
    }
    /** Client thread: resolve the states and materials a missed preview needs, publishing them for bake workers. */
    private void warmPreviewResources(){
        var current=session;
        if(!FAST_PREVIEW||current==null||current.cancelled||activeBake!=null)return;
        while(clientWorkBudget.canStart()){
            var facts=current.previewWarmup.peek();if(facts==null)return;
            long started=System.nanoTime();TerrainRebaker.PreparedBake prepared;
            try{prepared=current.rebaker.prepare(facts,true);}
            catch(RuntimeException failure){prepared=null;current.previewWarmup.poll();current.previewWarmupSize.decrementAndGet();continue;}
            finally{clientWorkBudget.charge(System.nanoTime()-started);}
            if(prepared!=null){current.previewWarmup.poll();current.previewWarmupSize.decrementAndGet();previewWarmed.incrementAndGet();}
            else if(current.rebaker.preparationWaitingForModels())return; // projections finish asynchronously
        }
    }
    /** TERRAIN worker: assemble, prepare from published resources and bake without native detail. */
    private void buildPreview(Session current,PreviewRequest request,dev.farfield.lod.facts.SourceNeighborhood input,SnapshotLease lease){
        try{
            if(current.cancelled)return;
            var facts=input.assemble();
            if(facts.hasKnownAirCore()){previewAir.incrementAndGet();return;} // known air is already cheap on the full path
            var prepared=current.rebaker.prepareOffThread(facts);
            if(prepared==null){
                previewMisses.incrementAndGet();
                // The client has not yet resolved these states: let it publish them, then try again a few ticks later.
                if(current.previewWarmupSize.get()<PREVIEW_WARMUP_LIMIT){current.previewWarmupSize.incrementAndGet();current.previewWarmup.add(facts);}
                if(request.attempt()+1<PREVIEW_ATTEMPTS)submit(()->{if(!current.cancelled&&!current.detailed.contains(request.key()))
                    current.previewReady.add(new PreviewRequest(request.key(),request.priority(),request.attempt()+1,liveTick+PREVIEW_RETRY_TICKS));});
                return;
            }
            var tile=prepared.bakePreview();previewBuilt.incrementAndGet();
            submit(()->commitPreview(current,request.key(),tile));
        }catch(RuntimeException failure){FarField.LOGGER.debug("Live preview failed for {}",request.key(),failure);}
        finally{lease.close();previewInFlight.decrementAndGet();}
    }
    /** I/O owner: mesh a preview unless the full result already committed; never stored or cached. */
    private void commitPreview(Session current,LodNodeKey key,VoxelTile tile){
        if(session!=current||current.cancelled||current.detailed.contains(key)||!wanted(current,key)){previewSuperseded.incrementAndGet();return;}
        long version=current.sequence.incrementAndGet();
        var lease=SnapshotLease.tryAcquire(meshBytes,Math.addExact(snapshotBytes(tile)*2,64L*1024));
        if(lease==null)return;
        long sourceStamp;
        try{sourceStamp=sourceStampForCache(current,key);}catch(IOException error){lease.close();return;}
        long submitted=System.nanoTime();current.versions.put(key,version);
        var sourceAccepted=current.sourceTimeline.receipt(key,sourceStamp);
        boolean accepted=TerrainWorkExecutor.tryExecuteMesh(0,()->{
            RenderTile result=null;
            try{
                if(lease.resize(buildReservation(tile)))result=build(current,key,tile,version,submitted,sourceAccepted);
            }catch(CancellationException stale){}
            catch(RuntimeException failure){FarField.LOGGER.debug("Live preview mesh failed for {}",key,failure);}
            RenderTile ready=result;
            complete(()->{
                try{
                    // A full result meshed after this preview owns the version and wins.
                    if(ready!=null&&session==current&&wanted(current,key)&&Objects.equals(current.versions.get(key),version)
                            &&(!residentContains(key)||previewResident.contains(key))){
                        installingPreview=true;
                        try{putResident(key,ready);}finally{installingPreview=false;}
                    }
                }finally{current.versions.remove(key,version);lease.close();}
            });
        });
        if(!accepted){current.versions.remove(key,version);lease.close();}
    }
    /**
     * farfield.storedFallbacks (default on). I/O owner: the live fallbacks whose centre has a stored
     * core. A fallback used to reach the storage queue only through knownFactKeys, which keeps the nearest 262,144
     * sections; past that (large worlds hold about 400,000, air included) far views were dropped and waited for the slow facts
     * rescan, so the far terrain in view finished last.
     */
    private static final boolean STORED_FALLBACKS=!"false".equalsIgnoreCase(System.getProperty("farfield.storedFallbacks"));
    private Set<LodNodeKey> storedFallbacks(Session current,List<LodNodeKey> fallbacks){
        if(!STORED_FALLBACKS||fallbacks.isEmpty())return Set.of();
        var stored=new HashSet<LodNodeKey>();
        for(var key:fallbacks)try{if(current.facts.revisionOf(key)!=0)stored.add(key);}catch(IOException|RuntimeException unreadable){}
        return stored;
    }
    /** I/O owner: decide timed-out views, then dispatch the nearest ready neighborhoods within bounds. */
    private void liveTurn(){
        var current=session;
        if(!LIVE_REBUILD||current==null||current.cancelled||current.liveScheduler==null)return;
        long started=System.nanoTime();
        if(started-current.viewWorkCounted>250_000_000L){
            current.viewWorkCounted=started;var screen=liveScreen;
            // On-screen sections whose live build is still waiting (debounce, not a hold for neighbours that have not
            // arrived), queued or only a preview.
            java.util.function.Predicate<LodNodeKey> onScreen=key->key.level()==0&&screen!=null&&screen.visible(key);
            int scheduled=current.liveScheduler.countWaiting(onScreen),ready=current.liveReady.count(onScreen),previews=0;
            for(var key:current.previewOnly.keySet())if(onScreen.test(key))previews++;
            // Coarse ancestors are needed to reach the L0 below them: on-screen ones still dirty count.
            int coarse=0;if(screen!=null)for(var key:current.idDirty.keySet())if(screen.visible(key))coarse++;
            coarse+=current.idCoarseBuilding;
            current.viewWorkOwner=scheduled+ready+previews+coarse;current.viewWorkParts="scheduled="+scheduled+" liveReady="+ready+" previews="+previews+" coarse="+coarse;
        }
        var fallbacks=new ArrayList<LodNodeKey>();
        try{acceptLive(current,current.liveScheduler.expired(System.nanoTime(),256,storedRevisions(current)),fallbacks);}
        catch(IOException|RuntimeException error){FarField.LOGGER.warn("Cannot decide live rebuilds",error);}
        var stored=storedFallbacks(current,fallbacks);
        if(!fallbacks.isEmpty())completeBackground(()->{
            if(session!=current)return;
            for(var key:fallbacks)if(knownFactKeys.contains(key)||stored.contains(key)){wakeRebuild(key);if(!offerLiveFallback(key))factsRecheckNeeded=true;}
        });
        int previews=FAST_PREVIEW?dispatchPreviews(current):0;
        if(previews>0&&!current.previewReady.isEmpty())submit(()->{});
        long now=System.nanoTime();
        if(now-current.liveReprioritizedAt>=250_000_000L){current.liveReady.prioritize(this::livePriority);current.liveReprioritizedAt=now;}
        int limit=TerrainWorkExecutor.workers()*8,dispatched=0;liveTurns.incrementAndGet();
        int stop=0;
        while(true){
            if(dispatched>=64){stop=1;break;}if(liveInFlight.get()>=limit){stop=2;break;}if(current.liveReady.isEmpty()){stop=3;break;}
            // One of sixteen admissions advances old background work without draining the entire aged prefix.
            var next=current.liveReady.peek(now,(current.liveDispatchTurns++&15)==0);
            if(liveNativeCoverage.ready(next.key())){
                current.liveReady.remove(next);liveNativeDeferred.incrementAndGet();
                completeBackground(()->{if(session==current)retryRebake(current,next.key());});continue;
            }
            if(TerrainWorkExecutor.remainingCapacity()<1){stop=4;break;}
            long stamp;
            try{stamp=current.facts.neighborhoodRevisionOf(next.key());}
            catch(IOException error){current.liveReady.remove(next);FarField.LOGGER.warn("Cannot check live rebuild {}",next.key(),error);continue;}
            // A preview is only drawn: one from an older neighbourhood still beats nothing, as long as no build of
            // the view is running. A stored build whose neighbourhood changed is queued again by that newer commit.
            boolean preview=PREVIEW_EAGER&&Objects.equals(current.previewOnly.get(next.key()),next.value().revision());
            if(preview&&!current.activeRebuilds.idle(next.key())){current.liveReady.remove(next);current.previewOnly.remove(next.key());previewBusy.incrementAndGet();continue;}
            if(stamp!=next.value().revision()&&!preview){current.liveReady.remove(next);liveStale.incrementAndGet();continue;}
            // Cores plus room for the assembled facts: a core neighbourhood is ~0.22 MiB and assembles to ~0.15-0.21 MiB.
            // A 4 MiB pad per build held dispatch to ~45 builds within the capture budget while queued builds waited.
            var lease=SnapshotLease.tryAcquire(captureBytes,next.value().estimatedBytes()+LIVE_ASSEMBLY_PAD);
            if(lease==null){stop=5;break;} // retried on a later owner turn; nothing is lost
            current.liveReady.remove(next);
            var task=admitTask(current,next.key(),next.value().revision(),true,lease);
            if(task==null){
                lease.close();
                if(!current.activeRebuilds.current(next.key(),next.value().revision())){current.liveReady.restore(next);stop=6;break;}
                coalescedRebuildAdmissions.incrementAndGet();continue;
            }
            task.request=new RebuildQueue.Request(next.key(),liveTick);task.source=next.value();task.stage="WAITING_SOURCE_ASSEMBLY";
            task.liveDirect=true;liveInFlight.incrementAndGet();
            task.previewOnly=preview;if(preview)current.previewOnly.remove(next.key());
            dev.farfield.diagnostics.TargetTimeline.mark(next.key(),dev.farfield.diagnostics.TargetTimeline.Event.REBUILD_ADMITTED);
            dev.farfield.diagnostics.DisplayTrace.mark(next.key(),dev.farfield.diagnostics.DisplayTrace.Stage.DISPATCHED);
            // On-screen views (and their previews) run ahead of hidden and storage-path terrain work.
            boolean urgentWork=PREVIEW_EAGER&&(preview||liveUrgent(next.key()));
            if(!(urgentWork?TerrainWorkExecutor.tryExecuteUrgent(()->assembleSavedTerrain(task)):TerrainWorkExecutor.tryExecute(()->assembleSavedTerrain(task)))){
                task.close();var displaced=current.liveReady.restore(next);
                if(displaced!=null)completeBackground(()->{if(session==current){retryRebake(current,displaced.key());factsRecheckNeeded=true;}});stop=7;break;
            }
            liveDispatched.incrementAndGet();dispatched++;
        }
        liveStops.incrementAndGet(stop);
        // Continue only while dispatch progresses; blocked or debouncing work is revisited by the per-tick wake.
        if(dispatched>0&&!current.liveReady.isEmpty())submit(()->{});
    }
    private void restoreNativeSources(Session current){
        if(current.nativeRestoreReady||current.nativeRestoring||ticks<current.nativeRestoreAfter)return;
        current.nativeRestoring=true;current.inFlight.incrementAndGet();
        submitEssential(()->{
            try{
                if(!current.cancelled)current.nativeJournal.read((core,revision)->{
                    // A crash may leave a handoff whose individual facts already committed. Never replay it over newer source data.
                    if(current.facts.revisionOf(core.key())!=revision)return;
                    if(!core.dimensionMatches(current.minY,current.height,current.nativeSky))throw new IOException("Native handoff dimension mismatch");
                    if(current.nativeCapture.offer(core)==dev.farfield.client.facts.NativeCaptureBuffer.Offer.FULL)throw new NativeRestoreDeferred();
                });
                if(!current.cancelled)current.nativeRestoreReady=true;
            }catch(IOException|RuntimeException error){
                // Preserve the durable handoff on any incomplete read. Live observations wait so an old restore cannot overwrite them.
                if(current.nativeCapture.stats().active()==0)current.nativeCapture.checkpointed();
                if(error instanceof NativeRestoreDeferred)FarField.LOGGER.warn("Native terrain handoff restore deferred",error);
                else if(!current.cancelled){
                    try{var preserved=current.nativeJournal.quarantine();current.nativeRestoreReady=true;
                        FarField.LOGGER.warn("Unreadable native handoff preserved at {}; fresh intake continues",preserved,error);}
                    catch(IOException preserveFailure){FarField.LOGGER.warn("Cannot preserve unreadable native handoff",preserveFailure);}
                }
            }finally{current.nativeRestoring=false;current.inFlight.decrementAndGet();completeBackground(()->{if(session==current)current.nativeRestoreAfter=ticks+100;});}
        });
    }
    private static final class NativeRestoreDeferred extends IOException {NativeRestoreDeferred(){super("Native handoff is waiting for work memory");}}

    /** Preparation is incremental; prepared CPU work never falls back to caller-runs. */
    /** Client thread: GPU-kernel bakes whose resume found no free worker; dispatched before new bakes. */
    private final ArrayDeque<TerrainTask> gpuResumed=new ArrayDeque<>();
    /** Window, table reference and kernel output of a bake waiting for the GPU. */
    private static final long GPU_WAIT_BYTES=5832L*8+4096L*24+4096;
    /** Client thread: take the bake's work reservation back and start it; false leaves it waiting. Stale bakes start at once and retire. */
    private boolean resumeGpuBake(TerrainTask task){
        boolean stale=task.current.cancelled||session!=task.current||!task.current.activeRebuilds.current(task.key,task.revision);
        if(!stale&&!task.lease.resize(task.reservedWork))return false;
        return TerrainWorkExecutor.tryExecute(()->bakeTask(task));
    }
    private void processReadyBakes(){
        while(!gpuResumed.isEmpty()&&resumeGpuBake(gpuResumed.peekFirst()))gpuResumed.pollFirst();
        while(clientWorkBudget.canStart()&&bakesStartedThisTick<config.sectionsPerTick()){
            if(activeBake==null)activeBake=pollReadyBake();
            if(activeBake==null){bakeStop=BakeStop.EMPTY;return;}
            var task=activeBake;task.stage="PREPARING";
            if(task.current.cancelled||session!=task.current){activeBake=null;retireTask(task);continue;}
            if(!task.current.activeRebuilds.current(task.key,task.revision)){activeBake=null;discardSupersededRebuild(task);continue;}
            if((!window.includes(task.key)||hasNativePending(task.key)
                    ||pendingColumns.contains(ChunkPos.pack(task.key.x(),task.key.z())))){
                activeBake=null;releaseRebuild(task,true);task.close();continue;
            }
            long started=PerformanceMetrics.start(),workStarted=System.nanoTime();
            try{
                if(task.knownAir!=null){
                    dev.farfield.diagnostics.TargetTimeline.mark(task.key,dev.farfield.diagnostics.TargetTimeline.Event.BAKE_STARTED);dev.farfield.diagnostics.TargetTimeline.mark(task.key,dev.farfield.diagnostics.TargetTimeline.Event.BAKED);
                    if(handOffBaked(task,task.knownAir)){task.stage="WAITING_COMMIT";readyRebuilds.addLast(new ReadyRebuild(task,task.knownAir,System.nanoTime()));}
                    task.knownAir=null;knownAirRebuilds++;activeBake=null;
                    // Still bounded per tick: each one becomes a commit and an upload.
                    if(AIR_OUTSIDE_TICK_CAP&&airStartedThisTick<AIR_PER_TICK){airStartedThisTick++;airOutsideCap++;}
                    else bakesStartedThisTick++;
                    continue;
                }
                if(task.prepared==null){
                    if(!ensureBakeRoom(task,task.factBytes()+BAKE_WORK_BYTES)){bakeStop=BakeStop.MEMORY;return;}
                    long prepareStarted=System.nanoTime();
                    task.prepared=task.current.rebaker.prepare(task.facts,TerrainRebaker.OFFTHREAD_SCAN&&!task.clientScan);
                    bakePrepareCalls++;bakePrepareNanos+=System.nanoTime()-prepareStarted;
                    if(task.prepared==null){
                        if(task.current.rebaker.preparationWaitingForModels()){task.stage="WAITING_MODELS";bakeStop=BakeStop.MODELS;return;}
                        continue;
                    }
                }
                long workBytes=task.factBytes()+task.prepared.estimatedWorkBytes();task.reservedWork=workBytes;
                if(workBytes>rebuildBytes.limit())throw new IllegalStateException("Prepared terrain exceeds snapshot budget");
                if(!ensureBakeRoom(task,workBytes)){bakeStop=BakeStop.MEMORY;return;}
                if(task.prepared.backgroundSafe()){
                    task.stage="WAITING_BAKE";
                    task.current.activeBakes.incrementAndGet();
                    if(!TerrainWorkExecutor.tryExecute(()->bakeTask(task))){task.current.activeBakes.decrementAndGet();bakeStop=BakeStop.SLOTS;return;}
                    backgroundBakes++;dev.farfield.diagnostics.TargetTimeline.mark(task.key,dev.farfield.diagnostics.TargetTimeline.Event.BAKE_STARTED);
                }else{compatibilityBakes++;task.current.activeBakes.incrementAndGet();bakeTask(task);}
                activeBake=null;bakesStartedThisTick++;
            }catch(Throwable failure){activeBake=null;failTask(task,failure);}
            finally{PerformanceMetrics.end(PerformanceMetrics.Stage.BAKE_PREPARE,started);clientWorkBudget.charge(System.nanoTime()-workStarted);}
        }
        bakeStop=clientWorkBudget.canStart()?BakeStop.TICK_CAP:BakeStop.BUDGET;
    }

    /** Waiting inputs must not consume all memory needed to advance the head task. */
    private boolean ensureBakeRoom(TerrainTask active,long bytes){
        if(active.lease.resizeIn(rebuildBytes,bytes))return true;
        // A running bake will soon shrink its reservation. Retiring waiting facts here would
        // turn a short bounded wait into a disk round trip and the repair retry delay.
        if(active.current.activeBakes.get()!=0)return false;
        while(!readyBakes.isEmpty()){
            var waiting=readyBakes.removeLast();
            waiting.close();releaseRebuild(waiting,true);deferRebuild(waiting.key,ticks+5);
            if(active.lease.resizeIn(rebuildBytes,bytes))return true;
        }
        return false; // Running conversions/commits settle without waiting for this client.
    }

    /**
     * farfield.idBakeProbe=N (with farfield.idStore): every Nth live bake without native detail is
     * repeated from the ID section store (18³ window, TerrainRebaker#bakeIds) and the two meshes compared. Measurement only.
     */
    private static final int ID_BAKE_PROBE=Integer.getInteger("farfield.idBakeProbe",0);
    private static final AtomicLong ID_BAKE_SEQUENCE=new AtomicLong();
    private static final java.util.concurrent.atomic.LongAdder[] ID_PROBE=java.util.stream.Stream.generate(java.util.concurrent.atomic.LongAdder::new).limit(16).toArray(java.util.concurrent.atomic.LongAdder[]::new);
    private static final String[] ID_PROBE_NAMES={"samples","skippedDetail","nulls","sameHash","sameQuads","refQuads","idQuads","bakeNanos","idWindowNanos","idBakeNanos","missingNeighbours","absentCentre","completeSamples","completeSameHash","completeSameQuads","completeQuadDelta"};
    private static final ThreadLocal<int[]> ID_PROBE_WINDOW=ThreadLocal.withInitial(()->new int[18*18*18]);
    private static final ThreadLocal<int[]> ID_GROUP_WINDOW=ThreadLocal.withInitial(()->new int[dev.farfield.lod.ids.IdSectionStore.GROUP_WINDOW_CELLS]);
    private static final ThreadLocal<int[][]> ID_GROUP_NOISE=ThreadLocal.withInitial(()->new int[8][]);
    private static final ThreadLocal<int[]> ID_GROUP_UNIQUE_BIOMES=ThreadLocal.withInitial(()->new int[dev.farfield.client.render.VulkanIdMesher.BIOME_QUARTS_INTS]);
    private static void idBakeProbe(Session current,LodNodeKey key,dev.farfield.lod.VoxelTile tile,long bakeNanos){
        try{
            if(tile.hasDetails()||tile.height()!=16||tile.cellSize()!=1){ID_PROBE[1].increment();return;}
            var store=current.idStore;if(store==null)return;
            long started=System.nanoTime();int[] window=ID_PROBE_WINDOW.get();
            int missing=store.window(key,window);var centre=store.get(key);
            long windowed=System.nanoTime();
            if(centre==null){ID_PROBE[11].increment();return;}
            var id=current.rebaker.bakeIds(key,window,current.idWorld.palette(),centre.noise(),current.nativeSky);
            long baked=System.nanoTime();
            ID_PROBE[0].increment();ID_PROBE[7].add(bakeNanos);ID_PROBE[8].add(windowed-started);ID_PROBE[9].add(baked-windowed);ID_PROBE[10].add(missing);
            if(id==null){ID_PROBE[2].increment();return;}
            var a=dev.farfield.lod.TileMesher.quads(tile);var b=dev.farfield.lod.TileMesher.quads(id);
            if(a.contentHash()==b.contentHash())ID_PROBE[3].increment();
            if(a.quadCount()==b.quadCount())ID_PROBE[4].increment();
            ID_PROBE[5].add(a.quadCount());ID_PROBE[6].add(b.quadCount());
            if(missing==0){ID_PROBE[12].increment();if(a.contentHash()==b.contentHash())ID_PROBE[13].increment();if(a.quadCount()==b.quadCount())ID_PROBE[14].increment();ID_PROBE[15].add(b.quadCount()-a.quadCount());}
        }catch(IOException|RuntimeException failure){FarField.LOGGER.debug("ID bake probe failed for {}",key,failure);}
    }
    private static String idBakeProbeStats(){
        var out=new StringBuilder();for(int i=0;i<ID_PROBE.length;i++)out.append(ID_PROBE_NAMES[i]).append('=').append(ID_PROBE[i].sum()).append(' ');
        return out.append(dev.farfield.client.facts.TerrainRebaker.idBakeStats()).toString();
    }
    private void bakeTask(TerrainTask task){
        task.current.sourceTimeline.mark(task.key,task.revision,dev.farfield.diagnostics.SourceTimeline.Stage.BAKE_STARTED);
        task.stage="BAKING";dev.farfield.diagnostics.DisplayTrace.mark(task.key,dev.farfield.diagnostics.DisplayTrace.Stage.BAKE_START);
        long started=PerformanceMetrics.start();
        try{
            if(task.current.cancelled){retireTask(task);return;}
            if(!task.current.activeRebuilds.current(task.key,task.revision)){discardSupersededRebuild(task);return;}
            if(dev.farfield.diagnostics.BakeRepeats.ENABLED)dev.farfield.diagnostics.BakeRepeats.record(task.key,task.revision,
                    task.previewOnly?dev.farfield.diagnostics.BakeRepeats.Kind.PREVIEW:task.live?dev.farfield.diagnostics.BakeRepeats.Kind.LIVE:dev.farfield.diagnostics.BakeRepeats.Kind.SAVED);
            dev.farfield.lod.VoxelTile tile;
            var measured=task.prepared;long allocatedBefore=THREADS.getCurrentThreadAllocatedBytes();
            boolean detail=detailWanted(task.key);if(!detail)detailSkipped.incrementAndGet();
            var kernelInput=task.kernelInput;task.kernelInput=null;
            long bakeStarted=System.nanoTime();
            try{tile=detail?(kernelInput!=null?task.prepared.bake(kernelInput):task.prepared.bake()):task.prepared.bakePreview();}
            catch(TerrainRebaker.ClientPreparationRequired overflow){
                // Too many native quads for a worker snapshot: prepare again on the client (compatibility path).
                task.prepared=null;task.clientScan=true;offthreadScanFallbacks.incrementAndGet();task.stage="WAITING_PREPARATION";
                complete(()->{if(task.current.cancelled||session!=task.current)retireTask(task);else readyBakes.addFirst(task);});
                return;
            }
            task.prepared=null;
            if(ID_BAKE_PROBE>0&&detail&&task.current.idStore!=null&&ID_BAKE_SEQUENCE.incrementAndGet()%ID_BAKE_PROBE==0)idBakeProbe(task.current,task.key,tile,System.nanoTime()-bakeStarted);
            var probeCores=task.probeCores;task.probeCores=null;
            if(probeCores!=null&&detail){
                long bakeNanos=System.nanoTime()-bakeStarted,idStarted=System.nanoTime();
                try{var id=task.current.rebaker.l0FromCores(task.key,probeCores,task.current.minY,task.current.height);
                    dev.farfield.client.facts.IdL0Probe.compare(tile,id,bakeNanos,System.nanoTime()-idStarted);}
                catch(RuntimeException failure){FarField.LOGGER.debug("ID L0 probe failed",failure);}
            }
            long bytes=task.factBytes()+snapshotBytes(tile);
            recordBakeMemory(new long[]{task.reservedWork,task.factBytes(),measured.estimatedWorkBytes(),measured.potentialQuads(),
                    THREADS.getCurrentThreadAllocatedBytes()-allocatedBefore,snapshotBytes(tile),task.directBake?1:0});
            // Only the immutable output and revision proof survive into commit/encoding.
            task.releaseFacts();bytes=snapshotBytes(tile);
            if(!task.lease.resize(bytes))throw new IllegalStateException("Baked terrain exceeds reserved snapshot budget");
            if(task.current.cancelled){retireTask(task);return;}
            if(!task.current.activeRebuilds.current(task.key,task.revision)){discardSupersededRebuild(task);return;}
            dev.farfield.diagnostics.DisplayTrace.mark(task.key,dev.farfield.diagnostics.DisplayTrace.Stage.BAKED);
            if(RELEASE_AFTER_BAKE)releaseLiveSlot(task);
            complete(()->{
                if(task.current.cancelled||session!=task.current){retireTask(task);return;}
                dev.farfield.diagnostics.DisplayTrace.mark(task.key,dev.farfield.diagnostics.DisplayTrace.Stage.CLIENT_BAKED);
                if(!handOffBaked(task,tile))return;
                task.stage="WAITING_COMMIT";task.bakedAt=System.nanoTime();readyRebuilds.addLast(new ReadyRebuild(task,tile,task.bakedAt));
                if(SHOW_BEFORE_COMMIT)showBaked(task.current,task.key,tile,task.bakedAt,true);task.current.sourceTimeline.mark(task.key,task.revision,dev.farfield.diagnostics.SourceTimeline.Stage.BAKED);dev.farfield.diagnostics.TargetTimeline.mark(task.key,dev.farfield.diagnostics.TargetTimeline.Event.BAKED);
            });
        }catch(Throwable failure){failTask(task,failure);}
        finally{task.current.activeBakes.decrementAndGet();PerformanceMetrics.end(PerformanceMetrics.Stage.REBAKE,started);}
    }

    /**
     * farfield.showBeforeCommit (default on). A baked section used to wait for its derived commit (parent tiles up to
     * the top level, then the transaction) before it was meshed; that serial pipeline held baked results for hundreds of
     * milliseconds under load. Now a baked section is meshed straight from memory and drawn as a preview resident: it
     * is never checkpointed or written to the geometry cache. The commit proceeds as before, and the mesh made from the
     * committed result replaces the preview by version, so what persists is unchanged.
     */
    private static final boolean SHOW_BEFORE_COMMIT=dev.farfield.client.ExecutionDefaults.enabled("farfield.showBeforeCommit");
    private final AtomicLong earlyShown=new AtomicLong(),earlyShowSkipped=new AtomicLong(),earlyShowNanos=new AtomicLong(),earlyMeshReused=new AtomicLong();
    /**
     * The mesh drawn before commit, kept for the mesh of the committed result: the committed leaf is the same tile
     * object, so its mesh is the same, and meshing it twice cost frame time while terrain fills in. Each entry is used
     * or dropped by the next mesh of its key; a bound covers results whose commit never meshes.
     */
    private record EarlyMesh(VoxelTile tile,RenderTile mesh,long keptAt){}
    private static final int EARLY_MESH_LIMIT=2048;private static final long EARLY_MESH_NANOS=2_000_000_000L;
    private final AtomicLong earlyShowNotVisible=new AtomicLong();
    /** Any thread. A full table first drops entries no commit claimed within two seconds (failed or superseded). */
    private static void keepEarlyMesh(Session current,LodNodeKey key,VoxelTile tile,RenderTile mesh){
        long now=System.nanoTime();
        if(current.earlyMeshes.size()>=EARLY_MESH_LIMIT)current.earlyMeshes.values().removeIf(entry->now-entry.keptAt()>EARLY_MESH_NANOS);
        if(current.earlyMeshes.size()<EARLY_MESH_LIMIT)current.earlyMeshes.put(key,new EarlyMesh(tile,mesh,now));
    }
    /** Diagnostics: committed sections drawn after their bake, and the summed bake-to-draw nanoseconds. */
    private long committedShown,committedShowNanos;
    /** Client thread: mesh a baked, not yet committed section and draw it unless a newer mesh owns the key. */
    /**
     * farfield.releaseAfterBake (default on): a live build gives back its in-flight slot once baked, so dispatch is no
     * longer paced by the derived commit. At most farfield.liveAwaitingCommit (1024) baked live results wait for it;
     * any more are drawn and left to the storage path, which rebuilds them from the stored sources.
     */
    /**
     * Client thread, for every baked result (terrain or known air) about to join the commit queue. A preview is drawn
     * and finished here. A live build gives back its in-flight slot; past the backlog limit it is drawn and left to
     * the storage path. False: the task is finished and must not be queued.
     */
    /**
     * Any thread: give back a live build's in-flight slot once. The bake worker does it as soon as the tile exists, so
     * dispatch no longer waits for the client thread to run the completion (which lags while frames are heavy).
     */
    private void releaseLiveSlot(TerrainTask task){
        synchronized(task){if(!task.liveDirect)return;task.liveDirect=false;}
        liveInFlight.decrementAndGet();
    }
    private boolean handOffBaked(TerrainTask task,VoxelTile tile){
        if(dev.farfield.client.facts.BakeRepeatProbe.ENABLED)dev.farfield.client.facts.BakeRepeatProbe.record(task.key,task.revision,task.live,tile.isKnownEmpty(),task.previewOnly);
        if(task.previewOnly){
            // Drawn, never stored: the complete or timed-out build of this view is the stored one.
            showBaked(task.current,task.key,tile,System.nanoTime(),false);previewOnlyBuilds.incrementAndGet();task.close();return false;
        }
        if(task.live&&RELEASE_AFTER_BAKE&&!task.awaiting){
            releaseLiveSlot(task);
            if(awaitingCommit.get()>=AWAITING_COMMIT_LIMIT){
                showBaked(task.current,task.key,tile,System.nanoTime(),false);commitsDeferred.incrementAndGet();if(dev.farfield.client.facts.BakeRepeatProbe.ENABLED)dev.farfield.client.facts.BakeRepeatProbe.dropped(task.key,task.revision);
                task.close();releaseRebuild(task,true);return false;
            }
            task.awaiting=true;awaitingCommit.incrementAndGet();
        }
        return true;
    }
    /** farfield.liveAssemblyPadKiB (default 1024, was 4096): capture budget reserved per live build beyond its cores. */
    private static final long LIVE_ASSEMBLY_PAD=Math.max(256,Long.getLong("farfield.liveAssemblyPadKiB",1024L))*1024;
    private static final boolean RELEASE_AFTER_BAKE=dev.farfield.client.ExecutionDefaults.enabled("farfield.releaseAfterBake");
    private static final int AWAITING_COMMIT_LIMIT=Math.max(1,Integer.getInteger("farfield.liveAwaitingCommit",1024));
    private final AtomicInteger awaitingCommit=new AtomicInteger();
    private final AtomicLong derivedDropped=new AtomicLong();
    private final AtomicLong previewOnlyBuilds=new AtomicLong(),commitsDeferred=new AtomicLong(),previewBusy=new AtomicLong(),liveTurns=new AtomicLong();
    /** Why each live dispatch loop stopped: 1 batch of 64, 2 in-flight cap, 3 queue empty, 4 CPU queue full, 5 capture budget, 6 admission, 7 rejected. */
    private final java.util.concurrent.atomic.AtomicLongArray liveStops=new java.util.concurrent.atomic.AtomicLongArray(8);
    private void showBaked(Session current,LodNodeKey key,VoxelTile tile,long bakedAt,boolean keep){
        if(session!=current||current.cancelled||tile.isKnownEmpty()||!wanted(current,key))return;
        // Only sections on screen and drawn by LOD gain from it; vanilla draws nearer ones, and off-screen ones can wait.
        if(!liveUrgent(key)){earlyShowNotVisible.incrementAndGet();return;}
        var lease=SnapshotLease.tryAcquire(meshBytes,Math.addExact(snapshotBytes(tile)*2,64L*1024));
        if(lease==null){earlyShowSkipped.incrementAndGet();return;}
        long version=current.sequence.incrementAndGet();current.versions.put(key,version);long submitted=System.nanoTime();
        boolean accepted=TerrainWorkExecutor.tryExecuteMesh(0,()->{
            RenderTile result=null;
            try{
                if(wanted(current,key)&&Objects.equals(current.versions.get(key),version)&&lease.resize(buildReservation(tile))){
                    result=build(current,key,tile,version,submitted,null);
                    if(keep)keepEarlyMesh(current,key,tile,result);dev.farfield.diagnostics.DisplayTrace.mark(key,dev.farfield.diagnostics.DisplayTrace.Stage.MESHED);
                }
            }catch(CancellationException stale){}
            catch(RuntimeException failure){FarField.LOGGER.debug("Early mesh failed for {}",key,failure);}
            RenderTile ready=result;
            complete(()->{
                try{
                    if(ready!=null&&session==current&&wanted(current,key)&&Objects.equals(current.versions.get(key),version)){
                        installingPreview=true;
                        try{putResident(key,ready);}finally{installingPreview=false;}
                        earlyShown.incrementAndGet();earlyShowNanos.addAndGet(System.nanoTime()-bakedAt);
                    }
                }finally{current.versions.remove(key,version);lease.close();}
            });
        });
        if(!accepted){current.versions.remove(key,version);lease.close();earlyShowSkipped.incrementAndGet();}
    }
    private TerrainTask pollReadyBake(){
        refreshRebuildPriorities();
        TerrainTask best=null;double score=Double.POSITIVE_INFINITY;long now=System.nanoTime();
        for(var task:readyBakes){
            // Old work receives an unbounded age override without interrupting a prepared model.
            double next=now-task.queuedAt>10_000_000_000L?-1e15+task.queuedAt/1e9:rebuildPriority(task.key);
            if(best==null||next<score){best=task;score=next;}
        }
        if(best!=null)readyBakes.remove(best);return best;
    }
    private void discardSupersededRebuild(TerrainTask task){
        task.current.supersededRebuilds.incrementAndGet();task.prepared=null;task.close();
        completeBackground(()->{if(session==task.current)releaseRebuild(task,true);});
    }
    /**
     * Client thread: release a closed rebuild. Only saved-source tasks hold a pendingRebakes slot; a live task shares
     * the key with them, so it must never free (and requeue as admitted) a saved-source rebuild still in flight.
     */
    private void releaseRebuild(TerrainTask task,boolean retry){
        if(task.live){if(retry)retryRebake(task.current,task.key);return;}
        if(retry)retryRebake(task.current,task.key,task.request);else pendingRebakes.remove(task.key);
    }
    private record ReadyRebuild(TerrainTask task,VoxelTile tile,long readyAt){}
    private void flushReadyRebuilds(){
        while(!readyRebuilds.isEmpty()){
            // A brief bounded window lets siblings share one ancestor update.
            // No idle-time credits: the oldest ready result still commits alone.
            if(!shuttingDown&&readyRebuilds.size()<REBAKE_BATCH_SIZE&&System.nanoTime()-readyRebuilds.getFirst().readyAt()<25_000_000L)return;
            var first=readyRebuilds.removeFirst();var current=first.task().current;
            var batch=new ArrayList<ReadyRebuild>();batch.add(first);
            while(batch.size()<REBAKE_BATCH_SIZE&&!readyRebuilds.isEmpty()&&readyRebuilds.getFirst().task().current==current)
                batch.add(readyRebuilds.removeFirst());
            // Leases remain charged through the single serial commit, including cancelled versions.
            submitEssential(()->{
                current.rebuildCommitBatches++;
                batch.forEach(r->r.task().stage="COMMITTING");rebakeJob(current,batch.stream().map(r->new BakedRebake(r.task().key,r.task().revision,r.tile(),r.task().request,r.task())).toList());
            });
        }
    }

    private void failTask(TerrainTask task,Throwable failure){
        FarField.LOGGER.warn("Terrain rebuild failed for {}",task.key,failure);task.close();
        completeBackground(()->{if(session==task.current)releaseRebuild(task,true);});
    }
    private void retireTask(TerrainTask task){task.prepared=null;task.close();}

    private TerrainTask admitTask(Session current,LodNodeKey key,long revision,boolean live,SnapshotLease lease){
        if(!current.activeRebuilds.tryAdmit(key,revision))return null;
        return new TerrainTask(current,key,revision,live,lease);
    }
    private final class TerrainTask implements AutoCloseable {
        final Session current;final LodNodeKey key;final long revision;final boolean live;final SnapshotLease lease;
        final long queuedAt=System.nanoTime();
        RebuildQueue.Request request;
        volatile boolean liveDirect;
        volatile long reservedWork;volatile boolean directBake;volatile long bakedAt;volatile boolean previewOnly,awaiting;
        volatile boolean clientScan;
        /** farfield.idL0Diff: this bake's cores, kept for the ID comparison. */
        volatile Map<LodNodeKey,dev.farfield.lod.facts.CoreSectionSource> probeCores;
        volatile String stage="WAITING_PREPARATION";
        final java.util.concurrent.atomic.AtomicBoolean closed=new java.util.concurrent.atomic.AtomicBoolean();
        volatile TerrainRebaker.KernelInput kernelInput;volatile dev.farfield.lod.facts.SourceNeighborhood source;volatile WorldSectionFacts facts;volatile dev.farfield.lod.facts.SharedFactBudget.Lease shared;TerrainRebaker.PreparedBake prepared;VoxelTile knownAir;
        volatile WorldFactsStorage.RebuildRead sourceRead;
        long factBytes(){if(facts==null)return 0;if(shared==null)return facts.estimatedBytes();long bytes=facts.estimatedBytes();var seen=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<dev.farfield.lod.facts.FactPage,Boolean>());for(var page:facts.pages())if(seen.add(page))bytes-=page.estimatedBytes();return bytes;}
        TerrainTask(Session current,LodNodeKey key,long revision,boolean live,SnapshotLease lease){
            this.current=current;this.key=key;this.revision=revision;this.live=live;this.lease=lease;current.inFlight.incrementAndGet();current.terrainTasks.add(this);
            current.sourceTimeline.mark(key,revision,dev.farfield.diagnostics.SourceTimeline.Stage.INPUT_READY);dev.farfield.diagnostics.TargetTimeline.mark(key,dev.farfield.diagnostics.TargetTimeline.Event.FACTS_READ);
        }
        void releaseFacts(){sourceRead=null;source=null;facts=null;var held=shared;shared=null;if(held!=null)held.close();}
        @Override public void close(){
            if(!closed.compareAndSet(false,true))return;
            current.activeRebuilds.complete(key,revision);
            releaseFacts();lease.close();current.terrainTasks.remove(this);current.inFlight.decrementAndGet();
            releaseLiveSlot(this);
            if(awaiting)awaitingCommit.decrementAndGet();
            if(current.cancelled)submitEssential(()->{});
        }
    }

    static void sortKeysByDistance(List<LodNodeKey> keys,double rx,double ry,double rz){
        if(!Double.isFinite(rx)||!Double.isFinite(ry)||!Double.isFinite(rz))throw new IllegalArgumentException("Position must be finite");
        if(keys==null||keys.size()<=1)return;
        int n=keys.size();
        long[] order=new long[n];
        LodNodeKey[] src=keys.toArray(LodNodeKey[]::new);
        for(int i=0;i<n;i++){
            LodNodeKey k=src[i];
            double d2=LodNodeKey.distanceSquaredToFinite(k.level(),k.x(),k.y(),k.z(),rx,ry,rz);
            float f=d2<=0.0?0f:(d2>=Float.MAX_VALUE?Float.MAX_VALUE:(float)d2);
            order[i]=(((long)Float.floatToRawIntBits(f))<<32)|(i&0xFFFF_FFFFL);
        }
        if(n>=4096)Arrays.parallelSort(order);
        else Arrays.sort(order);
        for(int i=0;i<n;i++)keys.set(i,src[(int)order[i]]);
    }

    /** Sort warm coarse keys descending by LOD level and ascending by squared distance to the camera. */
    private static void sortWarmCoarseKeys(List<LodNodeKey> keys,double rx,double ry,double rz){
        @SuppressWarnings("unchecked")
        ArrayList<LodNodeKey>[] buckets=new ArrayList[MAX_LEVEL+1];
        for(int i=0,n=keys.size();i<n;i++){
            LodNodeKey k=keys.get(i);
            int lvl=Math.clamp(k.level(),1,MAX_LEVEL);
            var b=buckets[lvl];
            if(b==null)buckets[lvl]=b=new ArrayList<>();
            b.add(k);
        }
        if(!Double.isFinite(rx)||!Double.isFinite(ry)||!Double.isFinite(rz))throw new IllegalArgumentException("Position must be finite");
        java.util.stream.IntStream.rangeClosed(1,MAX_LEVEL).parallel().forEach(lvl->{
            var b=buckets[lvl];
            if(b!=null&&b.size()>1)sortKeysByDistance(b,rx,ry,rz);
        });
        keys.clear();
        for(int lvl=MAX_LEVEL;lvl>=1;lvl--){
            var b=buckets[lvl];
            if(b!=null&&!b.isEmpty())keys.addAll(b);
        }
    }

    static List<LodNodeKey> capNearestWarmSources(
            List<LodNodeKey> raw,
            dev.farfield.lod.selection.StreamingWindow win,
            int limit) {
        if (raw == null || raw.isEmpty() || limit <= 0) return List.of();
        int n = raw.size();
        if (n <= limit || win == null) return raw;
        LodNodeKey[] keys = raw.toArray(new LodNodeKey[n]);
        double[] dists = new double[n];
        double wx = win.x(), wy = win.y(), wz = win.z();
        if (!Double.isFinite(wx) || !Double.isFinite(wy) || !Double.isFinite(wz))
            throw new IllegalArgumentException("Position must be finite");
        for (int i = 0; i < n; i++) {
            LodNodeKey key = keys[i];
            dists[i] = LodNodeKey.distanceSquaredToFinite(key.level(), key.x(), key.y(), key.z(), wx, wy, wz);
        }
        int lo = 0, hi = n - 1, k = limit - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (compareWarmKey(dists[mid], keys[mid], dists[lo], keys[lo]) < 0) swapWarmKey(keys, dists, lo, mid);
            if (compareWarmKey(dists[hi], keys[hi], dists[lo], keys[lo]) < 0) swapWarmKey(keys, dists, lo, hi);
            if (compareWarmKey(dists[hi], keys[hi], dists[mid], keys[mid]) < 0) swapWarmKey(keys, dists, mid, hi);
            double pd = dists[mid];
            LodNodeKey pk = keys[mid];
            int lt = lo, gt = hi, i = lo;
            while (i <= gt) {
                int cmp = compareWarmKey(dists[i], keys[i], pd, pk);
                if (cmp < 0) swapWarmKey(keys, dists, lt++, i++);
                else if (cmp > 0) swapWarmKey(keys, dists, i, gt--);
                else i++;
            }
            if (k < lt) hi = lt - 1;
            else if (k > gt) lo = gt + 1;
            else break;
        }
        return Arrays.asList(Arrays.copyOf(keys, limit));
    }

    private static int compareWarmKey(double d1, LodNodeKey k1, double d2, LodNodeKey k2) {
        int c = Double.compare(d1, d2);
        if (c != 0) return c;
        c = Integer.compare(k1.level(), k2.level());
        if (c != 0) return c;
        c = Integer.compare(k1.x(), k2.x());
        if (c != 0) return c;
        c = Integer.compare(k1.y(), k2.y());
        return c != 0 ? c : Integer.compare(k1.z(), k2.z());
    }

    private static void swapWarmKey(LodNodeKey[] keys, double[] dists, int i, int j) {
        if (i == j) return;
        LodNodeKey tk = keys[i]; keys[i] = keys[j]; keys[j] = tk;
        double td = dists[i]; dists[i] = dists[j]; dists[j] = td;
    }

    record WarmL0Partition(List<LodNodeKey> diskOwners, List<LodNodeKey> emptyOwners, List<LodNodeKey> partialAirLeaves) {}

    /** Deduplicate warm L0 owners and collapse full-empty 2x2x2 groups on the background worker. */
    static WarmL0Partition partitionWarmL0Owners(
            List<LodNodeKey> warmL0,
            java.util.function.Predicate<LodNodeKey> isKnownAir,
            int minY,
            int height) {
        if (warmL0.isEmpty()) return new WarmL0Partition(List.of(), List.of(), List.of());
        boolean[] flags = new boolean[warmL0.size()];
        for (int i = 0; i < flags.length; i++) flags[i] = isKnownAir.test(warmL0.get(i));
        return partitionWarmL0Owners(warmL0, flags, minY, height);
    }

    /** Batch-flag variant of {@link #partitionWarmL0Owners(List, java.util.function.Predicate, int, int)}. */
    static WarmL0Partition partitionWarmL0Owners(
            List<LodNodeKey> warmL0,
            boolean[] knownAirFlags,
            int minY,
            int height) {
        if (warmL0.isEmpty()) return new WarmL0Partition(List.of(), List.of(), List.of());
        int ownerEst = Math.max(16, warmL0.size() / 8);
        var diskOwners = new ArrayList<LodNodeKey>(ownerEst);
        var seenDisk = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(ownerEst);
        var nonAirOwners = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(Math.max(16, warmL0.size() / 16));
        var airMasks = new it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap(ownerEst);
        var airOwnerKeys = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<LodNodeKey>(ownerEst);
        HashSet<LodNodeKey> unpackedSeenDisk = null;
        HashSet<LodNodeKey> unpackedNonAirOwners = null;
        HashMap<LodNodeKey, Byte> unpackedAirMasks = null;
        var airLeaves = new ArrayList<LodNodeKey>();
        for (int i = 0, n = warmL0.size(); i < n; i++) {
            var k = warmL0.get(i);
            var owner = dev.farfield.lod.MeshGroups.owner(k);
            long op = owner.packed();
            if (knownAirFlags[i]) {
                int bit = 1 << dev.farfield.lod.MeshGroups.octant(k);
                if (op != LodNodeKey.UNPACKED) {
                    airMasks.put(op, (byte) ((airMasks.get(op) & 0xff) | bit));
                    airOwnerKeys.putIfAbsent(op, owner);
                } else {
                    if (unpackedAirMasks == null) unpackedAirMasks = new HashMap<>();
                    unpackedAirMasks.merge(owner, (byte) bit, (a, b) -> (byte) ((a & 0xff) | (b & 0xff)));
                }
                airLeaves.add(k);
            } else {
                if (op != LodNodeKey.UNPACKED) {
                    nonAirOwners.add(op);
                    if (seenDisk.add(op)) diskOwners.add(owner);
                } else {
                    if (unpackedNonAirOwners == null) unpackedNonAirOwners = new HashSet<>();
                    unpackedNonAirOwners.add(owner);
                    if (unpackedSeenDisk == null) unpackedSeenDisk = new HashSet<>();
                    if (unpackedSeenDisk.add(owner)) diskOwners.add(owner);
                }
            }
        }
        int minSecY = minY >> 4, maxSecY = (minY + height) >> 4;
        var emptyOwners = new ArrayList<LodNodeKey>();
        var fullEmptyPacked = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        HashSet<LodNodeKey> unpackedFullEmpty = null;
        for (var entry : airMasks.long2ByteEntrySet()) {
            long op = entry.getLongKey();
            if (nonAirOwners.contains(op)) continue;
            var owner = airOwnerKeys.get(op);
            int oy = owner.y();
            int extMask = 0;
            if (oy < minSecY || oy >= maxSecY) extMask |= 0x33;
            if (oy + 1 < minSecY || oy + 1 >= maxSecY) extMask |= 0xCC;
            if ((((entry.getByteValue() & 0xff) | extMask) & 0xff) == 0xff) {
                fullEmptyPacked.add(op);
                emptyOwners.add(owner);
            }
        }
        if (unpackedAirMasks != null) {
            for (var entry : unpackedAirMasks.entrySet()) {
                var owner = entry.getKey();
                if (unpackedNonAirOwners != null && unpackedNonAirOwners.contains(owner)) continue;
                int oy = owner.y();
                int extMask = 0;
                if (oy < minSecY || oy >= maxSecY) extMask |= 0x33;
                if (oy + 1 < minSecY || oy + 1 >= maxSecY) extMask |= 0xCC;
                if ((((entry.getValue() & 0xff) | extMask) & 0xff) == 0xff) {
                    if (unpackedFullEmpty == null) unpackedFullEmpty = new HashSet<>();
                    unpackedFullEmpty.add(owner);
                    emptyOwners.add(owner);
                }
            }
        }
        var partialAirLeaves = new ArrayList<LodNodeKey>();
        for (int i = 0, n = airLeaves.size(); i < n; i++) {
            var k = airLeaves.get(i);
            var owner = dev.farfield.lod.MeshGroups.owner(k);
            long op = owner.packed();
            if (op != LodNodeKey.UNPACKED) {
                if (!nonAirOwners.contains(op) && !fullEmptyPacked.contains(op)) {
                    partialAirLeaves.add(k);
                    if (owner.equals(k) && seenDisk.add(op)) diskOwners.add(owner);
                }
            } else {
                boolean isNonAir = unpackedNonAirOwners != null && unpackedNonAirOwners.contains(owner);
                boolean isFullEmpty = unpackedFullEmpty != null && unpackedFullEmpty.contains(owner);
                if (!isNonAir && !isFullEmpty) {
                    partialAirLeaves.add(k);
                    if (owner.equals(k)) {
                        if (unpackedSeenDisk == null) unpackedSeenDisk = new HashSet<>();
                        if (unpackedSeenDisk.add(owner)) diskOwners.add(owner);
                    }
                }
            }
        }
        return new WarmL0Partition(diskOwners, emptyOwners, partialAirLeaves);
    }

    /** Scan source metadata incrementally. Existing valid derived leaves need no client-thread rebake. */
    private void pumpFactsIndex(){
        if(factsPriorityRescan&&!factsIndexQueued&&session!=null){
            factsPriorityRescan=false;factsIndexReady=false;session.factsScanEpoch=-1;nextFactsIndexTick=ticks;
            refreshRebuildPriorities();
        }
        if(factsRecheckNeeded&&factsIndexReady&&!factsIndexQueued&&rebakeKeys.size()+pendingRebakes.size()<8192&&session!=null){
            factsRecheckNeeded=false;factsIndexReady=false;session.factsScanEpoch=-1;nextFactsIndexTick=ticks;
        }
        // Finish the bounded metadata scan even when the bake queue is full: later spatial
        // stripes may contain the visible holes. Admission below retains only the best window.
        if(factsIndexTurns>0&&!hotLoading&&!factsIndexQueued&&!factsIndexReady&&ticks>=nextFactsIndexTick)queueFactsIndex();
    }
    private void queueFactsIndex(){
        var current=session;var requested=window;long epoch=windowEpoch;
        var screen=renderer.residencyView();
        if(current==null||requested==null)return;
        factsIndexTurns--;factsIndexQueued=true;
        long queued=PerformanceMetrics.start();
        // Only one bounded metadata page is outstanding. Discovery must not sit
        // behind sixteen ordinary geometry jobs before it can reveal rebuilds.
        // Required commits retain FIFO order and every owner turn still services
        // remote facts, geometry reads and writeback after this small scan.
        submitEssential(()->{
            PerformanceMetrics.end(PerformanceMetrics.Stage.FACTS_INDEX_WAIT,queued);
            long started=PerformanceMetrics.start();
            try{
                if(current.cancelled||current.epoch!=epoch){completeBackground(()->{if(session==current)factsIndexQueued=false;});return;}
                if(current.factsScanEpoch!=epoch){
                    if(current.factsScan!=null)current.factsScan.close();
                    current.factsScan=current.facts.openWindowScan(requested,false);current.factsScanEpoch=epoch;
                }
                // Batch cheap metadata pages within 2 ms / 1024 keys instead of
                // paying a client tick and queue wakeup for every 256 sources.
                // Stamp checks are inside the budget; the last page is bounded.
                if(dev.farfield.lod.ids.IdSource.DIRECT_L0)ensureIdStore(current);
                if(tryRestoreIdFactsWarm(current)&&!current.idWarmWorldFailed&&dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage()&&dev.farfield.lod.ids.IdSource.DIRECT_L0){
                    boolean worldReady;synchronized(current.idWarmLock){worldReady=current.idWarmRestored;}
                    if(!worldReady&&!current.idWarmLoadFuture.isDone()){
                        // Keep the serial I/O owner unblocked while background Zstd warm render restore finishes.
                        completeBackground(()->{if(session==current){factsIndexQueued=false;nextFactsIndexTick=ticks+1;}});
                        return;
                    }
                    if(worldReady){
                        if(current.idWarmIndexedEpoch!=epoch){
                            current.idWarmIndexedEpoch=epoch;
                            StreamingWindow prevCoarse=current.idWarmCoarseWindow;
                            boolean incrementalCoarse=prevCoarse!=null
                                    &&prevCoarse.distanceChunks()==requested.distanceChunks()
                                    &&prevCoarse.maxLevel()==requested.maxLevel();
                            var warmCoarse=new ArrayList<LodNodeKey>();
                            var emptyCoarseList=new ArrayList<LodNodeKey>();
                            current.idWorld.collectAndPartitionWarmCoarseKeys(
                                    pk->requested.includesPacked(pk)&&(!incrementalCoarse||!prevCoarse.includesPacked(pk)),
                                    k->requested.includes(k)&&(!incrementalCoarse||!prevCoarse.includes(k)),
                                    current.minY,current.height,true,warmCoarse,emptyCoarseList);
                            var delta=current.drainWarmDelta(requested);
                            if(!delta.isEmpty())current.idFill.addAll(delta);
                            if(warmCoarse.size()>1)sortWarmCoarseKeys(warmCoarse,requested.x(),requested.y(),requested.z());
                            if(!current.cancelled&&current.epoch==epoch){
                                if(!warmCoarse.isEmpty())current.idAdvertised.addAll(warmCoarse);
                                if(!emptyCoarseList.isEmpty())current.idAdvertised.addAll(emptyCoarseList);
                            }
                            var deltaCoarseDisk=new ArrayList<LodNodeKey>();
                            var deltaL0Disk=new ArrayList<LodNodeKey>();
                            if(!delta.isEmpty()){
                                if(OWNER_ONLY_L0){
                                    var seenDelta=new LinkedHashSet<LodNodeKey>(delta.size());
                                    for(var k:delta){
                                        var d=k.level()==0?dev.farfield.lod.MeshGroups.owner(k):k;
                                        if(seenDelta.add(d)){
                                            if(d.level()>0)deltaCoarseDisk.add(d);else deltaL0Disk.add(d);
                                        }
                                    }
                                }else{
                                    for(var k:delta){if(k.level()>0)deltaCoarseDisk.add(k);else deltaL0Disk.add(k);}
                                }
                            }
                            final long drvVer=current.idStoreGeneration;
                            completePriority(()->{
                                if(session!=current)return;factsIndexQueued=false;
                                if(windowEpoch!=epoch)return;
                                if(!incrementalCoarse){
                                    pendingWarmCoarseKeys.clear();
                                    pendingWarmL0DiskKeys.clear();
                                    pendingWarmSourceKeys.clear();
                                    pendingWarmEmptyCoarse.clear();
                                    pendingWarmEmptyL0Owners.clear();
                                    pendingWarmEmptyL0.clear();
                                }
                                pendingWarmEmptyVersion=drvVer;
                                if(!warmCoarse.isEmpty()||!emptyCoarseList.isEmpty()){
                                    current.idFillRepaired+=warmCoarse.size()+emptyCoarseList.size();
                                    if(!warmCoarse.isEmpty())pendingWarmCoarseKeys.addAll(warmCoarse);
                                    if(!emptyCoarseList.isEmpty())pendingWarmEmptyCoarse.addAll(emptyCoarseList);
                                }
                                current.idWarmCoarseWindow=requested;
                                if(!delta.isEmpty()){
                                    pendingWarmSourceKeys.addAll(delta);
                                    if(!deltaCoarseDisk.isEmpty())pendingWarmCoarseKeys.addAll(deltaCoarseDisk);
                                    if(!deltaL0Disk.isEmpty())pendingWarmL0DiskKeys.addAll(deltaL0Disk);
                                }
                                if("miss".equals(hotSnapshotRoute)||"pending".equals(hotSnapshotRoute))hotSnapshotRoute="hot-id-warm";
                                factsIndexReady=true;nextFactsIndexTick=ticks;
                            });
                            current.inFlight.incrementAndGet();
                            ID_WARM_IO.execute(()->{
                                try{
                                    if(current.cancelled||current.idWarmIndexedEpoch!=epoch)return;
                                    StreamingWindow prevL0=current.idWarmL0Window;
                                    boolean incrementalL0=prevL0!=null
                                            &&prevL0.distanceChunks()==requested.distanceChunks()
                                            &&prevL0.maxLevel()==requested.maxLevel();
                                    var warmL0Raw=new ArrayList<LodNodeKey>();
                                    current.idWorld.collectWarmL0Keys(
                                            pk->requested.includesPacked(pk)&&(!incrementalL0||!prevL0.includesPacked(pk)),
                                            k->requested.includes(k)&&(!incrementalL0||!prevL0.includes(k)),warmL0Raw);
                                    if(current.cancelled||current.idWarmIndexedEpoch!=epoch)return;
                                    if(warmL0Raw.isEmpty()){current.idWarmL0Window=requested;return;}
                                    boolean[] warmL0AirFlags=current.facts.inMemoryKnownAirFlags(warmL0Raw);
                                    List<LodNodeKey> warmL0Disk;
                                    List<LodNodeKey> warmL0EmptyOwners;
                                    List<LodNodeKey> warmL0Air;
                                    if(OWNER_ONLY_L0){
                                        var partitioned=partitionWarmL0Owners(warmL0Raw,warmL0AirFlags,current.minY,current.height);
                                        warmL0Disk=new ArrayList<>(partitioned.diskOwners());
                                        warmL0EmptyOwners=new ArrayList<>(partitioned.emptyOwners());
                                        warmL0Air=partitioned.partialAirLeaves();
                                    }else if(dev.farfield.lod.MeshGroups.ENABLED){
                                        warmL0Disk=new ArrayList<>(warmL0Raw.size());
                                        warmL0EmptyOwners=List.of();
                                        warmL0Air=new ArrayList<>();
                                        for(int i=0,n=warmL0Raw.size();i<n;i++){
                                            var k=warmL0Raw.get(i);
                                            if(warmL0AirFlags[i]){
                                                if(dev.farfield.lod.MeshGroups.isOwner(k))warmL0Disk.add(k);
                                                warmL0Air.add(k);
                                            }else warmL0Disk.add(k);
                                        }
                                    }else{
                                        warmL0Disk=new ArrayList<>(warmL0Raw);
                                        warmL0EmptyOwners=List.of();
                                        warmL0Air=List.of();
                                    }
                                    double rx=requested.x(),ry=requested.y(),rz=requested.z();
                                    if(warmL0Disk.size()>1)sortKeysByDistance(warmL0Disk,rx,ry,rz);
                                    if(warmL0EmptyOwners.size()>1)sortKeysByDistance(warmL0EmptyOwners,rx,ry,rz);
                                    var warmSourceKeys=capNearestWarmSources(warmL0Raw,requested,dev.farfield.lod.selection.StreamingWindow.MAX_DISK_KNOWN_NODES);
                                    if(current.cancelled||current.idWarmIndexedEpoch!=epoch)return;
                                    submitEssential(()->{
                                        if(current.cancelled||current.idWarmIndexedEpoch!=epoch)return;
                                        boolean surfacesChanged=false;
                                        for(int i=0,n=warmL0Raw.size();i<n;i++)surfacesChanged|=current.surfaceIndex.update(warmL0Raw.get(i),!warmL0AirFlags[i]);
                                        current.surfaceHintsDirty|=surfacesChanged;flushSurfaceHints(current);
                                    });
                                    complete(()->{
                                        if(session!=current||current.cancelled||windowEpoch!=epoch)return;
                                        current.idWarmL0Window=requested;
                                        if(!warmSourceKeys.isEmpty())pendingWarmSourceKeys.addAll(warmSourceKeys);
                                        if(!warmL0Disk.isEmpty())pendingWarmL0DiskKeys.addAll(warmL0Disk);
                                        if(!warmL0EmptyOwners.isEmpty())pendingWarmEmptyL0Owners.addAll(warmL0EmptyOwners);
                                        if(!warmL0Air.isEmpty())pendingWarmEmptyL0.addAll(warmL0Air);
                                    });
                                }finally{
                                    current.inFlight.decrementAndGet();
                                    if(current.cancelled)submitEssential(()->{});
                                }
                            });
                        }else{
                            complete(()->{if(session==current){factsIndexQueued=false;factsIndexReady=true;nextFactsIndexTick=ticks;}});
                        }
                        return;
                    }
                }
                boolean done;long scanStarted=System.nanoTime();
                var discovered=new ArrayList<LodNodeKey>(1024);var missing=new ArrayList<LodNodeKey>();var existing=new ArrayList<LodNodeKey>();
                var readyL0=dev.farfield.lod.ids.IdSource.DIRECT_L0?new ArrayList<LodNodeKey>(1024):null;int scanned=0;boolean surfacesChanged=false;
                do{
                    done=current.factsScan.advance(256);scanned+=256;
                    var batch=current.factsScan.batchKeys();
                    prefetchL0Checks(current,batch);
                    for(var key:batch){
                        discovered.add(key);
                        boolean cached=dev.farfield.lod.ids.IdSource.DIRECT_L0&&key.level()==0
                                ?(current.facts.hasKnownAirProof(key)||idStoreContains(current,key))
                                :current.storage.contains(key);
                        if(cached&&readyL0!=null){
                            if(OWNER_ONLY_L0){
                                var owner=dev.farfield.lod.MeshGroups.owner(key);
                                if(!current.facts.hasInMemoryKnownAirProof(key)||owner.equals(key))readyL0.add(owner);
                            }else if(!dev.farfield.lod.MeshGroups.ENABLED||!current.facts.hasInMemoryKnownAirProof(key)||dev.farfield.lod.MeshGroups.isOwner(key))
                                readyL0.add(key);
                        }
                        if(ID_COARSE_DIRECT&&current.idWorld!=null&&key.level()==0&&!current.idWorld.hasSection(key))current.idFill.add(key);
                        if(!CACHE_REPLAY&&!cached)missing.add(key);
                        // Broad geometry discovery shells deliberately omit some fine records.
                        // Source metadata may reveal them even after their parent's gap closes.
                        if(cached&&screen!=null&&screen.visible(key)&&screen.refine(key.parent())){
                            if(!OWNER_ONLY_L0||key.level()!=0)existing.add(key);
                            else if(!current.facts.hasInMemoryKnownAirProof(key)||dev.farfield.lod.MeshGroups.isOwner(key))existing.add(dev.farfield.lod.MeshGroups.owner(key));
                        }
                        surfacesChanged|=current.surfaceIndex.update(key,!current.facts.hasKnownAirProof(key));
                    }
                }while(!done&&scanned<1024&&System.nanoTime()-scanStarted<2_000_000L);
                current.surfaceHintsDirty|=surfacesChanged;flushSurfaceHints(current);
                boolean scanDone=done;
                complete(()->{
                    if(session!=current)return;factsIndexQueued=false;
                    if(windowEpoch!=epoch)return;
                    addSourceKeys(discovered);factsIndexReady=scanDone;nextFactsIndexTick=ticks;
                    if(readyL0!=null&&!readyL0.isEmpty())addDiskKeys(readyL0);
                    addDiskKeys(existing);if(!gpuDrivenActive())for(var key:existing)offerVisibleGeometry(key);
                    for(var key:missing)if(!pendingRebakes.contains(key)&&!offerRankedRepair(key,16384))factsRecheckNeeded=true;
                    dev.farfield.diagnostics.TargetTimeline.markAll(missing,dev.farfield.diagnostics.TargetTimeline.Event.REBUILD_QUEUED);
                });
            }catch(IOException|RuntimeException error){
                FarField.LOGGER.warn("Cannot index saved world facts; retrying",error);current.factsScanEpoch=-1;
                completeBackground(()->{if(session==current){factsIndexQueued=false;nextFactsIndexTick=ticks+100;}});
            }finally{PerformanceMetrics.end(PerformanceMetrics.Stage.FACTS_INDEX,started);}
        });
    }

    /** I/O owner publishes immutable metadata; neither native world state nor source payloads cross threads. */
    private void publishSurfaceHints(Session current,Collection<LodNodeKey> keys)throws IOException{
        boolean changed=false;for(var key:keys)if(current.facts.contains(key))changed|=current.surfaceIndex.update(key,!current.facts.hasKnownAirProof(key));
        current.surfaceHintsDirty|=changed;flushSurfaceHints(current);
    }
    private void publishSurfaceHintsCores(Session current,List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> cores){
        boolean changed=false;for(var core:cores)changed|=current.surfaceIndex.update(core.key(),!core.source().hasKnownAirCore());
        current.surfaceHintsDirty|=changed;flushSurfaceHints(current);
    }
    private void flushSurfaceHints(Session current){
        if(current.cancelled||!current.surfaceHintsDirty||liveTick<current.surfaceHintsAfter)return;
        current.surfaceHintsDirty=false;current.surfaceHintsAfter=liveTick+5;
        var hints=current.surfaceIndex.snapshot();completeBackground(()->{if(session==current){surfaceHints=hints;nextRebuildPriorityTick=0;}});
    }
    private void addSourceKeys(Collection<LodNodeKey> keys){
        if(!rebuildSourceCheckAfter.isEmpty())for(var key:keys)rebuildSourceCheckAfter.remove(key);
        knownFactKeys.addAll(keys);dev.farfield.diagnostics.TargetTimeline.markAll(keys,dev.farfield.diagnostics.TargetTimeline.Event.FACT_INDEXED);
    }

    /** Reads persisted source data on the I/O owner; shared preparation consumes the client budget. */
    /**
     * Frame callbacks only top up free slots from the head of the queue; the tick's pass walks the whole queue.
     * Thousands of deferred keys at the head made every frame retest them (a sixth of the render thread).
     */
    /**
     * farfield.edgeCoarse (default off): a remote coarse or preview node only partly inside the vanilla-loaded area is
     * still the fallback for its unloaded part. Refusing it left that part blank until every leaf was rebuilt, while
     * importRemote already keeps any locally reconstructed node and the readiness mask hides Sodium's sections.
     * Such a node also overlaps columns still being captured, so a capture while it waits for the I/O owner voids its
     * authority. That answers RETRY, not LOCAL_PRIORITY: the receiver acknowledges LOCAL_PRIORITY as delivered, and
     * near the player no coarser ancestor exists to cover the lost node.
     */
    private static final boolean EDGE_COARSE=Boolean.getBoolean("farfield.edgeCoarse");
    private static final int FRAME_REBAKE_SCAN=64;
    /**
     * farfield.rebakeAdmitPerCall: saved rebuilds admitted per admission call (default 32; was the commit batch size, 8). Calls come
     * once per frame or tick, so this, not the in-flight limit, set the post-intake rebuild rate.
     */
    private static final int REBAKE_ADMIT_PER_CALL=Math.clamp(Integer.getInteger("farfield.rebakeAdmitPerCall",32),1,256);
    /** Measurement only: compare every Nth saved L0 bake with the tile built from ID cells. */
    private static final int ID_L0_DIFF=Integer.getInteger("farfield.idL0Diff",0);
    private static final AtomicLong ID_L0_SEQUENCE=new AtomicLong();
    /** Diagnostics: rebake admission calls ended by [session/disk, ready bakes, in flight, empty queue, capture bytes,
     * nothing eligible, admitted calls, admitted keys] and keys skipped as [outside window, retry delay, already
     * pending, native pending, column pending]. */
    private final long[] rebakeGate=new long[13];private long rebakeOutsideDropped;
    private void rebakeSavedTerrain(boolean frame){
        var current=session;
        // Diagnostics (rebakeGate): which condition ended each call.
        if(current==null||diskUsage.overBudget()){rebakeGate[0]++;return;}
        if(readyBakes.size()>=REBAKE_PREFETCH_LIMIT/2){rebakeGate[1]++;return;}
        if(pendingRebakes.size()>=REBAKE_PREFETCH_LIMIT){rebakeGate[2]++;return;}
        if(rebakeKeys.isEmpty()){rebakeGate[3]++;return;}
        if(captureBytes.used()>captureBytes.limit()-32L*1024*1024){rebakeGate[4]++;return;}
        refreshRebuildPriorities();
        int available=Math.min(REBAKE_ADMIT_PER_CALL,REBAKE_PREFETCH_LIMIT-pendingRebakes.size());
        var outside=new ArrayList<LodNodeKey>();var alreadyReady=new ArrayList<LodNodeKey>();
        var selected=rebakeKeys.takeRequests(available,key->{
                    if(!window.includes(key)){rebakeGate[8]++;outside.add(key);return false;}
                    if(dev.farfield.lod.ids.IdSource.DIRECT_L0&&key.level()==0&&(diskKeys.contains(key)||dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)&&!refreshingResidents.contains(key)&&!detailForced.contains(key)){alreadyReady.add(key);return false;}
                    if(ticks<rebakeAfter.getLong(key)){rebakeGate[9]++;return false;}
                    if(pendingRebakes.contains(key)){rebakeGate[10]++;return false;}
                    if(hasNativePending(key)){rebakeGate[11]++;return false;}
                    if(pendingColumns.contains(ChunkPos.pack(key.x(),key.z()))){rebakeGate[12]++;return false;}
                    return true;},
                frame?FRAME_REBAKE_SCAN:2048);
        if(selected.isEmpty())rebakeGate[5]++;else{rebakeGate[6]++;rebakeGate[7]+=selected.size();}
        // As a window change would: a key outside the window leaves the queue instead of blocking its head.
        for(var key:outside){rebakeKeys.remove(key);rebakeOutsideDropped++;}
        for(var key:alreadyReady)rebakeKeys.remove(key);
        var forced=new HashSet<LodNodeKey>();for(var request:selected)if(detailForced.remove(request.key()))forced.add(request.key());
        for(var request:selected){var key=request.key();wakeRebuild(key);refreshRebuilds.remove(key);pendingRebakes.add(key);dev.farfield.diagnostics.TargetTimeline.mark(key,dev.farfield.diagnostics.TargetTimeline.Event.REBUILD_ADMITTED);}
        if(selected.isEmpty())return;
        // Geometry reads and completion wakeups can keep the ordinary queue full.
        // Already-admitted source keys get the same bounded I/O turns as read
        // continuations instead of waiting indefinitely for three ordinary slots.
        readContinuations.add(()->{
            // Decode the batch's source neighbourhoods together on decode helpers; the reads below hit the core cache.
            if(dev.farfield.lod.OwnerHelpers.ENABLED&&!current.cancelled&&!dev.farfield.lod.ids.IdSource.ENABLED){
                var centers=new ArrayList<LodNodeKey>(selected.size());
                for(var request:selected)if(wanted(current,request.key()))centers.add(request.key());
                try{current.facts.prefetchRebuildNeighborhoods(centers);}
                catch(IOException|RuntimeException failure){FarField.LOGGER.debug("Cannot prefetch rebuild sources",failure);}
            }
            for(var request:selected){var key=request.key();
                TerrainTask task=null;SnapshotLease inputLease=null;boolean dispatched=false,retry=false,readFailed=false;long started=PerformanceMetrics.start();
                try{
                    if(dev.farfield.lod.ids.IdSource.DIRECT_L0&&key.level()==0){
                        if(wanted(current,key)){
                            ensureIdStore(current);
                            long revision=current.facts.neighborhoodRevisionOf(key);
                            if(revision==0)current.remoteAuthority.columnChanged(key.x(),key.z());
                            else if(current.facts.hasKnownAirProof(key)){
                                var empty=prepareEmptyPublications(current,List.of(key));
                                if(empty.isEmpty())retry=true;
                                else{dispatched=true;complete(()->{if(session==current){pendingRebakes.remove(key);publishEmptyPublications(current,empty);}});}
                            }else if(!forced.contains(key)&&!idStoreNeighborhoodPending(current,key)
                                    &&current.geometry.contains(key,new RenderTile.CacheStamp(revision,derivedVersion(current,key)))){
                                visibleExistingGeometryDiscoveries++;dispatched=true;
                                complete(()->{if(session==current){pendingRebakes.remove(key);addDiskKeys(List.of(key));offerVisibleGeometry(key);}});
                            }else if(idStoreNeighborhoodPending(current,key)){
                                retry=true;
                            }else if(idStoreContains(current,key)){
                                inputLease=SnapshotLease.tryAcquire(captureBytes,4L*1024*1024);
                                if(inputLease==null)retry=true;
                                else{
                                    idSavedRoutes.incrementAndGet();
                                    task=admitTask(current,key,revision,false,inputLease);
                                    if(task==null){
                                        if(current.activeRebuilds.current(key,revision)){
                                            coalescedRebuildAdmissions.incrementAndGet();dispatched=true;
                                            completeBackground(()->{if(session==current)pendingRebakes.remove(key);});
                                        }else retry=true;
                                    }else{
                                        inputLease=null;task.request=request;task.stage="ID_BAKE";
                                        TerrainTask submitted=task;
                                        if(TerrainWorkExecutor.tryExecute(()->idBakeSaved(submitted))){dispatched=true;task=null;}
                                        else retry=true;
                                    }
                                }
                            }else current.remoteAuthority.columnChanged(key.x(),key.z());
                        }
                    }else if(wanted(current,key)&&!forced.contains(key)&&current.storage.contains(key)){
                        // Fine records outside the discovery shell may already be cached.
                        // Expose them instead of silently dropping the visible repair.
                        visibleExistingGeometryDiscoveries++;
                        complete(()->{if(session==current){addDiskKeys(List.of(key));offerVisibleGeometry(key);}});
                    }else if(wanted(current,key)&&(forced.contains(key)||!current.storage.contains(key))){
                        // Admit before decoding up to 27 bounded sources; shrink to actual ownership immediately.
                        inputLease=SnapshotLease.tryAcquire(captureBytes,36L*1024*1024);
                        if(inputLease==null)retry=true;
                        else{
                            // farfield.idSource: no payload to read; revision and air proof come from facts metadata, cells from the store.
                            boolean idRoute=dev.farfield.lod.ids.IdSource.ENABLED&&current.idStore!=null&&!current.idStoreFailed&&current.idStore.contains(key);
                            var snapshot=idRoute?Optional.<WorldFactsStorage.RebuildRead>empty():current.facts.snapshotRebuildNeighborhood(key);
                            if(idRoute){
                                long revision=current.facts.neighborhoodRevisionOf(key);idSavedRoutes.incrementAndGet();
                                if(revision==0)current.remoteAuthority.columnChanged(key.x(),key.z());
                                else if(current.facts.hasKnownAirProof(key)){
                                    var empty=prepareEmptyPublications(current,List.of(key));
                                    if(empty.isEmpty())retry=true;
                                    else {dispatched=true;complete(()->{if(session==current){pendingRebakes.remove(key);publishEmptyPublications(current,empty);}});}
                                }else{
                                    task=admitTask(current,key,revision,false,inputLease);
                                    if(task==null){
                                        if(current.activeRebuilds.current(key,revision)){
                                            coalescedRebuildAdmissions.incrementAndGet();dispatched=true;
                                            completeBackground(()->{if(session==current)pendingRebakes.remove(key);});
                                        }else retry=true;
                                    }else{
                                        inputLease=null;task.request=request;task.stage="ID_BAKE";
                                        TerrainTask submitted=task;
                                        if(TerrainWorkExecutor.tryExecute(()->idBakeSaved(submitted))){dispatched=true;task=null;}
                                        else retry=true;
                                    }
                                }
                            }
                            else if(snapshot.isEmpty())current.remoteAuthority.columnChanged(key.x(),key.z());
                            else{
                                var input=snapshot.get();
                                if(input.verified()&&input.source().hasKnownAirCore()){
                                    var empty=prepareEmptyPublications(current,List.of(key));
                                    if(empty.isEmpty())retry=true;
                                    else {dispatched=true;complete(()->{if(session==current){pendingRebakes.remove(key);publishEmptyPublications(current,empty);}});}
                                }else if(!inputLease.resize(input.estimatedBytes()+4L*1024*1024))retry=true;
                                else{
                                    task=admitTask(current,key,input.revision(),false,inputLease);
                                    if(task==null){
                                        if(current.activeRebuilds.current(key,input.revision())){
                                            coalescedRebuildAdmissions.incrementAndGet();dispatched=true;
                                            completeBackground(()->{if(session==current)pendingRebakes.remove(key);});
                                        }else retry=true;
                                    }else{
                                        inputLease=null;task.request=request;task.sourceRead=input;task.stage="WAITING_SOURCE_ASSEMBLY";
                                        TerrainTask submitted=task;
                                        // A direct bake must never run inline on the serial I/O owner.
                                        dev.farfield.diagnostics.DisplayTrace.mark(key,dev.farfield.diagnostics.DisplayTrace.Stage.STORAGE_READ,dev.farfield.diagnostics.DisplayTrace.ENABLED&&liveUrgent(key));
                                        if(TerrainWorkExecutor.tryExecute(()->assembleSavedTerrain(submitted))){dispatched=true;task=null;}
                                        else retry=true;
                                    }
                                }
                            }
                        }
                    }
                }catch(IOException|RuntimeException failure){current.remoteAuthority.columnChanged(key.x(),key.z());FarField.LOGGER.warn("Cannot read saved source neighborhood {}",key,failure);retry=true;readFailed=true;}
                finally{
                    if(inputLease!=null)inputLease.close();if(task!=null)task.close();
                    PerformanceMetrics.end(PerformanceMetrics.Stage.FACTS_READ,started);
                }
                if(!dispatched){boolean again=retry,slowRetry=readFailed;completeBackground(()->{
                    if(session!=current)return;pendingRebakes.remove(key);if(again){retryRebake(current,key,request);if(slowRetry)deferRebuild(key,ticks+100);}
                });}
            }
        });
        submit(()->{});
    }

    /** Pure assembly runs on the shared CPU service; only already-materialized legacy facts take the I/O fast path. */
    /** TERRAIN worker: prepare from published resources and bake here. False leaves the task to the client path. */
    /**
     * farfield.idBake (needs farfield.idStore): a live rebuild bakes straight from the ID section store
     * (TerrainRebaker#bakeIds over its 18³ window) instead of assembling the 27 cores and preparing the facts bake. Used
     * when the store holds at least as many of the 27 sections as the task's core neighbourhood (so it never sees less
     * than the facts bake would) and the appearance table resolves every state; otherwise the task continues as before.
     * The tile then takes the facts bake's path: the same commit, show and install.
     */
    static final boolean ID_BAKE=Boolean.getBoolean("farfield.idBake")||dev.farfield.lod.ids.IdSource.ENABLED;
    private static final boolean ID_DIRECT_MESH=dev.farfield.client.ExecutionDefaults.enabled("farfield.idDirectMesh");
    private final AtomicLong idLiveBakes=new AtomicLong(),idLiveNanos=new AtomicLong(),idLiveAbsent=new AtomicLong(),idLiveFewer=new AtomicLong(),
            idLiveNull=new AtomicLong(),idLiveDetail=new AtomicLong(),idLivePending=new AtomicLong(),idLiveRequeued=new AtomicLong(),
            idDirectL0Builds=new AtomicLong(),idDirectL0Nanos=new AtomicLong(),idDirectL0MissLoads=new AtomicLong(),idDirectL0MissPending=new AtomicLong(),
            idCoarseOnDemandLoads=new AtomicLong(),idCoarseOnDemandEmpty=new AtomicLong(),idCoarseOnDemandEnclosed=new AtomicLong(),idCoarseOnDemandPending=new AtomicLong(),idCoarseOnDemandNanos=new AtomicLong();
    private boolean tryIdBake(TerrainTask task){
        if(task.source==null)return false;
        return idBake(task,task.source.cores().size());
    }
    /**
     * farfield.idSource: a saved rebuild (no facts payload to read) bakes from the store on this worker; when it cannot
     * yet (a neighbour's store write pending, a state unresolved, the centre not stored) it goes back to the queue.
     */
    private void idBakeSaved(TerrainTask task){
        try{
            if(task.current.cancelled){retireTask(task);return;}
            if(!task.current.activeRebuilds.current(task.key,task.revision)){discardSupersededRebuild(task);return;}
            if(idBake(task,-1)){idSavedBakes.incrementAndGet();return;}
            idSavedRetries.incrementAndGet();task.close();
            completeBackground(()->{if(session==task.current)releaseRebuild(task,true);});
        }catch(Throwable failure){failTask(task,failure);}
    }
    private final AtomicLong idSavedBakes=new AtomicLong(),idSavedRetries=new AtomicLong(),idSavedRoutes=new AtomicLong();
    /** {@code sourceCores}: the facts neighbourhood's core count the store must match, or -1 when there is none to fall back to. */
    private boolean idBake(TerrainTask task,int sourceCores){
        var current=task.current;
        if(current.idStore==null&&!current.idStoreFailed)ensureIdStore(current);
        var store=current.idStore;
        if(store==null||current.idStoreFailed||current.idWorld==null)return false;
        if(!dev.farfield.lod.ids.IdSource.ENABLED&&!dev.farfield.client.ModelBakeMode.shared()&&detailWanted(task.key)){idLiveDetail.incrementAndGet();return false;}
        long started=System.nanoTime();
        try{
            if(idStoreNeighborhoodPending(current,task.key)){idLivePending.incrementAndGet();return false;}
            int[] window=ID_PROBE_WINDOW.get();
            var centre=sourceCores<0?store.faceWindow(task.key,window):store.get(task.key);
            if(centre==null){idLiveAbsent.incrementAndGet();return false;}
            if(sourceCores>=0&&27-store.window(task.key,window)<sourceCores){idLiveFewer.incrementAndGet();return false;}
            task.stage="ID_BAKE";
            if(dev.farfield.lod.ids.IdSource.DIRECT_L0)return finishIdDirectL0(task,window,centre.noise(),started);
            var tile=current.rebaker.bakeIds(task.key,window,current.idWorld.palette(),centre.noise(),current.nativeSky);
            if(tile==null){idLiveNull.incrementAndGet();return false;}
            idLiveBakes.incrementAndGet();idLiveNanos.addAndGet(System.nanoTime()-started);
            task.source=null;
            finishIdBake(task,tile);
            return true;
        }catch(IOException failure){FarField.LOGGER.debug("ID bake failed for {}",task.key,failure);return false;}
    }
    /** farfield.idDirectL0: mesh and publish the ID section directly without L0 RocksDerivedStorage writes. */
    private boolean finishIdDirectL0(TerrainTask task,int[] window,int[] noise,long bakeStarted){
        if(task.current.cancelled){retireTask(task);return true;}
        if(!task.current.activeRebuilds.current(task.key,task.revision)){discardSupersededRebuild(task);return true;}
        if(!wanted(task.current,task.key)){
            boolean savedTask=!task.live;task.releaseFacts();task.close();
            if(savedTask)completeBackground(()->{if(session==task.current)pendingRebakes.remove(task.key);});
            return true;
        }
        var buildLease=SnapshotLease.tryAcquire(meshBytes,4L*1024*1024);
        if(buildLease==null){
            task.current.meshDeferred.incrementAndGet();task.close();
            completeBackground(()->{if(session==task.current)releaseRebuild(task,true);});return true;
        }
        long buildStarted=System.nanoTime();
        long version=task.current.sequence.incrementAndGet();boolean versionRegistered=false;
        try{
            boolean preview=task.previewOnly;
            task.stage="ID_MESHING";
            task.current.versions.put(task.key,version);versionRegistered=true;
            var sourceAccepted=task.current.sourceTimeline.receipt(task.key,task.revision);
            java.util.function.BooleanSupplier cancelled=()->!wanted(task.current,task.key)||!Objects.equals(task.current.versions.get(task.key),version);
            RenderTile ready=buildIdSection(task.current,task.key,window,noise,version,buildStarted,sourceAccepted,buildLease,cancelled);
            if(ready==null){
                task.current.versions.remove(task.key,version);versionRegistered=false;
                idLiveNull.incrementAndGet();return false;
            }
            idLiveBakes.incrementAndGet();idLiveNanos.addAndGet(System.nanoTime()-bakeStarted);
            task.source=null;task.releaseFacts();
            dev.farfield.diagnostics.DisplayTrace.mark(task.key,dev.farfield.diagnostics.DisplayTrace.Stage.BAKED);
            if(RELEASE_AFTER_BAKE)releaseLiveSlot(task);
            long derivedVer=derivedVersion(task.current,task.key);
            if(!preview)ready=ready.withCacheStamp(task.revision,derivedVer);
            task.current.meshJobs.incrementAndGet();
            buildLease.resize(Math.max(1024L,meshBytes(ready)+64L*1024));
            task.lease.resize(1024L);
            dev.farfield.diagnostics.DisplayTrace.mark(task.key,dev.farfield.diagnostics.DisplayTrace.Stage.MESHED);
            if(!preview&&!dev.farfield.lod.MeshGroups.grouped(task.key))queueGeometrySave(task.current,ready,task.revision,derivedVer);
            if(!task.current.activeRebuilds.current(task.key,task.revision)){
                task.current.versions.remove(task.key,version);versionRegistered=false;
                discardSupersededRebuild(task);return true;
            }
            idDirectL0Builds.incrementAndGet();idDirectL0Nanos.addAndGet(System.nanoTime()-buildStarted);
            RenderTile publishTile=ready;boolean savedTask=!task.live;SnapshotLease heldLease=buildLease;buildLease=null;
            task.stage="WAITING_PUBLICATION";
            complete(()->{
                try{
                    if(task.current.cancelled||session!=task.current){retireTask(task);return;}
                    boolean currentRev=task.current.activeRebuilds.current(task.key,task.revision);
                    boolean keep=currentRev&&wanted(task.current,task.key)&&Objects.equals(task.current.versions.get(task.key),version);
                    task.close();
                    if(savedTask)pendingRebakes.remove(task.key);
                    if(!keep){if(savedTask&&!currentRev&&wanted(task.current,task.key))retryRebake(task.current,task.key);return;}
                    if(preview){
                        installingPreview=true;
                        try{putResident(task.key,publishTile);}finally{installingPreview=false;}
                        previewOnlyBuilds.incrementAndGet();
                    }else{
                        rebakeKeys.remove(task.key);wakeRebuild(task.key);refreshRebuilds.remove(task.key);
                        addDiskKeys(List.of(task.key));
                        putResident(task.key,publishTile);
                        failedLoads.remove(task.key);
                        rebakedSections++;committedShown++;committedShowNanos+=System.nanoTime()-buildStarted;
                        task.current.sourceTimeline.mark(task.key,task.revision,dev.farfield.diagnostics.SourceTimeline.Stage.BAKED);
                        dev.farfield.diagnostics.TargetTimeline.mark(task.key,dev.farfield.diagnostics.TargetTimeline.Event.BAKED);
                        dev.farfield.diagnostics.TargetTimeline.mark(task.key,dev.farfield.diagnostics.TargetTimeline.Event.COMMITTED);
                    }
                }finally{task.current.versions.remove(task.key,version);heldLease.close();}
            });
            return true;
        }catch(CancellationException stale){
            if(versionRegistered)task.current.versions.remove(task.key,version);
            task.current.staleJobs.incrementAndGet();task.close();
            completeBackground(()->{if(session==task.current)releaseRebuild(task,true);});
            return true;
        }catch(Throwable failure){
            if(versionRegistered)task.current.versions.remove(task.key,version);
            failTask(task,failure);
            return true;
        }finally{if(buildLease!=null)buildLease.close();}
    }
    /** The tail of bakeTask for an ID-baked tile: reservation, staleness checks, then the same hand-off to commit and show. */
    private void finishIdBake(TerrainTask task,dev.farfield.lod.VoxelTile tile){
        task.releaseFacts();
        if(!task.lease.resize(snapshotBytes(tile)))throw new IllegalStateException("Baked terrain exceeds reserved snapshot budget");
        if(task.current.cancelled){retireTask(task);return;}
        if(!task.current.activeRebuilds.current(task.key,task.revision)){discardSupersededRebuild(task);return;}
        dev.farfield.diagnostics.DisplayTrace.mark(task.key,dev.farfield.diagnostics.DisplayTrace.Stage.BAKED);
        if(RELEASE_AFTER_BAKE)releaseLiveSlot(task);
        complete(()->{
            if(task.current.cancelled||session!=task.current){retireTask(task);return;}
            dev.farfield.diagnostics.DisplayTrace.mark(task.key,dev.farfield.diagnostics.DisplayTrace.Stage.CLIENT_BAKED);
            if(!handOffBaked(task,tile))return;
            task.stage="WAITING_COMMIT";task.bakedAt=System.nanoTime();readyRebuilds.addLast(new ReadyRebuild(task,tile,task.bakedAt));
            if(SHOW_BEFORE_COMMIT)showBaked(task.current,task.key,tile,task.bakedAt,true);task.current.sourceTimeline.mark(task.key,task.revision,dev.farfield.diagnostics.SourceTimeline.Stage.BAKED);dev.farfield.diagnostics.TargetTimeline.mark(task.key,dev.farfield.diagnostics.TargetTimeline.Event.BAKED);
        });
    }
    private boolean tryDirectBake(TerrainTask task){
        var prepared=task.current.rebaker.prepareOffThread(task.facts);
        if(prepared==null){directMisses.incrementAndGet();return false;}
        long workBytes=task.factBytes()+prepared.estimatedWorkBytes();task.reservedWork=workBytes;
        if(workBytes>rebuildBytes.limit()||!task.lease.resizeIn(rebuildBytes,workBytes)){directMemoryFallbacks.incrementAndGet();return false;}
        task.directBake=true;
        task.prepared=prepared;task.stage="WAITING_BAKE";
        dev.farfield.diagnostics.TargetTimeline.mark(task.key,dev.farfield.diagnostics.TargetTimeline.Event.ASSEMBLED);dev.farfield.diagnostics.TargetTimeline.mark(task.key,dev.farfield.diagnostics.TargetTimeline.Event.BAKE_STARTED);
        task.current.activeBakes.incrementAndGet();directBakes.incrementAndGet();
        // farfield.gpuBake: the kernel runs on the GPU while this worker moves on; the bake resumes on a worker after.
        if(dev.farfield.client.render.VulkanBakeKernel.accepting()&&detailWanted(task.key)){
            var input=prepared.kernelInput();
            if(input!=null){
                task.kernelInput=input;task.stage="GPU_KERNEL";
                // The live slot bounds CPU work in flight; a GPU wait is bounded by farfield.gpuBakeInFlight and its lease.
                if(RELEASE_AFTER_BAKE)releaseLiveSlot(task);
                // Waiting holds only the facts and the kernel arrays; the bake's work reservation is taken again on resume.
                task.lease.resize(task.factBytes()+GPU_WAIT_BYTES);
                input.onDone(()->complete(()->{if(!resumeGpuBake(task))gpuResumed.addLast(task);}));
                dev.farfield.client.render.VulkanBakeKernel.submit(input);return true;
            }
        }
        bakeTask(task);return true;
    }
    private void assembleSavedTerrain(TerrainTask task){
        long started=PerformanceMetrics.start();
        try{
            if(task.current.cancelled){retireTask(task);return;}
            if(!task.current.activeRebuilds.current(task.key,task.revision)){discardSupersededRebuild(task);return;}
            var read=task.sourceRead;
            if(read!=null){
                task.stage="VALIDATING_SOURCE";
                try{task.source=read.verify();}
                catch(WorldFactsStorage.ValidationFailure invalid){
                    submitEssential(()->{if(!task.current.cancelled)try{task.current.facts.rejectValidation(invalid);}catch(IOException error){FarField.LOGGER.warn("Cannot reject corrupt source",error);}});
                    throw invalid;
                }
                task.sourceRead=null;
                var receipt=read.receipt();
                submitEssential(()->{if(!task.current.cancelled)try{task.current.facts.acceptVerified(receipt);}catch(IOException error){FarField.LOGGER.warn("Cannot remember validated source",error);}});
            }
            if(task.source.hasKnownAirCore()){
                if(dev.farfield.lod.ids.IdSource.DIRECT_L0&&task.key.level()==0){
                    task.source=null;task.releaseFacts();
                    long srcStamp=task.revision,drvVer=derivedVersion(task.current,task.key);
                    if(!task.lease.resize(4096))throw new IllegalStateException("Empty certificate exceeds reservation");
                    task.stage="WAITING_PUBLICATION";if(RELEASE_AFTER_BAKE)releaseLiveSlot(task);
                    boolean savedTask=!task.live;
                    complete(()->{
                        if(task.current.cancelled||session!=task.current){retireTask(task);return;}
                        boolean currentRev=task.current.activeRebuilds.current(task.key,task.revision);
                        task.close();
                        if(savedTask)pendingRebakes.remove(task.key);
                        if(!currentRev){if(savedTask&&wanted(task.current,task.key))retryRebake(task.current,task.key);return;}
                        if(wanted(task.current,task.key)){knownAirRebuilds++;rebakedSections++;rebakeKeys.remove(task.key);wakeRebuild(task.key);refreshRebuilds.remove(task.key);addDiskKeys(List.of(task.key));putEmptyResident(task.key,srcStamp,drvVer);failedLoads.remove(task.key);}
                    });return;
                }
                task.source=null;task.knownAir=VoxelTile.emptyBrick(task.key.x(),task.key.z(),task.key.originBlockY(),1);
                if(!task.lease.resize(snapshotBytes(task.knownAir)+1024))throw new IllegalStateException("Empty certificate exceeds reservation");
                task.stage="WAITING_COMMIT";if(RELEASE_AFTER_BAKE)releaseLiveSlot(task);complete(()->{
                    if(task.current.cancelled||session!=task.current){retireTask(task);return;}
                    if(!task.current.activeRebuilds.current(task.key,task.revision)){discardSupersededRebuild(task);return;}
                    knownAirRebuilds++;if(handOffBaked(task,task.knownAir))readyRebuilds.addLast(new ReadyRebuild(task,task.knownAir,System.nanoTime()));
                });return;
            }
            if(ID_BAKE&&task.liveDirect&&tryIdBake(task))return;
            if(dev.farfield.lod.ids.IdSource.ENABLED&&task.liveDirect&&task.source!=null&&task.source.presence()){
                // Presence only: nothing to assemble. Back to the queue until the store can serve it.
                idLiveRequeued.incrementAndGet();task.close();
                completeBackground(()->{if(session==task.current)releaseRebuild(task,true);});return;
            }
            task.stage="ASSEMBLING_SOURCE";
            long expandStarted=PerformanceMetrics.start();
            try{
                var pageCache=Boolean.parseBoolean(System.getProperty("farfield.sourcePageReuse","true"))?task.current.sourcePages:null;
                var deferred=DIRECT_BAKE_WINDOW?task.source.deferred(pageCache):null;
                task.facts=deferred!=null?deferred:task.source.assemble(pageCache);
            }finally{PerformanceMetrics.end(PerformanceMetrics.Stage.FACTS_EXPAND,expandStarted);}
            if(ID_L0_DIFF>0&&!task.source.cores().isEmpty()&&ID_L0_SEQUENCE.incrementAndGet()%ID_L0_DIFF==0)task.probeCores=task.source.cores();
            task.source=null;
            if(!task.lease.resize(task.facts.estimatedBytes()+512L*1024))throw new IllegalStateException("Assembled neighborhood exceeds reservation");
            task.shared=sharedFacts.acquire(task.facts,task.lease);
            if(task.facts.hasKnownAirCore()&&task.lease.resize(task.factBytes()+512L*1024)){
                task.knownAir=VoxelTile.emptyBrick(task.key.x(),task.key.z(),task.key.originBlockY(),1);
                if(!task.lease.resize(task.factBytes()+snapshotBytes(task.knownAir)))throw new IllegalStateException("Empty terrain exceeds reservation");
            }
            if(DIRECT_AIR&&task.knownAir!=null){
                // Empty terrain needs no preparation or bake; only the serial commit remains.
                var air=task.knownAir;task.knownAir=null;task.stage="WAITING_COMMIT";directAir.incrementAndGet();if(RELEASE_AFTER_BAKE)releaseLiveSlot(task);
                complete(()->{
                    if(task.current.cancelled||session!=task.current){retireTask(task);return;}
                    if(!task.current.activeRebuilds.current(task.key,task.revision)){discardSupersededRebuild(task);return;}
                    knownAirRebuilds++;if(handOffBaked(task,air))readyRebuilds.addLast(new ReadyRebuild(task,air,System.nanoTime()));
                    dev.farfield.diagnostics.TargetTimeline.mark(task.key,dev.farfield.diagnostics.TargetTimeline.Event.ASSEMBLED);dev.farfield.diagnostics.TargetTimeline.mark(task.key,dev.farfield.diagnostics.TargetTimeline.Event.BAKE_STARTED);dev.farfield.diagnostics.TargetTimeline.mark(task.key,dev.farfield.diagnostics.TargetTimeline.Event.BAKED);
                });
                return;
            }
            if(DIRECT_BAKE&&task.knownAir==null&&tryDirectBake(task))return;
            task.stage="WAITING_PREPARATION";
            complete(()->{
                if(task.current.cancelled||session!=task.current){retireTask(task);return;}
                if(!task.current.activeRebuilds.current(task.key,task.revision)){discardSupersededRebuild(task);return;}
                readyBakes.addLast(task);dev.farfield.diagnostics.TargetTimeline.mark(task.key,dev.farfield.diagnostics.TargetTimeline.Event.ASSEMBLED);
            });
        }catch(Throwable failure){failTask(task,failure);}
        finally{PerformanceMetrics.end(PerformanceMetrics.Stage.FACTS_ASSEMBLE,started);}
    }

    private void refreshRebuildPriorities(){
        long priorityStarted=PerformanceMetrics.start();
        try{
        boolean motionActive=motionPacingActive();
        rebakeKeys.prioritizeStep(motionActive?32:128,motionActive?100_000L:250_000L);
        long viewEpoch=renderer.residencyViewEpoch();
        // A turning camera changes the view every frame; follow it at most four times a second.
        long minPeriod=motionActive?20L:5L;
        if(ticks<lastRebuildPriorityTick+minPeriod||ticks<nextRebuildPriorityTick&&viewEpoch==rebuildPriorityView)return;
        rebuildPriorityView=viewEpoch;lastRebuildPriorityTick=ticks;nextRebuildPriorityTick=ticks+20;rebuildGroupPriorities.clear();
        // Ancestor probes are predominantly misses. Mix spatial hashes instead
        // of probing the JDK compact set's clustered modulo table on the client.
        rebuildDemandNodes=Collections.unmodifiableSet(new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<>(renderer.refinementSourceGaps()));
        rebuildDemandGroups=dev.farfield.client.cache.ColumnRecovery.rebuildGroups(rebuildDemandNodes);
        rebuildNativeReadiness=SodiumBridge.readinessSnapshot(Minecraft.getInstance().level);
        if(session!=null){
            var masks=new HashMap<Long,int[]>();
            for(long column:loaded){int x=ChunkPos.getX(column),z=ChunkPos.getZ(column);masks.put((long)x<<32|z&0xffffffffL,rebuildNativeReadiness.readySectionMasks(x,z,session.minY>>4));}
            var previous=liveNativeCoverage;
            liveNativeCoverage=new dev.farfield.lod.selection.NativeCoverage(session.minY>>4,masks);
            recoverNativeCoverage(previous,liveNativeCoverage);
        }
        rebakeKeys.beginPrioritize(this::rebuildPriority);
        }finally{PerformanceMetrics.end(PerformanceMetrics.Stage.REBUILD_PRIORITY,priorityStarted);}
    }
    /** Recover already captured sections after Sodium unloads them or its draw distance shrinks. */
    private void recoverNativeCoverage(dev.farfield.lod.selection.NativeCoverage previous,dev.farfield.lod.selection.NativeCoverage next){
        var available=new ArrayList<LodNodeKey>();var reload=new ArrayList<LodNodeKey>();
        previous.forEachLost(next,key->{
            if(window==null||!window.includes(key))return;
            budgetDeferred.remove(key);debugAwaitingFeedback.remove(key);
            if(diskKeys.contains(key)){
                failedLoads.remove(key);available.add(key);
                if(!cpuLoadSatisfied(key)&&!gpuRequests.contains(key)&&!pendingJobs.contains(key))reload.add(key);
            }else if(!CACHE_REPLAY&&knownFactKeys.contains(key)&&!pendingRebakes.contains(key)){
                wakeRebuild(key);
                if(!offerRankedRepair(key,16384))factsRecheckNeeded=true;
            }
        });
        var screen=renderer.residencyView();
        gpuRequests.addAll(dev.farfield.lod.selection.LoadCandidates.select(reload,Math.max(0,1024-gpuRequests.size()),MAX_LEVEL,
                key->0,key->screen==null?window==null?0:key.distanceSquaredTo(window.x(),window.y(),window.z()):screen.sourcePriority(key)));
        renderer.streamingSourceAvailable(available,true);
    }
    private double rebuildPriority(LodNodeKey key){
        var screen=renderer.residencyView();
        // Vanilla already supplies this individual section. Group-wide readiness
        // is too coarse here: one missing sibling must not promote all the native
        // sections in its L2 group ahead of genuinely absent distant geometry.
        if(screen!=null&&liveNativeCoverage.ready(key))
            return 1e10+screen.sourcePriority(key);
        // A real read already proved this visible geometry absent. Keep that
        // repair ahead of speculative surface hints even if an ancestor's gap closes.
        if(screen!=null&&missingDerived.contains(key)&&screen.visible(key)&&screen.refine(key.parent()))
            return -4e8+screen.sourcePriority(key);
        var player=Minecraft.getInstance().player;var own=resident.get(key);
        if(SURFACE_PRIORITY&&screen!=null&&player!=null&&screen.visible(key)&&(own==null||own.mesh().quadCount()==0)
                &&dev.farfield.lod.selection.SourceSurfaceHints.preferred(surfaceHints,key,player.blockPosition().getY()>>4))
            return -3e8+screen.sourcePriority(key);

        // Progressive admission can draw a leaf without its entire L2 closure.
        // Repair visible holes first, then finish the group; RebuildQueue still
        // reserves aged work so off-screen siblings are not starved.
        if(screen!=null&&screen.visible(key)
                &&dev.farfield.client.cache.ColumnRecovery.coversGroup(rebuildDemandNodes,key))
            return -2e8+screen.sourcePriority(key);
        return rebuildGroupPriorities.computeIfAbsent(key.parent().parent(),this::rebuildGroupPriority);
    }
    private double rebuildGroupPriority(LodNodeKey group){
        var screen=renderer.residencyView();
        if(screen==null)return window==null?0:group.distanceSquaredTo(window.x(),window.y(),window.z());
        long bytes=0;
        for(var child:group.children())for(var leaf:child.children()){
            long hint=residentCostHints.getEncoded(leaf);bytes+=hint<0L?65536L:dev.farfield.lod.selection.ResidentCostHints.bytesOf(hint);
        }
        var coarse=resident.get(group);
        int coarseCode=coarse!=null?coarse.lodCode():(emptyResidentContains(group)?dev.farfield.lod.selection.ContentLod.EMPTY_CODE:0);
        double score=screen.streamingPriority(group,coarseCode,bytes);
        if(!screen.visible(group))return score;
        if(rebuildNativeReadiness!=null){
            boolean nativeCovered=true;
            for(int dz=0;dz<4&&nativeCovered;dz++)for(int dx=0;dx<4;dx++){
                if(!liveNativeCoverage.coversColumn(group.originChunkX()+dx,group.originChunkZ()+dz,group.originSectionY(),4)){nativeCovered=false;break;}
            }
            if(nativeCovered)return 1e10+score;
        }
        // Receiving the missing facts is only half the repair. Finish the same
        // visible child group before unrelated detail; queue aging still advances old work.
        if(dev.farfield.client.cache.ColumnRecovery.coversGroup(rebuildDemandGroups,group))return -1e8+score;
        // Keep sibling closure ahead of embellishing an already covered region.
        for(var ancestor=group;;ancestor=ancestor.parent()){
            if(residentContains(ancestor))return 1e8+score;
            if(ancestor.level()==MAX_LEVEL)return score;
        }
    }

    /** The task is closed (idempotently) before its key may be admitted again, so one identity never runs twice. */
    private record BakedRebake(LodNodeKey key,long revision,VoxelTile tile,RebuildQueue.Request request,TerrainTask task){}

    private void rebakeJob(Session current,List<BakedRebake> batch){
        if(current.derivedEncoding){
            if(current.derivedWaiting.size()<256){current.derivedWaiting.addLast(batch);return;}
            derivedDropped.addAndGet(batch.size());if(dev.farfield.client.facts.BakeRepeatProbe.ENABLED)batch.forEach(value->dev.farfield.client.facts.BakeRepeatProbe.dropped(value.key(),value.revision()));batch.forEach(value->value.task().close());completeBackground(()->batch.forEach(value->{if(session==current)releaseRebuild(value.task(),true);}));return;
        }
        rebakeJob(current,batch,0);
        if(!current.derivedEncoding)nextDerivedBatch(current);
    }
    private void rebakeJob(Session current,List<BakedRebake> batch,int attempt){
        long prepareStart=System.nanoTime();
        var accepted=new LinkedHashMap<LodNodeKey,VoxelTile>();
        boolean deferred=false;
        try{
            for(var value:batch){
                var key=value.key();
                if(!wanted(current,key)){value.task().close();completeBackground(()->{if(session==current)releaseRebuild(value.task(),false);});continue;}
                // The same serial owner checks a small revision record immediately before committing.
                // No second read/decompression of the facts payload is needed.
                long latest=current.facts.neighborhoodRevisionOf(key);
                if(latest!=value.revision()||latest==0||diskUsage.overBudget()){
                    value.task().close();
                    completeBackground(()->{if(session==current)releaseRebuild(value.task(),latest!=0);});continue;
                }
                accepted.put(key,value.tile());
            }
            if(accepted.isEmpty())return;
            if(FAST_PREVIEW)current.detailed.addAll(accepted.keySet());
            var changed=new LinkedHashMap<LodNodeKey,VoxelTile>();
            var emptyTiles=accepted.values().stream().filter(VoxelTile::isKnownEmpty).toList();
            var solidTiles=accepted.values().stream().filter(tile->!tile.isKnownEmpty()).toList();
            if(!emptyTiles.isEmpty())changed.putAll(current.storage.updateEmptyBricks(emptyTiles));
            if(!solidTiles.isEmpty()&&attempt<2&&!Boolean.getBoolean("farfield.serialDerivedCommit")&&current.storage.supportsPreparedUpdates()){
                var encoding=SnapshotLease.tryAcquire(rebuildBytes,1024L*1024);
                HierarchyStorage.PreparedUpdate prepared;
                try{prepared=encoding==null?null:current.storage.tryPrepareBricks(solidTiles,
                        bytes->encoding.resize(Math.addExact(Math.multiplyExact(bytes,4),1024L*1024))).orElse(null);}
                catch(IOException|RuntimeException failure){if(encoding!=null)encoding.close();throw failure;}
                if(prepared!=null){
                    current.derivedEncoding=true;current.derivedAsyncStarted++;
                    var emptyChanges=Map.copyOf(changed);var acceptedCopy=Set.copyOf(accepted.keySet());
                    long submitted=System.nanoTime();
                    boolean scheduled=TerrainWorkExecutor.tryExecuteEncoding(()->{
                        long encodeStart=System.nanoTime();
                        HierarchyStorage.EncodedUpdate encoded=null;Throwable error=null;
                        try{if(!current.cancelled)encoded=prepared.encode();}catch(IOException|RuntimeException failure){error=failure;}
                        var result=encoded;var failure=error;long encodeEnd=System.nanoTime();
                        submitDerivedCommit(()->{
                            long commitStart=System.nanoTime();var cycle=current.derivedCycleNanos;
                            cycle[0]+=submitted-prepareStart;cycle[1]+=encodeStart-submitted;cycle[2]+=encodeEnd-encodeStart;cycle[3]+=commitStart-encodeEnd;
                            cycle[6]++;cycle[7]+=acceptedCopy.size();
                            current.derivedEncoding=false;
                            try{
                                if(failure!=null)throw new IOException("Asynchronous derived encoding failed",failure);
                                boolean valid=result!=null&&!current.cancelled;
                                for(var value:batch)if(acceptedCopy.contains(value.key())
                                        &&(!wanted(current,value.key())||current.facts.neighborhoodRevisionOf(value.key())!=value.revision())){valid=false;break;}
                                var committed=valid?current.storage.commitPrepared(result):Optional.<Map<LodNodeKey,VoxelTile>>empty();
                                if(committed.isPresent()){
                                    var published=new LinkedHashMap<LodNodeKey,VoxelTile>(emptyChanges);published.putAll(committed.get());
                                    for(var tile:emptyTiles)published.putIfAbsent(new LodNodeKey(0,tile.chunkX(),tile.minY()>>4,tile.chunkZ()),tile);
                                    publishRebuilt(current,batch,acceptedCopy,published);current.derivedAsyncCommitted++;
                                }else{current.derivedAsyncConflicts++;rebakeJob(current,batch,attempt+1);}
                            }catch(IOException|RuntimeException problem){failRebuilt(current,batch,problem);}
                            finally{encoding.close();cycle[4]+=System.nanoTime()-commitStart;if(!current.derivedEncoding)nextDerivedBatch(current,DERIVED_PRIORITY);}
                        });
                    });
                    if(scheduled){deferred=true;return;}
                    current.derivedEncoding=false;encoding.close();
                }
                if(encoding!=null)encoding.close();
                current.derivedAsyncFallbacks++;
            }
            if(attempt>=2&&!solidTiles.isEmpty())current.derivedAsyncFallbacks++;
            if(!solidTiles.isEmpty())changed.putAll(current.storage.updateBricks(solidTiles));
            for(var tile:emptyTiles)changed.putIfAbsent(new LodNodeKey(0,tile.chunkX(),tile.minY()>>4,tile.chunkZ()),tile);
            publishRebuilt(current,batch,Set.copyOf(accepted.keySet()),changed);
        }catch(IOException|RuntimeException failure){failRebuilt(current,batch,failure);}
        finally{if(!deferred)batch.forEach(value->value.task().close());}
    }
    private void publishRebuilt(Session current,List<BakedRebake> batch,Set<LodNodeKey> acceptedKeys,Map<LodNodeKey,VoxelTile> changed)throws IOException{
            var invalidated=filterOnDemandSourceInvalidations(current,current.storage.drainInvalidations());invalidateVersions(current,invalidated);recordStorageStats(current);
            var changedKeys=Set.copyOf(changed.keySet());dev.farfield.diagnostics.TargetTimeline.markAll(acceptedKeys,dev.farfield.diagnostics.TargetTimeline.Event.COMMITTED);
            complete(()->{if(session==current){invalidateNodes(invalidated);addDiskKeys(changedKeys);rebakedSections+=acceptedKeys.size();}});
            // The commit is done: release the tasks before meshing, whose callback may run at once and readmit these keys.
            batch.forEach(value->value.task().close());
            var savedSourceKeys=new HashSet<LodNodeKey>();for(var value:batch)if(!value.task().live&&acceptedKeys.contains(value.key()))savedSourceKeys.add(value.key());
            var bakedAt=new HashMap<LodNodeKey,Long>();for(var value:batch)if(value.task().bakedAt!=0)bakedAt.put(value.key(),value.task().bakedAt);
            mesh(current,changed,(built,error)->{
                if(session!=current)return;pendingRebakes.removeAll(savedSourceKeys);
                long now=System.nanoTime();for(var key:built.keySet()){var at=bakedAt.get(key);if(at!=null){committedShown++;committedShowNanos+=now-at;}}
                if(error!=null)FarField.LOGGER.warn("Cannot mesh rebuilt terrain batch",error);
                failedLoads.removeAll(built.keySet());
            });
    }
    private void failRebuilt(Session current,List<BakedRebake> batch,Exception failure){
            FarField.LOGGER.warn("Cannot save rebuilt terrain batch",failure);
            batch.forEach(value->value.task().close());
            completeBackground(()->batch.forEach(value->{if(session==current)releaseRebuild(value.task(),true);}));
    }
    private void nextDerivedBatch(Session current){nextDerivedBatch(current,false);}
    /**
     * Owner. {@code now}: prepare the next queued batch in this turn. Only the asynchronous commit passes true, so a
     * chain of synchronous fallbacks still yields the owner between batches.
     */
    private void nextDerivedBatch(Session current,boolean now){
        var next=current.derivedWaiting.pollFirst();if(next==null)return;
        if(now){rebakeJob(current,next);return;}
        long queued=System.nanoTime();
        submitEssential(()->{current.derivedCycleNanos[5]+=System.nanoTime()-queued;rebakeJob(current,next);});
    }
    /**
     * farfield.derivedCommitPriority (default on). Derived commits run one at a time, and a round waited twice for
     * the owner: once behind every queued essential job (6-11 ms) to commit an encoded batch, and once more (4-9 ms)
     * to prepare the next queued batch, against 13-17 ms of encoding. Baked live rebuilds held their in-flight slots
     * through these waits. With this switch an encoded batch commits at the start of the next owner turn, and the
     * next queued batch is prepared in that same turn. At most one such commit per session is pending at a time.
     */
    private static final boolean DERIVED_PRIORITY=dev.farfield.client.ExecutionDefaults.enabled("farfield.derivedCommitPriority");
    private final ConcurrentLinkedQueue<Runnable> derivedCommits=new ConcurrentLinkedQueue<>();
    /** Owner: encoded derived batches, before and after each turn's job. */
    private void runDerivedCommits(){
        for(Runnable commit;(commit=derivedCommits.poll())!=null;){
            try{commit.run();}catch(Throwable failure){FarField.LOGGER.error("Required terrain completion failed",failure);}
        }
    }
    private void submitDerivedCommit(Runnable job){
        if(!DERIVED_PRIORITY){submitEssential(job);return;}
        derivedCommits.add(job);
        if(worker.getQueue().isEmpty())submit(()->{});
    }
    private void retryRebake(Session current,LodNodeKey key){
        retryRebake(current,key,null);
    }
    private void retryRebake(Session current,LodNodeKey key,RebuildQueue.Request request){
        if(session!=current)return;
        // SourceKeyIndex is bounded: absence is only a hint. Probe authoritative
        // metadata before spending a rebuild slot, including during index scanning
        // or after a distant source hint was evicted. Unknown space stays a gap.
        if(request==null&&!knownFactKeys.contains(key)){
            rebuildSourceMissSkips++;checkRebuildSource(current,key);return;
        }
        enqueueRebake(current,key,request);
    }
    private void checkRebuildSource(Session current,LodNodeKey key){
        if(window==null||!window.includes(key)||ticks<rebuildSourceCheckAfter.getOrDefault(key,0L)
                ||rebuildSourceChecks.size()>=16||!rebuildSourceChecks.add(key))return;
        current.inFlight.incrementAndGet();long retryAt=ticks+100;
        if(!submit(()->{
            boolean present=false;
            try{if(!current.cancelled)present=current.facts.contains(key);}
            catch(IOException failure){FarField.LOGGER.warn("Cannot check rebuild source {}",key,failure);}
            finally{current.inFlight.decrementAndGet();}
            boolean found=present;
            complete(()->{
                if(session!=current)return;rebuildSourceChecks.remove(key);
                if(found){rebuildSourceProbeHits++;addSourceKeys(List.of(key));enqueueRebake(current,key,null);}
                else{
                    rebuildSourceProbeMisses++;rebuildSourceCheckAfter.put(key,retryAt);
                    while(rebuildSourceCheckAfter.size()>2048)rebuildSourceCheckAfter.remove(rebuildSourceCheckAfter.keySet().iterator().next());
                }
            });
        })){current.inFlight.decrementAndGet();rebuildSourceChecks.remove(key);}
    }
    /**
     * A live rebuild that fell back to the storage path. It may displace lower-priority queued work (for example
     * sections the vanilla renderer still covers, which rank last); the displaced key is rediscovered by a facts
     * recheck. A full queue used to reject the fallback instead, leaving visible distant sections stale and their
     * coarse parents unmergeable.
     */
    /**
     * farfield.idCoarseDirect: a level-0 leaf outside the window's L0 detail radius is never drawn (its ancestors come
     * from the ID pyramid), so it is not baked. It counts as handled; the facts scan offers it again once the window moves
     * close enough.
     */
    private static boolean leafSkipped(StreamingWindow window,LodNodeKey key){
        return ID_LEAF_SKIP&&window!=null&&key.level()==0&&!window.detailIncludes(key);
    }
    /**
     * farfield.idLeafSkip (needs idCoarseDirect; default off). Not appearance-neutral: the screen-space selector refines
     * to L0 well beyond the L0 loading shell (an L1 node still exceeds lodPixels=32 at about 1000 blocks at 1080p), so
     * skipping these leaves draws coarser terrain there. It is a quality trade.
     */
    private static final boolean ID_LEAF_SKIP=ID_COARSE_DIRECT&&Boolean.getBoolean("farfield.idLeafSkip");
    private long skippedLeaves;
    private boolean offerLiveFallback(LodNodeKey key){
        if(leafSkipped(window,key)){skippedLeaves++;return true;}
        boolean accepted=rebakeKeys.offerRankedRepair(key,16384);long until=rebakeAfter.getLong(key);
        if(rebakeKeys.contains(key)&&until>=0L)rebakeKeys.defer(key,until);return accepted;
    }
    // Keys outside the window are never admitted and a window change drops them, so they are not queued: in the
    // corners of a square server radius they otherwise filled the queue head and starved the per-frame scan.
    private boolean offerReadyRepair(LodNodeKey key,int limit){if(window!=null&&!window.includes(key)){rebakeOutsideDropped++;return true;}if(leafSkipped(window,key)){skippedLeaves++;return true;}boolean accepted=rebakeKeys.offerRepair(key,limit);long until=rebakeAfter.getLong(key);if(accepted&&until>=0L)rebakeKeys.defer(key,until);return accepted;}
    private boolean offerRankedRepair(LodNodeKey key,int limit){if(window!=null&&!window.includes(key)){rebakeOutsideDropped++;return true;}if(leafSkipped(window,key)){skippedLeaves++;return true;}boolean accepted=rebakeKeys.offerRankedRepair(key,limit);long until=rebakeAfter.getLong(key);if(accepted&&until>=0L)rebakeKeys.defer(key,until);return accepted;}
    private void deferRebuild(LodNodeKey key,long until){rebakeAfter.put(key,until);rebakeKeys.defer(key,until);}
    private void wakeRebuild(LodNodeKey key){rebakeAfter.removeLong(key);rebakeKeys.wake(key);}
    private void enqueueRebake(Session current,LodNodeKey key,RebuildQueue.Request request){
        if(session!=current)return;
        // A discovery/invalidation hint does not own an admitted task's slot.
        // Keep that task in flight until its own completion/retry releases it;
        // otherwise repeated missing-geometry reads can admit the same key twice.
        if(request!=null)pendingRebakes.remove(key);
        if(window!=null&&window.includes(key)){
            // An admitted retry replaces its original queue slot. Keep its age even
            // when the discovery queue is larger than the optional repair limit.
            if(request!=null){rebakeKeys.retry(request);deferRebuild(key,ticks+2);}
            else if(rebakeKeys.contains(key)){/* Keep the original deadline; a duplicate hint is not a failed attempt. */}
            else if(missingDerived.contains(key)){
                boolean complete=offerRankedRepair(key,16384);
                if(rebakeKeys.contains(key))wakeRebuild(key);
                if(!complete)factsRecheckNeeded=true;
            }
            else if(offerReadyRepair(key,16384))wakeRebuild(key);
            // Finish a running scan before revisiting overflowed repair hints.
            // Repeated GPU requests must not continually reset its cursor.
            else factsRecheckNeeded=true;
        }
    }
    private void preload(Minecraft mc) {
        preload(mc,1_500_000L);
    }
    private void preload(Minecraft mc,long scanBudgetNanos) {
        long start = PerformanceMetrics.start();
        try {
            if(gpuDrivenActive())preloadGpuDriven(mc,scanBudgetNanos);
            else preloadMeasured(mc);
        } finally { PerformanceMetrics.end(PerformanceMetrics.Stage.PRELOAD, start); }
    }
    private static long snapshotBytes(CapturedTerrain captured){
        return snapshotBytes(captured.tile())+captured.facts().stream().mapToLong(WorldSectionFacts::estimatedBytes).sum();
    }

    private List<LodNodeKey> takeSavedReads(int slots,HierarchySelector.View view,dev.farfield.lod.selection.ScreenSpaceView savedView){
        return savedReads.take(slots,Math.max(512,Math.min(4096,slots*4)),
                key->{
                    if(!window.includes(key))return true;
                    int flags=nodeStates.flags(key);
                    return (flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.SAVED_DROP_MASK)!=0
                            ||((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)==0&&cpuLoadSatisfied(key,flags))
                            ||liveNativeCoverage.ready(key);
                },
                key->loadEligible(key,view,nodeStates.flags(key)),key->savedView==null||savedView.visible(key));
    }
    private void preloadGpuDriven(Minecraft mc,long scanBudgetNanos) {
        var current=session;if(current==null||window==null)return;
        var view=view(mc);
        boolean publicationPressure=renderer.sceneBackpressured();
        int slots=preloadSlots(publicationPressure,renderer.scenePublicationBacklog(),pendingJobs.size(),memoryPressure.optionalAllowed(),!savedReads.isEmpty(),frameStallBackoff.active(),motionPacingActive());
        var savedView=renderer.residencyView();
        var saved=takeSavedReads(slots,view,savedView);
        Set<LodNodeKey> savedSet=saved.isEmpty()?Set.of():new HashSet<>(saved);
        int limit=Math.min(Math.max(saved.size(),TerrainWorkExecutor.meshRemainingCapacity()),slots);
        preloadPasses++;preloadPendingSum+=pendingJobs.size();preloadLimitSum+=limit;if(publicationPressure)preloadPressured++;
        if(limit==0){preloadZeroLimit++;return;}
        boolean needBootstrap=!renderer.indirectActive()&&pendingJobs.isEmpty()&&!diskKeys.isEmpty();
        if(saved.isEmpty()&&gpuRequests.isEmpty()&&!needBootstrap){preloadNoWorkSkips++;return;}
        long scanDeadline=System.nanoTime()+Math.max(100_000L,scanBudgetNanos);
        var candidates=new LinkedHashSet<LodNodeKey>(saved);
        int gpuScanned=candidates.size()>=limit?0:drainGpuDrivenRequestsInto(view,candidates,limit,publicationPressure,scanDeadline);
        if(candidates.isEmpty()&&needBootstrap)gpuScanned+=bootstrapGpuDriven(current,view,candidates);
        preloadCandidatesSum+=candidates.size();preloadScanned+=gpuScanned;
        var admitted=admitAndQueuePreloadLoads(current,view,candidates,limit,
                key->savedSet.contains(key)?0:key.level()>0?1:2);
        if(!saved.isEmpty()){
            var savedRetry=savedRetryScratch;savedRetry.clear();
            for(var key:saved)if(!admitted.contains(key)&&!budgetDeferred.contains(key))savedRetry.add(key);
            if(!savedRetry.isEmpty()){savedReads.retry(savedRetry);savedRetry.clear();}
        }
    }

    /** Seed initial coarse/visible geometry while VulkanVisibility has zero resident geometry (candidates.isEmpty()). */
    private int bootstrapGpuDriven(Session current,HierarchySelector.View view,Collection<LodNodeKey> candidates) {
        int seedTarget=dev.farfield.client.render.VulkanIdMesher.COARSE_BATCH;
        var coarse=new ArrayList<LodNodeKey>(seedTarget);var near=new ArrayList<LodNodeKey>(64);
        int scanned=0;
        for(var key:diskKeys){
            if(++scanned>2048)break;
            if(!window.includes(key)||!loadEligible(key,view,nodeStates.flags(key)))continue;
            if(key.level()>0){coarse.add(key);if(coarse.size()>=seedTarget)break;}
            else if(near.size()<64)near.add(key);
        }
        var pool=coarse.isEmpty()?near:coarse;
        var selected=dev.farfield.lod.selection.LoadCandidates.select(pool,Math.min(seedTarget,pool.size()),MAX_LEVEL,
                key->key.level()>0?0:1,
                key->key.distanceSquaredTo(view.x(),view.y(),view.z())/(1.0+key.level()*4.0));
        candidates.addAll(selected);
        return scanned;
    }

    private static final int GPU_ROTATE_REJECT_MASK=dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_FAILED
            |dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_BUDGET_DEFERRED
            |dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_AWAITING_FEEDBACK;
    private boolean shouldSkipL1ToL0(LodNodeKey key,HierarchySelector.View view){
        if(key.distanceSquaredTo(view.x(),view.y(),view.z())<=256.0*256.0)return true;
        if(!zoomAwareStreaming())return false;
        var screen=renderer.residencyView();
        return screen!=null&&screen.isZoomed()&&screen.visible(key)&&screen.demand(key,0)>1.0;
    }
    private int prefetchZoomChildren(LodNodeKey key,dev.farfield.lod.selection.ScreenSpaceView screen,
            HierarchySelector.View currentView,int requestLimit,int remaining){
        if(remaining<=0)return 0;
        int added=0;
        for(var child:key.children()){
            if(added>=remaining)break;
            if(!screen.visible(child)||!inViewRoot(child,currentView))continue;
            if(session!=null&&session.window!=null&&!session.window.includes(child))continue;
            boolean known=diskKeys.contains(child)||(session!=null&&session.idAdvertised.tryContains(child)==1);
            if(!known)continue;
            int cf=nodeStates.flags(child);
            if((cf&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)==0&&cpuLoadSatisfied(child,cf))continue;
            if((cf&(dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_FAILED|dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_BUDGET_DEFERRED))!=0
                    ||gpuDrivenActive()&&(cf&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_PENDING_JOB)!=0)continue;
            if((child.level()>0||gpuRequests.size()<requestLimit)&&gpuRequests.add(child)){
                added++;
                gpuRequestsReceived++;
                dev.farfield.diagnostics.TargetTimeline.mark(child,dev.farfield.diagnostics.TargetTimeline.Event.GPU_REQUESTED);
            }
        }
        return added;
    }
    private boolean tryQueueOwnerFromCoords(int ox,int oy,int oz,HierarchySelector.View view,Collection<LodNodeKey> sink,
            it.unimi.dsi.fastutil.longs.LongOpenHashSet sinkPacked,int[] remainingRotate){
        long ownerPk=LodNodeKey.pack(0,ox,oy,oz);
        if(ownerPk!=LodNodeKey.UNPACKED){
            int ownerFlags=nodeStates.flagsPacked(ownerPk);
            if((ownerFlags&dev.farfield.lod.hierarchy.PackedNodeStateTable.PRESENT_MASK)!=0
                    &&(ownerFlags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)==0){
                return true;
            }
            if((ownerFlags&dev.farfield.lod.hierarchy.PackedNodeStateTable.INELIGIBLE_STATE_MASK)==0
                    &&(sinkPacked==null||!sinkPacked.contains(ownerPk))){
                var owner=new LodNodeKey(0,ox,oy,oz);
                if(loadEligible(owner,view,ownerFlags)&&(sinkPacked!=null||!sink.contains(owner))){
                    sink.add(owner);
                    if(sinkPacked!=null)sinkPacked.add(ownerPk);
                    if(remainingRotate!=null)remainingRotate[0]++;
                }
            }
            return false;
        }
        var owner=new LodNodeKey(0,ox,oy,oz);
        int ownerFlags=nodeStates.flags(owner);
        boolean ownerSettled=(ownerFlags&dev.farfield.lod.hierarchy.PackedNodeStateTable.PRESENT_MASK)!=0
                &&(ownerFlags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)==0;
        if(!ownerSettled&&(ownerFlags&dev.farfield.lod.hierarchy.PackedNodeStateTable.INELIGIBLE_STATE_MASK)==0
                &&loadEligible(owner,view,ownerFlags)&&!sink.contains(owner)){
            sink.add(owner);
            if(remainingRotate!=null)remainingRotate[0]++;
        }
        return ownerSettled;
    }

    private final ArrayList<LodNodeKey> drainExteriorScratch = new ArrayList<>();

    private int inspectGpuRequest(LodNodeKey key,int flags,HierarchySelector.View view,Collection<LodNodeKey> sink,
            it.unimi.dsi.fastutil.longs.LongOpenHashSet sinkPacked,int[] remainingRotate,List<LodNodeKey> exteriorSink){
        boolean refreshing=(flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)!=0;
        if(!refreshing&&cpuLoadSatisfied(key,flags))
            return dev.farfield.lod.hierarchy.PackedRequestQueue.DECISION_DROP;
        boolean inWindow=session.window!=null&&session.window.includes(key);
        if(inWindow&&exteriorSink!=null&&session.storage.exterior(key)){
            if(wanted(session,key)&&!emptyResidentContains(key)){
                if(exteriorSink.size()>=64)
                    return dev.farfield.lod.hierarchy.PackedRequestQueue.DECISION_ROTATE;
                exteriorSink.add(key);
            }
            refreshingResidents.remove(key);
            return dev.farfield.lod.hierarchy.PackedRequestQueue.DECISION_DROP;
        }
        if(inWindow&&dev.farfield.lod.MeshGroups.ENABLED&&dev.farfield.lod.ids.IdSource.DIRECT_L0){
            if(key.level()==0&&!dev.farfield.lod.MeshGroups.isOwner(key)){
                if(!tryQueueOwnerFromCoords(key.x()&~1,key.y()&~1,key.z()&~1,view,sink,sinkPacked,remainingRotate)){
                    refreshingResidents.remove(key);
                    return dev.farfield.lod.hierarchy.PackedRequestQueue.DECISION_DROP;
                }
            }else if(key.level()==1&&!refreshing&&(flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.PRESENT_MASK)==0
                    &&session.idAdvertised.tryContains(key)==1&&shouldSkipL1ToL0(key,view)){
                int ox=key.x()<<1,oy=key.y()<<1,oz=key.z()<<1;
                if(!tryQueueOwnerFromCoords(ox,oy,oz,view,sink,sinkPacked,remainingRotate)){
                    return dev.farfield.lod.hierarchy.PackedRequestQueue.DECISION_DROP;
                }else{
                    if(OWNER_ONLY_L0)return dev.farfield.lod.hierarchy.PackedRequestQueue.DECISION_DROP;
                    boolean allOctantsReady=true;
                    for(int o=1;o<8;o++){
                        int mx=ox+(o&1),my=oy+((o>>>1)&1),mz=oz+((o>>>2)&1);
                        long mp=LodNodeKey.pack(0,mx,my,mz);
                        boolean present=mp!=LodNodeKey.UNPACKED
                                ?nodeStates.hasPacked(mp,dev.farfield.lod.hierarchy.PackedNodeStateTable.PRESENT_MASK)
                                :nodeStates.has(new LodNodeKey(0,mx,my,mz),dev.farfield.lod.hierarchy.PackedNodeStateTable.PRESENT_MASK);
                        if(!present){allOctantsReady=false;break;}
                    }
                    if(allOctantsReady)return dev.farfield.lod.hierarchy.PackedRequestQueue.DECISION_DROP;
                }
            }
        }
        if(inWindow&&loadEligible(key,view,flags)){
            long pk=key.packed();
            if(sinkPacked==null||pk==LodNodeKey.UNPACKED||sinkPacked.add(pk)){
                sink.add(key);
                if(remainingRotate!=null)remainingRotate[0]++;
            }
            return dev.farfield.lod.hierarchy.PackedRequestQueue.DECISION_ROTATE;
        }
        if(!inWindow)gpuRequestsOutsideWindow++;
        if(inWindow&&inViewRoot(key,view)&&(flags&GPU_ROTATE_REJECT_MASK)==0
                &&!(refreshing&&(flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_DISK_KNOWN)==0)
                &&(remainingRotate==null||remainingRotate[0]<512)){
            if(remainingRotate!=null)remainingRotate[0]++;
            return dev.farfield.lod.hierarchy.PackedRequestQueue.DECISION_ROTATE;
        }
        refreshingResidents.remove(key);
        return dev.farfield.lod.hierarchy.PackedRequestQueue.DECISION_DROP;
    }

    private void flushDrainedExterior(List<LodNodeKey> exterior) {
        if (exterior == null || exterior.isEmpty() || session == null) return;
        long drvVer = session.idStoreGeneration;
        for (int i = 0, n = exterior.size(); i < n; i++) {
            var k = exterior.get(i);
            if (wanted(session, k) && !emptyResidentContains(k)) {
                addDiskKey(k);
                putEmptyResident(k, 0L, drvVer);
            }
        }
        exterior.clear();
    }

    private int drainGpuRequestsInto(HierarchySelector.View view,Collection<LodNodeKey> candidates,int maxScan,long scanDeadline) {
        if(gpuRequests.isEmpty())return 0;
        drainExteriorScratch.clear();
        var exteriorSink = (!geometryCacheActive(session)&&dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage())?drainExteriorScratch:null;
        dev.farfield.lod.hierarchy.PackedRequestQueue.DrainInspector inspector=(key,flags)->inspectGpuRequest(key,flags,view,candidates,null,null,exteriorSink);
        int scanned=gpuRequests.rotatePartition(true,maxScan,0,scanDeadline,inspector);
        if(scanned<maxScan&&System.nanoTime()<scanDeadline)
            scanned+=gpuRequests.rotatePartition(false,maxScan-scanned,0,scanDeadline,inspector);
        flushDrainedExterior(exteriorSink);
        return scanned;
    }
    private int drainGpuDrivenRequestsInto(HierarchySelector.View view,Collection<LodNodeKey> candidates,
            int limit,boolean publicationPressure,long scanDeadline) {
        if(gpuRequests.isEmpty())return 0;
        drainExteriorScratch.clear();
        var exteriorSink = (!geometryCacheActive(session)&&dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage())?drainExteriorScratch:null;
        var coarse=preloadCoarseScratch;
        var detail=preloadDetailScratch;
        coarse.clear();
        detail.clear();
        try{
            boolean burst=catchUpBurstActive();
            preloadSeenPacked.clear();
            int scanned=gpuRequests.rotatePartition(true,burst?512:256,Math.min(burst?4096:2048,Math.max(512,limit*8)),scanDeadline,
                    (key,flags)->inspectGpuRequest(key,flags,view,coarse,preloadSeenPacked,null,exteriorSink));
            if(System.nanoTime()<scanDeadline){
                preloadSeenPacked.clear();
                int[] keptDetail={0};
                scanned+=gpuRequests.rotatePartition(false,burst?256:192,Math.min(2048,Math.max(256,4096-scanned)),scanDeadline,
                        (key,flags)->inspectGpuRequest(key,flags,view,detail,preloadSeenPacked,keptDetail,exteriorSink));
            }
            preloadSeenPacked.clear();
            flushDrainedExterior(exteriorSink);
            int inFlightCoarse=pendingCoarseJobs,inFlightL0=pendingL0Jobs;
            int gpuCoarseLeft=dev.farfield.client.render.VulkanIdMesher.isCoarseGpuAvailable()
                    ?Math.max(0,dev.farfield.client.render.VulkanIdMesher.coarseRemainingCapacity()-inFlightCoarse)
                    :coarse.size();
            int coarseAdded=0;
            var currentSession=session;
            for(int i=0;i<coarse.size()&&coarseAdded<limit;i++){
                var k=coarse.get(i);
                boolean idCoarse=false;
                if(k.level()>0&&currentSession!=null&&idCoarseOnDemandActive(currentSession)){
                    int adv=currentSession.idAdvertised.tryContains(k);
                    idCoarse=adv!=0||currentSession.idWorld.tryComplete(k,currentSession.minY,currentSession.height)!=0;
                }
                if(idCoarse){
                    if(gpuCoarseLeft<=0)continue;
                    gpuCoarseLeft--;
                }
                candidates.add(k);
                coarseAdded++;
            }
            int coarseRoom=coarseAdded;
            if(!detail.isEmpty()&&(!publicationPressure||coarseRoom==0)){
                int maxL0=publicationPressure?Math.max(32,limit):coarseRoom>0?Math.max(32,limit-coarseRoom):Math.max(128,limit*2);
                int detailCap=Math.max(0,maxL0-inFlightL0);
                if(dev.farfield.client.render.VulkanIdMesher.isGpuAvailable()){
                    detailCap=Math.min(detailCap,Math.max(0,dev.farfield.client.render.VulkanIdMesher.l0RemainingCapacity()-inFlightL0));
                }
                int room=coarseRoom==0?detailCap:Math.min(detailCap,Math.max(0,limit-coarseRoom));
                for(int i=0;i<room&&i<detail.size();i++)candidates.add(detail.get(i));
            }
            return scanned;
        }finally{
            preloadSeenPacked.clear();
            coarse.clear();
            detail.clear();
        }
    }

    private List<LodNodeKey> admitAndQueuePreloadLoads(Session current,HierarchySelector.View view,
            Collection<LodNodeKey> candidates,int limit,java.util.function.ToIntFunction<LodNodeKey> tierFn) {
        if(candidates.isEmpty())return List.of();
        preloadRanksPacked.clear();
        if(preloadRanksOverflow!=null&&!preloadRanksOverflow.isEmpty())preloadRanksOverflow.clear();
        var screen=renderer.residencyView();
        var player=Minecraft.getInstance().player;
        boolean checkSurface=SURFACE_PRIORITY&&screen!=null&&player!=null;
        int playerSecY=player!=null?(player.blockPosition().getY()>>4):0;
        var ranked=dev.farfield.lod.selection.LoadCandidates.select(candidates,Math.min(1024,limit*4),MAX_LEVEL,
                tierFn,key->loadPriority(key,screen,checkSurface,playerSecY));
        var admitted=preloadAdmittedScratch;admitted.clear();long hintDeadline=System.nanoTime()+1_000_000L;
        List<LodNodeKey> requested;
        try{
            for(var key:ranked){
                long costHint=residentCostHints.getEncoded(key);
                if(costHint>=0L){
                    admissionHintChecks++;
                    // Read-only trial: the real completion must recheck the then-current budget.
                    // Source invalidation removes the hint before a smaller/new version is requested.
                    if(residentBudget.admit(key,dev.farfield.lod.selection.ResidentCostHints.bytesOf(costHint),
                            dev.farfield.lod.selection.ResidentCostHints.emptyOf(costHint),
                            cpuBudget(),config.residentNodeLimit(),Integer.MAX_VALUE,gpuOnlyCredit(key))==null){
                        budgetDeferred.add(key);gpuRequests.remove(key);refreshingResidents.remove(key);admissionHintDeferrals++;
                        if(System.nanoTime()>=hintDeadline)break;continue;
                    }
                }
                admitted.add(key);if(admitted.size()==limit||System.nanoTime()>=hintDeadline)break;
            }
            requested=List.copyOf(admitted);
        }finally{
            admitted.clear();
            preloadRanksPacked.clear();
            if(preloadRanksOverflow!=null&&!preloadRanksOverflow.isEmpty())preloadRanksOverflow.clear();
        }
        preloadAdmittedSum+=requested.size();
        if(requested.isEmpty())return List.of();
        addPendingJobs(requested);dev.farfield.diagnostics.TargetTimeline.markAll(requested,dev.farfield.diagnostics.TargetTimeline.Event.LOAD_REQUESTED);
        requested.forEach(key->current.loadStages.put(key,"QUEUED_IO"));
        boolean hasPrefetch=!prefetchKeys.isEmpty();
        boolean hasSpeculative=!current.speculative.isEmpty();
        if(hasPrefetch||hasSpeculative){
            for(var key:requested){
                if(hasPrefetch&&prefetchKeys.contains(key)&&!streamingKeys.contains(key)){current.speculative.put(key,current.predictionEpoch);prefetchRequested++;}
                else if(hasSpeculative)current.speculative.remove(key);
            }
        }
        for(var key:requested)queueVisibleRead(current,key,false);
        submit(()->{});
        return requested;
    }

    private void preloadMeasured(Minecraft mc) {
        var view = view(mc);
        long viewEpoch=renderer.residencyViewEpoch();
        if(!samePreloadArea(view,lastPreloadView)||viewEpoch!=preloadRequestedViewEpoch||ticks-lastPreloadTick>=4){
            preloadService.request(view,renderer.residencyView(),selectedKeys,SURFACE_PRIORITY?surfaceHints:Map.of(),liveNativeCoverage);
            lastPreloadView=view;lastPreloadTick=ticks;preloadRequestedViewEpoch=viewEpoch;
        }
        if(preloadService.failure()!=null)throw new IllegalStateException("Preload planning failed",preloadService.failure());
        var plan=preloadService.latest();
        if(plan!=null&&plan.revision()!=preloadAppliedRevision&&samePreloadArea(view,plan.view())){
            boolean moved=!samePreloadArea(preloadAppliedView,plan.view())
                    ||plan.screen()!=null&&!plan.screen().similar(preloadAppliedScreen);
            preloadAppliedRevision=plan.revision();preloadAppliedView=plan.view();
            preloadAppliedScreen=plan.screen();
            // These are immutable worker-owned results. Publication never copies or
            // ranks the entire world on the client thread.
            desiredKeys=plan.desired();streamingKeys=plan.streaming();session.buildDesired=desiredKeys;
            dev.farfield.diagnostics.TargetTimeline.markAll(streamingKeys,dev.farfield.diagnostics.TargetTimeline.Event.PRELOAD_STREAMING);
            desiredResidency.desire(desiredKeys,this::present);
            preloadBootstrap=plan.bootstrap();preloadCursor.update(plan.candidates(),moved);
            preloadCursor.promote(plan.candidates());
            var prediction=motionPrefetch.update(view.x(),view.y(),view.z(),System.nanoTime());
            Set<LodNodeKey> forecast=memoryPressure.optionalAllowed()&&Boolean.getBoolean("farfield.prefetch")&&residentBytes<cpuBudget()*3/4
                    &&TerrainWorkExecutor.meshQueued()<8&&!renderer.sceneBackpressured()
                    ?dev.farfield.lod.selection.MotionPrefetch.candidates(desiredKeys,diskKeys,window,prediction,32):Set.of();
            if(!forecast.equals(prefetchKeys)){prefetchKeys=forecast;session.predictionEpoch++;}
            // Speculative entries are bounded; walking all desired nodes here would
            // reintroduce a world-sized scan on every result adoption.
            session.speculative.keySet().removeIf(desiredKeys::contains);
            for(var it=prefetchedResident.iterator();it.hasNext();)if(desiredKeys.contains(it.next())){it.remove();prefetchUsed++;}
        }
        // Keep requests pending while render publication catches up. Capture/fact commits
        // use their own path and continue; this only slows rebuildable mesh prefetch.
        boolean publicationPressure=renderer.sceneBackpressured();
        long cacheHits=((Number)session.ioStats.getOrDefault("geometryCacheHits",0L)).longValue();
        long cacheMisses=((Number)session.ioStats.getOrDefault("geometryCacheMisses",0L)).longValue()
                +((Number)session.ioStats.getOrDefault("geometryCacheStale",0L)).longValue()
                +((Number)session.ioStats.getOrDefault("geometryCacheCorrupt",0L)).longValue();
        // Verified pages require no mesh worker. Keep ordinary voxel decode batches bounded
        // separately, so a formerly warm cache cannot expand the fallback input allocation.
        int slots=preloadSlots(publicationPressure,renderer.scenePublicationBacklog(),pendingJobs.size(),memoryPressure.optionalAllowed(),!savedReads.isEmpty(),frameStallBackoff.active(),motionPacingActive());
        var savedView=renderer.residencyView();
        var saved=takeSavedReads(slots,view,savedView);
        Set<LodNodeKey> savedSet=saved.isEmpty()?Set.of():new HashSet<>(saved);
        int admission=Math.max(saved.size(),cacheHits>=128&&cacheHits>cacheMisses*CACHE_WARM_RATIO?256:Math.max(16,TerrainWorkExecutor.meshRemainingCapacity()));
        // pendingJobs bounds outstanding loads. A full ordinary owner queue (often wakeups) no
        // longer stops admission: overflow loads continue through the owner's read turns.
        int limit = Math.min(admission,slots);
        if(!memoryPressure.optionalAllowed())limit=Math.min(limit,8);
        preloadPasses++;preloadPendingSum+=pendingJobs.size();preloadLimitSum+=limit;if(publicationPressure)preloadPressured++;
        if (limit == 0) {preloadZeroLimit++;return;}
        var bootstrap=preloadBootstrap;
        // A complete coarse cut does not finish progressive reads. Only a plan
        // without remaining candidates can declare this lane idle.
        if(saved.isEmpty()&&gpuRequests.isEmpty()&&bootstrap.isEmpty()&&allDesiredResident()&&plan!=null&&plan.candidates().isEmpty()
                &&prefetchKeys.stream().allMatch(this::residentContains)) {
            preloadNoWorkSkips++;
            return;
        }
        long scanDeadline=System.nanoTime()+1_000_000L;
        var candidates=new LinkedHashSet<LodNodeKey>(saved);
        int scanned=drainGpuRequestsInto(view,candidates,128,scanDeadline);
        int cursorScans=0;boolean cursorEnded=false;
        for(int i=0;i<2048&&candidates.size()<256&&System.nanoTime()<scanDeadline;i++){
            var key=preloadCursor.next();if(key==null){cursorEnded=true;break;}scanned++;cursorScans++;
            int flags=nodeStates.flags(key);
            boolean refreshing=(flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)!=0;
            if(!streamingKeys.contains(key)&&!bootstrap.contains(key)&&!refreshing){cursorNotWanted++;continue;}
            if(publicationPressure&&!desiredKeys.contains(key)&&!bootstrap.contains(key)&&!refreshing){cursorPressureSkipped++;continue;}
            if(loadEligible(key,view,flags))candidates.add(key);else {cursorIneligible++;cursorIneligibleBy[ineligibleReason(key,view)]++;}
        }
        cursorScanned+=cursorScans;if(cursorEnded)cursorPassEnds++;else if(cursorScans>=2048)cursorScanCapped++;else if(candidates.size()<256)cursorDeadlines++;
        preloadCandidatesSum+=candidates.size();
        if(!publicationPressure)for(var key:prefetchKeys)if(loadEligible(key,view))candidates.add(key);
        preloadScanned+=scanned;
        var loadScreen=renderer.residencyView();
        var requested=admitAndQueuePreloadLoads(session,view,candidates,limit,
                key->{int tier=PreloadService.readTier(key,view,loadScreen,bootstrap.contains(key),liveNativeCoverage);
                    if(tier<=1)return tier;
                    if(savedSet.contains(key))return Math.min(2,tier);
                    return prefetchKeys.contains(key)&&!desiredKeys.contains(key)?5:gpuRequests.contains(key)?Math.min(2,tier):tier;});
        var unadmitted=new ArrayList<LodNodeKey>();
        var savedRetry=new ArrayList<LodNodeKey>();
        for(var key:candidates)if(!requested.contains(key)&&!budgetDeferred.contains(key)){
            if(savedSet.contains(key))savedRetry.add(key);else unadmitted.add(key);
        }
        savedReads.retry(savedRetry);
        preloadCursor.retry(unadmitted);
        // Pending jobs own their request until publication, failure or explicit budget deferral.
    }

    /** Refill drained publication space instead of retaining an eight-per-tick throttle
     * throughout the upload queue's hysteresis band. Eight critical reads can still
     * make progress at a full queue; memory pressure keeps the previous low limit. */
    /** farfield.pendingLoads (default 512): accepted geometry loads kept in flight until publication. */
    static final int PENDING_LOADS=Math.clamp(Integer.getInteger("farfield.pendingLoads",512),64,4096);
    static int preloadSlots(boolean publicationPressure,int backlog,int pending,boolean optionalAllowed){
        return preloadSlots(publicationPressure,backlog,pending,optionalAllowed,false,false);
    }
    static int preloadSlots(boolean publicationPressure,int backlog,int pending,boolean optionalAllowed,boolean hotCheckpointReads){
        return preloadSlots(publicationPressure,backlog,pending,optionalAllowed,hotCheckpointReads,false);
    }
    static int preloadSlots(boolean publicationPressure,int backlog,int pending,boolean optionalAllowed,boolean hotCheckpointReads,boolean stallPressured){
        int max=hotCheckpointReads&&!publicationPressure?PENDING_LOADS:256;
        int limit=publicationPressure
                ?(hotCheckpointReads?(int)Math.clamp(8192L-backlog-pending,128L,512L):(int)Math.clamp(512L-backlog-pending,8L,64L))
                :max;
        if(!optionalAllowed)limit=Math.min(limit,8);
        if(stallPressured)limit=Math.min(limit,hotCheckpointReads?128:64);
        return Math.max(0,Math.min(limit,PENDING_LOADS-pending));
    }
    static int preloadSlots(boolean publicationPressure,int backlog,int pending,boolean optionalAllowed,boolean hotCheckpointReads,boolean stallPressured,boolean motionActive){
        int limit=preloadSlots(publicationPressure,backlog,pending,optionalAllowed,hotCheckpointReads,stallPressured);
        return motionActive?Math.min(limit,stallPressured?64:192):limit;
    }

    private static boolean samePreloadArea(HierarchySelector.View a,HierarchySelector.View b){
        return a!=null&&b!=null&&a.nearChunks()==b.nearChunks()&&a.distanceChunks()==b.distanceChunks()&&a.maxLevel()==b.maxLevel()
                &&Math.floor(a.x()/16)==Math.floor(b.x()/16)&&Math.floor(a.y()/16)==Math.floor(b.y()/16)&&Math.floor(a.z()/16)==Math.floor(b.z()/16);
    }
    // Diagnostic admission counters (cumulative): where each preload pass's scan and slots went.
    private long preloadPasses,preloadZeroLimit,preloadPressured,preloadPendingSum,preloadLimitSum,preloadCandidatesSum,preloadAdmittedSum;
    private long cursorScanned,cursorNotWanted,cursorPressureSkipped,cursorIneligible,cursorPassEnds,cursorScanCapped,cursorDeadlines;
    private final long[] cursorIneligibleBy=new long[9];
    private long gpuRequestsOutsideWindow;
    /**
     * Cache hits per miss at which preload admits 256 per tick instead of the mesh queue's remaining capacity
     * (farfield.cacheWarmRatio). At 8 a reload with 3.6 hits per miss admitted ~72 per tick for its whole load;
     * pending jobs, per-slice decode limits and work leases still bound miss-heavy work.
     */
    static final long CACHE_WARM_RATIO=Math.max(1,Long.getLong("farfield.cacheWarmRatio",2L));
    private static final String[] INELIGIBLE={"outsideView","satisfied","refreshNoDisk","pending","failed","budget","feedback","building","native"};
    /** Diagnostic: first loadEligible condition that rejects the key (columns pending fold into native). */
    private int ineligibleReason(LodNodeKey key,HierarchySelector.View view){
        if(!inViewRoot(key,view))return 0;if(cpuLoadSatisfied(key)&&!refreshingResidents.contains(key))return 1;
        if(refreshingResidents.contains(key)&&!diskKeys.contains(key))return 2;if(pendingJobs.contains(key))return 3;
        if(failedLoads.contains(key))return 4;if(budgetDeferred.contains(key))return 5;if(debugAwaitingFeedback.contains(key))return 6;
        if(session.versions.containsKey(key))return 7;return 8;
    }
    private boolean loadEligible(LodNodeKey key,HierarchySelector.View view){
        return loadEligible(key,view,nodeStates.flags(key));
    }
    private boolean loadEligible(LodNodeKey key,HierarchySelector.View view,int flags){
        if(!inViewRoot(key,view)||(flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.INELIGIBLE_STATE_MASK)!=0)return false;
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)!=0
                &&(flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_DISK_KNOWN)==0)return false;
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)==0&&cpuLoadSatisfied(key,flags))return false;
        return !session.versions.containsKey(key)&&!hasNativePending(key)
                &&(key.level()!=0||!pendingColumns.contains(ChunkPos.pack(key.x(),key.z())));
    }

    private double loadPriority(LodNodeKey key,
            dev.farfield.lod.selection.ScreenSpaceView screen,boolean checkSurface,int playerSecY){
        if(checkSurface&&key.level()==0&&screen.visible(key)&&!liveNativeCoverage.ready(key)
                &&dev.farfield.lod.selection.SourceSurfaceHints.preferred(surfaceHints,key,playerSecY))
            return -3e8+screen.sourcePriority(key);
        long pk=key.packed();
        if(pk!=LodNodeKey.UNPACKED){
            long gp=key.level()<MAX_LEVEL?LodNodeKey.parentPacked(pk):pk;
            if(gp!=LodNodeKey.UNPACKED){
                double cached=preloadRanksPacked.get(gp);
                if(!Double.isNaN(cached))return cached;
                double val=computeParentPriority(key.level()<MAX_LEVEL?null:key,gp,screen);
                preloadRanksPacked.put(gp,val);
                return val;
            }
        }
        var group=key.level()<MAX_LEVEL?key.parent():key;
        long gp=group.packed();
        if(gp!=LodNodeKey.UNPACKED){
            double cached=preloadRanksPacked.get(gp);
            if(!Double.isNaN(cached))return cached;
            double val=computeParentPriority(group,gp,screen);
            preloadRanksPacked.put(gp,val);
            return val;
        }
        if(preloadRanksOverflow==null){
            preloadRanksOverflow=new it.unimi.dsi.fastutil.objects.Object2DoubleOpenHashMap<>(8);
            preloadRanksOverflow.defaultReturnValue(Double.NaN);
        }
        double cached=preloadRanksOverflow.getDouble(group);
        if(!Double.isNaN(cached))return cached;
        double val=computeParentPriority(group,LodNodeKey.UNPACKED,screen);
        preloadRanksOverflow.put(group,val);
        return val;
    }

    private double computeParentPriority(LodNodeKey parentOrNull,long gp,dev.farfield.lod.selection.ScreenSpaceView screen){
        LodNodeKey parent=parentOrNull!=null?parentOrNull:LodNodeKey.unpack(gp);
        long bytes=0;
        if(parent.level()>0){
            if(gp!=LodNodeKey.UNPACKED){
                for(int o=0;o<8;o++){
                    long cp=LodNodeKey.childPacked(gp,o);
                    if(cp!=LodNodeKey.UNPACKED){
                        long hint=residentCostHints.getEncodedPacked(cp);
                        bytes+=hint>=0L?dev.farfield.lod.selection.ResidentCostHints.bytesOf(hint)
                                :(nodeStates.hasPacked(cp,dev.farfield.lod.hierarchy.PackedNodeStateTable.RESIDENT_MASK)?0L:65536L);
                    }else{
                        var child=new LodNodeKey(parent.level()-1,(parent.x()<<1)+(o&1),(parent.y()<<1)+(o>>>2),(parent.z()<<1)+((o>>>1)&1));
                        long hint=residentCostHints.getEncoded(child);
                        bytes+=hint>=0L?dev.farfield.lod.selection.ResidentCostHints.bytesOf(hint):(residentContains(child)?0L:65536L);
                    }
                }
            }else{
                for(var child:parent.children()){
                    long hint=residentCostHints.getEncoded(child);
                    bytes+=hint>=0L?dev.farfield.lod.selection.ResidentCostHints.bytesOf(hint):(residentContains(child)?0L:65536L);
                }
            }
        }
        var coarse=resident.get(parent);
        int coarseCode=coarse!=null?coarse.lodCode():(emptyResidentContains(parent)?dev.farfield.lod.selection.ContentLod.EMPTY_CODE:0);
        return screen==null?residentBudget.workPriority(parent,bytes):screen.streamingPriority(parent,coarseCode,bytes);
    }

    private void loadBatchJob(Session current,List<LodNodeKey> requested) {
        loadSliceJob(current,requested,0);
    }
    private void queueVisibleRead(Session current,LodNodeKey key,boolean skipGeometry){
        Runnable load=new NodeRead(current,key,skipGeometry);
        var priority=new java.util.function.DoubleSupplier(){
            dev.farfield.lod.selection.ScreenSpaceView observed;double rank;
            public double getAsDouble(){var view=renderer.residencyView();if(view!=observed){
                rank=view==null?0:(view.visible(key)?0:1e9)+view.sourcePriority(key);observed=view;}return rank;}
        };
        if(!visibleReads.offer(load,priority)){
            readContinuations.add(load);loadOverflowBatches++;
        }
    }
    private final class NodeRead implements Runnable {
        final Session current;final LodNodeKey key;final boolean skipGeometry;
        NodeRead(Session current,LodNodeKey key,boolean skipGeometry){this.current=current;this.key=key;this.skipGeometry=skipGeometry;}
        public void run(){loadSliceJob(current,List.of(key),0,skipGeometry);}
    }
    /** Preserve batch publication/meshing while selecting the current visible frontier. */
    /**
     * Visible reads per owner turn (farfield.readBatch). Each turn also runs writeback, checkpoint, live and
     * publication steps (~2.4 ms); at 8 keys per turn a cache-warm reload read ~2,200 nodes per second while each
     * key took ~0.07 ms. The slice's 4 ms bound still yields to the rest of the turn.
     */
    static final int READ_BATCH=Math.clamp(Integer.getInteger("farfield.readBatch",32),1,128);
    /**
     * farfield.readTurnMillis (default 8; 0 keeps one batch): each owner turn keeps reading visible batches for this long.
     * At one 32-key batch per turn, reads advanced only as fast as turns did, and a single window-scan or writeback
     * turn costs tens of milliseconds, so a warm reload left ~250 accepted reads queued behind an idle mesh lane.
     */
    static final long READ_TURN_NANOS=Math.clamp(Long.getLong("farfield.readTurnMillis",8L),0L,50L)*1_000_000L;
    private void readVisibleTurn(){
        long started=System.nanoTime();
        do readVisibleBatch();
        while(System.nanoTime()-started<READ_TURN_NANOS&&!visibleReads.isEmpty()&&(session==null||session.cancelled||TerrainWorkExecutor.meshRemainingCapacity()>=READ_BATCH));
    }
    private void readVisibleBatch(){
        var first=visibleReads.poll();if(first==null)return;
        if(!(first instanceof NodeRead read)){first.run();return;}
        var keys=new ArrayList<LodNodeKey>();keys.add(read.key);
        for(int i=1;i<READ_BATCH;i++){
            var next=visibleReads.poll();if(next==null)break;
            if(next instanceof NodeRead node&&node.current==read.current&&node.skipGeometry==read.skipGeometry)keys.add(node.key);
            else {readContinuations.add(next);}
        }
        loadSliceJob(read.current,keys,0,read.skipGeometry);
    }
    private void loadSliceJob(Session current,List<LodNodeKey> all,int from) {
        loadSliceJob(current,all,from,false);
    }
    private void loadSliceJob(Session current,List<LodNodeKey> all,int from,boolean skipGeometry) {
        if(current.cancelled){current.staleJobs.addAndGet(Math.max(0,all.size()-from));return;}
        long sliceStarted=System.nanoTime();
        var loaded=new LinkedHashMap<LodNodeKey,VoxelTile>();
        int decodeLimit=Math.min(128,TerrainWorkExecutor.meshRemainingCapacity());
        var speculativeLeases=new ArrayList<SnapshotLease>();
        var missing=new HashSet<LodNodeKey>();
        var failed=new HashSet<LodNodeKey>();
        var decoding=new HashSet<LodNodeKey>();
        ArrayList<EmptyCoarseResult> emptyCoarseBatch=null;
        int end=from;
        boolean useGeometry=!skipGeometry&&geometryCacheActive(current);
        try{
            var slice=all.subList(from,Math.min(all.size(),from+READ_BATCH));
            if(dev.farfield.lod.ids.IdSource.DIRECT_L0){
                var coarse=new ArrayList<LodNodeKey>(slice.size());var leafKeys=new ArrayList<LodNodeKey>(slice.size());
                for(var key:slice)if(key.level()>0)coarse.add(key);else leafKeys.add(key);
                if(!coarse.isEmpty()){
                    if(!idCoarseOnDemandActive(current))current.storage.prefetchLoads(coarse);
                    else{
                        var storageCoarse=new ArrayList<LodNodeKey>(coarse.size());
                        for(var k:coarse)if(k.level()>0&&!current.idAdvertised.contains(k)&&!current.idWorld.complete(k,current.minY,current.height))storageCoarse.add(k);
                        if(!storageCoarse.isEmpty())current.storage.prefetchLoads(storageCoarse);
                    }
                }
                if(!leafKeys.isEmpty())prefetchL0Checks(current,leafKeys,useGeometry);
            }else current.storage.prefetchLoads(slice);
            if(useGeometry)current.geometry.prefetch(slice);
        }catch(IOException|RuntimeException ignored){}// the point reads below report real failures per key
        for(;end<all.size();end++) {
            if(end>from&&(end-from>=READ_BATCH||System.nanoTime()-sliceStarted>=4_000_000L))break;
            var key=all.get(end);
            if(!wanted(current,key)){current.staleJobs.incrementAndGet();continue;}
            current.loadStages.put(key,"GEOMETRY_READ");
            try {
                if(!dev.farfield.lod.ids.IdSource.DIRECT_L0&&dev.farfield.lod.MeshGroups.grouped(key)&&!current.storage.exterior(key)){
                    // Legacy VoxelTile mesh groups: the owner loads all eight members and meshes them as one 32³ tile.
                    boolean hasMember=current.storage.contains(key);
                    if(!hasMember){missing.add(key);continue;}
                    if(!dev.farfield.lod.MeshGroups.isOwner(key)){publishGroupEmpty(current,key,false);continue;}
                    if(loaded.size()>=decodeLimit)continue;
                    current.loadStages.put(key,"VOXEL_READ");
                    var members=new VoxelTile[8];boolean any=false;
                    for(var member:dev.farfield.lod.MeshGroups.members(key)){
                        if(current.storage.exterior(member))continue;
                        var tile=loadGroupMemberTile(current,member);
                        if(tile.isPresent()&&!tile.get().isKnownEmpty()){members[dev.farfield.lod.MeshGroups.octant(member)]=tile.get();any=true;}
                    }
                    if(!wanted(current,key)){current.staleJobs.incrementAndGet();continue;}
                    if(!any){publishGroupEmpty(current,key,true);continue;}
                    loaded.put(key,dev.farfield.lod.MeshGroups.combine(key,members));
                    continue;
                }
                boolean groupedDirect=dev.farfield.lod.ids.IdSource.DIRECT_L0&&dev.farfield.lod.MeshGroups.grouped(key);
                if(current.storage.exterior(key)) {
                    long srcStamp=sourceStampForCache(current,key),drvVer=derivedVersion(current,key);
                    completeHot(()->{if(session==current&&wanted(current,key)) {
                        addDiskKeys(List.of(key));putEmptyResident(key,srcStamp,drvVer);
                    }});
                    continue;
                }
                if(!groupedDirect&&derivedEmpty(current,key)){
                    long srcStamp=sourceStampForCache(current,key),drvVer=derivedVersion(current,key);
                    long version=current.sequence.incrementAndGet();current.versions.put(key,version);
                    completeHot(()->{try{if(session==current&&wanted(current,key)&&Objects.equals(current.versions.get(key),version)){
                        addDiskKeys(List.of(key));putEmptyResident(key,srcStamp,drvVer);failedLoads.remove(key);emptyMeshPublications++;
                    }}finally{current.versions.remove(key,version);}});continue;
                }
                if(useGeometry){
                    long version=current.sequence.incrementAndGet();
                    if(!Boolean.getBoolean("farfield.serialGeometryDecode")){
                        var input=current.geometry.read(key,()->current.facts.nodeStamp(key),()->derivedVersion(current,key),
                                current.materialGeneration,version,System.nanoTime(),current.speculative.containsKey(key)?prefetchBytes:meshBytes);
                        if(input!=null){
                            if(decodeGeometryRead(current,key,version,input)){decoding.add(key);continue;}
                            input.close();
                        }
                    }else{
                    var cached=current.geometry.load(key,()->current.facts.nodeStamp(key),()->derivedVersion(current,key),
                            current.materialGeneration,version,System.nanoTime(),current.speculative.containsKey(key)?prefetchBytes:meshBytes);
                    if(cached!=null){
                        current.loadStages.put(key,"PUBLICATION");
                        current.versions.put(key,version);
                        completePriority(()->{try{
                            if(session==current&&wanted(current,key)&&Objects.equals(current.versions.get(key),version)){
                                addDiskKey(key);
                                putResident(key,cached.tile());failedLoads.remove(key);if(current.speculative.containsKey(key))prefetchedResident.add(key);
                            }
                        }finally{current.versions.remove(key,version);cached.close();}});
                        continue;
                    }
                    }
                }
                if(dev.farfield.lod.ids.IdSource.DIRECT_L0&&key.level()==0){
                    if(loaded.size()+decoding.size()<decodeLimit){
                        if(dev.farfield.lod.MeshGroups.ENABLED)loadIdDirectGroupL0(current,key,missing,decoding);
                        else loadIdDirectL0(current,key,missing,decoding);
                    }
                    continue;
                }
                if(idCoarseOnDemandActive(current)&&key.level()>0&&(current.idAdvertised.contains(key)||current.idWorld.complete(key,current.minY,current.height))){
                    if(loaded.size()+decoding.size()<decodeLimit){
                        if(emptyCoarseBatch==null)emptyCoarseBatch=new ArrayList<>();
                        loadIdCoarseDirect(current,key,missing,decoding,emptyCoarseBatch);
                    }
                    continue;
                }
                if(loaded.size()>=decodeLimit)continue;
                current.loadStages.put(key,"VOXEL_READ");
                var tile=current.storage.load(key);
                if(!wanted(current,key)){current.staleJobs.incrementAndGet();continue;}
                if(tile.isEmpty()){missing.add(key);
                    // Direct mode: a coarse node the renderer wants but storage lacks (stamp-stale or never stored) is
                    // rebuilt from IDs right away when its ID node is complete.
                    if(ID_COARSE_DIRECT&&!idCoarseOnDemandActive(current)&&key.level()>0&&current.idWorld!=null&&!current.idDirty.containsKey(key)){
                        long now=System.nanoTime();current.idDirty.put(key,new long[]{now-ID_COARSE_MAX_DELAY_NANOS,now-ID_COARSE_QUIET_NANOS});current.idOnDemand++;
                        // An incomplete ID node (the window is still filling) cannot build it: merge it from stored children.
                        current.storage.requestRebuild(key);}}
                else {validateBrickDimension(key,current);
                    if(current.speculative.containsKey(key)){var speculative=SnapshotLease.tryAcquire(prefetchBytes,snapshotBytes(tile.get())*2+65536);if(speculative==null)continue;speculativeLeases.add(speculative);}
                    loaded.put(key,tile.get());}
            } catch(IOException|RuntimeException error) {
                failed.add(key);FarField.LOGGER.warn("FarField terrain load failed for {}",key,error);
            }
        }
        var requested=all.subList(from,end).stream().filter(key->!decoding.contains(key)).toList();
        if(end<all.size()){
            int next=end;
            readContinuations.add(()->loadSliceJob(current,all,next,skipGeometry));
        }
        if(emptyCoarseBatch!=null&&!emptyCoarseBatch.isEmpty()){
            var emptyBatch=List.copyOf(emptyCoarseBatch);
            complete(()->{
                for(var entry:emptyBatch){
                    try{if(session==current&&!current.cancelled&&wanted(current,entry.key())&&Objects.equals(current.versions.get(entry.key()),entry.version())){
                        if(!gpuDrivenActive())addDiskKey(entry.key());putEmptyResident(entry.key(),entry.sourceStamp(),entry.derivedVer());failedLoads.remove(entry.key());emptyMeshPublications++;
                    }}finally{current.versions.remove(entry.key(),entry.version());current.coarseWarmupDefers.remove(entry.key());}
                }
            });
        }
        PerformanceMetrics.elapsed(PerformanceMetrics.Stage.LOAD_SLICE,System.nanoTime()-sliceStarted);
        recordStorageStats(current);
        var invalidated=current.storage.drainInvalidations().withDiscarded(failed);invalidateVersions(current,invalidated);
        // Publish the I/O result in owner order, before asynchronous meshing. A delayed
        // callback must not invalidate a newer capture that has already completed.
        loaded.keySet().removeAll(invalidated.keys());
        completeHot(()->{
            if(session!=current)return;
            invalidateNodes(invalidated);failedLoads.addAll(failed);failedLoads.addAll(missing);
            renderer.streamingSourceAvailable(failed,false);renderer.streamingSourceAvailable(missing,false);
            missingDerived.addAll(missing);for(var key:failed)loadRetries.failed(key,ticks);
            missing.forEach(residentCostHints::invalidate);failed.forEach(residentCostHints::invalidate);
            gpuRequests.removeAll(missing);gpuRequests.removeAll(failed);
            refreshingResidents.removeAll(missing);refreshingResidents.removeAll(failed);
            boolean removed=false;
            for(var key:missing)if(removeDiskKey(key))removed=true;
            if(removed)diskRevision++;
            addDiskKeys(loaded.keySet());
            for(var key:missing)if(!CACHE_REPLAY&&key.level()==0&&knownFactKeys.contains(key))retryRebake(current,key);
        });
        var loadedKeys=Set.copyOf(loaded.keySet());
        mesh(current,loaded,(built,error)->{
            speculativeLeases.forEach(SnapshotLease::close);
            requested.forEach(current.loadStages::remove);
            for(var key:requested){if(current.speculative.remove(key)!=null&&session==current){if(built.containsKey(key))prefetchedResident.add(key);else if(!residentContains(key))prefetchCancelled++;}}
            if(session!=current)return;
            removePendingJobs(requested);
            if(error!=null){
                FarField.LOGGER.warn("FarField terrain mesh batch failed",error);
                for(var key:loadedKeys)if(!built.containsKey(key))failed.add(key);
            }
            failedLoads.addAll(failed);
            renderer.streamingSourceAvailable(failed,false);
            if(error!=null)for(var key:loadedKeys)if(!built.containsKey(key))loadRetries.failed(key,ticks);
        });
    }
    private Optional<VoxelTile> loadGroupMemberTile(Session current,LodNodeKey member)throws IOException{
        if(!dev.farfield.lod.ids.IdSource.DIRECT_L0||member.level()!=0)return current.storage.load(member);
        if(current.facts.hasKnownAirProof(member))return Optional.of(VoxelTile.emptyBrick(member.x(),member.z(),member.originBlockY(),1));
        if(idStoreNeighborhoodPending(current,member)||!idStoreContainsAndWarm(current,member))return Optional.empty();
        var store=current.idStore;if(store==null||current.idWorld==null)return Optional.empty();
        int[] window=ID_PROBE_WINDOW.get();var centre=store.faceWindow(member,window);
        if(centre==null)return Optional.empty();
        return Optional.ofNullable(current.rebaker.bakeIds(member,window,current.idWorld.palette(),centre.noise(),current.nativeSky));
    }
    private java.util.function.BooleanSupplier meshCancelSupplier(Session current,LodNodeKey key,long version){
        return new java.util.function.BooleanSupplier(){
            private int calls=1;
            @Override public boolean getAsBoolean(){
                if(current.cancelled||current.diagnosticPaused)return true;
                if(((++calls)&31)!=0)return false;
                return !Objects.equals(current.versions.get(key),version)||!wanted(current,key);
            }
        };
    }
    /** farfield.idDirectL0: reload an L0 geometry-cache miss straight from IdSectionStore on MESH workers. */
    private void loadIdDirectL0(Session current,LodNodeKey key,Set<LodNodeKey> missing,Set<LodNodeKey> decoding)throws IOException{
        ensureIdStore(current);
        var store=current.idStore;
        if(store==null||current.idStoreFailed||current.idWorld==null){missing.add(key);return;}
        if(idStoreNeighborhoodPending(current,key)){idDirectL0MissPending.incrementAndGet();return;}
        if(!store.containsAndWarm(key)){missing.add(key);return;}
        long sourceStamp=sourceStampForCache(current,key),derivedVer=derivedVersion(current,key);
        boolean speculative=current.speculative.containsKey(key);
        var lease=SnapshotLease.tryAcquire(speculative?prefetchBytes:meshBytes,4L*1024*1024);
        if(lease==null){current.meshDeferred.incrementAndGet();return;}
        long version=current.sequence.incrementAndGet();long submitted=System.nanoTime();
        current.inFlight.incrementAndGet();current.versions.put(key,version);current.loadStages.put(key,"MESH_QUEUED");
        int priority=gpuDrivenActive()||current.buildDesired.contains(key)?0:current.window!=null&&current.window.detailIncludes(key)?1:2;
        boolean accepted=TerrainWorkExecutor.tryExecuteMesh(priority,()->{
            current.loadStages.computeIfPresent(key,(ignored,state)->"MESH_RUNNING");
            RenderTile result=null;boolean absent=false,failed=false;
            try{
                if(!wanted(current,key)||!Objects.equals(current.versions.get(key),version))throw new CancellationException();
                int[] window=ID_PROBE_WINDOW.get();
                var centre=store.faceWindow(key,window);
                if(centre==null)absent=true;
                else{
                    java.util.function.BooleanSupplier cancelled=meshCancelSupplier(current,key,version);
                    var built=buildIdSection(current,key,window,centre.noise(),version,submitted,current.sourceTimeline.receipt(key,sourceStamp),lease,cancelled);
                    if(built==null)failed=true;
                    else{
                        result=built.withCacheStamp(sourceStamp,derivedVer);
                        current.meshJobs.incrementAndGet();
                        lease.resize(Math.max(1024L,meshBytes(result)+64L*1024));
                        queueGeometrySave(current,result,sourceStamp,derivedVer);
                        idDirectL0MissLoads.incrementAndGet();
                    }
                }
            }catch(CancellationException stale){current.staleJobs.incrementAndGet();}
            catch(IOException|RuntimeException error){failed=true;FarField.LOGGER.debug("Direct L0 load failed for {}",key,error);}
            RenderTile ready=result;boolean missingSection=absent,loadFailed=failed;
            finishDirectMeshLoad(current,key,version,speculative,lease,ready,false,0L,0L,missingSection,loadFailed,true);
        });
        if(accepted)decoding.add(key);
        else{current.versions.remove(key,version);lease.close();current.inFlight.decrementAndGet();current.meshDeferred.incrementAndGet();}
    }
    /** Loads and binary-meshes a 32³ L0 group straight from IdSectionStore on MESH workers, publishing all present octants atomically. */
    private void loadIdDirectGroupL0(Session current,LodNodeKey key,Set<LodNodeKey> missing,Set<LodNodeKey> decoding)throws IOException{
        ensureIdStore(current);
        var store=current.idStore;
        if(store==null||current.idStoreFailed||current.idWorld==null){missing.add(key);return;}
        var owner=dev.farfield.lod.MeshGroups.owner(key);
        if(decoding.contains(owner)||current.versions.containsKey(owner))return;
        if(!key.equals(owner)){
            boolean airProof=current.facts.hasInMemoryKnownAirProof(key);
            boolean stored=!airProof&&store.containsAndWarm(key);
            if(!stored&&!airProof)airProof=current.facts.hasKnownAirProof(key);
            if(!stored&&!airProof){missing.add(key);return;}
            boolean knownAir=airProof;
            long drvVer=current.idStoreGeneration;
            completePriority(()->{
                if(session!=current||current.cancelled||!wanted(current,key))return;
                if(knownAir){
                    if(!OWNER_ONLY_L0)addDiskKey(key);
                    publishDirectGroupEmpty(current,key,0L,drvVer);
                    emptyMeshPublications++;
                    failedLoads.remove(key);
                    return;
                }
                boolean ownerSettled=(residentContains(owner)||emptyResidentContains(owner)||gpuOnlyResidentKeys.contains(owner))
                        &&!refreshingResidents.contains(owner);
                if(ownerSettled){
                    if(emptyResidentContains(owner)){
                        removeEmptyResident(owner);
                        if(gpuDrivenActive()&&gpuRequests.size()<gpuRequestLimit())gpuRequests.add(owner);
                    }else{
                        long now=System.nanoTime();
                        Long last=idL0LastRefreshed.get(owner);
                        if(ID_L0_REFRESH_COOLDOWN_NANOS>0&&last!=null&&now-last<ID_L0_REFRESH_COOLDOWN_NANOS){
                            idL0Dirty.putIfAbsent(owner,now);
                        }else{
                            idL0Dirty.remove(owner);
                            idL0LastRefreshed.put(owner,now);
                            requestGroupRefresh(owner);
                        }
                    }
                }else if(gpuDrivenActive()&&gpuRequests.size()<gpuRequestLimit()){
                    gpuRequests.add(owner);
                }
            });
            return;
        }
        if(idStoreGroupNeighborhoodPending(current,owner)||groupNativePending(current,owner)){
            idDirectL0MissPending.incrementAndGet();
            return;
        }
        boolean anyStored=false,allAirOrExt=true;
        int ox=owner.x(),oy=owner.y(),oz=owner.z();
        int extMask=0;
        if(current.storage.exteriorL0Y(oy))extMask|=0x33;
        if(current.storage.exteriorL0Y(oy+1))extMask|=0xCC;
        int airMask=current.facts.inMemoryKnownAirMask(ox,oy,oz)&~extMask;
        int remainingMask=(~(airMask|extMask))&0xff;
        if(remainingMask!=0){
            if(dev.farfield.client.render.VulkanIdMesher.isGpuAvailable()&&!dev.farfield.client.render.VulkanIdMesher.accepting()){
                current.meshDeferred.incrementAndGet();
                return;
            }
            boolean memoryStored=false;
            for(int o=0;o<8;o++){
                if((remainingMask&(1<<o))==0)continue;
                int cx=ox+(o&1),cy=oy+((o>>>1)&1),cz=oz+((o>>>2)&1);
                if(store.isKnownPresentCached(cx,cy,cz)||current.idWorld.hasSection(cx,cy,cz)){
                    memoryStored=true;
                    break;
                }
            }
            if(memoryStored){
                anyStored=true;
                allAirOrExt=false;
            }else{
                int foundMask=store.containsAndWarmOctants(ox,oy,oz,remainingMask);
                if(foundMask!=0){
                    anyStored=true;
                    allAirOrExt=false;
                }else{
                    for(int o=0;o<8;o++){
                        if((remainingMask&(1<<o))==0)continue;
                        var member=new LodNodeKey(0,ox+(o&1),oy+((o>>>1)&1),oz+((o>>>2)&1));
                        if(current.facts.hasKnownAirProof(member))airMask|=1<<o;
                        else allAirOrExt=false;
                    }
                }
            }
        }
        if(!anyStored){
            if(allAirOrExt){
                long drvVer=current.idStoreGeneration;
                completePriority(()->{
                    if(session!=current||current.cancelled)return;
                    if(OWNER_ONLY_L0){
                        if(wanted(current,owner)){
                            if(!current.storage.exterior(owner))addDiskKey(owner);
                            if(!emptyResidentContains(owner)){
                                putEmptyResidentNow(owner,0L,drvVer);
                                emptyMeshPublications++;
                            }
                            failedLoads.remove(owner);
                        }
                    }else{
                        for(int o=0;o<8;o++){
                            var member=new LodNodeKey(0,ox+(o&1),oy+((o>>>1)&1),oz+((o>>>2)&1));
                            if(wanted(current,member)){
                                if(!current.storage.exterior(member))addDiskKey(member);
                                if(!emptyResidentContains(member)){
                                    putEmptyResidentNow(member,0L,drvVer);
                                    emptyMeshPublications++;
                                }
                                failedLoads.remove(member);
                            }
                        }
                    }
                    refreshingResidents.remove(owner);
                });
                return;
            }
            missing.add(owner);
            return;
        }
        final int knownAirMask=airMask,knownExtMask=extMask,skipOctantsMask=airMask|extMask;
        long derivedVer=derivedVersion(current,owner);
        boolean speculative=current.speculative.containsKey(owner);
        boolean gpuCandidate=dev.farfield.client.render.VulkanIdMesher.isGpuAvailable()
                &&current.rebaker.hasCurrentResources()
                &&dev.farfield.lod.facts.FastAppearance.ENABLED;
        var lease=SnapshotLease.tryAcquire(speculative?prefetchBytes:meshBytes,gpuCandidate?256L*1024L:4L*1024*1024);
        if(lease==null){current.meshDeferred.incrementAndGet();return;}
        long version=current.sequence.incrementAndGet();long submitted=System.nanoTime();
        current.inFlight.incrementAndGet();current.versions.put(owner,version);current.loadStages.put(owner,"GROUP_MESH_QUEUED");
        int priority=gpuDrivenActive()||current.buildDesired.contains(owner)?0:current.window!=null&&current.window.detailIncludes(owner)?1:2;
        boolean accepted=TerrainWorkExecutor.tryExecuteMesh(priority,()->{
            current.loadStages.computeIfPresent(owner,(ignored,state)->"GROUP_MESH_RUNNING");
            RenderTile result=null;boolean emptyBuilt=false,absent=false,failed=false;
            int presentMask=0,readyMask=0,diskMask=0;long ownerStamp=0L;
            boolean borrowedGpuWin=dev.farfield.client.render.VulkanIdMesher.isGpuAvailable()
                    &&current.rebaker.hasCurrentResources()
                    &&dev.farfield.lod.facts.FastAppearance.ENABLED;
            int[] window34=borrowedGpuWin?dev.farfield.client.render.VulkanIdMesher.borrowWindow34():ID_GROUP_WINDOW.get();
            boolean handedOffGpuWin=false;
            try{
                if(!wanted(current,owner)||!Objects.equals(current.versions.get(owner),version))throw new CancellationException();
                ownerStamp=sourceStampForCache(current,owner);
                int[][] octantNoise=ID_GROUP_NOISE.get();
                int skipNeighboursMask=current.facts.inMemoryKnownAirFaceNeighboursMask(ox,oy,oz);
                if(current.storage.exteriorL0Y(oy-1))skipNeighboursMask|=0x0F<<8;
                if(current.storage.exteriorL0Y(oy+2))skipNeighboursMask|=0x0F<<12;
                if(current.storage.exteriorL0Y(oy))skipNeighboursMask|=0b0101|(0b0101<<4)|(0b0011<<16)|(0b0011<<20);
                if(current.storage.exteriorL0Y(oy+1))skipNeighboursMask|=0b1010|(0b1010<<4)|(0b1100<<16)|(0b1100<<20);
                presentMask=store.groupFaceWindow(owner,skipOctantsMask,skipNeighboursMask,true,window34,octantNoise);
                if(presentMask==0){
                    int unskipped=(~skipOctantsMask)&0xff;
                    boolean allAirAfterLookup=true;
                    diskMask=knownAirMask;
                    readyMask=knownAirMask|knownExtMask;
                    for(int o=0;o<8;o++){
                        if((unskipped&(1<<o))==0)continue;
                        var m=new LodNodeKey(0,ox+(o&1),oy+((o>>>1)&1),oz+((o>>>2)&1));
                        if(current.facts.hasKnownAirProof(m)){diskMask|=1<<o;readyMask|=1<<o;}
                        else{allAirAfterLookup=false;}
                    }
                    if(allAirAfterLookup)emptyBuilt=true;else absent=true;
                }else{
                    diskMask=presentMask|knownAirMask;
                    readyMask=presentMask|knownAirMask|knownExtMask;
                    if(!OWNER_ONLY_L0){
                        for(int o=1;o<8;o++){
                            if((readyMask&(1<<o))!=0)continue;
                            var m=new LodNodeKey(0,ox+(o&1),oy+((o>>>1)&1),oz+((o>>>2)&1));
                            if(current.facts.hasKnownAirProof(m)){diskMask|=1<<o;readyMask|=1<<o;}
                            else if(current.storage.exterior(m)){readyMask|=1<<o;}
                        }
                    }
                    java.util.function.BooleanSupplier cancelled=meshCancelSupplier(current,owner,version);
                    if(dev.farfield.client.render.VulkanIdMesher.isGpuAvailable()
                            &&current.rebaker.hasCurrentResources()
                            &&dev.farfield.lod.facts.FastAppearance.ENABLED){
                        int[] gpuWin;
                        if(borrowedGpuWin){
                            gpuWin=window34;
                        }else{
                            gpuWin=dev.farfield.client.render.VulkanIdMesher.borrowWindow34();
                            System.arraycopy(window34,0,gpuWin,0,dev.farfield.client.render.VulkanIdMesher.WINDOW34_INTS);
                        }
                        int[] gpuBiomes=dev.farfield.client.render.VulkanIdMesher.borrowBiomes512();
                        int[] tmpUnique=ID_GROUP_UNIQUE_BIOMES.get();
                        int uniqueCount=dev.farfield.client.render.VulkanIdMesher.flattenBiomes(octantNoise,gpuBiomes,tmpUnique);
                        int[] uniqueBiomes=java.util.Arrays.copyOf(tmpUnique,uniqueCount);
                        int[][] noiseCopy=new int[8][];
                        for(int o=0;o<8;o++)if(octantNoise[o]!=null)noiseCopy[o]=octantNoise[o].clone();
                        int fDiskMask=diskMask,fReadyMask=readyMask;long fOwnerStamp=ownerStamp;
                        var palette=current.idWorld.palette();
                        var doneGuard=new java.util.concurrent.atomic.AtomicBoolean();
                        lease.resize(192L*1024L);
                        handedOffGpuWin=true;
                        dev.farfield.client.render.VulkanIdMesher.submit(new dev.farfield.client.render.VulkanIdMesher.Work(){
                            @Override public LodNodeKey owner(){return owner;}
                            @Override public int[] window34(){return gpuWin;}
                            @Override public int[][] octantNoise(){return noiseCopy;}
                            @Override public int[] biomeQuarts512(){return gpuBiomes;}
                            @Override public int[] uniqueBiomes(){return uniqueBiomes;}
                            @Override public int uniqueBiomeCount(){return uniqueBiomes.length;}
                            @Override public boolean sky(){return current.nativeSky;}
                            @Override public long sourceStamp(){return fOwnerStamp;}
                            @Override public long derivedVer(){return derivedVer;}
                            @Override public dev.farfield.client.facts.TerrainRebaker rebaker(){return current.rebaker;}
                            @Override public dev.farfield.lod.ids.IdPalette palette(){return palette;}
                            @Override public boolean isStale(){
                                return session!=current||current.cancelled||current.diagnosticPaused
                                        ||!Objects.equals(current.versions.get(owner),version);
                            }
                            @Override public void onGpuComplete(RenderTile gpuTile,boolean gpuEmpty){
                                if(!doneGuard.compareAndSet(false,true))return;
                                if(gpuTile==null&&!gpuEmpty){
                                    finishDirectGroup32Load(current,owner,fDiskMask,fReadyMask,version,speculative,lease,null,false,fOwnerStamp,derivedVer,false,false);
                                    return;
                                }
                                current.meshJobs.incrementAndGet();
                                if(gpuTile!=null)lease.resize(Math.max(1024L,meshBytes(gpuTile)+64L*1024));
                                idDirectL0MissLoads.incrementAndGet();
                                finishDirectGroup32Load(current,owner,fDiskMask,fReadyMask,version,speculative,lease,gpuTile,gpuEmpty,fOwnerStamp,derivedVer,false,false);
                            }
                            @Override public void onFallbackCpu(int[] w34,int[][] noiseFallback,Runnable releaseBuffers){
                                if(!doneGuard.compareAndSet(false,true)){releaseBuffers.run();return;}
                                if(session!=current||current.cancelled||current.diagnosticPaused||!Objects.equals(current.versions.get(owner),version)){
                                    releaseBuffers.run();
                                    finishDirectGroup32Load(current,owner,fDiskMask,fReadyMask,version,speculative,lease,null,false,fOwnerStamp,derivedVer,false,false);
                                    return;
                                }
                                boolean reaccepted=TerrainWorkExecutor.tryExecuteMesh(priority,()->{
                                    RenderTile fallbackTile=null;boolean fallbackEmpty=false,fallbackFailed=false;
                                    try{
                                        if(!wanted(current,owner)||!Objects.equals(current.versions.get(owner),version))throw new CancellationException();
                                        var fallbackCancelled=meshCancelSupplier(current,owner,version);
                                        long start=PerformanceMetrics.start();
                                        dev.farfield.lod.QuadMesh mesh;
                                        try{mesh=current.rebaker.meshGroup32Ids(owner,w34,palette,noiseFallback,current.nativeSky,fallbackCancelled);}
                                        finally{PerformanceMetrics.end(PerformanceMetrics.Stage.MESH,start);}
                                        if(mesh==null)fallbackFailed=true;
                                        else if(mesh.quadCount()==0){
                                            fallbackEmpty=true;current.meshJobs.incrementAndGet();idDirectL0MissLoads.incrementAndGet();
                                        }else{
                                            if(!lease.resize(Math.max(4L*1024*1024,mesh.byteSize()*3L+64L*1024))){current.meshDeferred.incrementAndGet();throw new CancellationException();}
                                            fallbackTile=packRenderTile(current,owner,owner.originBlockY(),mesh,0f,version,submitted,
                                                    current.sourceTimeline.receipt(owner,fOwnerStamp),fallbackCancelled).withCacheStamp(fOwnerStamp,derivedVer);
                                            current.meshJobs.incrementAndGet();
                                            lease.resize(Math.max(1024L,meshBytes(fallbackTile)+64L*1024));
                                            idDirectL0MissLoads.incrementAndGet();
                                        }
                                    }catch(CancellationException stale){current.staleJobs.incrementAndGet();}
                                    catch(RuntimeException err){fallbackFailed=true;FarField.LOGGER.debug("Fallback CPU group L0 load failed for {}",owner,err);}
                                    finally{releaseBuffers.run();}
                                    finishDirectGroup32Load(current,owner,fDiskMask,fReadyMask,version,speculative,lease,fallbackTile,fallbackEmpty,fOwnerStamp,derivedVer,false,fallbackFailed);
                                });
                                if(!reaccepted){
                                    releaseBuffers.run();
                                    finishDirectGroup32Load(current,owner,fDiskMask,fReadyMask,version,speculative,lease,null,false,fOwnerStamp,derivedVer,false,true);
                                }
                            }
                        });
                        return;
                    }
                    long start=PerformanceMetrics.start();
                    dev.farfield.lod.QuadMesh mesh;
                    try{mesh=current.rebaker.meshGroup32Ids(owner,window34,current.idWorld.palette(),octantNoise,current.nativeSky,cancelled);}
                    finally{PerformanceMetrics.end(PerformanceMetrics.Stage.MESH,start);}
                    if(mesh==null)failed=true;
                    else if(mesh.quadCount()==0){
                        emptyBuilt=true;
                        current.meshJobs.incrementAndGet();
                        idDirectL0MissLoads.incrementAndGet();
                    }else{
                        if(!lease.resize(Math.max(4L*1024*1024,mesh.byteSize()*3L+64L*1024))){current.meshDeferred.incrementAndGet();throw new CancellationException();}
                        result=packRenderTile(current,owner,owner.originBlockY(),mesh,0f,version,submitted,
                                current.sourceTimeline.receipt(owner,ownerStamp),cancelled).withCacheStamp(ownerStamp,derivedVer);
                        current.meshJobs.incrementAndGet();
                        lease.resize(Math.max(1024L,meshBytes(result)+64L*1024));
                        idDirectL0MissLoads.incrementAndGet();
                    }
                }
            }catch(CancellationException stale){current.staleJobs.incrementAndGet();}
            catch(IOException|RuntimeException error){failed=true;FarField.LOGGER.debug("Direct group L0 load failed for {}",owner,error);}
            finally{
                if(borrowedGpuWin&&!handedOffGpuWin)dev.farfield.client.render.VulkanIdMesher.releaseWindow34(window34);
            }
            finishDirectGroup32Load(current,owner,diskMask,readyMask,version,speculative,lease,result,emptyBuilt,ownerStamp,derivedVer,absent,failed);
        });
        if(accepted)decoding.add(owner);
        else{current.versions.remove(owner,version);lease.close();current.inFlight.decrementAndGet();current.meshDeferred.incrementAndGet();}
    }
    private void finishDirectGroup32Load(Session current,LodNodeKey owner,int diskMask,int readyMask,long version,boolean speculative,
            SnapshotLease lease,RenderTile ready,boolean emptyBuilt,long sourceStamp,long derivedVer,boolean missingSection,boolean loadFailed){
        completePriority(()->{
            try{
                if(session!=current||current.cancelled){
                    if(ready!=null&&!ready.mesh().sourceAvailable())renderer.invalidateStaleGpuMesh(owner,ready.mesh());
                    return;
                }
                if(missingSection){
                    missingDerived.add(owner);failedLoads.add(owner);refreshingResidents.remove(owner);
                    if(!gpuDrivenActive())renderer.streamingSourceAvailable(List.of(owner),false);
                    if(removeDiskKey(owner))diskRevision++;
                    if(!CACHE_REPLAY&&knownFactKeys.contains(owner))retryRebake(current,owner);
                }else if(loadFailed){
                    failedLoads.add(owner);loadRetries.failed(owner,ticks);refreshingResidents.remove(owner);
                    if(!gpuDrivenActive())renderer.streamingSourceAvailable(List.of(owner),false);
                }else if((ready!=null||emptyBuilt)&&wanted(current,owner)&&Objects.equals(current.versions.get(owner),version)){
                    if(!emptyBuilt||!gpuDrivenActive())addDiskKey(owner);
                    idL0LastRefreshed.put(owner,System.nanoTime());
                    if(emptyBuilt){putEmptyResidentNow(owner,sourceStamp,derivedVer);emptyMeshPublications++;}
                    else{
                        if(OWNER_ONLY_L0){long op=owner.packed();if(op!=LodNodeKey.UNPACKED)current.directGroupEmptyBits.remove(op);}
                        putResidentNow(owner,ready);
                    }
                    failedLoads.remove(owner);
                    if(speculative)prefetchedResident.add(owner);
                    if(!OWNER_ONLY_L0){
                        int ox=owner.x(),oy=owner.y(),oz=owner.z();
                        for(int o=1;o<8;o++){
                            if((readyMask&(1<<o))==0)continue;
                            var member=new LodNodeKey(0,ox+(o&1),oy+((o>>>1)&1),oz+((o>>>2)&1));
                            if((diskMask&(1<<o))!=0)addDiskKey(member);
                            if(wanted(current,member)){
                                if(!emptyResidentContains(member)){
                                    putEmptyResidentNow(member,sourceStamp,derivedVer);
                                    emptyMeshPublications++;
                                }
                                failedLoads.remove(member);
                            }
                        }
                    }
                }else if(ready!=null&&!ready.mesh().sourceAvailable()){
                    renderer.invalidateStaleGpuMesh(owner,ready.mesh());
                }
            }finally{finishGeometryRead(current,owner,version);lease.close();current.inFlight.decrementAndGet();if(current.cancelled)submitEssential(()->{});}
        });
    }
    private static final int[] EMPTY_INTS=new int[0];
    private static final ThreadLocal<int[]> COARSE_UNIQUE_BIOMES=ThreadLocal.withInitial(()->new int[4096]);
    private record EmptyCoarseResult(LodNodeKey key,long version,long sourceStamp,long derivedVer){}

    private void finishDirectMeshLoad(Session current,LodNodeKey key,long version,boolean speculative,SnapshotLease lease,
            RenderTile ready,boolean emptyReady,long emptySourceStamp,long emptyDerivedVer,
            boolean missingSection,boolean loadFailed,boolean retryFactsOnMissing){
        finishDirectMeshLoad(current,key,version,speculative,lease,ready,emptyReady,emptySourceStamp,emptyDerivedVer,
                missingSection,loadFailed,retryFactsOnMissing,false);
    }
    private void finishDirectMeshLoad(Session current,LodNodeKey key,long version,boolean speculative,SnapshotLease lease,
            RenderTile ready,boolean emptyReady,long emptySourceStamp,long emptyDerivedVer,
            boolean missingSection,boolean loadFailed,boolean retryFactsOnMissing,boolean shortWarmupRetry){
        completePriority(()->{
            try{
                if(session!=current||current.cancelled){
                    if(ready!=null&&!ready.mesh().sourceAvailable())renderer.invalidateStaleGpuMesh(key,ready.mesh());
                    return;
                }
                if(!(loadFailed&&shortWarmupRetry))current.coarseWarmupDefers.remove(key);
                if(missingSection){
                    missingDerived.add(key);failedLoads.add(key);refreshingResidents.remove(key);
                    if(!gpuDrivenActive())renderer.streamingSourceAvailable(List.of(key),false);
                    if(removeDiskKey(key))diskRevision++;
                    if(retryFactsOnMissing&&!CACHE_REPLAY&&knownFactKeys.contains(key))retryRebake(current,key);
                }else if(loadFailed){
                    failedLoads.add(key);
                    if(shortWarmupRetry)loadRetries.failedAfter(key,ticks,4L);
                    else loadRetries.failed(key,ticks);
                    refreshingResidents.remove(key);
                    if(!gpuDrivenActive())renderer.streamingSourceAvailable(List.of(key),false);
                }else if((ready!=null||emptyReady)&&wanted(current,key)&&Objects.equals(current.versions.get(key),version)){
                    if(!emptyReady||!gpuDrivenActive())addDiskKey(key);
                    if(emptyReady){putEmptyResident(key,emptySourceStamp,emptyDerivedVer);emptyMeshPublications++;}
                    else putResident(key,ready);
                    failedLoads.remove(key);
                    if(speculative)prefetchedResident.add(key);
                }else if(ready!=null&&!ready.mesh().sourceAvailable()){
                    renderer.invalidateStaleGpuMesh(key,ready.mesh());
                }
            }finally{finishGeometryRead(current,key,version);lease.close();current.inFlight.decrementAndGet();if(current.cancelled)submitEssential(()->{});}
        });
    }
    private static boolean idCoarsePending(Session current,LodNodeKey key){
        if(current.idStorePending.isEmpty())return false;
        long pk=key.packed();
        if(current.idStorePendingUnpacked.get()==0&&pk!=LodNodeKey.UNPACKED&&key.level()>=1&&key.level()<=6){
            return current.idStorePendingAncestors.containsKey(pk);
        }
        int level=key.level(),kx=key.x(),ky=key.y(),kz=key.z();
        for(var p:current.idStorePending.keySet()){
            if(p.level()==0&&(p.x()>>level)==kx&&(p.y()>>level)==ky&&(p.z()>>level)==kz)return true;
        }
        return false;
    }
    /** farfield.idCoarseOnDemand: build and mesh a requested coarse node directly from IdWorld on MESH workers (or async GPU compute). */
    private void loadIdCoarseDirect(Session current,LodNodeKey key,Set<LodNodeKey> missing,Set<LodNodeKey> decoding,
            List<EmptyCoarseResult> emptyCoarseBatch)throws IOException{
        var world=current.idWorld;var builder=current.idCoarse;var meshBuilder=current.idCoarseMesh;
        if(world==null||(builder==null&&meshBuilder==null)){missing.add(key);return;}
        long sourceStamp=sourceStampForCache(current,key);
        long derivedVer=derivedVersion(current,key);
        if(idCoarsePending(current,key)){idCoarseOnDemandPending.incrementAndGet();return;}
        if(world.isEmptyComplete(key,current.minY,current.height)){
            long version=current.sequence.incrementAndGet();current.versions.put(key,version);
            idCoarseOnDemandEmpty.incrementAndGet();
            if(emptyCoarseBatch!=null){
                emptyCoarseBatch.add(new EmptyCoarseResult(key,version,sourceStamp,derivedVer));
                return;
            }
            complete(()->{try{if(session==current&&!current.cancelled&&wanted(current,key)&&Objects.equals(current.versions.get(key),version)){
                if(!gpuDrivenActive())addDiskKey(key);putEmptyResident(key,sourceStamp,derivedVer);failedLoads.remove(key);emptyMeshPublications++;
            }}finally{current.versions.remove(key,version);current.coarseWarmupDefers.remove(key);}});
            return;
        }
        int[] coarseFlags=current.rebaker.peekCoarseStateFlags(world.palette());
        if(coarseFlags!=null&&world.isEnclosedFullOpaque(key,current.minY,current.height,coarseFlags,dev.farfield.client.facts.TerrainRebaker.ID_FLAG_FULL_OPAQUE)){
            long version=current.sequence.incrementAndGet();current.versions.put(key,version);
            idCoarseOnDemandEnclosed.incrementAndGet();
            idCoarseOnDemandEmpty.incrementAndGet();
            if(emptyCoarseBatch!=null){
                emptyCoarseBatch.add(new EmptyCoarseResult(key,version,sourceStamp,derivedVer));
                return;
            }
            complete(()->{try{if(session==current&&!current.cancelled&&wanted(current,key)&&Objects.equals(current.versions.get(key),version)){
                if(!gpuDrivenActive())addDiskKey(key);putEmptyResident(key,sourceStamp,derivedVer);failedLoads.remove(key);emptyMeshPublications++;
            }}finally{current.versions.remove(key,version);current.coarseWarmupDefers.remove(key);}});
            return;
        }
        boolean speculative=current.speculative.containsKey(key);
        boolean gpuCandidate=dev.farfield.client.render.VulkanIdMesher.isCoarseGpuAvailable()
                &&key.level()>=1&&key.level()<=6
                &&meshBuilder!=null
                &&dev.farfield.client.facts.TerrainRebaker.ID_COARSE_DIRECT_MESH&&ID_DIRECT_MESH
                &&dev.farfield.client.facts.TerrainRebaker.ID_COARSE_FAST
                &&dev.farfield.lod.facts.FastAppearance.ENABLED
                &&!geometryCacheActive(current)
                &&current.rebaker.hasCurrentResources();
        if(gpuCandidate&&!dev.farfield.client.render.VulkanIdMesher.acceptingCoarse()){current.meshDeferred.incrementAndGet();return;}
        var lease=SnapshotLease.tryAcquire(speculative?prefetchBytes:meshBytes,gpuCandidate?128L*1024L:4L*1024*1024);
        if(lease==null){current.meshDeferred.incrementAndGet();return;}
        long version=current.sequence.incrementAndGet();long submitted=System.nanoTime();
        current.inFlight.incrementAndGet();current.versions.put(key,version);current.loadStages.put(key,"COARSE_MESH_QUEUED");
        int priority=gpuDrivenActive()||current.buildDesired.contains(key)?0:current.window!=null&&current.window.detailIncludes(key)?1:2;
        boolean accepted=TerrainWorkExecutor.tryExecuteMesh(priority,()->{
            current.loadStages.computeIfPresent(key,(ignored,state)->"COARSE_MESH_RUNNING");
            long meshStart=System.nanoTime();
            boolean gpuEligible=dev.farfield.client.render.VulkanIdMesher.isCoarseGpuAvailable()
                    &&key.level()>=1&&key.level()<=6
                    &&meshBuilder!=null
                    &&dev.farfield.client.facts.TerrainRebaker.ID_COARSE_DIRECT_MESH&&ID_DIRECT_MESH
                    &&dev.farfield.client.facts.TerrainRebaker.ID_COARSE_FAST
                    &&dev.farfield.lod.facts.FastAppearance.ENABLED
                    &&!geometryCacheActive(current)
                    &&current.rebaker.hasCurrentResources();
            if(gpuEligible){
                try{
                    if(!wanted(current,key)||!Objects.equals(current.versions.get(key),version))throw new CancellationException();
                    if(idCoarsePending(current,key))throw new CancellationException();
                    if(!current.rebaker.hasCurrentResources()){
                        finishDirectMeshLoad(current,key,version,speculative,lease,null,false,sourceStamp,derivedVer,false,true,false);
                        return;
                    }
                    var coarse=world.coarseInputs(key);
                    var snap=coarse.nodes();
                    if(snap[0]==null||snap[7]==null
                            ||dev.farfield.client.facts.TerrainRebaker.unknownInside(key,snap[0],current.minY,current.height)
                            ||dev.farfield.client.facts.TerrainRebaker.unknownInside(key,snap[7],current.minY,current.height)){
                        boolean absent=!world.complete(key,current.minY,current.height);
                        finishDirectMeshLoad(current,key,version,speculative,lease,null,false,sourceStamp,derivedVer,absent,!absent,false);
                        return;
                    }
                    boolean noSolid=snap[0].onlyEmptyOrUnknown(dev.farfield.lod.ids.IdWorld.EMPTY_STATE);
                    boolean noFluid=snap[7].onlyEmptyOrUnknown(dev.farfield.lod.ids.IdWorld.EMPTY_STATE);
                    if(noSolid&&noFluid){
                        current.meshJobs.incrementAndGet();
                        idCoarseOnDemandLoads.incrementAndGet();
                        idCoarseOnDemandNanos.addAndGet(System.nanoTime()-meshStart);
                        finishDirectMeshLoad(current,key,version,speculative,lease,null,true,sourceStamp,derivedVer,false,false,false);
                        return;
                    }
                    var gpuView=current.rebaker.prepareCoarseGpuView(world.palette(),snap[0],snap[7],noSolid,noFluid);
                    boolean skipFast=false;
                    if(gpuView!=null&&gpuView.deferUnwarmed()){
                        if(!gpuView.unwarmedStates().isEmpty()){
                            current.urgentWarmStates.addAll(gpuView.unwarmedStates());
                            current.warmStates.addAll(gpuView.unwarmedStates());
                        }
                        if(current.coarseWarmupDefers.merge(key,1,Integer::sum)<=4){
                            finishDirectMeshLoad(current,key,version,speculative,lease,null,false,sourceStamp,derivedVer,false,true,false,true);
                            return;
                        }
                        skipFast=true;
                        gpuView=null;
                    }
                    if(gpuView!=null&&!gpuView.deferUnwarmed()&&!noSolid&&noFluid
                            &&snap[0].allFullOpaque(gpuView.flags(),dev.farfield.client.facts.TerrainRebaker.ID_FLAG_FULL_OPAQUE)){
                        boolean enclosed=true;
                        for(int f=0;f<6;f++){
                            if(snap[1+f]==null||!snap[1+f].boundaryFaceAllFullOpaque(
                                    f,gpuView.flags(),dev.farfield.client.facts.TerrainRebaker.ID_FLAG_FULL_OPAQUE)){
                                enclosed=false;break;
                            }
                        }
                        if(enclosed){
                            current.meshJobs.incrementAndGet();
                            idCoarseOnDemandEnclosed.incrementAndGet();
                            idCoarseOnDemandLoads.incrementAndGet();
                            idCoarseOnDemandNanos.addAndGet(System.nanoTime()-meshStart);
                            finishDirectMeshLoad(current,key,version,speculative,lease,null,true,sourceStamp,derivedVer,false,false,false);
                            return;
                        }
                    }
                    if(gpuView!=null&&trySubmitCoarseGpu(current,world,key,coarse,noSolid,noFluid,gpuView,
                            version,speculative,lease,submitted,sourceStamp,derivedVer,priority,meshStart)){
                        return;
                    }
                    runCoarseCpuMesh(current,world,key,coarse,null,builder,meshBuilder,version,speculative,lease,submitted,sourceStamp,derivedVer,meshStart,gpuView==null||skipFast);
                    return;
                }catch(CancellationException stale){
                    current.staleJobs.incrementAndGet();
                    finishDirectMeshLoad(current,key,version,speculative,lease,null,false,sourceStamp,derivedVer,false,false,false);
                    return;
                }catch(RuntimeException error){
                    FarField.LOGGER.debug("On-demand ID coarse GPU prep failed for {}",key,error);
                    finishDirectMeshLoad(current,key,version,speculative,lease,null,false,sourceStamp,derivedVer,false,true,false);
                    return;
                }
            }
            runCoarseCpuMesh(current,world,key,null,builder,builder,meshBuilder,version,speculative,lease,submitted,sourceStamp,derivedVer,meshStart,false);
        });
        if(accepted)decoding.add(key);
        else{current.versions.remove(key,version);lease.close();current.inFlight.decrementAndGet();current.meshDeferred.incrementAndGet();}
    }

    private boolean trySubmitCoarseGpu(
            Session current,dev.farfield.lod.ids.IdWorld world,LodNodeKey key,
            dev.farfield.lod.ids.IdWorld.CoarseInputs coarse,boolean noSolid,boolean noFluid,
            dev.farfield.client.facts.TerrainRebaker.CoarseGpuView gpuView,
            long version,boolean speculative,SnapshotLease lease,long submitted,
            long sourceStamp,long derivedVer,int priority,long meshStart){
        var snap=coarse.nodes();
        int[] flags=gpuView.flags(),fLayerOcc=gpuView.fLayerOcc();
        var palette=world.palette();
        int[] input=dev.farfield.client.render.VulkanIdMesher.borrowCoarseInput();
        try{
            if(!noSolid){
                snap[0].cellsInto(input,dev.farfield.client.render.VulkanIdMesher.COARSE_SOLID_OFF);
                for(int f=0;f<6;f++){
                    dev.farfield.client.render.VulkanIdMesher.packCoarseAroundFace(
                            snap[1+f],f,input,dev.farfield.client.render.VulkanIdMesher.COARSE_SOLID_AROUND_OFF+f*256);
                }
            }
            if(!noFluid){
                snap[7].cellsInto(input,dev.farfield.client.render.VulkanIdMesher.COARSE_FLUID_OFF);
                for(int f=0;f<6;f++){
                    dev.farfield.client.render.VulkanIdMesher.packCoarseAroundFace(
                            snap[8+f],f,input,dev.farfield.client.render.VulkanIdMesher.COARSE_FLUID_AROUND_OFF+f*256);
                }
            }
            byte[] drops=!noFluid?coarse.fluidDrops():null;
            boolean hasDrops=drops!=null;
            if(hasDrops){
                dev.farfield.client.render.VulkanIdMesher.packCoarseDrops(drops,input,dev.farfield.client.render.VulkanIdMesher.COARSE_DROPS_OFF);
            }
            boolean solidTinted=!noSolid&&dev.farfield.client.facts.TerrainRebaker.nodeHasAnyFlag(
                    snap[0],flags,dev.farfield.client.facts.TerrainRebaker.ID_FLAG_SOLID_TINTED);
            boolean fluidTinted=!noFluid&&dev.farfield.client.facts.TerrainRebaker.nodeHasAnyFlag(
                    snap[7],flags,dev.farfield.client.facts.TerrainRebaker.ID_FLAG_FLUID_TINTED);
            boolean singleBiome=false;
            int singleBiomeCol=0;
            int[] tmpUnique=COARSE_UNIQUE_BIOMES.get();
            int uniqueCount=0;
            if(!solidTinted&&!fluidTinted){
                singleBiome=true;
            }else{
                var cache=Session.ID_QUART_CACHE.get();
                cache.begin(world);
                try{
                    int cellSize=1<<key.level(),halfCell=cellSize>>1;
                    int ox=key.x()*16*cellSize,oy=key.y()*16*cellSize,oz=key.z()*16*cellSize;
                    int minQuartY=current.minY>>2,maxQuartY=(int)(((long)current.minY+current.height-1)>>2);
                    if(dev.farfield.client.facts.TerrainRebaker.ID_FAST_SINGLE_TINT){
                        int b=cache.noiseBiome(world,(ox+cellSize*8)>>2,Math.clamp((oy+cellSize*8)>>2,minQuartY,maxQuartY),(oz+cellSize*8)>>2);
                        if(b==Integer.MIN_VALUE){dev.farfield.client.render.VulkanIdMesher.releaseCoarseInput(input);return false;}
                        int col=b<0?0:b+1;
                        if(col>65535){dev.farfield.client.render.VulkanIdMesher.releaseCoarseInput(input);return false;}
                        singleBiome=true;
                        singleBiomeCol=col;
                        tmpUnique[0]=b;
                        uniqueCount=1;
                    }else{
                        int uniformBox=findUniformCoarseBoxBiome(world,ox,oy,oz,cellSize,minQuartY,maxQuartY,cache);
                        if(uniformBox>=0&&(uniformBox+1)<=65535){
                            singleBiome=true;
                            singleBiomeCol=uniformBox+1;
                            tmpUnique[0]=uniformBox;
                            uniqueCount=1;
                        }else{
                        int sOff=dev.farfield.client.render.VulkanIdMesher.COARSE_SOLID_OFF;
                        int fOff=dev.farfield.client.render.VulkanIdMesher.COARSE_FLUID_OFF;
                        int bOff=dev.farfield.client.render.VulkanIdMesher.COARSE_BIOMES_OFF;
                        int flagsLen=flags.length;
                        int lastQx=Integer.MIN_VALUE,lastQy=Integer.MIN_VALUE,lastQz=Integer.MIN_VALUE,lastBiome=Integer.MIN_VALUE;
                        int lastU=Integer.MIN_VALUE;
                        for(int y=0;y<16;y++){
                            boolean intY=y>0&&y<15;
                            int by=oy+y*cellSize+halfCell;
                            int qy=Math.clamp(by>>2,minQuartY,maxQuartY);
                            int yGrid=y<<8,byGrid=y<<7;
                            for(int z=0;z<16;z++){
                                boolean intYZ=intY&&z>0&&z<15;
                                int bz=oz+z*cellSize+halfCell;
                                int qz=bz>>2;
                                int zGrid=yGrid|(z<<4),bzGrid=byGrid|(z<<3);
                                int sRow=sOff+zGrid,fRow=fOff+zGrid,bRow=bOff+bzGrid;
                                int pairLo=0;
                                for(int x=0;x<16;x++){
                                    boolean interior=intYZ&&x>0&&x<15;
                                    boolean needBiome=false;
                                    if(solidTinted){
                                        int sc=input[sRow+x];
                                        if(sc!=dev.farfield.lod.ids.IdNode.UNKNOWN&&(sc>>>8)!=dev.farfield.lod.ids.IdWorld.EMPTY_STATE){
                                            int sid=sc>>>8;
                                            if(sid<flagsLen&&(flags[sid]&dev.farfield.client.facts.TerrainRebaker.ID_FLAG_SOLID_TINTED)!=0){
                                                if(!interior)needBiome=true;
                                                else{
                                                    int sBase=sRow+x;
                                                    int w=input[sBase-1],e=input[sBase+1],d=input[sBase-256],u=input[sBase+256],n=input[sBase-16],s=input[sBase+16];
                                                    if((w|e|d|u|n|s)<0
                                                            ||!fullOpaque(w>>>8,flags)||!fullOpaque(e>>>8,flags)
                                                            ||!fullOpaque(d>>>8,flags)||!fullOpaque(u>>>8,flags)
                                                            ||!fullOpaque(n>>>8,flags)||!fullOpaque(s>>>8,flags)){
                                                        needBiome=true;
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if(!needBiome&&fluidTinted){
                                        int fc=input[fRow+x];
                                        if(fc!=dev.farfield.lod.ids.IdNode.UNKNOWN&&(fc>>>8)!=dev.farfield.lod.ids.IdWorld.EMPTY_STATE){
                                            int fid=fc>>>8;
                                            if(fid<flagsLen&&(flags[fid]&dev.farfield.client.facts.TerrainRebaker.ID_FLAG_FLUID_TINTED)!=0){
                                                if(!interior||(fLayerOcc[fid]&3)!=2)needBiome=true;
                                                else{
                                                    int fBase=fRow+x;
                                                    if((input[fBase-1]>>>8)!=fid||(input[fBase+1]>>>8)!=fid
                                                            ||(input[fBase-256]>>>8)!=fid||(input[fBase+256]>>>8)!=fid
                                                            ||(input[fBase-16]>>>8)!=fid||(input[fBase+16]>>>8)!=fid){
                                                        needBiome=true;
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    int col=0;
                                    if(needBiome){
                                        int bx=ox+x*cellSize+halfCell;
                                        int qx=bx>>2;
                                        int biome;
                                        if(qx==lastQx&&qy==lastQy&&qz==lastQz)biome=lastBiome;
                                        else{
                                            biome=cache.noiseBiome(world,qx,qy,qz);
                                            if(biome==Integer.MIN_VALUE){dev.farfield.client.render.VulkanIdMesher.releaseCoarseInput(input);return false;}
                                            lastQx=qx;lastQy=qy;lastQz=qz;lastBiome=biome;
                                        }
                                        col=biome<0?0:biome+1;
                                        if(col>65535){dev.farfield.client.render.VulkanIdMesher.releaseCoarseInput(input);return false;}
                                        if(uniqueCount==0||biome!=lastU){
                                            boolean seen=false;
                                            for(int k=0;k<uniqueCount;k++){if(tmpUnique[k]==biome){seen=true;break;}}
                                            if(!seen){
                                                if(uniqueCount>=tmpUnique.length){dev.farfield.client.render.VulkanIdMesher.releaseCoarseInput(input);return false;}
                                                tmpUnique[uniqueCount++]=biome;
                                            }
                                            lastU=biome;
                                        }
                                    }
                                    if((x&1)==0)pairLo=col;
                                    else input[bRow+(x>>1)]=pairLo|(col<<16);
                                }
                            }
                        }
                        if(uniqueCount==0){
                            singleBiome=true;
                            singleBiomeCol=0;
                        }else if(uniqueCount==1){
                            singleBiome=true;
                            int b=tmpUnique[0];
                            singleBiomeCol=b<0?0:b+1;
                        }
                        }
                    }
                }finally{cache.end();}
            }

            input[0]=dev.farfield.client.render.VulkanIdMesher.packCoarseJobFlags(
                    key.level(),current.nativeSky,!noSolid,!noFluid,hasDrops,singleBiome);
            input[1]=singleBiomeCol;
            for(int p=2;p<8;p++)input[p]=0;
            int[] uniqueBiomes=uniqueCount==0?EMPTY_INTS:Arrays.copyOf(tmpUnique,uniqueCount);
            if(!lease.resize(96L*1024L)){
                dev.farfield.client.render.VulkanIdMesher.releaseCoarseInput(input);
                current.meshDeferred.incrementAndGet();
                throw new CancellationException();
            }
            idCoarseOnDemandNanos.addAndGet(System.nanoTime()-meshStart);
            var doneGuard=new java.util.concurrent.atomic.AtomicBoolean();
            dev.farfield.client.render.VulkanIdMesher.submitCoarse(new dev.farfield.client.render.VulkanIdMesher.CoarseWork(){
                @Override public LodNodeKey owner(){return key;}
                @Override public int[] inputWords(){return input;}
                @Override public dev.farfield.lod.ids.IdWorld.CoarseInputs coarseInputs(){return coarse;}
                @Override public int[] uniqueBiomes(){return uniqueBiomes;}
                @Override public int uniqueBiomeCount(){return uniqueBiomes.length;}
                @Override public long sourceStamp(){return sourceStamp;}
                @Override public long derivedVer(){return derivedVer;}
                @Override public dev.farfield.client.facts.TerrainRebaker rebaker(){return current.rebaker;}
                @Override public dev.farfield.lod.ids.IdPalette palette(){return palette;}
                @Override public boolean isStale(){
                    return session!=current||current.cancelled||current.diagnosticPaused
                            ||!Objects.equals(current.versions.get(key),version)||idCoarsePending(current,key);
                }
                @Override public java.util.function.Supplier<dev.farfield.client.facts.TerrainRebaker.CoarseMeshResult> cpuCheckSupplier(){
                    return ()->{
                        var c=Session.ID_QUART_CACHE.get();
                        c.begin(world);
                        try{
                            return current.rebaker.meshCoarseIds(key,snap[0],snap[7],palette,current.idBiomes,
                                    Session.coarseNeighbours(key,snap,coarse.fluidDrops()),current.minY,current.height,()->false);
                        }finally{c.end();}
                    };
                }
                @Override public void onGpuComplete(RenderTile gpuTile,boolean gpuEmpty){
                    if(!doneGuard.compareAndSet(false,true))return;
                    if(gpuTile==null&&!gpuEmpty){
                        finishDirectMeshLoad(current,key,version,speculative,lease,null,false,sourceStamp,derivedVer,false,false,false);
                        return;
                    }
                    current.meshJobs.incrementAndGet();
                    idCoarseOnDemandLoads.incrementAndGet();
                    if(gpuTile!=null)lease.resize(Math.max(1024L,meshBytes(gpuTile)+64L*1024));
                    finishDirectMeshLoad(current,key,version,speculative,lease,gpuTile,gpuEmpty,sourceStamp,derivedVer,false,false,false);
                }
                @Override public void onFallbackCpu(dev.farfield.lod.ids.IdWorld.CoarseInputs fallbackInputs){
                    if(!doneGuard.compareAndSet(false,true))return;
                    if(session!=current||current.cancelled||current.diagnosticPaused||!Objects.equals(current.versions.get(key),version)){
                        finishDirectMeshLoad(current,key,version,speculative,lease,null,false,sourceStamp,derivedVer,false,false,false);
                        return;
                    }
                    boolean reaccepted=TerrainWorkExecutor.tryExecuteMesh(priority,()->runCoarseCpuMesh(
                            current,world,key,fallbackInputs,null,current.idCoarse,current.idCoarseMesh,
                            version,speculative,lease,submitted,sourceStamp,derivedVer,System.nanoTime(),false));
                    if(!reaccepted){
                        finishDirectMeshLoad(current,key,version,speculative,lease,null,false,sourceStamp,derivedVer,false,true,false);
                    }
                }
            });
            return true;
        }catch(CancellationException stale){
            dev.farfield.client.render.VulkanIdMesher.releaseCoarseInput(input);
            throw stale;
        }catch(RuntimeException error){
            dev.farfield.client.render.VulkanIdMesher.releaseCoarseInput(input);
            throw error;
        }
    }

    static int findUniformCoarseBoxBiome(dev.farfield.lod.ids.IdWorld world,int ox,int oy,int oz,int cellSize,int minQuartY,int maxQuartY){
        var cache=Session.ID_QUART_CACHE.get();
        cache.begin(world);
        try{return findUniformCoarseBoxBiome(world,ox,oy,oz,cellSize,minQuartY,maxQuartY,cache);}
        finally{cache.end();}
    }

    static int findUniformCoarseBoxBiome(dev.farfield.lod.ids.IdWorld world,int ox,int oy,int oz,int cellSize,int minQuartY,int maxQuartY,Session.QuartBiomeCache cache){
        int halfCell=cellSize>>1;
        int minSx=((ox+halfCell)>>2)>>2;
        int maxSx=((ox+15*cellSize+halfCell)>>2)>>2;
        int qy0=Math.clamp((oy+halfCell)>>2,minQuartY,maxQuartY);
        int qy1=Math.clamp((oy+15*cellSize+halfCell)>>2,minQuartY,maxQuartY);
        int minSy=qy0>>2,maxSy=qy1>>2;
        int minSz=((oz+halfCell)>>2)>>2;
        int maxSz=((oz+15*cellSize+halfCell)>>2)>>2;
        long count=(long)(maxSx-minSx+1)*(maxSy-minSy+1)*(maxSz-minSz+1);
        if(count<=0L||count>64L)return -1;
        int first=-1;
        for(int sy=minSy;sy<=maxSy;sy++){
            for(int sz=minSz;sz<=maxSz;sz++){
                for(int sx=minSx;sx<=maxSx;sx++){
                    int u=cache.uniformSectionBiome(world,sx,sy,sz);
                    if(u<0)return -1;
                    if(first<0)first=u;
                    else if(u!=first)return -1;
                }
            }
        }
        return first;
    }

    private static boolean fullOpaque(int id,int[] flags){
        return id!=dev.farfield.lod.ids.IdWorld.EMPTY_STATE&&id<flags.length
                &&(flags[id]&dev.farfield.client.facts.TerrainRebaker.ID_FLAG_FULL_OPAQUE)!=0;
    }

    private void runCoarseCpuMesh(
            Session current,dev.farfield.lod.ids.IdWorld world,LodNodeKey key,
            dev.farfield.lod.ids.IdWorld.CoarseInputs preFetched,
            java.util.function.Function<LodNodeKey,VoxelTile> builder,
            java.util.function.Function<LodNodeKey,VoxelTile> fallbackBuilder,
            java.util.function.BiFunction<LodNodeKey,java.util.function.BooleanSupplier,dev.farfield.client.facts.TerrainRebaker.CoarseMeshResult> meshBuilder,
            long version,boolean speculative,SnapshotLease lease,long submitted,
            long sourceStamp,long derivedVer,long meshStart,boolean skipFast){
        RenderTile result=null;boolean emptyBuilt=false,absent=false,failed=false;
        try{
            if(!wanted(current,key)||!Objects.equals(current.versions.get(key),version))throw new CancellationException();
            if(idCoarsePending(current,key))throw new CancellationException();
            if(!current.rebaker.hasCurrentResources())failed=true;
            else if(meshBuilder!=null){
                java.util.function.BooleanSupplier cancelled=meshCancelSupplier(current,key,version);
                long start=PerformanceMetrics.start();
                dev.farfield.client.facts.TerrainRebaker.CoarseMeshResult built;
                try{
                    built=preFetched!=null
                            ?current.meshCoarseIdsFromInputs(key,preFetched,cancelled,skipFast)
                            :meshBuilder.apply(key,cancelled);
                }finally{PerformanceMetrics.end(PerformanceMetrics.Stage.MESH,start);}
                if(cancelled.getAsBoolean()||idCoarsePending(current,key))throw new CancellationException();
                if(built==null){
                    if(!world.complete(key,current.minY,current.height))absent=true;
                    else failed=true;
                }else{
                    if(built.knownEmpty()){emptyBuilt=true;if(CACHE_ZERO_FACE)result=RenderTile.empty(key).withCacheStamp(sourceStamp,derivedVer);}
                    else{
                        var mesh=built.mesh();
                        if(!lease.resize(Math.max(4L*1024*1024,mesh.byteSize()*3L+64L*1024))){current.meshDeferred.incrementAndGet();throw new CancellationException();}
                        result=packRenderTile(current,key,key.originBlockY(),mesh,built.lodError(),
                                version,submitted,current.sourceTimeline.receipt(key,sourceStamp),cancelled)
                                .withCacheStamp(sourceStamp,derivedVer);
                        lease.resize(Math.max(1024L,meshBytes(result)+64L*1024));
                    }
                    current.meshJobs.incrementAndGet();
                    if(result!=null)queueGeometrySave(current,result,sourceStamp,derivedVer);
                    idCoarseOnDemandLoads.incrementAndGet();
                    idCoarseOnDemandNanos.addAndGet(System.nanoTime()-meshStart);
                }
            }else if(fallbackBuilder!=null){
                var tile=fallbackBuilder.apply(key);
                if(tile==null){
                    if(!world.complete(key,current.minY,current.height))absent=true;
                    else failed=true;
                }else{
                    if(!wanted(current,key)||!Objects.equals(current.versions.get(key),version))throw new CancellationException();
                    if(idCoarsePending(current,key))throw new CancellationException();
                    if(tile.isKnownEmpty()){emptyBuilt=true;if(CACHE_ZERO_FACE)result=RenderTile.empty(key).withCacheStamp(sourceStamp,derivedVer);}
                    else{
                        if(!lease.resize(buildReservation(tile))){current.meshDeferred.incrementAndGet();throw new CancellationException();}
                        result=build(current,key,tile,version,submitted,current.sourceTimeline.receipt(key,sourceStamp))
                                .withCacheStamp(sourceStamp,derivedVer);
                        lease.resize(Math.max(1024L,meshBytes(result)+64L*1024));
                    }
                    current.meshJobs.incrementAndGet();
                    if(result!=null)queueGeometrySave(current,result,sourceStamp,derivedVer);
                    idCoarseOnDemandLoads.incrementAndGet();
                    idCoarseOnDemandNanos.addAndGet(System.nanoTime()-meshStart);
                }
            }else failed=true;
        }catch(CancellationException stale){current.staleJobs.incrementAndGet();}
        catch(RuntimeException error){failed=true;FarField.LOGGER.debug("On-demand ID coarse load failed for {}",key,error);}
        finishDirectMeshLoad(current,key,version,speculative,lease,result,emptyBuilt,sourceStamp,derivedVer,absent,failed,false);
    }
    /** CPU decode owns bytes only; the owner and client each validate before publication. */
    private boolean decodeGeometryRead(Session current,LodNodeKey key,long version,GeometryPageStore.Read input){
        current.inFlight.incrementAndGet();current.versions.put(key,version);current.loadStages.put(key,"GEOMETRY_DECODE");
        boolean accepted=TerrainWorkExecutor.tryExecuteMesh(current.buildDesired.contains(key)?0:1,()->{
            GeometryPageStore.Loaded decoded=null;Throwable failure=null;
            try{if(wanted(current,key)&&Objects.equals(current.versions.get(key),version))decoded=input.decode();}
            catch(IOException|RuntimeException error){failure=error;}
            var result=decoded;var error=failure;
            submitEssential(()->{
                boolean publish=false;
                try{
                    if(result!=null)current.geometry.decoded(input,true);else if(error!=null)current.geometry.decoded(input,false);
                    publish=result!=null&&wanted(current,key)&&Objects.equals(current.versions.get(key),version)
                            &&result.tile().cacheStamp().equals(cacheStamp(current,key));
                    if(publish){
                        current.loadStages.put(key,"PUBLICATION");
                        completePriority(()->{try{
                            if(session==current&&wanted(current,key)&&Objects.equals(current.versions.get(key),version)){
                                addDiskKey(key);putResident(key,result.tile());failedLoads.remove(key);
                                if(current.speculative.containsKey(key))prefetchedResident.add(key);
                            }
                        }finally{finishGeometryRead(current,key,version);input.close();current.inFlight.decrementAndGet();if(current.cancelled)submitEssential(()->{});}});
                    }else{
                        input.close();boolean owns=current.versions.remove(key,version);
                        if(owns&&wanted(current,key)){current.loadStages.put(key,"QUEUED_IO");queueVisibleRead(current,key,true);}
                        else completePriority(()->finishGeometryRead(current,key,version));
                    }
                }catch(IOException|RuntimeException problem){
                    input.close();boolean owns=current.versions.remove(key,version);
                    if(owns&&wanted(current,key))queueVisibleRead(current,key,true);else completePriority(()->finishGeometryRead(current,key,version));
                }finally{if(!publish){current.inFlight.decrementAndGet();if(current.cancelled)submitEssential(()->{});}}
            });
        });
        if(!accepted){current.versions.remove(key,version);current.inFlight.decrementAndGet();}
        return accepted;
    }
    /** Mesh groups: an empty member, or an owner whose whole group is empty, published like a known-empty leaf. */
    private void publishGroupEmpty(Session current,LodNodeKey key,boolean owner)throws IOException{
        long srcStamp=sourceStampForCache(current,key),drvVer=derivedVersion(current,key);
        long version=current.sequence.incrementAndGet();current.versions.put(key,version);
        complete(()->{try{if(session==current&&wanted(current,key)&&Objects.equals(current.versions.get(key),version)){
            if(owner)groupEmptyOwners.add(key);
            addDiskKey(key);putEmptyResident(key,srcStamp,drvVer);failedLoads.remove(key);emptyMeshPublications++;
        }}finally{current.versions.remove(key,version);}});
    }
    private void finishGeometryRead(Session current,LodNodeKey key,long version){
        current.versions.remove(key,version);current.loadStages.remove(key);current.speculative.remove(key);
        if(session==current)removePendingJob(key);
    }
    /** Called only by the serial I/O owner; immutable snapshots never access Minecraft here. */
    private static boolean wanted(Session current,LodNodeKey key){return !current.cancelled&&!current.diagnosticPaused&&current.window!=null&&current.window.includes(key)
            &&(current.speculative.getOrDefault(key,current.predictionEpoch)==current.predictionEpoch||current.buildDesired.contains(key));}
    private void mesh(Session current, Map<LodNodeKey,VoxelTile> tiles, BiConsumer<Map<LodNodeKey,RenderTile>,Throwable> done) {
        long version=current.sequence.incrementAndGet();
        var built=new HashMap<LodNodeKey,RenderTile>();
        var failure=new AtomicReference<Throwable>();var remaining=new AtomicInteger(1);
        var leases=new ArrayList<SnapshotLease>();var keys=new ArrayList<LodNodeKey>();
        Runnable finish=()->{
            if(remaining.decrementAndGet()!=0)return;
            complete(()->{
                try {
                    built.keySet().removeIf(key->!wanted(current,key)||!Objects.equals(current.versions.get(key),version));
                    keys.forEach(key->current.versions.remove(key,version));done.accept(built,failure.get());
                }finally{leases.forEach(SnapshotLease::close);}
            });
        };
        var ordered=new ArrayList<>(tiles.keySet());
        if(current.window!=null)ordered.sort(current.window.priority());
        try {
            for(var key:ordered) {
                if(!wanted(current,key)){current.staleJobs.incrementAndGet();continue;}
                VoxelTile tile=tiles.get(key);
                long sourceStamp,derivedVersion;
                try{sourceStamp=current.facts.nodeStamp(key);derivedVersion=derivedVersion(current,key);}
                catch(IOException error){failure.compareAndSet(null,error);continue;}
                if(dev.farfield.lod.MeshGroups.grouped(key)&&tile.width()!=32){
                    // Mesh groups: a single rebuilt leaf is not meshed. Its group owner rebuilds from storage; a member
                    // is published empty (ready once stored).
                    long stampSource=sourceStamp,stampDerived=derivedVersion;
                    complete(()->{if(session!=current||!wanted(current,key))return;
                        if(!dev.farfield.lod.MeshGroups.isOwner(key))putEmptyResident(key,stampSource,stampDerived);
                        requestGroupRefresh(dev.farfield.lod.MeshGroups.owner(key));groupLeafSkips++;});
                    continue;
                }
                if(tile.isKnownEmpty()){
                    var empty=RenderTile.empty(key).withCacheStamp(sourceStamp,derivedVersion);
                    long stampSource=sourceStamp,stampDerived=derivedVersion;
                    current.versions.put(key,version);keys.add(key);
                    complete(()->{if(session==current&&wanted(current,key)&&Objects.equals(current.versions.get(key),version)){
                        built.put(key,empty);putEmptyResident(key,stampSource,stampDerived);failedLoads.remove(key);emptyMeshPublications++;
                    }});continue;
                }
                // Queued work owns its input only. Reserve the output immediately before execution,
                // then shrink to the immutable result instead of charging worst-case faces until upload.
                long inputBytes=Math.addExact(snapshotBytes(tile)*2,64L*1024);
                var lease=SnapshotLease.tryAcquire(meshBytes,inputBytes);
                if(lease==null){current.meshDeferred.incrementAndGet();continue;}
                long submitted=System.nanoTime();current.versions.put(key,version);remaining.incrementAndGet();
                current.loadStages.computeIfPresent(key,(ignored,state)->"MESH_QUEUED");
                var sourceAccepted=current.sourceTimeline.receipt(key,sourceStamp);
                int priority=current.buildDesired.contains(key)?0:current.window.detailIncludes(key)?1:2;
                boolean accepted=TerrainWorkExecutor.tryExecuteMesh(priority,()->{
                    current.loadStages.computeIfPresent(key,(ignored,state)->"MESH_RUNNING");
                    RenderTile result=null;Throwable error=null;
                    try {
                        if(!wanted(current,key)||!Objects.equals(current.versions.get(key),version))throw new CancellationException();
                        long reservation=buildReservation(tile);
                        if(!lease.resize(reservation)){current.meshDeferred.incrementAndGet();}
                        else {
                            var early=current.earlyMeshes.remove(key);
                            if(early!=null&&early.tile()==tile){result=early.mesh().withCacheStamp(sourceStamp,derivedVersion);earlyMeshReused.incrementAndGet();}
                            else{result=build(current,key,tile,version,submitted,sourceAccepted).withCacheStamp(sourceStamp,derivedVersion);current.meshJobs.incrementAndGet();}
                            dev.farfield.diagnostics.DisplayTrace.mark(key,dev.farfield.diagnostics.DisplayTrace.Stage.MESHED);
                            if(!dev.farfield.lod.MeshGroups.grouped(key))queueGeometrySave(current,result,sourceStamp,derivedVersion);
                            long retained=meshBytes(result)+snapshotBytes(tile)+64L*1024;
                            if(retained>reservation)throw new IllegalStateException("Build output exceeded reservation");
                            lease.resize(retained);
                        }
                    }catch(CancellationException stale){current.staleJobs.incrementAndGet();}
                    catch(Throwable problem){result=null;error=problem;}
                    RenderTile ready=result;Throwable problem=error;long completed=System.nanoTime();
                    complete(()->{
                        try {
                            PerformanceMetrics.end(PerformanceMetrics.Stage.MESH_READY_WAIT,completed);
                            if(problem!=null)failure.compareAndSet(null,problem);
                            if(ready!=null&&session==current&&wanted(current,key)&&Objects.equals(current.versions.get(key),version)) {
                                if(dev.farfield.lod.MeshGroups.isOwner(key)&&tile.width()==32)groupTiles.add(ready);
                                built.put(key,ready);putResident(key,ready);failedLoads.remove(key);
                                if(DETAIL_RADIUS>0&&key.level()==0){
                                    if(!tile.hasDetails()&&ready.mesh().quadCount()>0)proxyLeaves.add(key);
                                    else{proxyLeaves.remove(key);detailRequested.remove(key);}
                                }
                            }else if(ready!=null)current.staleJobs.incrementAndGet();
                        }finally{finish.run();}
                    });
                });
                if(accepted){leases.add(lease);keys.add(key);}
                else {lease.close();current.versions.remove(key,version);current.meshDeferred.incrementAndGet();finish.run();}
            }
        }finally{finish.run();}
    }

    /** Encoding is CPU work; only bounded, immutable compressed records enter the I/O queue. */
    /**
     * farfield.cacheZeroFace (default on): a solid node with no visible faces also gets a geometry page. Its source is
     * not air, so no empty marker covers it, and without a page every warm reload re-decoded and re-meshed thousands of
     * them on the serial owner. Reads of zero-face pages were always supported.
     */
    static final boolean CACHE_ZERO_FACE=!"false".equalsIgnoreCase(System.getProperty("farfield.cacheZeroFace"));
    private void queueGeometrySave(Session current,RenderTile tile,long sourceStamp,long derivedVersion){
        if(tile.mesh().quadCount()==0){geometrySaveZeroFace.incrementAndGet();if(!CACHE_ZERO_FACE)return;}
        if(!geometryCacheActive(current)||current.cancelled||diskUsage.overBudget())return;
        if(!geometryWriteback.hasCapacity()){geometrySaveLaneFull.incrementAndGet();return;}
        long reservation=tile.artifact()!=null
                ?Math.max(16384L,16384L+(long)tile.mesh().quadCount()*32L)
                :Math.max(tile.mesh().sourceWorkBytes(),Math.max(32768L,VoxelMemory.estimatedBytes(tile.mesh())));
        var lease=SnapshotLease.tryAcquire(geometryCacheBytes,reservation);if(lease==null){geometrySaveNoBudget.incrementAndGet();return;}
        var cpuProof=dev.farfield.client.cache.CpuGeometryResidency.Proof.of(tile,current.materialGeneration);
        current.inFlight.incrementAndGet();
        Runnable release=()->{lease.close();current.inFlight.decrementAndGet();if(current.cancelled)submitEssential(()->{});};
        if(!TerrainWorkExecutor.tryExecuteCacheEncoding(()->encodeAndEnqueueGeometrySave(current,tile,sourceStamp,derivedVersion,lease,cpuProof,release))){
            var mc=Minecraft.getInstance();
            if((mc==null||!mc.isSameThread())&&geometryWriteback.hasCapacity()){
                encodeAndEnqueueGeometrySave(current,tile,sourceStamp,derivedVersion,lease,cpuProof,release);
            }else{
                geometrySaveLaneFull.incrementAndGet();release.run();
            }
        }
    }
    private void encodeAndEnqueueGeometrySave(Session current,RenderTile tile,long sourceStamp,long derivedVersion,
                                              SnapshotLease lease,dev.farfield.client.cache.CpuGeometryResidency.Proof cpuProof,Runnable release){
        boolean transferred=false;
        try{
            if(current.cancelled||diskUsage.overBudget())return;
            GeometryPageStore.Encoded encoded;
            if(tile.artifact()!=null)encoded=GeometryPageStore.encode(tile);
            else try(var source=tile.mesh().openSource(lease)){encoded=GeometryPageStore.encode(tile);}
            if(!lease.resize(encoded.bytes().length+512L))return;
            var node=tile.key();
            submitEssential(()->geometryWriteback.enqueue(current.geometry,node,sourceStamp,derivedVersion,encoded,
                    ()->{try{return !current.cancelled&&!diskUsage.overBudget()&&current.facts.nodeStamp(node)==sourceStamp
                            &&derivedVersion(current,node)==derivedVersion;}catch(IOException error){return false;}},
                    ()->{release.run();recordStorageStats(current);},
                    ()->queueSavedCpuRelease(current,cpuProof)));
            transferred=true;
        }catch(IOException|RuntimeException error){FarField.LOGGER.debug("Geometry cache encoding skipped for {}",tile.key(),error);}
        finally{if(!transferred)release.run();}
    }

    /** Includes transient growth/copies, packed output and retained scratch, before work is queued. */
    private static long buildReservation(VoxelTile tile) {
        long quads=TileMesher.maximumQuadCount(TileMesher.meshSource(tile));
        return Math.addExact(snapshotBytes(tile)*2,64L*1024+quads*256L);
    }
    private static long snapshotBytes(VoxelTile tile){return VoxelMemory.estimatedBytes(tile);}
    private static void invalidateVersions(Session current, Set<LodNodeKey> keys) {
        // Mesh groups: an owner mesh in flight was built from the member that just changed.
        keys.forEach(key->{current.versions.remove(key);if(dev.farfield.lod.MeshGroups.grouped(key))current.versions.remove(dev.farfield.lod.MeshGroups.owner(key));});
        if(current.scan!=null)current.scan.forget(keys);
    }
    private static void invalidateVersions(Session current, HierarchyStorage.Invalidations changes) { invalidateVersions(current,changes.keys()); }
    /**
     * Rebuilding the stats map read every storage, database and geometry counter after each commit (about a tenth of the
     * owner thread while rebuilds drain). Readers are status lines and a cumulative warm-cache
     * ratio, so the map is rebuilt at most every 250 ms; {@link #recordStorageStatsNow} forces it.
     */
    private static void recordStorageStats(Session current) {
        current.seedPreviewNodes=current.storage.previewNodes();
        long now=System.nanoTime();
        if(current.storageStatsAt!=0&&now-current.storageStatsAt<250_000_000L)return;
        recordStorageStatsNow(current);
    }
    private static void recordStorageStatsNow(Session current) {
        current.storageStatsAt=System.nanoTime();
        current.seedPreviewNodes=current.storage.previewNodes();
        var stats=new LinkedHashMap<String,Object>(current.storage.storageStats());
        stats.put("seedPreviewLogicalBytes",current.storage.previewBytes());
        stats.put("remoteCoverageNodes",current.storage.remoteCoverageNodes());
        stats.put("refreshingCoverageNodes",current.storage.refreshingCoverageNodes());
        stats.putAll(current.facts.database().storageStats());stats.putAll(current.geometry.stats());
        stats.put("remoteCommitGroups",current.remoteGroups);stats.put("remoteMergedBatches",current.remoteMerged);
        current.facts.storageStats().forEach((name,value)->stats.put("facts"+Character.toUpperCase(name.charAt(0))+name.substring(1),value));
        stats.putAll(Map.of("changedLeaves",current.changedLeaves,"ancestorPatches",current.storage.patchedOctants(),
                "storageReads",current.storage.payloadLoads(),"regionCommits",current.storage.committedBatches(),
                "decodedCacheBytes",current.storage.decodedCacheBytes(),"recoveredTailBytes",current.storage.recoveredTailBytes(),
                "captureBatches",current.captureBatches,"pendingRepairs",current.storage.pendingRepairCount()));
        current.ioStats=Map.copyOf(stats);
    }
    private void diskChanged() { diskIndex = null; diskRevision++; }
    private boolean removeDiskKey(LodNodeKey key) {
        if (!diskKeys.remove(key)) return false;
        if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.disk(key,false);
        dirtyDiskAdded.remove(key);dirtyDiskRemoved.add(key);
        if (diskPriority != null) diskPriority.remove(key);
        if (diskIndex != null) diskIndex.remove(key);
        return true;
    }
    private void reorderDiskPriorityIfNeeded() {
        if ((!diskPriorityDirty && (diskPriority == null || !diskPriority.isDirty())) || diskPriority == null || window == null) return;
        diskPriority.reorderRanked(window);
        diskPriorityDirty = false;
    }
    private static boolean mayHaveExteriorChildren(Session current,Collection<LodNodeKey> keys){
        for(var key:keys){
            if(key.level()>0
                    &&!dev.farfield.lod.hierarchy.HierarchyStorage.exterior(key,current.minY,current.height)
                    &&(key.originBlockY()<current.minY
                            ||(long)key.originBlockY()+key.spanBlocks()>(long)current.minY+current.height))return true;
        }
        return false;
    }
    private boolean isUnpublishedWarmDiskKey(LodNodeKey key) {
        long pk = key.packed();
        boolean known = pk != LodNodeKey.UNPACKED
                ? nodeStates.hasPacked(pk, dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_DISK_KNOWN)
                : diskKeys.contains(key);
        return !known && window.includes(key);
    }

    private boolean addDiskKeyInternal(LodNodeKey key){
        return addDiskKeyInternal(key, false);
    }

    private boolean addDiskKeyInternal(LodNodeKey key, boolean windowChecked){
        long pk=key.packed();
        int flags=pk!=LodNodeKey.UNPACKED?nodeStates.flagsPacked(pk):nodeStates.flags(key);
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_DISK_KNOWN)!=0
                ||(!windowChecked&&!window.includes(key)))return false;
        if(pk!=LodNodeKey.UNPACKED)dev.farfield.lod.hierarchy.PackedNodeStateTable.addPackedKnownAbsent(diskKeys,pk,flags);
        else if(!diskKeys.add(key))return false;
        dev.farfield.diagnostics.TargetTimeline.mark(key,dev.farfield.diagnostics.TargetTimeline.Event.DISK_KNOWN);
        diskBounds.add(key);
        if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.disk(key,true);
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_FAILED)!=0)failedLoads.remove(key);
        if(!dirtyDiskRemoved.isEmpty())dirtyDiskRemoved.remove(key);
        dirtyDiskAdded.add(key);
        diskPriority.add(key);if(diskIndex!=null)diskIndex.add(key);
        return true;
    }
    private static final int DISK_LIMIT_REORDER_SLACK=8192;
    private boolean enforceDiskKeyLimit(){
        return enforceDiskKeyLimit(!inDrainSweep&&(windowCatchUp&CATCH_UP_DISK)==0);
    }
    private boolean enforceDiskKeyLimit(boolean allowReorder){
        if(diskKeys.size()<=StreamingWindow.MAX_DISK_KNOWN_NODES)return false;
        if(diskPriorityDirty&&!allowReorder&&diskKeys.size()<=StreamingWindow.MAX_DISK_KNOWN_NODES+DISK_LIMIT_REORDER_SLACK)return false;
        reorderDiskPriorityIfNeeded();
        boolean removed=false;
        while(diskKeys.size()>StreamingWindow.MAX_DISK_KNOWN_NODES){
            removeDiskKey(diskPriority.last());metadataOmitted++;removed=true;
        }
        return removed;
    }
    private void addDiskKey(LodNodeKey key){
        if(window==null)return;
        if(diskKeys.contains(key)){
            if(!gpuDrivenActive())renderer.streamingSourceAvailable(List.of(key),true);
            return;
        }
        var current=session;
        boolean needExteriorCheck=key.level()>0&&current!=null
                &&!dev.farfield.lod.hierarchy.HierarchyStorage.exterior(key,current.minY,current.height)
                &&(key.originBlockY()<current.minY||(long)key.originBlockY()+key.spanBlocks()>(long)current.minY+current.height);
        if(!needExteriorCheck){
            if(!gpuDrivenActive())renderer.streamingSourceAvailable(List.of(key),true);
            if(addDiskKeyInternal(key)){enforceDiskKeyLimit();diskRevision++;}
            return;
        }
        addDiskKeys(List.of(key));
    }
    private void addDiskKeys(Collection<LodNodeKey> keys) {
        addDiskKeys(keys, false);
    }

    private void addWarmDiskKeys(Collection<LodNodeKey> keys) {
        addDiskKeys(keys, true);
    }

    private void addDiskKeys(Collection<LodNodeKey> keys, boolean windowChecked) {
        if(window==null||keys.isEmpty())return;boolean changed=false;
        var current=session;
        boolean expanded=current!=null&&mayHaveExteriorChildren(current,keys);
        if(expanded)keys=current.storage.withExteriorChildren(keys);
        if(!gpuDrivenActive())renderer.streamingSourceAvailable(keys,true);
        boolean trustedWindow=windowChecked&&!expanded;
        if(windowChecked&&diskPriority!=null&&keys.size()>=32
                &&(long)diskKeys.size()+keys.size()<=StreamingWindow.MAX_DISK_KNOWN_NODES){
            diskPriority.markDirty();
        }
        for(var key:keys)if(addDiskKeyInternal(key,trustedWindow))changed=true;
        if(enforceDiskKeyLimit())changed=true;
        if(changed)diskRevision++;
    }

    private void evict(Minecraft mc) {
        if ((withinCpuBudget()) || mc.player == null) return;
        var view = view(mc);
        residentBudget.view(view.x(),view.y(),view.z());
        var victims=residentBudget.trimPreservingCoverage(cpuBudget(),config.residentNodeLimit(),Integer.MAX_VALUE);
        if(victims!=null)for(var key:victims)deferResident(key);
    }
    private void deferResident(LodNodeKey key) {
        removeResident(key);budgetDeferred.add(key);gpuRequests.remove(key);budgetDeferrals++;
    }

    private long cpuBudget() { return Math.min((long)config.maxCpuMemoryMiB()*1024*1024,memoryPressure.residentLimit()); }
    private long gpuOnlyStateBytes(){return gpuOnlyResidentKeys.size()*dev.farfield.client.render.CpuResidentCost.GPU_ONLY_STATE_BYTES;}
    private long gpuOnlyCredit(LodNodeKey key){return gpuOnlyResidentKeys.contains(key)?dev.farfield.client.render.CpuResidentCost.GPU_ONLY_STATE_BYTES:0;}
    private void updateResidentBytes(){
        long external=gpuOnlyStateBytes();residentBudget.externalBytes(external);
        residentBytes=residentPayloads.totalBytes()+external;
    }
    /** The upload event carries metadata only. Never retain the source mesh in a completion receipt. */
    private void uploadedCpuGeometry(RenderTile uploaded){
        var tile=resident.get(uploaded.key());
        if(tile!=null&&!tile.knownEmpty()&&tile.mesh().sourceIdentity()==uploaded.mesh().sourceIdentity()){
            residentBudget.gpuBacked(tile.key(),true);checkCpuGeometryRelease(tile);
        }
    }
    private void gpuGeometryEvicted(LodNodeKey key){
        residentBudget.gpuBacked(key,false);
        if(!gpuOnlyResidentKeys.remove(key))return;
        syncActiveL0Watch(key);
        updateResidentBytes();
        budgetDeferred.remove(key);
        boolean cpuPresent=residentContains(key);
        desiredResidency.changed(key,true,cpuPresent);
        if(!cpuPresent&&!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.missing(key);
    }
    private void requestCpuGeometry(RenderTile descriptor){
        var tile=resident.get(descriptor.key());
        if(session==null||tile==null||tile.mesh().sourceAvailable()
                ||tile.mesh().sourceIdentity()!=descriptor.mesh().sourceIdentity())return;
        if(gpuRequests.size()<1024&&gpuRequests.add(tile.key()))cpuGeometryReloadRequests++;
    }
    private static final int CPU_RELEASE_BATCH=64;
    private final ArrayList<dev.farfield.client.cache.CpuGeometryResidency.Proof> pendingCpuReleaseChecks=new ArrayList<>(CPU_RELEASE_BATCH);
    private Session pendingCpuReleaseSession;
    private final ArrayList<dev.farfield.client.cache.CpuGeometryResidency.Proof> pendingSavedCpuReleases=new ArrayList<>(CPU_RELEASE_BATCH);
    private Session pendingSavedReleaseSession;
    private long pendingSavedReleaseSinceNs;

    private void queueSavedCpuRelease(Session current,dev.farfield.client.cache.CpuGeometryResidency.Proof proof){
        if(pendingSavedReleaseSession!=current&&!pendingSavedCpuReleases.isEmpty())flushPendingSavedCpuReleases(true);
        if(pendingSavedCpuReleases.isEmpty()){pendingSavedReleaseSession=current;pendingSavedReleaseSinceNs=System.nanoTime();}
        pendingSavedCpuReleases.add(proof);
        if(pendingSavedCpuReleases.size()>=CPU_RELEASE_BATCH)flushPendingSavedCpuReleases(true);
    }

    private void flushPendingSavedCpuReleases(boolean force){
        if(pendingSavedCpuReleases.isEmpty())return;
        if(!force&&pendingSavedCpuReleases.size()<CPU_RELEASE_BATCH
                &&!(worker.getQueue().isEmpty()&&!geometryWriteback.pending())
                &&System.nanoTime()-pendingSavedReleaseSinceNs<10_000_000L)return;
        var target=pendingSavedReleaseSession;
        var batch=List.copyOf(pendingSavedCpuReleases);
        pendingSavedCpuReleases.clear();pendingSavedReleaseSession=null;
        completeBackground(()->{if(session==target&&target!=null&&!target.cancelled)for(var proof:batch)releaseCpuGeometry(target,proof);});
    }

    private void checkCpuGeometryRelease(RenderTile tile){
        var current=session;
        if(!canReleaseCpuGeometry(current)||current==null||current.cancelled
                ||tile.cacheStamp()==null||!tile.mesh().sourceAvailable()||tile.mesh().quadCount()==0
                ||!renderer.geometryUploaded(tile)||cpuReleaseChecks.containsKey(tile.key()))return;
        if(!geometryCacheActive(current)){
            releaseCpuGeometry(current,dev.farfield.client.cache.CpuGeometryResidency.Proof.of(tile,current.materialGeneration));
            return;
        }
        if(pendingCpuReleaseSession!=null&&pendingCpuReleaseSession!=current)flushPendingCpuReleaseChecks(true);
        var proof=dev.farfield.client.cache.CpuGeometryResidency.Proof.of(tile,current.materialGeneration);
        cpuReleaseChecks.put(tile.key(),proof.identity());current.inFlight.incrementAndGet();
        pendingCpuReleaseSession=current;
        pendingCpuReleaseChecks.add(proof);
        if(pendingCpuReleaseChecks.size()>=CPU_RELEASE_BATCH)flushPendingCpuReleaseChecks(false);
    }

    private void flushPendingCpuReleaseChecks(boolean retiring){
        if(pendingCpuReleaseChecks.isEmpty())return;
        var current=pendingCpuReleaseSession;
        var batch=List.copyOf(pendingCpuReleaseChecks);
        pendingCpuReleaseChecks.clear();pendingCpuReleaseSession=null;
        if(current==null||current.cancelled||retiring){
            if(current!=null)current.inFlight.addAndGet(-batch.size());
            return;
        }
        submitEssential(()->{
            boolean[] ready=new boolean[batch.size()];
            try{
                if(!current.cancelled){
                    for(int i=0;i<batch.size();i++){
                        var proof=batch.get(i);
                        try{ready[i]=proof.stamp().equals(cacheStamp(current,proof.key()))&&current.geometry.contains(proof.key(),proof.stamp());}
                        catch(IOException|RuntimeException error){FarField.LOGGER.debug("CPU geometry release deferred for {}",proof.key(),error);}
                    }
                }
            }finally{
                current.inFlight.addAndGet(-batch.size());
                completeBackground(()->{
                    for(int i=0;i<batch.size();i++){
                        var proof=batch.get(i);
                        if(session==current){
                            cpuReleaseChecks.remove(proof.key(),proof.identity());
                            if(ready[i])releaseCpuGeometry(current,proof);
                        }
                    }
                });
            }
        });
    }
    private void releaseCpuGeometry(Session current,dev.farfield.client.cache.CpuGeometryResidency.Proof proof){
        if(!canReleaseCpuGeometry(current)||session!=current||current.cancelled
                ||current.materialGeneration!=MaterialResolver.generation())return;
        var tile=resident.get(proof.key());
        if(tile==null)return;
        var next=dev.farfield.client.cache.CpuGeometryResidency.release(tile,proof,current.materialGeneration,renderer.geometryUploaded(tile));
        if(next==tile)return;
        long previous=meshBytes(tile),cost=meshBytes(next);
        renderer.releaseCpuGeometry(tile);
        residentPut(next.key(),next);residentPayloads.replace(tile,next,previous,cost);updateResidentBytes();
        residentBudget.put(next.key(),cost,false,next.lodCode(),dev.farfield.client.render.CpuResidentCost.retainedAfterEviction(next));
        if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.resident(next.key(),next.lodCode(),cost);
        // Loading still reserves the actual source/output cost rather than the tiny metadata descriptor.
        residentCostHints.put(next.key(),previous,false);
        dirtyRenderNodes.add(next.key());residentContentRevision++;
        cpuGeometryReleasedNodes++;cpuGeometryReleasedBytes+=Math.max(0,previous-cost);
    }
    private boolean cpuLoadSatisfied(LodNodeKey key){
        return cpuLoadSatisfied(key,nodeStates.flags(key));
    }
    private boolean cpuLoadSatisfied(LodNodeKey key,int flags){
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT)!=0)return true;
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_RESIDENT)==0)return renderer.geometryUploaded(key);
        var tile=resident.get(key);return tile==null?renderer.geometryUploaded(key)
                :dev.farfield.client.cache.CpuGeometryResidency.loadSatisfied(tile,renderer.geometryUploaded(tile));
    }

    /** Transfer a finished renderer encoding into the already charged immutable CPU artifact. */
    private RenderTile retainResolvedGeometry(RenderTile uploaded,PackedGeometry packed) {
        var current=resident.get(uploaded.key());
        if(session==null||session.cancelled||session.materialGeneration!=MaterialResolver.generation()
                ||current==null||current.mesh()!=uploaded.mesh()||current.artifact()==null)return uploaded;
        if(current.artifact().geometry()==packed)return current;
        var next=new RenderTile(current.key(),current.minY(),current.mesh(),current.artifact().withGeometry(packed),current.lodError(),current.cacheStamp(),current.knownEmpty());
        long cost=residentTileBytes(next),previousCost=residentTileBytes(current),delta=cost-previousCost;
        if(delta>0&&delta>cpuBudget()-residentBytes)return uploaded;
        residentPut(next.key(),next);residentPayloads.replace(current,next,previousCost,cost);updateResidentBytes();
        residentBudget.put(next.key(),cost,next.mesh().quadCount()==0,next.lodCode(),dev.farfield.client.render.CpuResidentCost.retainedAfterEviction(next));
        if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.resident(next.key(),next.lodCode(),cost);
        residentCostHints.put(next.key(),cost,next.mesh().quadCount()==0);
        dirtyRenderNodes.add(next.key());residentContentRevision++;
        return next;
    }
    /**
     * Mesh groups (client thread): meshes the owner built from its whole group, by identity until published; members
     * held while their owner rebuilds, so a group never shows a member as ready before the owner mesh contains it.
     */
    private final Set<RenderTile> groupTiles=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final Set<LodNodeKey> groupEmptyOwners=new HashSet<>();
    private final Map<LodNodeKey,RenderTile> heldMembers=new HashMap<>();
    private long groupRejected,groupMembersHeld,groupLeafSkips;
    /** Rebuild a resident group owner from its members, keeping its current mesh until the new one is published. */
    private void requestGroupRefresh(LodNodeKey owner){
        if(!residentContains(owner)&&!gpuOnlyResidentKeys.contains(owner))return;
        // A resident owner is stored; its own invalidation may have dropped it from the disk index, which a refresh needs.
        if(!diskKeys.contains(owner))addDiskKeys(List.of(owner));
        refreshingResidents.add(owner);
        if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.refresh(owner);
        else if(gpuRequests.size()<gpuRequestLimit())gpuRequests.add(owner);
        budgetDeferred.remove(owner);
    }
    private void putResident(LodNodeKey key, RenderTile tile) {
        if(tile.knownEmpty()){
            var stamp=tile.cacheStamp();
            putEmptyResident(key,stamp==null?-1L:stamp.source(),stamp==null?-1L:stamp.derived());
            return;
        }
        if(!dev.farfield.lod.ids.IdSource.DIRECT_L0&&dev.farfield.lod.MeshGroups.grouped(key)){
            var owner=dev.farfield.lod.MeshGroups.owner(key);
            if(!key.equals(owner)){
                // Any member publication (live rebuild, cached geometry, empty proof) draws nothing; its cells reach the
                // screen through the owner, which rebuilds when a member had geometry of its own.
                if(tile.mesh().quadCount()>0){
                    var stamp=tile.cacheStamp();requestGroupRefresh(owner);
                    putEmptyResident(key,stamp==null?-1L:stamp.source(),stamp==null?-1L:stamp.derived());
                    return;
                }
                if(refreshingResidents.contains(owner)){heldMembers.put(key,tile);groupMembersHeld++;return;}
            }else if(!groupTiles.remove(tile)){groupRejected++;requestGroupRefresh(owner);return;}
        }
        putResidentNow(key,tile);
        if(!dev.farfield.lod.ids.IdSource.DIRECT_L0&&dev.farfield.lod.MeshGroups.isOwner(key)&&!heldMembers.isEmpty())for(var member:dev.farfield.lod.MeshGroups.members(key)){
            var held=heldMembers.remove(member);if(held!=null)putResidentNow(member,held);
        }
    }
    private boolean publishDirectGroupFullEmpty(Session current, LodNodeKey owner, long sourceStamp, long derivedVersion) {
        return publishDirectGroupFullEmpty(current, owner, sourceStamp, derivedVersion, false);
    }

    private boolean publishDirectGroupFullEmpty(Session current, LodNodeKey owner, long sourceStamp, long derivedVersion, boolean trustedWanted) {
        if (current == null || session != current || (!trustedWanted && !wanted(current, owner))) return false;
        long op = owner.packed();
        if (op != LodNodeKey.UNPACKED) {
            if (nodeStates.hasPacked(op, dev.farfield.lod.hierarchy.PackedNodeStateTable.PRESENT_MASK
                    | dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)) return false;
        } else {
            if (refreshingResidents.contains(owner)) return false;
            if (residentContains(owner) || gpuOnlyResidentKeys.contains(owner) || emptyResidentContains(owner)) return false;
        }
        int ox = owner.x(), oy = owner.y(), oz = owner.z();
        if (current.nativeCapture.anyPendingInGroup(ox, oy, oz)) return false;
        if (!current.idStorePending.isEmpty()) {
            for (int o = 0; o < 8; o++) {
                var m = o == 0 ? owner : new LodNodeKey(0, ox + (o & 1), oy + ((o >>> 1) & 1), oz + ((o >>> 2) & 1));
                if (current.idStorePending.containsKey(m)) return false;
            }
        }
        if (op != LodNodeKey.UNPACKED) current.directGroupEmptyBits.put(op, (byte) 0xff);
        else {
            if (current.directGroupEmptyOverflow == null) current.directGroupEmptyOverflow = new HashMap<>();
            current.directGroupEmptyOverflow.put(owner, (byte) 0xff);
        }
        finishDirectGroupEmptyOwner(current, owner, sourceStamp, derivedVersion, oy, true);
        return true;
    }

    private void finishDirectGroupEmptyOwner(Session current, LodNodeKey owner, long sourceStamp, long derivedVersion, int oy) {
        finishDirectGroupEmptyOwner(current, owner, sourceStamp, derivedVersion, oy, false);
    }

    private void finishDirectGroupEmptyOwner(Session current, LodNodeKey owner, long sourceStamp, long derivedVersion, int oy, boolean trustedWanted) {
        int minSecY = current.minY >> 4, maxSecY = (current.minY + current.height) >> 4;
        boolean anyInterior = (oy >= minSecY && oy < maxSecY) || (oy + 1 >= minSecY && oy + 1 < maxSecY);
        if (anyInterior && !gpuDrivenActive()) addDiskKey(owner);
        putEmptyResidentNow(owner, sourceStamp, derivedVersion, trustedWanted);
    }

    private void publishDirectGroupEmpty(Session current, LodNodeKey key, long sourceStamp, long derivedVersion) {
        if(current==null||session!=current||!wanted(current,key))return;
        if(OWNER_ONLY_L0&&key.level()==0){
            int ox=key.x()&~1,oy=key.y()&~1,oz=key.z()&~1;
            long op=LodNodeKey.pack(0,ox,oy,oz);
            if(op!=LodNodeKey.UNPACKED){
                if(nodeStates.hasPacked(op,dev.farfield.lod.hierarchy.PackedNodeStateTable.PRESENT_MASK
                        |dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING))return;
                int bit=1<<dev.farfield.lod.MeshGroups.octant(key);
                int mask=(current.directGroupEmptyBits.get(op)&0xff)|bit;
                current.directGroupEmptyBits.put(op,(byte)mask);
                int minSecY=current.minY>>4,maxSecY=(current.minY+current.height)>>4;
                if(mask!=0xff){
                    int extMask=0;
                    if(oy<minSecY||oy>=maxSecY)extMask|=0x33; // octants with (o & 2) == 0 -> y = oy (0,1,4,5)
                    if(oy+1<minSecY||oy+1>=maxSecY)extMask|=0xCC; // octants with (o & 2) != 0 -> y = oy + 1 (2,3,6,7)
                    if(((mask|extMask)&0xff)!=0xff)return;
                }
                if(current.nativeCapture.anyPendingInGroup(ox,oy,oz))return;
                var owner=(ox==key.x()&&oy==key.y()&&oz==key.z())?key:new LodNodeKey(0,ox,oy,oz);
                if(!current.idStorePending.isEmpty()){
                    for(int o=0;o<8;o++){
                        var m=o==0?owner:new LodNodeKey(0,ox+(o&1),oy+((o>>>1)&1),oz+((o>>>2)&1));
                        if(current.idStorePending.containsKey(m))return;
                    }
                }
                if(wanted(current,owner)){
                    finishDirectGroupEmptyOwner(current,owner,sourceStamp,derivedVersion,oy);
                }
                return;
            }
        }
        var owner=dev.farfield.lod.MeshGroups.owner(key);
        if(refreshingResidents.contains(owner))return;
        boolean ownerHasMesh=residentContains(owner)||gpuOnlyResidentKeys.contains(owner);
        boolean ownerEmpty=emptyResidentContains(owner);
        if(OWNER_ONLY_L0){
            if(ownerHasMesh||ownerEmpty)return;
            int bit=1<<dev.farfield.lod.MeshGroups.octant(key);
            long op=owner.packed();
            int mask;
            if(op!=LodNodeKey.UNPACKED){
                mask=(current.directGroupEmptyBits.get(op)&0xff)|bit;
                current.directGroupEmptyBits.put(op,(byte)mask);
            }else{
                if(current.directGroupEmptyOverflow==null)current.directGroupEmptyOverflow=new HashMap<>();
                mask=(current.directGroupEmptyOverflow.getOrDefault(owner,(byte)0)&0xff)|bit;
                current.directGroupEmptyOverflow.put(owner,(byte)mask);
            }
            int oy=owner.y(),minSecY=current.minY>>4,maxSecY=(current.minY+current.height)>>4;
            if(mask!=0xff){
                int extMask=0;
                if(oy<minSecY||oy>=maxSecY)extMask|=0x33; // octants with (o & 2) == 0 -> y = oy (0,1,4,5)
                if(oy+1<minSecY||oy+1>=maxSecY)extMask|=0xCC; // octants with (o & 2) != 0 -> y = oy + 1 (2,3,6,7)
                if(((mask|extMask)&0xff)!=0xff)return;
            }
            int ox=owner.x(),oz=owner.z();
            for(int o=0;o<8;o++){
                var m=o==0?owner:new LodNodeKey(0,ox+(o&1),oy+((o>>>1)&1),oz+((o>>>2)&1));
                if(hasNativePending(m)||current.idStorePending.containsKey(m))return;
            }
            if(wanted(current,owner)){
                finishDirectGroupEmptyOwner(current,owner,sourceStamp,derivedVersion,oy);
            }
            return;
        }
        if(!key.equals(owner)){
            putEmptyResidentNow(key,sourceStamp,derivedVersion);
            if(ownerHasMesh||ownerEmpty)return;
            if(!allNonOwnerMembersEmptyOrExterior(current,owner))return;
            if(!current.facts.hasInMemoryKnownAirProof(owner)&&!current.storage.exterior(owner))return;
            if(hasNativePending(owner)||current.idStorePending.containsKey(owner))return;
            if(wanted(current,owner)){
                if(!current.storage.exterior(owner))addDiskKey(owner);
                putEmptyResidentNow(owner,sourceStamp,derivedVersion);
                failedLoads.remove(owner);
            }
            return;
        }
        if(ownerHasMesh)return;
        if(ownerEmpty||allNonOwnerMembersEmptyOrExterior(current,owner)){
            putEmptyResidentNow(owner,sourceStamp,derivedVersion);
        }
    }
    private boolean allNonOwnerMembersEmptyOrExterior(Session current, LodNodeKey owner) {
        int ox=owner.x(),oy=owner.y(),oz=owner.z();
        for(int o=1;o<8;o++){
            var member=new LodNodeKey(0,ox+(o&1),oy+((o>>>1)&1),oz+((o>>>2)&1));
            if(!emptyResidentContains(member)&&!current.storage.exterior(member))return false;
        }
        return true;
    }
    private void putEmptyResident(LodNodeKey key, long sourceStamp, long derivedVersion) {
        if(dev.farfield.lod.MeshGroups.grouped(key)){
            if(dev.farfield.lod.ids.IdSource.DIRECT_L0){
                publishDirectGroupEmpty(session,key,sourceStamp,derivedVersion);
                return;
            }
            var owner=dev.farfield.lod.MeshGroups.owner(key);
            if(!key.equals(owner)){
                if(refreshingResidents.contains(owner)){
                    var empty=RenderTile.empty(key);
                    if(sourceStamp>=0L&&derivedVersion>=0L)empty=empty.withCacheStamp(sourceStamp,derivedVersion);
                    heldMembers.put(key,empty);groupMembersHeld++;return;
                }
            }else if(!groupEmptyOwners.remove(key)){groupRejected++;requestGroupRefresh(owner);return;}
        }
        putEmptyResidentNow(key,sourceStamp,derivedVersion);
        if(!dev.farfield.lod.ids.IdSource.DIRECT_L0&&dev.farfield.lod.MeshGroups.isOwner(key)&&!heldMembers.isEmpty())for(var member:dev.farfield.lod.MeshGroups.members(key)){
            var held=heldMembers.remove(member);
            if(held!=null){
                if(held.knownEmpty()){
                    var stamp=held.cacheStamp();
                    putEmptyResidentNow(member,stamp==null?-1L:stamp.source(),stamp==null?-1L:stamp.derived());
                }else putResidentNow(member,held);
            }
        }
    }
    private void clearPendingResidentMetadata(LodNodeKey key) {
        if(!missingDerived.isEmpty())missingDerived.remove(key);
        loadRetries.forget(key);
    }
    static boolean sameEmptyRenderState(RenderTile previous, RenderTile next) {
        if (previous == null || next == null || !previous.knownEmpty() || !next.knownEmpty()) return false;
        var oldStamp = previous.cacheStamp();
        var newStamp = next.cacheStamp();
        boolean oldSaved = oldStamp != null, newSaved = newStamp != null;
        boolean oldUnderlay = oldSaved && oldStamp.derived() >= (1L << 62);
        boolean newUnderlay = newSaved && newStamp.derived() >= (1L << 62);
        return oldSaved == newSaved && oldUnderlay == newUnderlay;
    }
    static boolean shouldQueueEmptyRenderDirty(Set<LodNodeKey> publishedRootMembers, LodNodeKey key) {
        return publishedRootMembers != null && !publishedRootMembers.contains(key);
    }
    private void putEmptyResidentNow(LodNodeKey key, long sourceStamp, long derivedVersion) {
        putEmptyResidentNow(key, sourceStamp, derivedVersion, false);
    }

    private void putEmptyResidentNow(LodNodeKey key, long sourceStamp, long derivedVersion, boolean trustedWanted) {
        long pk=key.packed();
        int flags=pk!=LodNodeKey.UNPACKED?nodeStates.flagsPacked(pk):nodeStates.flags(key);
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_MISSING_DERIVED)!=0)missingDerived.remove(key);
        loadRetries.forget(key);
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_FAILED)!=0&&failedLoads.remove(key)&&!gpuDrivenActive())renderer.streamingSourceAvailable(List.of(key),true);
        if(session==null||(!trustedWanted&&!wanted(session,key)))return;
        byte nextFlags=dev.farfield.client.cache.EmptyResidentTable.renderFlags(key.level(),sourceStamp,derivedVersion);
        if(!installingPreview&&(flags&(dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT|dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_GPU_ONLY))==dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT
                &&(previewResident.isEmpty()||!previewResident.contains(key))){
            byte prevFlags=pk!=LodNodeKey.UNPACKED?emptyResidents.renderFlagsPacked(pk):emptyResidents.renderFlags(key);
            if(prevFlags!=0&&prevFlags==nextFlags){
                if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_BUDGET_DEFERRED)!=0)budgetDeferred.remove(key);
                if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_GPU_REQUESTED)!=0)gpuRequests.remove(key);
                if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)!=0)refreshingResidents.remove(key);
                if(pk!=LodNodeKey.UNPACKED)emptyResidents.putPacked(pk,sourceStamp,derivedVersion);
                else emptyResidents.put(key,sourceStamp,derivedVersion);
                if(key.level()==0&&!activeL0WatchedKeys.isEmpty()&&activeL0WatchedKeys.contains(key))syncActiveL0Watch(key);
                if(!(dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage()||gpuDrivenActive())&&sourceStamp>=0L&&derivedVersion>=0L)
                    checkpointIndex.put(RenderTile.empty(key).withCacheStamp(sourceStamp,derivedVersion));
                dev.farfield.diagnostics.DisplayTrace.mark(key,dev.farfield.diagnostics.DisplayTrace.Stage.RESIDENT);
                dev.farfield.diagnostics.TargetTimeline.mark(key,dev.farfield.diagnostics.TargetTimeline.Event.CPU_RESIDENT);
                completedNodeLoads++;
                var pub=publishedRenderRoots.get(rootOf(key));
                if(pub!=null&&!pub.containsEmpty(key))markEmptyDirty(key);
                return;
            }
        }
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_BUDGET_DEFERRED)!=0)budgetDeferred.remove(key);
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_GPU_REQUESTED)!=0)gpuRequests.remove(key);
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)!=0)refreshingResidents.remove(key);
        var prevNonEmpty=(flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_RESIDENT)!=0?residentRemove(key):null;
        if(prevNonEmpty!=null){
            residentPayloads.replace(prevNonEmpty,null,residentTileBytes(prevNonEmpty),0L);
            if(!prevNonEmpty.knownEmpty())residentBudget.remove(key);
            if(prevNonEmpty.mesh().quadCount()>0)residentNonEmpty--;
            getOrCreateRenderRootBucket(key,pk).nonEmpty.remove(key);
            dirtyRenderNodes.add(key);
        }
        boolean gpuBacked=(flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_GPU_ONLY)!=0&&gpuOnlyResidentKeys.remove(key);
        byte prevEmpty=pk!=LodNodeKey.UNPACKED?emptyResidents.putPacked(pk,sourceStamp,derivedVersion):emptyResidents.put(key,sourceStamp,derivedVersion);
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT)==0){
            if(pk!=LodNodeKey.UNPACKED)nodeStates.setBitPacked(pk,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT);
            else nodeStates.setBit(key,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT);
        }
        if(key.level()==0&&((prevNonEmpty!=null&&prevNonEmpty.mesh().quadCount()>0)||gpuBacked
                ||(!activeL0WatchedKeys.isEmpty()&&activeL0WatchedKeys.contains(key))))syncActiveL0Watch(key);
        dev.farfield.diagnostics.DisplayTrace.mark(key,dev.farfield.diagnostics.DisplayTrace.Stage.RESIDENT);
        dev.farfield.diagnostics.TargetTimeline.mark(key,dev.farfield.diagnostics.TargetTimeline.Event.CPU_RESIDENT);
        if(installingPreview){if(prevNonEmpty!=null||!dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage()&&!gpuDrivenActive())checkpointIndex.remove(key);previewResident.add(key);previewInstalled.incrementAndGet();}
        else if(dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage()||gpuDrivenActive()){if(prevNonEmpty!=null&&checkpointIndex.bytes()>0)checkpointIndex.remove(key);if(!previewResident.isEmpty())previewResident.remove(key);}
        else{
            if(sourceStamp>=0L&&derivedVersion>=0L)checkpointIndex.put(RenderTile.empty(key).withCacheStamp(sourceStamp,derivedVersion));
            else if(checkpointIndex.bytes()>0)checkpointIndex.remove(key);
            if(!previewResident.isEmpty())previewResident.remove(key);
        }
        completedNodeLoads++;
        if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.resident(key,dev.farfield.lod.selection.ContentLod.EMPTY_CODE,0L);
        markEmptyDirty(key);
        if(prevEmpty==0){
            if(pk!=LodNodeKey.UNPACKED)getOrCreateRenderRootBucket(key,pk).addEmptyPacked(pk);
            else getOrCreateRenderRootBucket(key,pk).addEmpty(key);
            if(prevNonEmpty==null){
                desiredResidency.changed(key,gpuBacked,true);
                if(residentIndex!=null)residentIndex.add(key);
            }
        }
        residentContentRevision++;
        if(gpuBacked||prevNonEmpty!=null)updateResidentBytes();
    }
    private void putResidentNow(LodNodeKey key, RenderTile tile) {
        if(tile.knownEmpty()){
            var stamp=tile.cacheStamp();
            putEmptyResidentNow(key,stamp==null?-1L:stamp.source(),stamp==null?-1L:stamp.derived());
            return;
        }
        long pk=key.packed();
        int flags=pk!=LodNodeKey.UNPACKED?nodeStates.flagsPacked(pk):nodeStates.flags(key);
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_MISSING_DERIVED)!=0)missingDerived.remove(key);
        loadRetries.forget(key);
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_FAILED)!=0&&failedLoads.remove(key)&&!gpuDrivenActive())renderer.streamingSourceAvailable(List.of(key),true);
        if(session==null||!wanted(session,key))return;
        tile=compatibleArtifact(tile,session.materialGeneration);
        boolean trackBudget=true;
        long cost=meshBytes(tile);boolean empty=tile.mesh().quadCount()==0;
        residentCostHints.put(key,cost,empty);
        if(cost>cpuBudget()){budgetDeferred.add(key);if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_GPU_REQUESTED)!=0)gpuRequests.remove(key);if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)!=0)refreshingResidents.remove(key);budgetDeferrals++;return;}
        if(!inDrainSweep){
            var mc=Minecraft.getInstance();
            if(mc.player!=null)residentBudget.view(mc.player.getX(),mc.player.getY(),mc.player.getZ());
        }
        var victims=residentBudget.admit(key,cost,empty,
                cpuBudget(),config.residentNodeLimit(),Integer.MAX_VALUE,gpuOnlyCredit(key));
        if(victims==null){budgetDeferred.add(key);if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_GPU_REQUESTED)!=0)gpuRequests.remove(key);if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)!=0)refreshingResidents.remove(key);budgetDeferrals++;return;}
        if(!victims.isEmpty()){
            victims.forEach(this::deferResident);
            flags=pk!=LodNodeKey.UNPACKED?nodeStates.flagsPacked(pk):nodeStates.flags(key);
        }
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_BUDGET_DEFERRED)!=0)budgetDeferred.remove(key);
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_GPU_REQUESTED)!=0)gpuRequests.remove(key);
        if((flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_REFRESHING)!=0)refreshingResidents.remove(key);
        boolean gpuBacked=(flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_GPU_ONLY)!=0&&gpuOnlyResidentKeys.remove(key);
        boolean prevWasEmpty=(flags&dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT)!=0&&emptyResidents.remove(key)!=0;
        if(prevWasEmpty){
            nodeStates.clearBit(key,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT);
            var bucket=renderRoots.get(rootOf(key));
            if(bucket!=null)bucket.removeEmpty(key);
            markEmptyDirty(key);
        }
        var previous = residentPut(key, tile);syncActiveL0Watch(key);dev.farfield.diagnostics.DisplayTrace.mark(key,dev.farfield.diagnostics.DisplayTrace.Stage.RESIDENT);if(tile.artifact()!=null&&tile.artifact().sourceReceipt()!=null)tile.artifact().sourceReceipt().mark(dev.farfield.diagnostics.SourceTimeline.Stage.CPU_READY);dev.farfield.diagnostics.TargetTimeline.mark(key,dev.farfield.diagnostics.TargetTimeline.Event.CPU_RESIDENT);
        residentPayloads.replace(previous,tile,previous==null?0L:residentTileBytes(previous),cost);
        if(installingPreview){if((previous!=null||prevWasEmpty)&&checkpointIndex.bytes()>0)checkpointIndex.remove(key);previewResident.add(key);previewInstalled.incrementAndGet();}
        else if(!geometryCacheActive(session)||(empty&&(dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage()||gpuDrivenActive()))){if((previous!=null||prevWasEmpty)&&checkpointIndex.bytes()>0)checkpointIndex.remove(key);if(!previewResident.isEmpty())previewResident.remove(key);}
        else{checkpointIndex.put(tile);if(!previewResident.isEmpty())previewResident.remove(key);}
        completedNodeLoads++;
        boolean isGpuBacked=renderer.geometryUploaded(key)&&renderer.geometryUploaded(tile);
        residentBudget.put(key,cost,empty,tile.lodCode(),dev.farfield.client.render.CpuResidentCost.retainedAfterEviction(tile),isGpuBacked);
        if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.resident(key,tile.lodCode(),cost);
        dirtyRenderNodes.add(key);
        if (previous == null) {
            getOrCreateRenderRootBucket(key,pk).nonEmpty.add(key);
            if (!prevWasEmpty) {
                desiredResidency.changed(key,gpuBacked,true);
                if (residentIndex != null) residentIndex.add(key);
            }
        } else {
            if (previous.mesh().quadCount() > 0) residentNonEmpty--;
        }
        residentContentRevision++;
        updateResidentBytes();
        if (tile.mesh().quadCount() > 0) residentNonEmpty++;
    }
    private void removeResident(LodNodeKey key) {
        if(emptyResidentContains(key)){removeEmptyResident(key);return;}
        // A held member is requested again once it is not resident; the owner it waited for is gone.
        if(dev.farfield.lod.MeshGroups.isOwner(key)&&!heldMembers.isEmpty())dev.farfield.lod.MeshGroups.members(key).forEach(heldMembers::remove);
        if(prefetchedResident.remove(key))prefetchCancelled++;
        refreshingResidents.remove(key);
        cpuReleaseChecks.remove(key);
        var previous = residentRemove(key);
        residentPayloads.replace(previous,null,previous==null?0L:residentTileBytes(previous),0L);
        boolean gpuBacked=previous!=null&&renderer.geometryUploaded(key)&&renderer.geometryUploaded(previous);
        if(gpuBacked)gpuOnlyResidentKeys.add(key);
        syncActiveL0Watch(key);
        if(previous!=null)desiredResidency.changed(key,true,gpuBacked);
        if(checkpointIndex.bytes()>0)checkpointIndex.remove(key);
        if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN){
            if(gpuBacked)preloadService.resident(key,previous.lodCode(),dev.farfield.client.render.CpuResidentCost.GPU_ONLY_STATE_BYTES);else preloadService.missing(key);
        }
        if(previous!=null&&!previous.knownEmpty())residentBudget.remove(key);
        updateResidentBytes();
        if(previous!=null) {
            dirtyRenderNodes.add(key);
            var root=rootOf(key);var bucket=renderRoots.get(root);
            if(bucket!=null){bucket.nonEmpty.remove(key);if(bucket.isEmpty())renderRoots.remove(root);}
        }
        if (previous != null && residentIndex != null) residentIndex.remove(key);
        if (previous != null) { residentContentRevision++; if (previous.mesh().quadCount() > 0) residentNonEmpty--; }
    }
    private void removeEmptyResident(LodNodeKey key) {
        if(OWNER_ONLY_L0&&session!=null&&dev.farfield.lod.MeshGroups.isOwner(key)){
            long op=key.packed();if(op!=LodNodeKey.UNPACKED)session.directGroupEmptyBits.remove(op);
        }
        if(dev.farfield.lod.MeshGroups.isOwner(key)&&!heldMembers.isEmpty())dev.farfield.lod.MeshGroups.members(key).forEach(heldMembers::remove);
        groupEmptyOwners.remove(key);
        if(prefetchedResident.remove(key))prefetchCancelled++;
        refreshingResidents.remove(key);
        cpuReleaseChecks.remove(key);
        boolean removed=emptyResidents.remove(key)!=0;
        nodeStates.clearBit(key,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT);
        if(!removed)return;
        if(checkpointIndex.bytes()>0)checkpointIndex.remove(key);
        desiredResidency.changed(key,true,false);
        if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.missing(key);
        markEmptyDirty(key);
        var root=rootOf(key);var bucket=renderRoots.get(root);
        if(bucket!=null){bucket.removeEmpty(key);if(bucket.isEmpty())renderRoots.remove(root);}
        if(residentIndex!=null)residentIndex.remove(key);
        residentContentRevision++;
    }
    private void evictRootBucket(LodNodeKey root) {
        var bucket=renderRoots.get(root);
        if(bucket==null)return;
        if(!bucket.nonEmpty.isEmpty()){
            for(var key:List.copyOf(bucket.nonEmpty))removeResident(key);
        }
        bucket=renderRoots.get(root);
        if(bucket==null)return;
        if(bucket.emptyPacked!=null&&!bucket.emptyPacked.isEmpty()){
            var pks=bucket.emptyPacked.toLongArray();
            bucket.emptyPacked.clear();
            for(long pk:pks){
                if(OWNER_ONLY_L0&&session!=null&&LodNodeKey.unpackLevel(pk)==0)session.directGroupEmptyBits.remove(pk);
                if(!prefetchedResident.isEmpty()||!refreshingResidents.isEmpty()||!cpuReleaseChecks.isEmpty()
                        ||!desiredKeys.isEmpty()||!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN||residentIndex!=null||dev.farfield.lod.MeshGroups.ENABLED){
                    LodNodeKey key=LodNodeKey.unpack(pk);
                    if(dev.farfield.lod.MeshGroups.isOwner(key)&&!heldMembers.isEmpty())dev.farfield.lod.MeshGroups.members(key).forEach(heldMembers::remove);
                    groupEmptyOwners.remove(key);
                    if(prefetchedResident.remove(key))prefetchCancelled++;
                    refreshingResidents.remove(key);
                    cpuReleaseChecks.remove(key);
                    if(emptyResidents.removePacked(pk)!=0){
                        nodeStates.clearBitPacked(pk,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT);
                        if(checkpointIndex.bytes()>0)checkpointIndex.remove(key);
                        desiredResidency.changed(key,true,false);
                        if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.missing(key);
                        dirtyEmptyNodes.add(pk);
                        if(residentIndex!=null)residentIndex.remove(key);
                        residentContentRevision++;
                    }
                }else if(emptyResidents.removePacked(pk)!=0){
                    nodeStates.clearBitPacked(pk,dev.farfield.lod.hierarchy.PackedNodeStateTable.BIT_EMPTY_RESIDENT);
                    dirtyEmptyNodes.add(pk);
                    residentContentRevision++;
                }
            }
        }
        if(bucket.emptyOverflow!=null&&!bucket.emptyOverflow.isEmpty()){
            for(var key:List.copyOf(bucket.emptyOverflow))removeEmptyResident(key);
        }
        bucket=renderRoots.get(root);
        if(bucket!=null&&bucket.isEmpty())renderRoots.remove(root);
    }
    private void invalidateNodes(HierarchyStorage.Invalidations changes) {
        if(changes.isEmpty())return;
        if(!gpuDrivenActive())renderer.streamingSourceAvailable(changes.keys(),true);
        var relevant = new HashSet<LodNodeKey>();
        var discarded = new HashSet<LodNodeKey>();
        boolean diskMembershipChanged = false;
        for (var key : changes.keys()) {
            residentCostHints.invalidate(key);
            if (residentContains(key) || emptyResidentContains(key) || diskKeys.contains(key)) relevant.add(key);
            if(changes.discarded().contains(key)) {
                removeResident(key);discarded.add(key);
            } else if(residentContains(key)) {
                // Storage freshness and draw coverage have different lifetimes. Removing an
                // intact mesh here makes the GPU collapse its cut while the rebake is queued.
                // putResident publishes its successor; the renderer keeps the old GPU range
                // until that successor has actually uploaded (including an empty replacement).
                refreshingResidents.add(key);
                if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.refresh(key);
                else if(gpuRequests.size()<gpuRequestLimit())gpuRequests.add(key);
            }
            // A held estimate stays loadable while the real terrain below it is rebuilt.
            if(!changes.previews().contains(key))diskMembershipChanged |= removeDiskKey(key);
            failedLoads.remove(key);
            // Every drain path (scan, capture, import and load) must preserve the recovery request.
            if(session!=null&&!CACHE_REPLAY&&!session.diagnosticPaused&&key.level()==0
                    &&!(dev.farfield.client.ExecutionDefaults.GPU_DRIVEN&&ID_STORE)
                    &&key.originBlockY()>=session.minY&&(long)key.originBlockY()+16<=(long)session.minY+session.height)
                retryRebake(session,key);
        }
        // Mesh groups: a member's change reaches the screen through its owner.
        if(!dev.farfield.lod.ids.IdSource.DIRECT_L0&&dev.farfield.lod.MeshGroups.ENABLED)for(var key:changes.keys())if(dev.farfield.lod.MeshGroups.grouped(key))requestGroupRefresh(dev.farfield.lod.MeshGroups.owner(key));
        // A changed source retries that source, not every unrelated budget-refused mesh.
        budgetDeferred.removeAll(relevant);
        if (diskMembershipChanged) diskRevision++;
        if (!discarded.isEmpty()) renderer.invalidateNodes(discarded);
    }
    /**
     * Measurement only (farfield.meshStats, client thread): L0 quads and cells by projected-model kind. "empty" faces
     * draw nothing (whole face discarded); "boundedCells" is the share of single-cell projected quads inside the model's
     * projected bounds, the fragments that would remain if such quads were shrunk to their bounds.
     */
    private static Map<String,Object> plantStats(){
        long quads=0,cells=0,projectedQuads=0,projectedCells=0,emptyQuads=0,emptyCells=0,singleQuads=0,unresolved=0;double singleBounded=0;
        var top=new java.util.TreeMap<Long,String>();
        for(var entry:dev.farfield.lod.TileMesher.materialStats().entrySet()){
            long[] v=entry.getValue();quads+=v[0];cells+=v[2];
            int split=entry.getKey().lastIndexOf('|');String key=entry.getKey().substring(0,split);int face=Integer.parseInt(entry.getKey().substring(split+1));
            dev.farfield.client.material.MaterialResolver.FaceMaterial material;
            try{material=dev.farfield.client.material.MaterialResolver.resolve(key,face);}catch(RuntimeException pending){unresolved+=v[0];continue;}
            var projection=material.projection();if(projection==null)continue;
            projectedQuads+=v[0];projectedCells+=v[2];
            if(projection.empty()){emptyQuads+=v[0];emptyCells+=v[2];}
            else{
                int b=projection.bounds();double fraction=(((b>>>10)&31)-(b&31))*(double)(((b>>>15)&31)-((b>>>5)&31))/256.0;
                singleQuads+=v[1];singleBounded+=v[1]*fraction;
            }
            top.put(v[2]*16+top.size()%16,key+"|"+face+(projection.empty()?" empty":""));if(top.size()>12)top.pollFirstEntry();
        }
        var out=new LinkedHashMap<String,Object>();
        out.put("quads",quads);out.put("cells",cells);out.put("projectedQuads",projectedQuads);out.put("projectedCells",projectedCells);
        out.put("emptyQuads",emptyQuads);out.put("emptyCells",emptyCells);out.put("singleCellProjectedQuads",singleQuads);
        out.put("singleCellBoundedCells",Math.round(singleBounded));out.put("unresolvedQuads",unresolved);out.put("topProjectedByCells",top.descendingMap().values());
        return out;
    }
    private static long residentTileBytes(RenderTile tile) {return tile.knownEmpty()?0L:meshBytes(tile);}
    private static long meshBytes(RenderTile tile) {return dev.farfield.client.render.CpuResidentCost.estimatedBytes(tile);}
    private int nonEmptyResidentCount() { return residentNonEmpty; }
    private boolean withinCpuBudget() {
        return nonEmptyResidentCount() <= config.residentNodeLimit() && residentBytes <= cpuBudget();
    }
    private HierarchySelector.Index diskIndex() { if (diskIndex == null) diskIndex = new HierarchySelector.Index(diskKeys, MAX_LEVEL, KNOWN_NODES * 2); return diskIndex; }
    private HierarchySelector.Index residentIndex() {
        if (residentIndex == null) {
            if (emptyResidents.isEmpty()) {
                residentIndex = new HierarchySelector.Index(resident.keySet(), MAX_LEVEL, KNOWN_NODES * 2);
            } else {
                var all = new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<LodNodeKey>(resident.size() + emptyResidents.size());
                all.addAll(resident.keySet());
                emptyResidents.forEachKey(all::add);
                residentIndex = new HierarchySelector.Index(all, MAX_LEVEL, KNOWN_NODES * 2);
            }
        }
        return residentIndex;
    }
    private boolean allDesiredResident() {
        return refreshingResidents.isEmpty()&&desiredResidency.complete();
    }
    /** Cheap readiness check for the one-shot production load timing. */
    boolean fullViewReadyForTelemetry() {
        boolean readySet=gpuDrivenActive()
                ?(!diskKeys.isEmpty()&&gpuRequests.isEmpty()&&pendingJobs.isEmpty()&&refreshingResidents.isEmpty())
                :(!desiredKeys.isEmpty()&&allDesiredResident());
        return enabled && session != null && indexReady && readySet
                && renderer.initialUploadComplete()
                && renderer.allUploadsCompleteForTelemetry()
                && renderer.renderedTileCount() > 0
                && (!config.preferOit() || renderer.oitStageMask() == 7)
                && (!config.ssaoEnabled() || Boolean.TRUE.equals(renderer.debugSsao().get("active")));
    }
    boolean enabledForTelemetry() { return enabled; }
    int desiredNodeCountForTelemetry() { return desiredKeys.size(); }
    private record ResidentCut(Set<LodNodeKey> keys) {}
    private ResidentCut residentCut(HierarchySelector.View view) {
        var index = residentIndex();
        if (index != lastResidentCutIndex || index.revision() != lastResidentCutRevision || !view.equals(lastResidentCutView)) {
            residentCut = new ResidentCut(HierarchySelector.selectSet(index, view));
            lastResidentCutIndex = index; lastResidentCutRevision = index.revision(); lastResidentCutView = view;
        }
        return residentCut;
    }
    private static void validateBrickDimension(LodNodeKey key, Session current) throws IOException {
        int alignment = 16 << MAX_LEVEL;
        long min = (long) Math.floorDiv(current.minY, alignment) * alignment;
        long max = -Math.floorDiv(-(long) current.minY - current.height, alignment) * alignment;
        if (key.originBlockY() < min || (long) key.originBlockY() + key.spanBlocks() > max)
            throw new IOException("Brick lies outside this dimension's padded bounds");
    }
    private static void validateColumnDimension(VoxelTile tile, Session current) throws IOException {
        if (tile.minY() != current.minY || (long) tile.height() * tile.cellSize() != current.height)
            throw new IOException("Imported column is incompatible with this dimension");
    }
    private HierarchySelector.View view(Minecraft mc) {
        int nativeDistance=mc.options.getEffectiveRenderDistance();
        return new HierarchySelector.View(mc.player.getX(), mc.player.getY(), mc.player.getZ(),
                nativeDistance, config.effectiveDistanceChunks(nativeDistance), MAX_LEVEL);
    }
    private void select(Minecraft mc) {
        long start = PerformanceMetrics.start();
        try {
            if(gpuDrivenActive())selectGpuDriven(mc);
            else selectMeasured(mc);
        } finally { PerformanceMetrics.end(PerformanceMetrics.Stage.SELECTION, start); }
    }

    private static final class EmptyDeltaBuilder {
        private long[] upsertP = new long[0];
        private byte[] upsertF = new byte[0];
        private int upsertCount;
        private long[] removedP = new long[0];
        private int removedCount;
        private Map<LodNodeKey, Byte> overflowUpserts;
        private Set<LodNodeKey> overflowRemovals;

        void addUpsertPacked(long packed, byte flags) {
            if (upsertCount == upsertP.length) {
                int next = Math.max(32, upsertP.length * 2);
                upsertP = Arrays.copyOf(upsertP, next);
                upsertF = Arrays.copyOf(upsertF, next);
            }
            upsertP[upsertCount] = packed;
            upsertF[upsertCount] = flags;
            upsertCount++;
        }

        void addRemovedPacked(long packed) {
            if (removedCount == removedP.length) {
                int next = Math.max(32, removedP.length * 2);
                removedP = Arrays.copyOf(removedP, next);
            }
            removedP[removedCount++] = packed;
        }

        void addUpsertOverflow(LodNodeKey key, byte flags) {
            if (overflowUpserts == null) overflowUpserts = new HashMap<>(4);
            overflowUpserts.put(key, flags);
        }

        void addRemovedOverflow(LodNodeKey key) {
            if (overflowRemovals == null) overflowRemovals = new HashSet<>(4);
            overflowRemovals.add(key);
        }

        boolean isEmpty() {
            return upsertCount == 0 && removedCount == 0 && overflowUpserts == null && overflowRemovals == null;
        }

        dev.farfield.client.render.PersistentEmptyMap.EmptyDelta build() {
            if (isEmpty()) return dev.farfield.client.render.PersistentEmptyMap.EmptyDelta.EMPTY;
            return new dev.farfield.client.render.PersistentEmptyMap.EmptyDelta(
                    upsertP, upsertF, upsertCount, removedP, removedCount, overflowUpserts, overflowRemovals);
        }
    }

    /** Publish bounded geometry deltas without recomputing the global fallback cut. */
    private void publishReadyGeometry(Minecraft mc) {
        boolean gpuDriven=gpuDrivenActive();
        if(Boolean.getBoolean("farfield.disableFastPublication")||!renderScenePublished
                ||!hasDirtyRenderNodes()&&(!gpuDriven||dirtyDiskAdded.isEmpty()&&dirtyDiskRemoved.isEmpty()))return;
        long now=System.nanoTime();if(now<nextIncrementalPublication)return;
        boolean burst=catchUpBurstActive();
        nextIncrementalPublication=now+(burst?16_000_000L:50_000_000L);
        long started=PerformanceMetrics.start(),deadline=now+(burst?2_000_000L:1_000_000L);
        int maxNonEmpty=burst?1024:256,maxEmpty=burst?2048:512;
        var view=view(mc);var changed=new ArrayList<RenderTile>();var removed=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<LodNodeKey>();
        var emptyBuilder=new EmptyDeltaBuilder();
        var addedDisk=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<LodNodeKey>();var removedDisk=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<LodNodeKey>();int count=0;
        for(var it=dirtyRenderNodes.iterator();it.hasNext()&&count<maxNonEmpty;){
            if(count>0&&System.nanoTime()>=deadline)break;
            var key=it.next();count++;var root=rootOf(key);var tile=resident.get(key);
            // A newly visible root is published as a whole by selectMeasured. Marking it
            // present here would hide its already-clean members from that initial publication.
            if(tile!=null&&inViewRoot(root,view)&&!publishedRenderRoots.containsKey(root))continue;
            it.remove();
            if(tile!=null&&inViewRoot(root,view)){
                changed.add(tile);publishedRenderRoots.computeIfAbsent(root,unused->new RootBucket()).nonEmpty.add(key);
            }else{
                var published=publishedRenderRoots.get(root);
                if(published!=null&&published.nonEmpty.remove(key)){removed.add(key);if(published.isEmpty())publishedRenderRoots.remove(root);}
            }
            if(dirtyDiskAdded.remove(key))addedDisk.add(key);
            if(dirtyDiskRemoved.remove(key))removedDisk.add(key);
        }
        int emptyCount=0;
        for(var it=dirtyEmptyNodes.iterator();it.hasNext()&&emptyCount<maxEmpty;){
            if((count>0||emptyCount>0)&&System.nanoTime()>=deadline)break;
            long pk=it.nextLong();emptyCount++;count++;
            var root=rootOfPacked(pk);
            byte ef=emptyResidents.renderFlagsPacked(pk);
            if(ef!=0&&inViewRoot(root,view)&&!publishedRenderRoots.containsKey(root))continue;
            it.remove();
            if(ef!=0&&inViewRoot(root,view)){
                emptyBuilder.addUpsertPacked(pk,ef);
                publishedRenderRoots.computeIfAbsent(root,unused->new RootBucket()).addEmptyPacked(pk);
            }else{
                var published=publishedRenderRoots.get(root);
                if(published!=null&&published.removeEmptyPacked(pk)){
                    emptyBuilder.addRemovedPacked(pk);
                    if(published.isEmpty())publishedRenderRoots.remove(root);
                }
            }
        }
        if(dirtyOverflowEmpty!=null&&!dirtyOverflowEmpty.isEmpty()){
            for(var it=dirtyOverflowEmpty.iterator();it.hasNext()&&emptyCount<maxEmpty;){
                var key=it.next();emptyCount++;count++;
                var root=rootOf(key);byte ef=emptyResidents.renderFlags(key);
                if(ef!=0&&inViewRoot(root,view)&&!publishedRenderRoots.containsKey(root))continue;
                it.remove();
                if(ef!=0&&inViewRoot(root,view)){
                    emptyBuilder.addUpsertOverflow(key,ef);
                    publishedRenderRoots.computeIfAbsent(root,unused->new RootBucket()).addEmpty(key);
                }else{
                    var published=publishedRenderRoots.get(root);
                    if(published!=null&&published.removeEmpty(key)){
                        emptyBuilder.addRemovedOverflow(key);
                        if(published.isEmpty())publishedRenderRoots.remove(root);
                    }
                }
            }
        }
        var emptyDelta=emptyBuilder.build();
        if(gpuDriven&&(!changed.isEmpty()||!removed.isEmpty()||!emptyDelta.isEmpty()||dirtyDiskAdded.size()>=1024||!dirtyDiskRemoved.isEmpty())){
            for(var it=dirtyDiskAdded.iterator();it.hasNext()&&System.nanoTime()<deadline;){
                addedDisk.add(it.next());it.remove();
            }
            for(var it=dirtyDiskRemoved.iterator();it.hasNext()&&System.nanoTime()<deadline;){
                removedDisk.add(it.next());it.remove();
            }
        }
        if(!changed.isEmpty()||!removed.isEmpty()||!emptyDelta.isEmpty()||!addedDisk.isEmpty()||!removedDisk.isEmpty()){
            renderer.updateTiles(changed,removed,emptyDelta,null,addedDisk,removedDisk);
            incrementalPublications++;incrementalPublishedNodes+=count;
        }
        PerformanceMetrics.end(PerformanceMetrics.Stage.PUBLICATION,started);
        // Full-cut revision markers deliberately remain unchanged for the normal selection turn.
    }

    private void selectGpuDriven(Minecraft mc) {
        var view=view(mc);
        boolean rootsChanged=!renderScenePublished;
        if(!rootsChanged){
            int visibleCount=0;
            for(var root:renderRoots.keySet()){
                if(inViewRoot(root,view)){
                    visibleCount++;
                    if(!publishedRenderRoots.containsKey(root)){rootsChanged=true;break;}
                }
            }
            if(!rootsChanged&&visibleCount!=publishedRenderRoots.size())rootsChanged=true;
        }
        boolean hasDelta=hasDirtyRenderNodes()||!dirtyDiskAdded.isEmpty()||!dirtyDiskRemoved.isEmpty();
        if(!rootsChanged&&(!hasDelta||!gpuPublishDue())){
            lastSelectedView=view;
            return;
        }
        var visibleRoots=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<LodNodeKey>(Math.max(16,renderRoots.size()*2));
        for(var root:renderRoots.keySet())if(inViewRoot(root,view))visibleRoots.add(root);
        publishRootSceneDelta(view,visibleRoots,!renderScenePublished?Set.of():null);
    }

    private void selectMeasured(Minecraft mc) {
        var index = residentIndex();
        var view = view(mc);
        if(index==lastSelectedIndex&&index.revision()==lastSelectedResidentRevision
                &&residentContentRevision==lastSelectedContentRevision
                &&view.equals(lastSelectedView)&&diskRevision==lastSelectedDiskRevision)return;
        var cut = residentCut(view);
        boolean sameCut = cut.keys().equals(selectedKeys);
        if(index==lastSelectedIndex&&index.revision()==lastSelectedResidentRevision
                &&residentContentRevision==lastSelectedContentRevision
                &&diskRevision==lastSelectedDiskRevision&&sameCut) {
            // The camera moved, but the selected cut and resident geometry did
            // not. GPU traversal sees the live camera independently; rebuilding
            // and resorting thousands of identical draw candidates only dirties
            // the persistent frame template.
            lastSelectedView=view;
            return;
        }
        if (!sameCut) selectedKeys = cut.keys();
        submittedNodes = selectedKeys.size();
        var visibleRoots=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<LodNodeKey>(Math.max(16,renderRoots.size()*2));
        for(var root:renderRoots.keySet())if(inViewRoot(root,view))visibleRoots.add(root);
        publishRootSceneDelta(view,visibleRoots,!renderScenePublished||!sameCut?selectedKeys:null);
        lastSelectedIndex=index;
        lastSelectedResidentRevision=index.revision();
    }

    private void publishRootSceneDelta(HierarchySelector.View view,Set<LodNodeKey> visibleRoots,Set<LodNodeKey> desiredCut) {
        var changedKeys=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<>(dirtyRenderNodes);
        var newlyVisibleRoots=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<LodNodeKey>();
        var leavingRoots=new ArrayList<LodNodeKey>();
        for(var root:visibleRoots)if(!publishedRenderRoots.containsKey(root)){
            newlyVisibleRoots.add(root);
            var bucket=renderRoots.get(root);
            if(bucket!=null&&!bucket.nonEmpty.isEmpty())changedKeys.addAll(bucket.nonEmpty);
        }
        for(var entry:publishedRenderRoots.entrySet())if(!visibleRoots.contains(entry.getKey())){
            leavingRoots.add(entry.getKey());
            if(!entry.getValue().nonEmpty.isEmpty())changedKeys.addAll(entry.getValue().nonEmpty);
        }
        var changed=new ArrayList<RenderTile>();var removed=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<LodNodeKey>();
        for(var key:changedKeys) {
            var root=rootOf(key);RenderTile tile=resident.get(key);
            if(tile!=null&&visibleRoots.contains(root)) {
                changed.add(tile);publishedRenderRoots.computeIfAbsent(root,unused->new RootBucket()).nonEmpty.add(key);
            } else {
                var published=publishedRenderRoots.get(root);
                if(published!=null&&published.nonEmpty.remove(key)) {
                    removed.add(key);if(published.isEmpty())publishedRenderRoots.remove(root);
                }
            }
        }
        var emptyBuilder=new EmptyDeltaBuilder();
        for(var root:newlyVisibleRoots){
            var bucket=renderRoots.get(root);
            if(bucket==null)continue;
            if(bucket.emptyPacked!=null&&!bucket.emptyPacked.isEmpty()){
                var pub=publishedRenderRoots.computeIfAbsent(root,unused->new RootBucket());
                for(var it=bucket.emptyPacked.iterator();it.hasNext();){
                    long pk=it.nextLong();byte ef=emptyResidents.renderFlagsPacked(pk);
                    if(ef!=0){emptyBuilder.addUpsertPacked(pk,ef);pub.addEmptyPacked(pk);}
                }
            }
            if(bucket.emptyOverflow!=null&&!bucket.emptyOverflow.isEmpty()){
                var pub=publishedRenderRoots.computeIfAbsent(root,unused->new RootBucket());
                for(var key:bucket.emptyOverflow){
                    byte ef=emptyResidents.renderFlags(key);
                    if(ef!=0){emptyBuilder.addUpsertOverflow(key,ef);pub.addEmpty(key);}
                }
            }
        }
        for(var root:leavingRoots){
            var published=publishedRenderRoots.get(root);
            if(published==null)continue;
            if(published.emptyPacked!=null&&!published.emptyPacked.isEmpty()){
                for(var it=published.emptyPacked.iterator();it.hasNext();)emptyBuilder.addRemovedPacked(it.nextLong());
                published.emptyPacked.clear();
            }
            if(published.emptyOverflow!=null&&!published.emptyOverflow.isEmpty()){
                for(var key:published.emptyOverflow)emptyBuilder.addRemovedOverflow(key);
                published.emptyOverflow.clear();
            }
            if(published.isEmpty())publishedRenderRoots.remove(root);
        }
        for(var it=dirtyEmptyNodes.iterator();it.hasNext();){
            long pk=it.nextLong();
            var root=rootOfPacked(pk);
            if(newlyVisibleRoots.contains(root))continue;
            byte ef=emptyResidents.renderFlagsPacked(pk);
            if(ef!=0&&visibleRoots.contains(root)){
                emptyBuilder.addUpsertPacked(pk,ef);
                publishedRenderRoots.computeIfAbsent(root,unused->new RootBucket()).addEmptyPacked(pk);
            }else{
                var published=publishedRenderRoots.get(root);
                if(published!=null&&published.removeEmptyPacked(pk)){
                    emptyBuilder.addRemovedPacked(pk);
                    if(published.isEmpty())publishedRenderRoots.remove(root);
                }
            }
        }
        if(dirtyOverflowEmpty!=null&&!dirtyOverflowEmpty.isEmpty()){
            for(var key:dirtyOverflowEmpty){
                var root=rootOf(key);
                if(newlyVisibleRoots.contains(root))continue;
                byte ef=emptyResidents.renderFlags(key);
                if(ef!=0&&visibleRoots.contains(root)){
                    emptyBuilder.addUpsertOverflow(key,ef);
                    publishedRenderRoots.computeIfAbsent(root,unused->new RootBucket()).addEmpty(key);
                }else{
                    var published=publishedRenderRoots.get(root);
                    if(published!=null&&published.removeEmpty(key)){
                        emptyBuilder.addRemovedOverflow(key);
                        if(published.isEmpty())publishedRenderRoots.remove(root);
                    }
                }
            }
        }
        // Prioritize only changed candidates. An insertion no longer rebuilds and sorts every resident.
        if(changed.size()>1)changed.sort(Comparator.comparingInt((RenderTile tile)->selectedKeys.contains(tile.key())?0:1)
                .thenComparing(Comparator.comparingInt((RenderTile tile)->tile.key().level()).reversed())
                .thenComparingDouble(tile->tile.key().distanceSquaredTo(view.x(),view.y(),view.z())));
        renderer.updateTiles(changed,removed,emptyBuilder.build(),desiredCut,renderScenePublished?dirtyDiskAdded:diskKeys,dirtyDiskRemoved);
        lastGpuPublishTick=ticks;
        dirtyDiskAdded.clear();dirtyDiskRemoved.clear();visibleDiskRevision=diskRevision;
        dirtyRenderNodes.clear();clearDirtyEmptyNodes();renderScenePublished=true;
        lastSelectedView=view;
        lastSelectedContentRevision=residentContentRevision;
        lastSelectedDiskRevision=diskRevision;
    }

    private void resetRenderPublication() {
        publishedRenderRoots.clear();renderScenePublished=false;lastSelectedIndex=null;
        dirtyDiskAdded.clear();dirtyDiskRemoved.clear();
        lastSelectedContentRevision=-1;lastSelectedDiskRevision=-1;
    }
    private LodNodeKey rootOfPacked(long packed) {
        int level=LodNodeKey.unpackLevel(packed);
        int shift=MAX_LEVEL-level;
        int x=LodNodeKey.unpackX(packed),y=LodNodeKey.unpackY(packed),z=LodNodeKey.unpackZ(packed);
        int rx=shift>=0?x>>shift:x<<-shift;
        int ry=shift>=0?y>>shift:y<<-shift;
        int rz=shift>=0?z>>shift:z<<-shift;
        long rootPacked=LodNodeKey.pack(MAX_LEVEL,rx,ry,rz);
        if(rootPacked==LodNodeKey.UNPACKED)return new LodNodeKey(MAX_LEVEL,rx,ry,rz);
        LodNodeKey cached=canonicalRoots.get(rootPacked);
        if(cached==null){
            cached=new LodNodeKey(MAX_LEVEL,rx,ry,rz);
            canonicalRoots.put(rootPacked,cached);
        }
        return cached;
    }
    private RootBucket getOrCreateRenderRootBucket(LodNodeKey key, long pk) {
        if (pk != LodNodeKey.UNPACKED) {
            int level = LodNodeKey.unpackLevel(pk);
            int shift = MAX_LEVEL - level;
            int rx = shift == 0 ? LodNodeKey.unpackX(pk) : LodNodeKey.unpackX(pk) >> shift;
            int ry = shift == 0 ? LodNodeKey.unpackY(pk) : LodNodeKey.unpackY(pk) >> shift;
            int rz = shift == 0 ? LodNodeKey.unpackZ(pk) : LodNodeKey.unpackZ(pk) >> shift;
            long rootPacked = LodNodeKey.pack(MAX_LEVEL, rx, ry, rz);
            if (rootPacked != LodNodeKey.UNPACKED) {
                if (rootPacked == lastRenderRootPacked && lastRenderRootBucket != null) {
                    return lastRenderRootBucket;
                }
                LodNodeKey cached = canonicalRoots.get(rootPacked);
                if (cached == null) {
                    cached = new LodNodeKey(MAX_LEVEL, rx, ry, rz);
                    canonicalRoots.put(rootPacked, cached);
                }
                RootBucket bucket = renderRoots.computeIfAbsent(cached, unused -> new RootBucket());
                lastRenderRootPacked = rootPacked;
                lastRenderRootBucket = bucket;
                return bucket;
            }
        }
        return renderRoots.computeIfAbsent(rootOf(key), unused -> new RootBucket());
    }

    private LodNodeKey rootOf(LodNodeKey key) {
        int shift = MAX_LEVEL-key.level();
        if(shift==0)return key;
        int rx=key.x()>>shift,ry=key.y()>>shift,rz=key.z()>>shift;
        long packed=LodNodeKey.pack(MAX_LEVEL,rx,ry,rz);
        if(packed==LodNodeKey.UNPACKED)return new LodNodeKey(MAX_LEVEL,rx,ry,rz);
        LodNodeKey cached=canonicalRoots.get(packed);
        if(cached==null){
            cached=new LodNodeKey(MAX_LEVEL,rx,ry,rz);
            canonicalRoots.put(packed,cached);
        }
        return cached;
    }
    private static boolean inViewRoot(LodNodeKey key, HierarchySelector.View view) {
        int shift = MAX_LEVEL - key.level();
        int rx = shift == 0 ? key.x() : key.x() >> shift;
        int ry = shift == 0 ? key.y() : key.y() >> shift;
        int rz = shift == 0 ? key.z() : key.z() >> shift;
        double limit = view.distanceChunks() * 16.0;
        return LodNodeKey.distanceSquaredTo(MAX_LEVEL, rx, ry, rz, view.x(), view.y(), view.z()) <= limit * limit;
    }
    long monitorEpoch() { return monitorEpoch; }
    dev.farfield.client.monitor.MonitorSnapshot.NativeIntake monitorNative(){
        if(session==null)return dev.farfield.client.monitor.MonitorSnapshot.NativeIntake.UNKNOWN;
        var n=session.nativeCapture.stats();
        return new dev.farfield.client.monitor.MonitorSnapshot.NativeIntake(loaded.size(),captures.size(),n.accepted(),n.persisted(),
                n.pending(),n.active(),n.bytes(),n.limit(),captures.lostFirst(),captures.omitted(),n.failures(),
                ((Number)session.ioStats.getOrDefault("factsCoreStoredSections",0L)).longValue(),
                ((Number)session.ioStats.getOrDefault("factsCoreCompleteColumns",0L)).longValue());
    }
    dev.farfield.client.monitor.MonitorSnapshot.Work monitorWork(){
        return session==null?dev.farfield.client.monitor.MonitorSnapshot.Work.UNKNOWN:
                new dev.farfield.client.monitor.MonitorSnapshot.Work(session.sourceWrites,rebakedSections,rebakeKeys.size(),pendingRebakes.size(),rebakeKeys.oldestTicks());
    }
    dev.farfield.client.monitor.MonitorSnapshot.Memory memorySnapshot(){return memoryPressure.snapshot();}
    dev.farfield.client.render.ResidentPayloadStats.Snapshot payloadSnapshot(){
        var s=residentPayloads.snapshot();
        return new dev.farfield.client.render.ResidentPayloadStats.Snapshot(s.sourceLogical(),s.sourceRetained(),s.uploadLogical(),s.uploadRetained(),s.metadataEstimate()+gpuOnlyStateBytes());
    }
    dev.farfield.client.monitor.MonitorSnapshot.Terrain monitorSnapshot() {
        boolean present=session!=null&&session.level==Minecraft.getInstance().level;
        return new dev.farfield.client.monitor.MonitorSnapshot.Terrain(present,enabled,
                present&&(!indexReady||indexQueued||!factsIndexReady||factsIndexQueued||factsRecheckNeeded||!session.nativeRestoreReady),
                present?residentBytes:0,cpuBudget(),present?residentNonEmpty:0,config.maxResidentTiles(),
                present?budgetDeferred.size():0,present?pendingJobs.size():0,
                present?rebakeKeys.size()+pendingRebakes.size():0,present?loadRetries.size()+(int)Math.min(Integer.MAX_VALUE,indexFailedRegions):0,
                present?missingDerived.size():0,present?captures.size()+session.nativeCapture.stats().pending():0,
                present?completedNodeLoads:0,present?worker.getActiveCount():0,present?TerrainWorkExecutor.activeTasks():0,
                present?((Number)session.ioStats.getOrDefault("remoteCoverageNodes",0)).intValue():0,
                present?((Number)session.ioStats.getOrDefault("refreshingCoverageNodes",0)).intValue():0);
    }
    dev.farfield.client.monitor.RequestObservation.Result monitorRequests(
            dev.farfield.client.monitor.RequestObservation<LodNodeKey> observer) {
        var screen=renderer.residencyView();
        return observer.sample(session==null?Set.of():desiredKeys,session==null?Set.of():gpuRequests,
                key->screen==null||screen.visible(key),key->switch(recoveryStage(key)) {
                    case "READY" -> dev.farfield.client.monitor.RequestObservation.Stage.READY;
                    case "UPLOAD", "PUBLICATION" -> dev.farfield.client.monitor.RequestObservation.Stage.UPLOAD;
                    case "CPU_BUDGET" -> dev.farfield.client.monitor.RequestObservation.Stage.CPU_BUDGET;
                    case "READ_ERROR" -> dev.farfield.client.monitor.RequestObservation.Stage.READ_ERROR;
                    case "DERIVED_ABSENT" -> dev.farfield.client.monitor.RequestObservation.Stage.DERIVED_ABSENT;
                    case "SOURCE_REBUILD" -> dev.farfield.client.monitor.RequestObservation.Stage.SOURCE_REBUILD;
                    case "QUEUED_IO", "GEOMETRY_READ", "GEOMETRY_DECODE", "VOXEL_READ" -> dev.farfield.client.monitor.RequestObservation.Stage.READ;
                    default -> dev.farfield.client.monitor.RequestObservation.Stage.ADMISSION;
                },key->{
                    var tile=resident.get(key);
                    var stamp=emptyResidentContains(key)?emptyResidents.cacheStamp(key):tile==null?null:tile.cacheStamp();
                    String source=knownFactKeys.contains(key)?"facts":diskKeys.contains(key)?"derived":"unknown";
                    if(key.level()==0&&source.equals("facts")&&session!=null){
                        for(int y=session.minY>>4;y<(session.minY+session.height)>>4;y++)
                            if(!knownFactKeys.contains(new LodNodeKey(0,key.x(),y,key.z()))){source="partial";break;}
                    }
                    return new dev.farfield.client.monitor.RequestObservation.Context(renderer.monitorCoveringLevel(key),key.level(),
                            stamp==null?-1:stamp.source(),stamp==null?-1:stamp.derived(),source);
                },System::nanoTime);
    }

    Map<String,Object> debugPipelineStats() {
        // Full development observations are explicitly requested, never sampled by a closed UI.
        if(session!=null){
            var demand=new HashSet<>(desiredKeys);demand.addAll(gpuRequests);var screen=renderer.residencyView();
            session.recovery.observe(demand,key->screen==null||screen.visible(key),this::recoveryStage,indexReady);
        }
        var result = new LinkedHashMap<String,Object>(); if(session!=null) { result.putAll(session.ioStats); result.put("meshJobs",session.meshJobs.get()); result.put("staleJobs",session.staleJobs.get()); }
        if(session!=null)result.putAll(session.remoteAuthority.stats());
        result.putAll(TerrainRebaker.lightSampleStats());
        if(session!=null)result.putAll(session.recovery.stats());
        result.putAll(checkpointWrites.stats());
        var heap=memoryPressure.snapshot();
        result.put("heapUsed",heap.heapUsed());result.put("heapMax",heap.heapMax());result.put("heapAfterGc",heap.afterGc());
        result.put("memoryAdmission",heap.reason());result.put("cpuConfiguredBytes",heap.requested());
        result.put("checkpointIndexBytes",checkpointIndex.bytes());result.put("checkpointIndexSkipped",checkpointIndex.skipped());
        result.put("workMemoryBytes",TerrainWorkExecutor.memoryBudget().used());result.put("workActiveLimit",TerrainWorkExecutor.activeLimit());
        result.put("nonEmpty",residentNonEmpty);result.put("empty",(resident.size()-residentNonEmpty)+emptyResidents.size());result.put("cpuBudgetBytes",cpuBudget());
        result.put("ioQueued",worker.getQueue().size());result.putAll(visibleReads.stats());result.put("remoteCommitQueued",remoteIo.size());result.put("meshQueued",TerrainWorkExecutor.meshQueued());
        if(session!=null){result.put("derivedAsyncStarted",session.derivedAsyncStarted);result.put("derivedAsyncCommitted",session.derivedAsyncCommitted);
            result.put("derivedAsyncConflicts",session.derivedAsyncConflicts);result.put("derivedAsyncFallbacks",session.derivedAsyncFallbacks);
            result.put("earlyShown",earlyShown.get());result.put("earlyShowSkipped",earlyShowSkipped.get());result.put("earlyShowNanos",earlyShowNanos.get());result.put("earlyMeshReused",earlyMeshReused.get());result.put("previewOnlyBuilds",previewOnlyBuilds.get());result.put("commitsDeferred",commitsDeferred.get());result.put("derivedDropped",derivedDropped.get());result.put("awaitingCommit",awaitingCommit.get());result.put("previewBusy",previewBusy.get());result.put("liveTurns",liveTurns.get());
            String[] stops={"none","batch","inFlight","empty","cpuQueue","captureBudget","admission","rejected"};
            for(int i=1;i<stops.length;i++)result.put("liveStop."+stops[i],liveStops.get(i));
            var slots=new HashMap<String,Integer>();for(var task:session.terrainTasks)if(task.liveDirect)slots.merge(task.stage,1,Integer::sum);
            for(var slot:slots.entrySet())result.put("liveSlot."+slot.getKey(),slot.getValue());if(dev.farfield.diagnostics.DisplayTrace.ENABLED)result.put("displayTrace",dev.farfield.diagnostics.DisplayTrace.summary());result.put("earlyShowNotVisible",earlyShowNotVisible.get());
            result.put("committedShown",committedShown);result.put("committedShowNanos",committedShowNanos);
            String[] steps={"prepare","encodeWait","encode","commitWait","commit","nextWait","rounds","sections"};
            for(int i=0;i<steps.length;i++)result.put("derivedCycle."+steps[i],session.derivedCycleNanos[i]);}
        result.put("cpuQueued",TerrainWorkExecutor.queued());result.put("cpuActive",TerrainWorkExecutor.active());
        result.put("unchangedCaptures",unchangedCaptures);result.put("backgroundBakes",backgroundBakes);result.put("compatibilityBakes",compatibilityBakes);
        result.put("knownAirRebuilds",knownAirRebuilds);
        {var current=session;if(current!=null&&current.facts!=null)result.put("affectedMemoHits",current.facts.affectedMemoHits());}
        result.put("emptyFastPublications",emptyFastPublications);result.put("emptyMeshPublications",emptyMeshPublications);
        result.put("nativeJournalDrains",session==null?0L:session.nativeJournalDrains);
        result.put("earlyUnchangedCaptures",earlyUnchangedCaptures);
        {var gate=new LinkedHashMap<String,Long>();for(var stop:BakeStop.values())gate.put(stop.name(),bakeStopTicks[stop.ordinal()]);
            gate.put("BUDGET_BEFORE_ANY_START",bakeStarvedTicks);gate.put("started",bakeStartedTotal);
            gate.put("prepareCalls",bakePrepareCalls);gate.put("prepareNanos",bakePrepareNanos);
            gate.put("offthreadScanFallbacks",offthreadScanFallbacks.get());gate.put("airOutsideCap",airOutsideCap);
            result.put("bakeMemory",bakeMemoryStats());
            result.put("nativeGeometryReuse",dev.farfield.client.material.NativeGeometryReuse.statistics());
            result.put("coalescedRebuildAdmissions",coalescedRebuildAdmissions.get());
            if(session!=null)result.put("rebuildRevisionPreemptions",session.activeRebuilds.preemptions());
            if(DETAIL_RADIUS>0||!NATIVE_DETAIL){result.put("detailSkipped",detailSkipped.get());result.put("detailUpgrades",detailUpgrades.get());result.put("proxyLeaves",proxyLeaves.size());}
            {var stages=TerrainRebaker.bakeStageNanos();var named=new LinkedHashMap<String,Long>();String[] names={"setup","modelScan","cells","nativeDetail","tile","bakes"};
                for(int i=0;i<names.length;i++)named.put(names[i],stages[i]);result.put("bakeStageNanos",named);
                if(TerrainRebaker.BAKE_CENSUS)result.put("bakeCensus",TerrainRebaker.bakeCensus());
                if(Boolean.getBoolean("farfield.gpuTimestamps")){result.put("gpu",renderer.gpuTimingSnapshot());result.put("gpuVisibility",renderer.gpuVisibilityDiagnostics());if(com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread())result.put("gpuCulling",renderer.debugGpuCulling());result.put("meshStats",dev.farfield.lod.TileMesher.meshStats());result.put("plantStats",plantStats());}
                result.put("bakeExact",TerrainRebaker.bakeExactStats());
                if(dev.farfield.client.render.VulkanBakeKernel.CHECK_EVERY>0||dev.farfield.client.render.VulkanBakeKernel.GPU_BAKE)result.put("gpuBake",dev.farfield.client.render.VulkanBakeKernel.stats());
                if(dev.farfield.client.render.VulkanIdMesher.ENABLED)result.put("gpuIdMesh",dev.farfield.client.render.VulkanIdMesher.stats());
                result.put("modelBaking",ModelBakeMode.name());result.put("compactCpuGeometry",Boolean.parseBoolean(System.getProperty("farfield.compactCpuGeometry","true")));
                result.put("cpuRecordMeshes",QuadMesh.RECORD_MESHES.sum());result.put("cpuSourceExpansions",QuadMesh.SOURCE_EXPANSIONS.sum());result.put("sharedNumeric",Boolean.parseBoolean(System.getProperty("farfield.sharedNumeric","true")));result.put("sharedModelBakes",TerrainRebaker.SHARED_MODEL_BAKES.sum());}
            gate.put("directAir",directAir.get());gate.put("uniformSolid",dev.farfield.client.facts.TerrainRebaker.UNIFORM_SOLID_BAKES.get());
            {var steps=new LinkedHashMap<String,Long>();String[] names={"drain","publish","factsIndex","bakes","savedRebuilds","fastPreload"};
                for(int i=0;i<names.length;i++)steps.put(names[i],frameStepNanos[i]);result.put("frameStepNanos",steps);}
            {var cpu=new LinkedHashMap<String,Object>();cpu.put("frames",renderThreadFrames);cpu.put("ticks",renderThreadTicks);
                for(int i=0;i<RENDER_THREAD_STEPS.length;i++)cpu.put(RENDER_THREAD_STEPS[i]+"Nanos",renderThreadNanos[i]);
                var work=new LinkedHashMap<String,Long>();
                for(int i=0;i<TICK_WORK_STEPS.length;i++)work.put(TICK_WORK_STEPS[i],tickWorkNanos[i]);
                cpu.put("tickWorkNanos",work);
                var win=new LinkedHashMap<String,Long>();
                for(int i=0;i<TICK_WINDOW_STEPS.length;i++)win.put(TICK_WINDOW_STEPS[i],tickWindowNanos[i]);
                cpu.put("tickWindowNanos",win);
                result.put("renderThreadCpu",cpu);}
            gate.put("directBakes",directBakes.get());gate.put("directMisses",directMisses.get());gate.put("directMemoryFallbacks",directMemoryFallbacks.get());result.put("bakeGate",gate);}
        result.put("bakeReady",readyBakes.size());result.put("preparingBake",activeBake!=null);
        result.put("inFlightSnapshots",session==null?0:session.inFlight.get());
        result.put("layerLightReads",dev.farfield.client.facts.TerrainFactsCapture.layerLightReads.get());result.put("columnLightReads",dev.farfield.client.facts.TerrainFactsCapture.columnLightReads.get());result.put("layerLightDense",dev.farfield.client.facts.TerrainFactsCapture.layerLightDense.get());result.put("layerLightMismatches",dev.farfield.client.facts.TerrainFactsCapture.layerLightMismatches.get());result.put("captureSnapshotBytes",captureBytes.used());result.put("meshSnapshotBytes",meshBytes.used());
        if(session!=null)result.putAll(session.sourcePages.stats());
        result.putAll(sharedFacts.stats());result.putAll(geometryWriteback.stats());result.put("geometrySaveNoBudget",geometrySaveNoBudget.get());
        result.put("preloadPasses",preloadPasses);result.put("preloadZeroLimit",preloadZeroLimit);result.put("preloadPressured",preloadPressured);
        result.put("preloadPendingSum",preloadPendingSum);result.put("preloadLimitSum",preloadLimitSum);result.put("preloadCandidatesSum",preloadCandidatesSum);result.put("preloadAdmittedSum",preloadAdmittedSum);
        result.put("cursorScanned",cursorScanned);result.put("cursorNotWanted",cursorNotWanted);result.put("cursorPressureSkipped",cursorPressureSkipped);result.put("cursorIneligible",cursorIneligible);
        result.put("cursorPassEnds",cursorPassEnds);result.put("cursorScanCapped",cursorScanCapped);result.put("cursorDeadlines",cursorDeadlines);result.put("gpuRequestsOutsideWindow",gpuRequestsOutsideWindow);
        for(int i=0;i<INELIGIBLE.length;i++)result.put("cursorIneligible."+INELIGIBLE[i],cursorIneligibleBy[i]);result.put("geometrySaveLaneFull",geometrySaveLaneFull.get());result.put("windowRefreshes",windowRefreshes);result.put("windowRefreshMs",windowRefreshNanos/1e6);result.put("windowRefreshMaxMs",windowRefreshMaxNanos/1e6);for(int i=0;i<windowPassMaxNanos.length;i++)result.put("windowPassMaxMs."+i,windowPassMaxNanos[i]/1e6);result.put("windowPassCatchUpMaxMs",windowCatchUpMaxNanos/1e6);result.put("windowPassCatchUpTicks",windowCatchUpTicks);result.put("geometrySaveZeroFace",geometrySaveZeroFace.get());result.put("geometryCacheWorkBytes",geometryCacheBytes.used());result.put("prefetchWorkBytes",prefetchBytes.used());result.put("prefetchRequested",prefetchRequested);result.put("prefetchUsed",prefetchUsed);result.put("prefetchCancelled",prefetchCancelled);
        result.put("buildWorkBytes",TerrainWorkExecutor.memoryBudget().used());result.put("buildWorkers",TerrainWorkExecutor.workers());
        result.put("buildPeakWorkBytes",TerrainWorkExecutor.memoryBudget().peak());
        result.put("buildWorkByteLimit",TerrainWorkExecutor.memoryBudget().limit());
        result.put("buildScratchReservation",TerrainWorkExecutor.SCRATCH_RESERVATION);
        result.put("buildOldestQueuedMs",TerrainWorkExecutor.oldestQueuedNanos()/1e6);result.put("meshDeferred",session==null?0:session.meshDeferred.get());
        result.put("snapshotByteLimit",captureBytes.limit());result.put("indexPending",!indexScanComplete||indexQueued);
        result.put("indexReadReady",indexReady);result.put("indexMaintenancePending",indexReady&&!indexScanComplete);
        result.put("budgetDeferrals",budgetDeferrals);result.put("budgetDeferredNodes",budgetDeferred.size());
        result.put("knownNodes",diskKeys.size());result.put("knownNodeLimit",StreamingWindow.MAX_DISK_KNOWN_NODES);
        result.put("cpuCoverageBudgetShortfall",Math.max(0,residentBytes-cpuBudget()));
        result.put("indexFailedRegions",indexFailedRegions);result.put("indexLastError",indexLastError);
        result.put("metadataOmitted",metadataOmitted);result.put("indexRegions",indexRegions);result.put("indexTotalRegions",indexTotalRegions);
        result.put("remoteCoreColumns",remoteCoreColumns);result.put("remoteCoreSections",remoteCoreSections);result.put("remoteIntakePaused",remoteIntakePaused);
        result.put("motionFastTicks",motionFastTicks);result.put("motionRemoteDeferred",motionRemoteDeferred);
        if(session!=null)result.put("pendingParentRepairs",session.storage.pendingRepairCount());
        result.put("captureFirstSelected",captures.selected(0));result.put("captureEditSelected",captures.selected(1));result.put("captureRefreshSelected",captures.selected(2));
        result.put("captureOmitted",captures.omitted());result.put("captureHistory",captures.historySize());
        var nativeStats=session==null?null:session.nativeCapture.stats();
        if(nativeStats!=null){result.put("nativeAccepted",nativeStats.accepted());result.put("nativeReused",nativeStats.reused());
            result.put("nativePersisted",nativeStats.persisted());result.put("nativePending",nativeStats.pending());
            result.put("nativeActive",nativeStats.active());result.put("nativeBytes",nativeStats.bytes());
            result.put("nativeFailures",nativeStats.failures());result.put("nativeSuperseded",nativeStats.superseded());}
        result.put("nativeUnacceptedOnUnload",captures.lostFirst());result.put("nativePendingOnUnload",nativeUnaccepted);
        result.put("gpuOnlyResidencyEnabled",GPU_ONLY_RESIDENCY);result.put("cpuGeometryReleasedNodes",cpuGeometryReleasedNodes);
        result.put("cpuGeometryReleasedBytes",cpuGeometryReleasedBytes);result.put("cpuGeometryReloadRequests",cpuGeometryReloadRequests);
        result.put("cpuGeometryReleaseChecks",cpuReleaseChecks.size());
        result.put("gpuOnlyMetadataNodes",gpuOnlyResidentKeys.size());
        result.put("gpuOnlyCpuStateBytes",gpuOnlyStateBytes());
        result.put("cpuResidentNodeQuota",config.maxResidentTiles());
        result.put("residentNodes",resident.size()+emptyResidents.size());result.put("residentBytes",residentBytes);result.put("windowEpoch",windowEpoch);
        long sourceLogical=0,sourceRetained=0,packedRetained=0;int compactMeshes=0,gpuOnlyMeshes=0,missingPayloads=0;
        for(var tile:resident.values()){
            sourceLogical+=tile.mesh().byteSize();sourceRetained+=tile.mesh().residentSourceBytes();
            if(tile.mesh().compactSource())compactMeshes++;
            if(!tile.mesh().sourceAvailable()){missingPayloads++;if(renderer.geometryUploaded(tile))gpuOnlyMeshes++;}
            if(tile.artifact()!=null)packedRetained+=tile.artifact().estimatedBytes();
        }
        result.put("residentSourceLogicalBytes",sourceLogical);result.put("residentSourceRetainedBytes",sourceRetained);
        result.put("residentGpuOnlyNodes",gpuOnlyMeshes);result.put("residentCpuPayloadMissingNodes",missingPayloads);result.put("residentPackedBytes",packedRetained);result.put("residentCompactMeshes",compactMeshes);
        var payloads=payloadSnapshot();
        result.put("residentUploadLogicalBytes",payloads.uploadLogical());result.put("residentUploadRetainedBytes",payloads.uploadRetained());
        result.put("residentMetadataEstimate",payloads.metadataEstimate());
        result.put("incrementalPublications",incrementalPublications);result.put("incrementalPublishedNodes",incrementalPublishedNodes);
        result.put("refreshingResidents",refreshingResidents.size());
        result.put("sectionCaptures",completedCaptures); result.put("gpuRequests",gpuRequestsReceived);
        result.put("gpuRequestsAlreadyResident",gpuRequestsAlreadyResident);
        result.put("gpuRequestsOutsideDesired",gpuRequestsOutsideDesired);
        result.put("preloadNoWorkSkips",preloadNoWorkSkips);
        result.put("preloadScanned",preloadScanned);
        var preloadPlan=preloadService.latest();
        result.put("preloadPlanNanos",preloadPlan==null?0:preloadPlan.nanos());
        result.put("preloadPlanCandidates",preloadPlan==null?0:preloadPlan.candidates().size());
        result.put("preloadSelectionBuilds",preloadService.selectionBuilds());
        result.put("pendingSections",session==null?0:session.nativeCapture.stats().active()); result.put("captureQueue",captures.size());
        result.put("clientWorkDebtNanos",clientWorkBudget.debtNanos());
        result.put("diskCacheBytes",diskUsage.bytes());result.put("diskBudgetBytes",DISK_BUDGET_BYTES);
        result.put("diskWritesPaused",diskUsage.overBudget());result.put("diskReclaimedBytes",diskUsage.reclaimedBytes());
        result.put("sourceSections",knownFactKeys.size());result.put("sourceWrites",session==null?0:session.sourceWrites);
        result.put("admissionCostHints",residentCostHints.size());result.put("admissionHintChecks",admissionHintChecks);result.put("admissionHintDeferrals",admissionHintDeferrals);
        result.put("rebakedSections",rebakedSections);result.put("rebakePending",rebakeKeys.size()+pendingRebakes.size());
        result.put("rebuildCommitBatches",session==null?0:session.rebuildCommitBatches);
        result.put("supersededRebuilds",session==null?0:session.supersededRebuilds.get());
        result.put("activeRebuildRevisions",session==null?0:session.activeRebuilds.size());
        result.put("rebuildSourceMissSkips",rebuildSourceMissSkips);
        result.put("rebuildSourceProbeHits",rebuildSourceProbeHits);result.put("rebuildSourceProbeMisses",rebuildSourceProbeMisses);
        result.put("rebuildSourceChecksPending",rebuildSourceChecks.size());result.put("rebuildQueued",rebakeKeys.size());result.put("surfaceHintColumns",surfaceHints.size());result.put("liveNativeDeferred",liveNativeDeferred.get());result.put("rebuildDelayed",rebakeKeys.delayedCount());result.put("rebuildSnapshotBytes",rebuildBytes.used());result.put("rebuildSnapshotLimit",rebuildBytes.limit());result.put("rebuildOldestTicks",rebakeKeys.oldestTicks());
        result.put("refreshRebuildRequests",refreshRebuilds.requests());result.put("refreshRebuildMerged",refreshRebuilds.merged());
        result.put("seedPreviewNodes",seedPreviewNodes());
        result.put("rebuildReadingOrBaking",pendingRebakes.size());
        result.put("rebakeGate",java.util.Arrays.toString(rebakeGate));result.put("rebakeOutsideDropped",rebakeOutsideDropped);result.put("completionsQueued",completions.size()+backgroundCompletions.size()+priorityCompletions.size());result.put("drainStops",java.util.Arrays.toString(drainStops));
        if(dev.farfield.client.facts.BakeRepeatProbe.ENABLED)result.put("bakeRepeat",dev.farfield.client.facts.BakeRepeatProbe.stats());
        if(dev.farfield.diagnostics.BakeRepeats.ENABLED)result.put("bakeRepeats",dev.farfield.diagnostics.BakeRepeats.report());
        if(dev.farfield.diagnostics.SectionTimeline.ENABLED){
            var drawn=new HashSet<LodNodeKey>();for(var key:renderer.debugRecentlyDrawn())if(key.level()==0)drawn.add(key);
            int queued=0,pending=0,delayed=0;for(var key:drawn){if(rebakeKeys.contains(key))queued++;if(pendingRebakes.contains(key))pending++;if(rebakeAfter.containsKey(key))delayed++;}
            int head=0;for(var key:rebakeKeys.debugHead(2000))if(drawn.contains(key))head++;
            result.put("drawnRebuilds","drawnL0="+drawn.size()+" queued="+queued+" inFirst2000="+head+" inFlight="+pending+" delayed="+delayed+" queue="+rebakeKeys.size());
        }
        if(Integer.getInteger("farfield.exposureCensus",0)>0)result.put("exposureCensus",dev.farfield.client.facts.TerrainRebaker.exposureStats());
        if(ID_L0_DIFF>0)result.put("idL0Probe",dev.farfield.client.facts.IdL0Probe.stats());result.put("awaitingCommit",awaitingCommit.get());
        {var current=session;int waitingSections=0;if(current!=null)try{for(var batch:List.copyOf(current.derivedWaiting))waitingSections+=batch.size();}catch(RuntimeException racing){waitingSections=-1;}
        result.put("rebuildStages","readContinuations="+readContinuations.size()+" derivedWaitingSections="+waitingSections+" derivedEncoding="+(current!=null&&current.derivedEncoding)
                +" meshActive="+TerrainWorkExecutor.meshActive()+" meshQueued="+TerrainWorkExecutor.meshQueued()+" poolActive="+TerrainWorkExecutor.activeTasks()
                +" readyBakes="+readyBakes.size()+" essentialIo="+essentialIo.size()+" ownerQueue="+worker.getQueue().size());
        }
        if(ID_STORE&&session!=null){var current=session;var store=current.idStore;
            if(store!=null)result.put("idStore",store.stats().toString());
            result.put("idStoreLane","batches="+current.idStoreBatches+" nanos="+current.idStoreNanos+" convertNanos="+current.idConvertNanos.get()+" idWorld="+(current.idWorld==null?"none":current.idWorld.stats().toString()));
            if(ID_BAKE_PROBE>0)result.put("idBakeProbe",idBakeProbeStats());
            result.put("idCoarseFast",dev.farfield.client.facts.TerrainRebaker.idCoarseFastStats().toString());
            result.put("idCoarseOnDemand","enabled="+ID_COARSE_ON_DEMAND+" advertised="+current.idCoarseOnDemandAds+" incompleteSkipped="+current.idCoarseOnDemandSkipped
                    +" loads="+idCoarseOnDemandLoads.get()+" empty="+idCoarseOnDemandEmpty.get()+" pending="+idCoarseOnDemandPending.get()+" nanos="+idCoarseOnDemandNanos.get());
            result.put("idFactsLite","enabled="+ID_FACTS_LITE+" active="+idFactsLiteActive(current)+" coarseStamps="+current.idCoarseStamps);
            if(ID_BAKE)result.put("idLiveBake","directL0="+dev.farfield.lod.ids.IdSource.DIRECT_L0+" directL0Builds="+idDirectL0Builds.get()+" directL0Nanos="+idDirectL0Nanos.get()
                    +" directL0MissLoads="+idDirectL0MissLoads.get()+" directL0MissPending="+idDirectL0MissPending.get()+" bakes="+idLiveBakes.get()+" nanos="+idLiveNanos.get()+" absent="+idLiveAbsent.get()+" fewer="+idLiveFewer.get()+" null="+idLiveNull.get()
                    +" detail="+idLiveDetail.get()+" pending="+idLivePending.get()+" liveRequeued="+idLiveRequeued.get()+" savedRoutes="+idSavedRoutes.get()+" savedBakes="+idSavedBakes.get()+" savedRetries="+idSavedRetries.get()+" backfilled="+current.idStoreBackfilled+" "+dev.farfield.client.facts.TerrainRebaker.idBakeStats());
            result.put("ownerCommit","cores="+current.commitCores+" commitNanos="+current.commitNanos+" saveCoresNanos="+current.saveCoresNanos);
            var threads=java.lang.management.ManagementFactory.getThreadMXBean();var cpu=new StringBuilder();
            for(var thread:Thread.getAllStackTraces().keySet()){String name=thread.getName();
                if(name.equals("FarField terrain worker")||name.equals("FarField ID world")||name.equals("FarField ID store"))cpu.append(name).append('=').append(threads.getThreadCpuTime(thread.threadId())).append(' ');}
            result.put("threadCpuNanos",cpu.toString().trim());
        }
        if(LIVE_REBUILD){
            result.put("liveComplete",liveComplete.get());result.put("livePartial",livePartial.get());result.put("liveFallback",liveFallback.get());
            result.put("liveDropped",liveDropped.get());result.put("liveDispatched",liveDispatched.get());result.put("liveStale",liveStale.get());
            result.put("liveInFlight",liveInFlight.get());result.put("liveUrgent",liveUrgent.get());
            if(FAST_PREVIEW){result.put("previewDispatched",previewDispatched.get());result.put("previewBuilt",previewBuilt.get());result.put("previewMisses",previewMisses.get());
                result.put("previewAir",previewAir.get());result.put("previewSuperseded",previewSuperseded.get());result.put("previewInstalled",previewInstalled.get());
                result.put("previewResident",previewResident.size());result.put("previewInFlight",previewInFlight.get());result.put("previewWarmed",previewWarmed.get());}
            if(RESOURCE_WARMUP){result.put("warmResolved",warmResolved.get());result.put("warmCalls",warmCalls.get());
                if(session!=null){result.put("warmStatesPending",session.warmStates.size()+session.warmRetryStates.size());result.put("warmBiomesPending",session.warmBiomes.size());}}
            if(session!=null&&session.liveScheduler!=null){result.put("liveEagerBuilds",session.liveScheduler.eagerBuilds());result.put("liveUnchangedRefreshes",session.liveScheduler.unchangedRefreshes());
                result.put("liveCooldownDeferred",session.liveScheduler.cooldownDeferred());
                if(LIVE_HOLD_PARTIAL_NANOS>0)result.put("liveHold","held="+session.liveScheduler.heldPartials()+" expiredPartial="+session.liveScheduler.holdExpired()+" holding="+session.liveScheduler.holding()+" unreachableNotHeld="+session.liveScheduler.unreachableNotHeld());
                result.put("viewWorkOwner",session.viewWorkOwner);result.put("viewWorkParts",session.viewWorkParts+" "+viewWorkClientParts);}
            if(session!=null){result.put("liveWindowBytes",session.liveWindow.bytes());result.put("liveWindowCores",session.liveWindow.size());result.put("liveWindowEvictions",session.liveWindow.evictions());
                result.put("livePending",session.liveScheduler==null?0:session.liveScheduler.pending());result.put("liveReady",session.liveReady.size());}
        }result.put("loadOverflowBatches",loadOverflowBatches);
        result.put("loadFailedOrAbsent",failedLoads.size());result.put("geometryLoadsPending",pendingJobs.size());
        result.put("derivedRecordsAbsent",missingDerived.size());result.put("idSkippedLeaves",skippedLeaves);result.put("meshGroupRejected",groupRejected);result.put("meshGroupLeafSkips",groupLeafSkips);result.put("meshGroupMembersHeld",groupMembersHeld);result.put("meshGroupHeldNow",(long)heldMembers.size());result.put("geometryLoadErrors",loadRetries.size());
        var stages=new LinkedHashMap<String,Integer>();
        stages.put("SOURCE_QUEUED",rebakeKeys.size());stages.put("GEOMETRY_LOAD_OR_MESH",pendingJobs.size());
        stages.put("CPU_BUDGET",budgetDeferred.size());stages.put("READ_ERROR",loadRetries.size());stages.put("DERIVED_ABSENT",missingDerived.size());
        if(session!=null)for(var task:session.terrainTasks)stages.merge(task.stage,1,Integer::sum);
        result.put("requestStates",Map.copyOf(stages));
        result.put("factsIndexPending",!factsIndexReady||factsIndexQueued);result.put("visibleSourceRebuildHints",visibleSourceRebuildHints);result.put("visibleExistingGeometryDiscoveries",visibleExistingGeometryDiscoveries);result.put("visibleGeometryLoadHints",visibleGeometryLoadHints);
        result.put("rebuildRepairRescanPending",factsRecheckNeeded);
        result.put("cacheTier",cacheTier());result.put("hotSnapshotRoute",hotSnapshotRoute);
        result.put("hotSnapshotMissingAtRestore",hotSnapshotMissing);
        result.put("savedReadHints",savedReads.total());result.put("savedReadRemaining",savedReads.remaining());
        result.put("savedReadOffered",savedReads.offered());result.put("savedReadRetried",savedReads.retried());
        if(session!=null&&session.hotRead!=null){var read=session.hotRead;result.put("hotSnapshotReason",read.reason());
            result.put("hotSnapshotStoredTiles",read.storedTiles());result.put("hotSnapshotStaleTiles",read.staleTiles());result.put("hotSnapshotOutsideTiles",read.outsideTiles());}
        result.put("compatibleGeometryReuses",compatibleGeometryReuses);
        result.put("sharedNativeModelBytes",dev.farfield.client.material.FrozenNativeModels.sharedBytes());
        result.put("sharedNativeModelHits",dev.farfield.client.material.FrozenNativeModels.sharedHits());
        result.put("requiredNodesMissing",requiredNodesMissing());
        return Map.copyOf(result);
    }
    private int requiredNodesMissing() {
        if(!indexReady)return -1;
        int missing=0;
        for(var key:desiredKeys)if(!residentContains(key))missing++;
        return missing;
    }
    private String cacheTier() {
        if(session==null)return "closed";
        if(!indexReady)return "indexing";
        if(!rebakeKeys.isEmpty()||!pendingRebakes.isEmpty())return "facts-rebuilding";
        if(!factsIndexReady||factsIndexQueued)return "checking-facts";
        if(!diskKeys.isEmpty())return requiredNodesMissing()==0
                ? hotSnapshotRoute.startsWith("hot-")?"hot-ready":"derived-ready"
                : "derived-streaming";
        if(!factsIndexReady)return "checking-facts";
        return knownFactKeys.isEmpty()?"uncaptured":"facts-only";
    }
    long debugNodeRevision(LodNodeKey key) { var tile=resident.get(key); return tile!=null ? tile.mesh().contentHash() : emptyResidentContains(key) ? QuadMesh.empty().contentHash() : 0; }
    boolean debugEvictCpuNode(LodNodeKey key) {
        if (!diskKeys.contains(key) || pendingJobs.contains(key) || hasNativePending(key)) return false;
        removeResident(key); debugAwaitingFeedback.add(key); gpuRequests.remove(key); refreshingResidents.remove(key);
        if (enabled && Minecraft.getInstance().player!=null) select(Minecraft.getInstance());
        return true;
    }

    // Diagnostic snapshots are taken on the client thread, only on request.
    Set<LodNodeKey> debugDiskNodes() { return Set.copyOf(diskKeys); }
    Set<String> debugNodeMaterialKeys(LodNodeKey key) {
        var tile = resident.get(key);
        return tile == null ? Set.of() : Set.copyOf(Arrays.asList(tile.mesh().materialKeys()));
    }
    long debugTileRevision(int x, int z) {
        long hash = 0;
        var keys = new ArrayList<LodNodeKey>();
        for (var k : resident.keySet()) if (k.level() == 0 && k.x() == x && k.z() == z) keys.add(k);
        emptyResidents.forEachKey(k -> { if (k.level() == 0 && k.x() == x && k.z() == z) keys.add(k); });
        keys.sort(Comparator.comparingInt(LodNodeKey::y));
        for (var key : keys) {
            var t = resident.get(key);
            long contentHash = t != null ? t.mesh().contentHash() : QuadMesh.empty().contentHash();
            hash = Long.rotateLeft(hash, 7) ^ contentHash ^ key.y();
        }
        return hash;
    }
    long debugCompletedCaptures() { return completedCaptures; }
    Map<String,Long> debugFrameEventTimings() {
        return Map.of("frameStartCalls",frameStartTraceCalls,"frameStartNanos",frameStartTraceNanos,
                "tickCalls",tickTraceCalls,"tickNanos",tickTraceNanos);
    }
    LocalWorldImporter.Progress importProgress() { return !currentSession(Minecraft.getInstance()) || importer == null ? null : importer.progress(); }
    void cancelImport() { if(!Minecraft.getInstance().isSameThread())throw new IllegalStateException("Import cancellation requires client thread");if(currentSession(Minecraft.getInstance())&&importer!=null)importer.cancel(); }
    LocalWorldImporter.Progress debugImportProgress() { return importProgress(); }
    int debugDirtyChunks() { return captures.dirtyCount(); }
    Set<LodNodeKey> debugSelectedNodes() { return selectedKeys; }
    boolean debugTerrainIdle() {
        return session != null && indexReady && !indexQueued && pendingColumns.isEmpty() && pendingColumnChecks.isEmpty() && pendingJobs.isEmpty() && completions.isEmpty() && backgroundCompletions.isEmpty() && priorityCompletions.isEmpty()
                && refreshingResidents.isEmpty()&&rebuildSourceChecks.isEmpty()&&factsIndexReady&&!factsIndexQueued&&!factsRecheckNeeded&&rebakeKeys.isEmpty()&&pendingRebakes.isEmpty()&&readyBakes.isEmpty()&&activeBake==null
                &&session.nativeRestoreReady&&session.nativeCapture.stats().pending()==0&&session.inFlight.get()==0&&essentialIo.isEmpty()&&derivedCommits.isEmpty()
                &&visibleReads.isEmpty()&&readContinuations.isEmpty()&&worker.getActiveCount() == 0 && worker.getQueue().isEmpty() && TerrainWorkExecutor.meshActive() == 0 && TerrainWorkExecutor.meshQueued()==0;
    }
    private static RenderTile build(LodNodeKey key, VoxelTile tile) {
        long start = PerformanceMetrics.start();
        try { return new RenderTile(key, tile.minY(), TileMesher.quads(TileMesher.meshSource(tile)),null,tile.lodError()); }
        finally { PerformanceMetrics.end(PerformanceMetrics.Stage.MESH, start); }
    }
    private RenderTile build(Session current,LodNodeKey key,VoxelTile tile,long version,long submitted,dev.farfield.diagnostics.SourceTimeline.Receipt sourceAccepted) {
        java.util.function.BooleanSupplier cancelled=()->!wanted(current,key)||!Objects.equals(current.versions.get(key),version);
        long start=PerformanceMetrics.start();QuadMesh mesh;
        try{mesh=TileMesher.quads(TileMesher.meshSource(tile),cancelled);}finally{PerformanceMetrics.end(PerformanceMetrics.Stage.MESH,start);}
        return packRenderTile(current,key,tile.minY(),mesh,tile.lodError(),version,submitted,sourceAccepted,cancelled);
    }
    private RenderTile buildIdSection(Session current,LodNodeKey key,int[] window,int[] noise,long version,long submitted,
            dev.farfield.diagnostics.SourceTimeline.Receipt sourceAccepted,SnapshotLease lease,java.util.function.BooleanSupplier cancelled){
        if(!ID_DIRECT_MESH){
            var tile=current.rebaker.bakeIds(key,window,current.idWorld.palette(),noise,current.nativeSky);
            if(tile==null)return null;
            if(!lease.resize(buildReservation(tile))){current.meshDeferred.incrementAndGet();throw new CancellationException();}
            return build(current,key,tile,version,submitted,sourceAccepted);
        }
        long start=PerformanceMetrics.start();QuadMesh mesh;
        try{mesh=current.rebaker.meshIds(key,window,current.idWorld.palette(),noise,current.nativeSky,cancelled);}
        finally{PerformanceMetrics.end(PerformanceMetrics.Stage.MESH,start);}
        if(mesh==null)return null;
        if(!lease.resize(Math.max(4L*1024*1024,mesh.byteSize()*3L+64L*1024))){current.meshDeferred.incrementAndGet();throw new CancellationException();}
        return packRenderTile(current,key,key.originBlockY(),mesh,0f,version,submitted,sourceAccepted,cancelled);
    }
    private RenderTile packRenderTile(Session current,LodNodeKey key,int minY,QuadMesh mesh,float lodError,
            long version,long submitted,dev.farfield.diagnostics.SourceTimeline.Receipt sourceAccepted,java.util.function.BooleanSupplier cancelled){
        if(cancelled.getAsBoolean())throw new CancellationException();
        if(!PackedGeometry.backgroundEnabled()||mesh.quadCount()==0)return new RenderTile(key,minY,mesh,null,lodError);
        boolean skipCpuCompression=GPU_ONLY_RESIDENCY&&!geometryCacheActive(current);
        long start=PerformanceMetrics.start();PackedGeometry packed;
        try{packed=PackedGeometry.pack(mesh).prepareWithResidentCopy(!skipCpuCompression);}finally{PerformanceMetrics.end(PerformanceMetrics.Stage.GEOMETRY_ENCODE,start);}
        if(!skipCpuCompression)mesh=mesh.compactForResidency();
        return new RenderTile(key,minY,mesh,new dev.farfield.client.render.BuildArtifact(mesh,packed,current.materialGeneration,version,submitted,sourceAccepted),lodError);
    }
    private boolean submit(Runnable job) {
        long submitted=PerformanceMetrics.start();
        try { worker.execute(()->{
            PerformanceMetrics.end(PerformanceMetrics.Stage.IO_QUEUE_WAIT,submitted);
            runDerivedCommits();
            try{job.run();}finally{
                runDerivedCommits();
                try{readVisibleTurn();}catch(Throwable failure){FarField.LOGGER.error("Visible terrain read failed",failure);}
                dev.farfield.client.cache.IoTurn.drain(essentialIo,ESSENTIAL_BATCH,2_000_000L,failure->FarField.LOGGER.error("Required terrain completion failed",failure));
                // Geometry reads can keep the ordinary queue full for many seconds. Give
                // accepted remote facts one turn without bypassing the database owner.
                remoteIo.step();
                dev.farfield.client.cache.IoTurn.drain(readContinuations,1,4_000_000L,failure->FarField.LOGGER.error("Terrain read continuation failed",failure));
                geometryWriteback.step();
                checkpointWrites.step();
                flushPendingSavedCpuReleases(false);
                liveTurn();
                var current=session;if(current!=null){flushSurfaceHints(current);publishStorageChanges(current);pumpIdFill(current);pumpIdCoarse(current);}
                if(worker.getQueue().isEmpty()&&visibleReads.isEmpty()&&essentialIo.isEmpty()&&derivedCommits.isEmpty()&&readContinuations.isEmpty())closeRetiredSessions();
                // A busy queue supplies the next step; an idle owner needs one continuation.
                // Encoding completion explicitly wakes this owner. A repair which is
                // deliberately waiting for that generation must not spin no-op turns.
                if((!derivedCommits.isEmpty()||!visibleReads.isEmpty()||!essentialIo.isEmpty()||!readContinuations.isEmpty()||remoteIo.pending()||geometryWriteback.pending()||checkpointWrites.pending()
                        ||session!=null&&!session.derivedEncoding&&session.storage.pendingRepairCount()!=0)&&worker.getQueue().isEmpty())submit(()->{});
            }
        }); return true; }
        catch (RejectedExecutionException ignored) { return false; }
    }
    private boolean submitRemote(Runnable job){
        return remoteIo.offer(job,()->submit(()->{}));
    }
    /** Accepted CPU tasks must be able to settle even when the ordinary I/O queue is full. */
    /**
     * Required completions run per owner turn (farfield.essentialBatch, was 4); the 2 ms bound still applies. Every
     * cache-hit decode returns here; a wakeup turn is only submitted when none is queued. Measured alone this did not
     * shorten a warm reload (28.1 s vs 25.6-27.4 s); it removes no-op turns that repeat writeback/checkpoint steps.
     */
    static final int ESSENTIAL_BATCH=Math.clamp(Integer.getInteger("farfield.essentialBatch",64),1,1024);
    private void submitEssential(Runnable job){
        essentialIo.add(job);
        // A queued turn drains essentials in its finally and resubmits while any remain.
        if(worker.getQueue().isEmpty())submit(()->{});
    }
    /** Covers corruption discovered by metadata checks and failed scans as well as normal load/save paths. */
    private static final long MERGE_QUIET_NANOS=Long.getLong("farfield.mergeQuietMillis",1000L)*1_000_000L;
    private static final long MERGE_BUDGET_NANOS=Long.getLong("farfield.mergeBudgetMicros",2000L)*1_000L;
    private void publishStorageChanges(Session current){
        // Visible reads and incoming coverage get most owner turns during startup; keep one repair turn in eight.
        boolean busy=remoteIo.pending()||!visibleReads.isEmpty()||!readContinuations.isEmpty()||!essentialIo.isEmpty()||!derivedCommits.isEmpty()||!worker.getQueue().isEmpty();
        if(!idCoarseOnDemandActive(current)){
            int repairs=current.derivedEncoding?0:busy?((++current.parentRepairTurns&7)==0?1:0):2;
            try{if(!current.cancelled&&repairs>0)current.storage.repairUpper(repairs);}
            catch(IOException error){FarField.LOGGER.warn("Deferred terrain parent repair failed",error);}
            // farfield.coalescedMerges: rebuild quiet dirty parents within a bounded slice of this owner turn.
            try{if(!current.cancelled)current.storage.mergeDirty(MERGE_QUIET_NANOS,MERGE_BUDGET_NANOS);}
            catch(IOException error){FarField.LOGGER.warn("Coalesced terrain parent merge failed",error);}
        }
        long statsNow=System.nanoTime();
        if(current.storage.dirtyParentCount()>0&&statsNow-current.coalescedLogged>10_000_000_000L){
            current.coalescedLogged=statsNow;FarField.LOGGER.info("FarField coalesced merges: {}",current.storage.coalescedStats());
        }
        var repaired=current.storage.drainRepairedKeys();
        var invalidated=current.storage.drainInvalidations().withRefreshed(repaired);
        if(invalidated.isEmpty()&&repaired.isEmpty())return;
        invalidateVersions(current,invalidated);
        complete(()->{if(session==current){
            invalidateNodes(invalidated);addDiskKeys(repaired);
        }});
    }
    private void closeRetiredSessions(){
        int remaining=retiredSessions.size();Session retired;
        while(remaining-->0&&(retired=retiredSessions.poll())!=null){
            drainCancelledIdInsertQueue(retired);
            // CPU work and queued main-thread completions still own this database generation.
            if(!retired.nativeCheckpointed&&retired.nativeJobs.get()==0&&!retired.nativeRestoring){
                try{
                    if(retired.nativeRestoreReady)retired.nativeJournal.write(retired.nativeCapture.checkpoint(),retired.facts::revisionOf);
                    retired.nativeCapture.checkpointed();retired.nativeCheckpointed=true;
                }catch(IOException error){FarField.LOGGER.warn("Cannot checkpoint accepted native sources",error);}
            }
            if(retired.inFlight.get()!=0||!retired.nativeCheckpointed){retiredSessions.add(retired);continue;}
            try{
                try{if(retired.scan!=null)retired.scan.close();}catch(IOException error){FarField.LOGGER.warn("Cannot close cache index",error);}
                if(retired.factsScan!=null)retired.factsScan.close();
                if(retired.hotData!=null){
                    try {
                        long started=System.nanoTime();Session closing=retired;
                        var checked=HotTerrainSnapshot.verify(retired.hotData,retired.hotData.window(),key->cacheStamp(closing,key),false);
                        if(!checked.data().tiles().isEmpty())HotTerrainSnapshot.write(retired.directory,Long.parseLong(retired.facts.revision()),
                                retired.storage.revision(),checked.data(),TerrainWorkExecutor.memoryBudget());
                        FarField.LOGGER.info("FarField hot terrain save finished: meshes={}, stale={}, elapsedMs={}, reason={}",
                                checked.data().tiles().size(),checked.staleTiles(),(System.nanoTime()-started)/1e6,checked.reason());
                    }
                    catch(IOException|RuntimeException error){FarField.LOGGER.warn("Cannot save FarField hot terrain snapshot",error);}
                    finally{retired.hotData=null;}
                }
                saveIdWorldWarm(retired,true);
                try{retired.storage.close();retired.lease.touch();}catch(IOException error){FarField.LOGGER.warn("Cannot flush retired FarField cache",error);}
                finally{
                    try{retired.facts.close();}catch(IOException error){FarField.LOGGER.warn("Cannot close world database",error);}
                    if(ID_STORE){
                        var closing=retired;drainCancelledIdInsertQueue(closing);
                        java.util.concurrent.CompletableFuture<Void> closeFuture;
                        synchronized(closing.idPrepLock){
                            closeFuture=closing.idStoreTail=closing.idStoreTail.whenCompleteAsync((ignored,err)->{var store=closing.idStore;closing.idStore=null;closing.idStoreFailed=true;if(store!=null)store.close();},ID_STORE_LANE);
                        }
                        try{closeFuture.get(15,TimeUnit.SECONDS);}
                        catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                        catch(java.util.concurrent.ExecutionException|java.util.concurrent.TimeoutException error){FarField.LOGGER.warn("Timed out closing retired ID section store",error);}
                    }
                    try{retired.lease.close();}catch(IOException error){FarField.LOGGER.warn("Cannot release cache writer",error);}
                    try{retired.worldLease.touch();}catch(IOException error){FarField.LOGGER.warn("Cannot touch world facts access marker",error);}
                    try{retired.worldLease.close();}catch(IOException error){FarField.LOGGER.warn("Cannot release world facts writer",error);}
                }
            }finally{retiringSessions.decrementAndGet();}
        }
    }
    /** farfield.checkpointShrinkGuard (default on, read per write): keep a larger restored checkpoint for the same area. */
    private static boolean checkpointShrinkGuard(){return !"false".equals(System.getProperty("farfield.checkpointShrinkGuard"));}
    private static boolean sameCheckpointArea(StreamingWindow now,StreamingWindow restored){
        return restored!=null&&now.distanceChunks()==restored.distanceChunks()&&now.maxLevel()==restored.maxLevel()
                &&Math.abs(now.centerChunkX()-restored.centerChunkX())<=8&&Math.abs(now.centerChunkZ()-restored.centerChunkZ())<=8;
    }
    /** farfield.skipWorkingSet (diagnostic, read per use): join without the saved working set and leave it unchanged. */
    private static boolean skipWorkingSet(){return Boolean.getBoolean("farfield.skipWorkingSet");}
    private boolean shouldSkipPeriodicCheckpoint(Session current){
        if(lastCheckpointIndexRevision<0||current==null)return false;
        if(!Objects.equals(window,lastCheckpointWindow))return false;
        long membershipDelta=Math.abs(checkpointIndex.membershipRevision()-lastCheckpointMembershipRevision);
        long stampDelta=Math.abs(checkpointIndex.revision()-lastCheckpointIndexRevision);
        long idDelta=current.idWorld==null?0L:Math.max(0L,current.idWorld.insertCount()-lastCheckpointIdInserts);
        return (ticks-lastCheckpointTick)<2400L&&membershipDelta<32L&&stampDelta<1024L&&idDelta<2048L;
    }
    private void queueWorkingSetCheckpoint(Session current,boolean retiring){
        if(skipWorkingSet())return;
        if(current==null||window==null||(resident.isEmpty()&&emptyResidents.isEmpty())||diskUsage.overBudget())return;
        var metadata=checkpointIndex.snapshot();var savedWindow=window;var recent=renderer.recentGeometryUse();var admitted=renderer.geometryWorkingSet();
        if(metadata.entries().isEmpty())return;
        final long savedIdxRev=checkpointIndex.revision();
        final long savedMemRev=checkpointIndex.membershipRevision();
        final long savedIdIns=current.idWorld==null?0L:current.idWorld.insertCount();
        final long savedTick=ticks;
        // Checkpoints are written from 10 s after join and at exit. Until this session has reloaded most of the set it
        // restored, writing would replace a good checkpoint with a partial one and the next join would start nearly cold.
        int keepAbove=checkpointShrinkGuard()&&sameCheckpointArea(savedWindow,restoredCheckpointWindow)?restoredCheckpointNodes:0;
        if(metadata.entries().size()*10L<keepAbove*9L){
            if(!retiring)nextCheckpointTick=ticks+200;
            return;
        }
        // Source metadata, persistent trie versions, sorting workspace and bounded encoded output.
        // Neither this publication nor the worker captures the live resident map/meshes.
        var lease=SnapshotLease.tryAcquire(checkpointBytes,metadata.bytes()*2+(recent.size()+admitted.size())*64L+18L*1024*1024+65536);
        if(lease==null){if(!retiring)nextCheckpointTick=ticks+100;return;}
        current.inFlight.incrementAndGet();checkpointQueued=true;
        Runnable release=()->{lease.close();current.inFlight.decrementAndGet();if(current.cancelled)submitEssential(()->{});completeBackground(()->{if(session==current)checkpointQueued=false;});};
        if(!TerrainWorkExecutor.tryExecuteCacheEncoding(()->{
            boolean handedOff=false;
            try{
                if(!retiring&&current.cancelled)return;
                var data=dev.farfield.client.cache.WorkingSetCheckpoint.captureMetadata(savedWindow,metadata.entries(),recent,admitted);
                if(data.entries().isEmpty())return;
                // CPU planning is finished. The serial I/O owner alone validates durable versions.
                lease.resize(data.retainedBytes()*3+65536);
                submitEssential(()->checkpointWrites.enqueue(current.directory,data,
                    entry->entry.stamp().equals(cacheStamp(current,entry.key())),
                    entry->current.geometry.contains(entry.key(),entry.stamp()),
                    ()->retiring||!current.cancelled,release,ready->{
                        try{HotTerrainSnapshot.writeRecent(current.directory,Long.parseLong(current.facts.revision()),current.storage.revision(),ready.window());}
                        catch(IOException error){FarField.LOGGER.warn("Cannot save recent working set pointer",error);}
                        saveIdWorldWarm(current,retiring);
                        completeBackground(()->{
                            if(session==current){
                                lastCheckpointIndexRevision=savedIdxRev;
                                lastCheckpointMembershipRevision=savedMemRev;
                                lastCheckpointIdInserts=savedIdIns;
                                lastCheckpointTick=savedTick;
                                lastCheckpointWindow=savedWindow;
                            }
                        });
                        FarField.LOGGER.info("FarField working set checkpoint saved: {} durable nodes, metadataBytes={}, retiring={}",ready.entries().size(),ready.retainedBytes(),retiring);
                    },ready->ready.entries().size()*10L>=keepAbove*9L,slice->{if(batchedStampChecks())prefetchStamps(current,slice);}));
                handedOff=true;
            }catch(RuntimeException error){FarField.LOGGER.warn("Cannot prepare FarField working set directory",error);}
            finally{if(!handedOff)release.run();}
        })){release.run();if(!retiring)nextCheckpointTick=ticks+100;}
    }
    private void queueMaintenance(){
        var current=session;
        maintenanceQueued=submit(()->{
            try{
                if(current.cancelled)return;
                current.storage.maintenance();current.lease.touch();current.worldLease.touch();
            }catch(IOException error){FarField.LOGGER.warn("FarField cache maintenance deferred",error);}
            finally{
                var repaired=current.storage.drainRepairedKeys();
                var invalidated=current.storage.drainInvalidations().withRefreshed(repaired);
                invalidateVersions(current,invalidated);recordStorageStats(current);
                completeBackground(()->{if(session==current){invalidateNodes(invalidated);addDiskKeys(repaired);}});
                completeBackground(()->maintenanceQueued=false);
            }
        });
    }
    private void shutdown(){
        if(shuttingDown)return;shuttingDown=true;
        try{dev.farfield.diagnostics.TargetTimeline.write(Minecraft.getInstance().gameDirectory.toPath().resolve("farfield-target-timeline.json"));}
        catch(IOException|RuntimeException error){FarField.LOGGER.warn("Cannot write FarField target timeline",error);}
        try{dev.farfield.diagnostics.LiveRebuildProbe.write(Minecraft.getInstance().gameDirectory.toPath().resolve("farfield-live-probe.json"));}
        catch(IOException|RuntimeException error){FarField.LOGGER.warn("Cannot write FarField live rebuild probe",error);}
        reset(null);preloadService.close();
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        try{
            // Drain callbacks while the CPU and I/O owners settle accepted tasks. Neither owner waits on the client.
            while(System.nanoTime()<deadline){
                drainCompletions();
                if(retiringSessions.get()!=0&&worker.getQueue().isEmpty())submit(()->{});
                if(retiringSessions.get()==0&&TerrainWorkExecutor.idle()&&visibleReads.isEmpty()&&essentialIo.isEmpty()&&derivedCommits.isEmpty()&&readContinuations.isEmpty()&&!remoteIo.pending()&&completions.isEmpty()&&backgroundCompletions.isEmpty()&&priorityCompletions.isEmpty())break;
                Thread.sleep(2);
            }
            TerrainWorkExecutor.shutdown();worker.shutdown();ID_WARM_IO.shutdown();
            long remaining=Math.max(0,deadline-System.nanoTime());
            if(!worker.awaitTermination(remaining,TimeUnit.NANOSECONDS)||retiringSessions.get()!=0)
                FarField.LOGGER.warn("FarField shutdown timed out; unsaved accepted snapshots need recapture");
            ID_WARM_IO.awaitTermination(Math.max(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();TerrainWorkExecutor.shutdown();worker.shutdown();ID_WARM_IO.shutdown();}
        try{renderer.close();}
        catch(RuntimeException error){FarField.LOGGER.warn("Cannot close FarField renderer on shutdown",error);}
        MaterialResolver.clear();
        retentionWorker.shutdownNow();
    }

    FarFieldConfig config() {
        return new FarFieldConfig(config.distanceChunks(), config.maxResidentTiles(), config.maxCpuMemoryMiB(),
                config.sectionsPerTick(), config.refreshSeconds(), enabled, config.captureEnabled(),
                config.ssaoEnabled(), config.ssaoStrength(), config.gpuBudgetMiB(), config.lodPixels(),config.preferOit(),config.visibleDistanceChunks(),config.seedPreview());
    }

    void applyConfig(FarFieldConfig next) {
        if(config.seedPreview()!=next.seedPreview()){seedPreviewEpoch.incrementAndGet();if(!next.seedPreview())previewClearRequested=true;}
        var mc = Minecraft.getInstance();
        if(next.withVisibleDistanceChunks(config.visibleDistanceChunks()).equals(config())) {
            // Draw distance alone never invalidates loading selection, CPU residents or GPU geometry.
            config=next;
            renderer.setRenderDistanceBlocks(next.effectiveVisibleDistanceChunks(mc.options.getEffectiveRenderDistance()) * 16);
            return;
        }
        boolean wasCapturing = config.captureEnabled();
        boolean gpuBudgetChanged = config.gpuBudgetMiB() != next.gpuBudgetMiB();
        lastSelectedView = null;
        config = next;budgetDeferred.clear();
        enabled = next.enabled();
        renderer.setRenderDistanceBlocks(next.effectiveVisibleDistanceChunks(mc.options.getEffectiveRenderDistance()) * 16);
        renderer.setSsao(next.ssaoEnabled(), next.ssaoStrength());
        renderer.setGpuBudgetMiB(next.gpuBudgetMiB());
        // Resizing GPU residency can clear the renderer's entire source scene.
        // Republish unchanged CPU tiles too; ordinary dirty deltas cannot restore them.
        if (gpuBudgetChanged) resetRenderPublication();
        renderer.setLodPixels(next.lodPixels());
        if (!enabled) { if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.pause();renderer.clear();resetRenderPublication(); selectedKeys = Set.of(); submittedNodes = 0; }
        if (!next.captureEnabled()) captures.clearPending();
        else if (!wasCapturing && !CACHE_REPLAY) for (long key : loaded) enqueueColumn(key,false);
        if (session != null && !session.diagnosticPaused && mc.level == session.level && mc.player != null) {
            refreshWindow(mc); windowCatchUp(false); evict(mc);
            if (enabled) { preload(mc); select(mc); }
        }
    }

    private LocalWorldImporter.SinkResult importTile(Session current, CapturedTerrain captured, Consumer<Throwable> completion) {
        VoxelTile tile=captured.tile();
        if (session != current) return LocalWorldImporter.SinkResult.SKIPPED;
        long packed = ChunkPos.pack(tile.chunkX(), tile.chunkZ());
        // A live column always wins, even while capture is paused. Partial old caches are only filled, never overwritten.
        if (loaded.contains(packed) || Boolean.TRUE.equals(importColumnKnown.get(packed)) || columnKnown(tile.chunkX(), tile.chunkZ(), current)) return LocalWorldImporter.SinkResult.SKIPPED;
        if(captured.facts().stream().anyMatch(fact->current.nativeCapture.pending(fact.key())))return LocalWorldImporter.SinkResult.RETRY;
        if (!indexReady || pendingColumns.contains(packed) || worker.getQueue().remainingCapacity() < 4) return LocalWorldImporter.SinkResult.RETRY;
        if(!importColumnKnown.containsKey(packed)){
            if(pendingColumnChecks.add(packed)){
                if(!submit(()->{
                    boolean known=true;try{
                        for(var facts:captured.facts())if(!current.facts.contains(facts.key())){known=false;break;}
                    }
                    catch(IOException ignored){/* Actual accepted write reports a corrupt source cache explicitly. */}
                    boolean result=known;completeBackground(()->{if(session==current){pendingColumnChecks.remove(packed);importColumnKnown.put(packed,result);}});
                }))pendingColumnChecks.remove(packed);
            }
            return LocalWorldImporter.SinkResult.RETRY;
        }
        long bytes=snapshotBytes(captured);
        if(bytes>captureBytes.limit())throw new IllegalArgumentException("Imported column facts exceed the snapshot memory budget");
        if(!captureBytes.tryAcquire(bytes))return LocalWorldImporter.SinkResult.RETRY;
        pendingColumns.add(packed);
        current.remoteAuthority.columnChanged(tile.chunkX(),tile.chunkZ());
        if (!submit(() -> {try{importJob(current, packed, captured, completion);}finally{captureBytes.release(bytes);}})) { captureBytes.release(bytes);pendingColumns.remove(packed); return LocalWorldImporter.SinkResult.RETRY; }
        return LocalWorldImporter.SinkResult.ACCEPTED;
    }
    private boolean columnKnown(int x, int z, Session current) {
        int first = current.minY >> 4, last = (current.minY + current.height) >> 4;
        for (int y = first; y < last; y++) {
            var key = new LodNodeKey(0, x, y, z);
            if (!diskKeys.contains(key) && !emptyResidentContains(key)) return false;
        }
        return true;
    }
    private void importJob(Session current, long packed, CapturedTerrain captured, Consumer<Throwable> completion) {
        var tile=captured.tile();var accepted=new ArrayList<WorldSectionFacts>();
        try {
            if(diskUsage.overBudget())throw new IOException("FarField disk quota reached; increase farfield.diskBudgetMiB or reset an unused cache");
            validateColumnDimension(tile, current);
            for(var facts:captured.facts())if(!current.nativeCapture.pending(facts.key())&&!current.facts.contains(facts.key()))accepted.add(facts);
            Map<LodNodeKey,VoxelTile> changed=Map.of();
            if(!accepted.isEmpty()){
                var sourceChanges=current.facts.saveBatch(accepted);current.sourceWrites+=sourceChanges.size();
                current.nativeCapture.invalidate(sourceChanges);
                var affected=current.facts.affectedSourceKeys(sourceChanges);current.activeRebuilds.invalidate(affected);
                current.storage.invalidateSourceChanges(affected);
                completeBackground(()->{if(session==current)for(var key:affected)if(knownFactKeys.contains(key)&&!offerReadyRepair(key,16384))factsRecheckNeeded=true;});
                var leaves=accepted.stream().map(facts->tile.sliceY(facts.key().y()*16-tile.minY(),16)).toList();
                changed=current.storage.updateBricks(leaves);
            }
            var invalidated = current.storage.drainInvalidations();
            complete(() -> { if (session == current) invalidateNodes(invalidated); });
            invalidateVersions(current,invalidated); recordStorageStats(current);
            var changedKeys=Set.copyOf(changed.keySet());
            var acceptedKeys=accepted.stream().map(WorldSectionFacts::key).toList();
            complete(() -> { if(session==current) { addDiskKeys(changedKeys);rebakeKeys.removeAll(changedKeys);addSourceKeys(acceptedKeys); } });
            mesh(current,changed,(built,error) -> {
                if (session == current) {
                    pendingColumns.remove(packed); importColumnKnown.put(packed,true); failedLoads.removeAll(built.keySet());
                }
                completion.accept(error);
            });
        } catch (Exception error) {
            FarField.LOGGER.warn("Cannot import FarField column {}", packed, error);
            if(!accepted.isEmpty()){
                try{current.storage.discardSourceLeaves(accepted.stream().map(WorldSectionFacts::key).toList());}catch(IOException cleanup){error.addSuppressed(cleanup);}
                completeBackground(()->accepted.forEach(facts->retryRebake(current,facts.key())));
            }
            var invalidated = current.storage.drainInvalidations();
            invalidateVersions(current,invalidated);
            Set<LodNodeKey> recovered = Set.of();
            try { recovered = recoveryKeys(current); }
            catch (IOException indexFailure) { error.addSuppressed(indexFailure); }
            Set<LodNodeKey> committed = recovered;
            recordStorageStats(current);
            complete(() -> {
                if (session == current) {
                    pendingColumns.remove(packed); importColumnKnown.remove(packed); invalidateNodes(invalidated); addDiskKeys(committed);
                }
                completion.accept(error);
            });
        }
    }

    private int startImport(CommandContext<CommandSourceStack> context, String kind) {
        if (CACHE_REPLAY || !currentSession(Minecraft.getInstance()) || !indexReady) {
            context.getSource().sendFailure(Component.literal(CACHE_REPLAY ? "Cache replay is read-only" : "Terrain cache is still opening; try again shortly"));
            return 0;
        }
        if (importer != null && importer.progress().state() == LocalWorldImporter.State.RUNNING) {
            context.getSource().sendFailure(Component.literal("An import is running; use /farfield import status or cancel"));
            return 0;
        }
        var mc = Minecraft.getInstance();
        try {
            Path root;
            if (kind.equals("current")) {
                if (mc.getSingleplayerServer() == null) throw new IOException("Current-world import requires a local singleplayer world");
                root = mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT);
            } else {
                String text = StringArgumentType.getString(context, "path").trim();
                if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) text = text.substring(1, text.length() - 1);
                root = Path.of(text);
                if (!root.isAbsolute()) root = mc.gameDirectory.toPath().resolve(root);
            }
            Path destination = session.directory;
            ImportSource source = kind.equals("region") ? ImportSource.directory(ImportPaths.resolveRawRegion(root, destination))
                    : ImportPaths.resolveWorldSource(root, mc.level.dimension().identifier().toString(), destination);
            var current = session;
            if (importer != null) importer.close();
            importer = LocalWorldImporter.start(source, current.level, (tile, completion) -> importTile(current, tile, completion));
            reportedImportState = LocalWorldImporter.State.RUNNING;
            context.getSource().sendSuccess(() -> Component.literal("Importing missing chunks from " + source + "; /farfield import status shows progress"), false);
            return 1;
        } catch (IOException | IllegalArgumentException error) {
            context.getSource().sendFailure(Component.literal("Cannot start import: " + error.getMessage()));
            return 0;
        }
    }

    private static String importStatus(LocalWorldImporter.Progress progress) {
        String state = progress.state() == LocalWorldImporter.State.COMPLETED && progress.failedChunks() > 0
                ? "COMPLETED WITH FAILURES" : progress.state().toString();
        return "FarField import " + state + " | regions=" + progress.scannedRegions() + "/" + progress.totalRegions()
                + " imported=" + progress.importedChunks() + " skipped=" + progress.skippedChunks()
                + " failed=" + progress.failedChunks() + " inFlight=" + progress.inFlightChunks()
                + (progress.lastError().isEmpty() ? "" : " | " + progress.lastError());
    }

    private void commands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("farfield")
                .then(Commands.literal("import")
                        .then(Commands.literal("current").executes(context -> startImport(context, "current")))
                        .then(Commands.literal("world").then(Commands.argument("path", StringArgumentType.greedyString())
                                .executes(context -> startImport(context, "world"))))
                        .then(Commands.literal("region").then(Commands.argument("path", StringArgumentType.greedyString())
                                .executes(context -> startImport(context, "region"))))
                        .then(Commands.literal("status").executes(context -> {
                            context.getSource().sendSuccess(() -> Component.literal(importer == null ? "No import in this world" : importStatus(importer.progress())), false);
                            return 1;
                        }))
                        .then(Commands.literal("cancel").executes(context -> {
                            if (importer != null) importer.cancel();
                            context.getSource().sendSuccess(() -> Component.literal("Import cancelled; already accepted writes may finish"), false);
                            return 1;
                        })))
                .then(Commands.literal("status").executes(context -> {
                    int nativeDistance=Minecraft.getInstance().options.getEffectiveRenderDistance();
                    context.getSource().sendSuccess(() -> Component.literal("FarField " + (enabled ? "on" : "off")
                            + " capture=" + config.captureEnabled()
                            + " | loaded=" + loaded.size() + " cachedNodes=" + (resident.size() + emptyResidents.size()) + " diskNodes=" + diskKeys.size()
                            + " selectedNodes=" + submittedNodes + " coveredBricks=" + coveredBricks()
                            + " queued=" + (pendingJobs.size() + pendingColumns.size()) + " capturePending=" + captures.size()
                            + " dirty=" + captures.dirtyCount()
                            + " CPU=" + (residentBytes / 1048576) + "MiB GPU=" + (renderer.residentBytes() / 1048576) + "MiB"
                            + " rendered=" + renderer.renderedTileCount() + " coarse=" + renderer.renderedCoarseTileCount()
                            + " draws=" + renderer.drawCalls() + " indirect=" + renderer.indirectActive()
                            + " | native=" + nativeDistance + " configuredFar=" + config.distanceChunks()
                            + " effectiveFar=" + config.effectiveDistanceChunks(nativeDistance) + " chunks"), false);
                    context.getSource().sendSuccess(() -> Component.literal("FarField cache=" + cacheTier()
                            + " hot=" + hotSnapshotRoute + " hotMissing=" + hotSnapshotMissing
                            + " requiredMissing=" + requiredNodesMissing()
                            + " savedDerived=" + diskKeys.size() + " savedFacts=" + knownFactKeys.size()
                            + " factsIndexed=" + factsIndexReady), false);
                    return 1;
                }))
                .then(Commands.literal("diagnostics").executes(context -> {
                    var detail = NativeDetailCapture.statistics();
                    var models = MaterialResolver.debugModelBake();
                    context.getSource().sendSuccess(() -> Component.literal("FarField detail since launch: cells="
                            + detail.capturedCells() + " quads=" + detail.capturedQuads()
                            + " | proxy=" + detail.entityProxyFallbacks()
                            + " missingHalo=" + detail.missingHaloFallbacks()
                            + " unsupported=" + detail.unsupportedFallbacks()
                            + " capacity=" + detail.capacityFallbacks()), false);
                    context.getSource().sendSuccess(() -> Component.literal("Models this resource generation: baked="
                            + models.get("bakedModels") + " fallback=" + models.get("bakeFallbacks")
                            + " animated=" + models.get("animatedFaces")
                            + " animatedFallback=" + models.get("animatedFallbacks")), false);
                    context.getSource().sendSuccess(() -> Component.literal("Render last frame: mode=" + renderer.geometryMode()
                            + " prepare=" + (renderer.prepareNanosLastFrame() / 1_000_000.0) + "ms"
                            + " draw=" + (renderer.drawNanosLastFrame() / 1_000_000.0) + "ms"
                            + " alphaDraws=" + renderer.classicTranslucentDrawCalls()
                            + " OIT=" + renderer.oitStageMask()), false);
                    return 1;
                }))
                .then(Commands.literal("settings").executes(context -> { settingsRequested = true; return 1; }))
                .then(Commands.literal("cache")
                        .then(Commands.literal("reset").executes(context -> {
                            context.getSource().sendSuccess(() -> Component.translatable("farfield.cache.reset_hint"), false);
                            return 1;
                        }).then(Commands.literal("confirm").executes(context -> {
                            try {
                                resetCache();
                                context.getSource().sendSuccess(() -> Component.translatable("farfield.cache.reset_done"), false);
                                return 1;
                            } catch (IOException error) {
                                FarField.LOGGER.warn("Cannot reset FarField cache", error);
                                context.getSource().sendFailure(Component.translatable("farfield.cache.reset_failed"));
                                return 0;
                            }
                        }))))
                .then(Commands.literal("toggle").executes(context -> {
                    enabled = !enabled;
                    lastSelectedView = null;
                    if (!enabled) { if(!dev.farfield.client.ExecutionDefaults.GPU_DRIVEN)preloadService.pause();renderer.clear();resetRenderPublication(); selectedKeys = Set.of(); submittedNodes = 0; }
                    context.getSource().sendSuccess(() -> Component.literal("FarField " + (enabled ? "enabled" : "disabled")), false);
                    return 1;
                }))
                .then(Commands.literal("rescan").executes(context -> {
                    if (CACHE_REPLAY) {
                        context.getSource().sendFailure(Component.literal("Cache replay is read-only; capture is disabled"));
                        return 0;
                    }
                    if (!config.captureEnabled()) {
                        context.getSource().sendFailure(Component.literal("Terrain capture is paused; enable it in /farfield settings"));
                        return 0;
                    }
                    if (!currentSession(Minecraft.getInstance())) {
                        context.getSource().sendFailure(Component.literal("Terrain cache is still opening; try again shortly"));
                        return 0;
                    }
                    for (long key : loaded) enqueueColumn(key,true);
                    context.getSource().sendSuccess(() -> Component.literal("Queued " + loaded.size() + " loaded chunks for capture"), false);
                    return 1;
                }))
                .then(Commands.literal("preview")
                        .executes(context -> setSeedPreviewCommand(context, !config.seedPreview()))
                        .then(Commands.literal("on").executes(context -> setSeedPreviewCommand(context, true)))
                        .then(Commands.literal("off").executes(context -> setSeedPreviewCommand(context, false)))
                        .then(Commands.literal("clear").executes(context -> setSeedPreviewCommand(context, false))))
                .then(Commands.literal("metrics").executes(context -> {
                    context.getSource().sendSuccess(() -> Component.literal(PerformanceMetrics.enabled()
                            ? PerformanceMetrics.snapshot().toString() : "Start with -Dfarfield.metrics=true to enable timings"), false);
                    return 1;
                })));
    }
    private int setSeedPreviewCommand(CommandContext<CommandSourceStack> context, boolean enable) {
        applyConfig(config().withSeedPreview(enable));
        if (!enable) {
            seedPreviewEpoch.incrementAndGet();
            previewClearRequested = true;
            clearPreviewIfRequested();
        }
        context.getSource().sendSuccess(() -> Component.literal("FarField seed preview " + (enable ? "enabled (manual trigger)" : "disabled and cleared")), false);
        return 1;
    }
    private static final class Session {
        final dev.farfield.lod.facts.SourcePageCache sourcePages=new dev.farfield.lod.facts.SourcePageCache(2048);
        final dev.farfield.lod.selection.SourceSurfaceHints surfaceIndex=new dev.farfield.lod.selection.SourceSurfaceHints(8192);
        final dev.farfield.client.facts.NativeCaptureBuffer nativeCapture=dev.farfield.client.facts.NativeCaptureBuffer.direct(
                new SnapshotBudget(64L*1024*1024,TerrainWorkExecutor.memoryBudget()));
        final TerrainFactsCapture.Names nativeNames=new TerrainFactsCapture.Names();
        final AtomicInteger nativeJobs=new AtomicInteger();
        final dev.farfield.client.facts.NativeCaptureJournal nativeJournal;
        boolean nativeJournalClearing;volatile long nativeJournalDrains;long parentRepairTurns;
        final boolean nativeSky;
        volatile boolean nativeRestoreReady,nativeRestoring;boolean nativeCheckpointed;long nativeRestoreAfter;
        final Set<TerrainTask> terrainTasks=ConcurrentHashMap.newKeySet();
        final ClientLevel level; final Path directory; final HierarchyStorage storage; final int minY,height; final String resourceSignature;
        final CacheWriterLease lease,worldLease;
        final WorldFactsStorage facts;final GeometryPageStore geometry;final DerivedCacheState derived;final TerrainRebaker rebaker;
        volatile int seedPreviewNodes;
        WorldFactsStorage.WindowScan factsScan;long factsScanEpoch=-1;
        volatile long sourceWrites;
        boolean surfaceHintsDirty;long surfaceHintsAfter;
        final dev.farfield.diagnostics.SourceTimeline sourceTimeline=new dev.farfield.diagnostics.SourceTimeline(8192);
        long captureBatches,remoteGroups,remoteMerged;
        final AtomicInteger inFlight=new AtomicInteger();
        // I/O-owner state for live rebuilding (farfield.liveRebuild).
        final dev.farfield.client.facts.LiveCoreWindow liveWindow=new dev.farfield.client.facts.LiveCoreWindow(LIVE_WINDOW_BYTES);
        dev.farfield.client.facts.LiveRebuildScheduler liveScheduler;
        final dev.farfield.lod.selection.LatestRebuildQueue<dev.farfield.lod.facts.SourceNeighborhood> liveReady=new dev.farfield.lod.selection.LatestRebuildQueue<>(8192);
        long liveReprioritizedAt;int liveDispatchTurns;
        // I/O owner state for fast previews (farfield.fastPreview).
        final PriorityQueue<PreviewRequest> previewReady=new PriorityQueue<>(Comparator.comparingLong(PreviewRequest::priority));
        final HashSet<LodNodeKey> previewRequested=new HashSet<>(),detailed=new HashSet<>();
        final java.util.concurrent.ConcurrentLinkedQueue<WorldSectionFacts> previewWarmup=new java.util.concurrent.ConcurrentLinkedQueue<>();
        final AtomicInteger previewWarmupSize=new AtomicInteger();
        // I/O owner adds, client thread resolves (farfield.resourceWarmup).
        final java.util.Set<String> warmStates=ConcurrentHashMap.newKeySet(),warmBiomes=ConcurrentHashMap.newKeySet();
        final java.util.concurrent.ConcurrentLinkedDeque<String> urgentWarmStates=new java.util.concurrent.ConcurrentLinkedDeque<>();
        final java.util.LinkedHashSet<String> warmRetryStates=new java.util.LinkedHashSet<>();
        long warmRetryTick;
        int seededPaletteStates,seededPaletteBiomes;
        final dev.farfield.client.cache.RemoteAuthority remoteAuthority=new dev.farfield.client.cache.RemoteAuthority();
        final dev.farfield.client.cache.RecoveryProgress recovery=new dev.farfield.client.cache.RecoveryProgress();
        final AtomicInteger activeBakes=new AtomicInteger();
        /** farfield.idPath: the direct path's ID pyramid, filled alongside the current pipeline (I/O owner only). */
        final dev.farfield.lod.ids.IdWorld idWorld=ID_PATH?new dev.farfield.lod.ids.IdWorld(new dev.farfield.lod.ids.IdPalette(TerrainRebaker::idClass),ID_PATH_LEVEL_ZERO_BYTES,ID_HOT_NODES):null;
        /**
         * farfield.idSource, owner thread during a core save: the cells of {@code next} that differ from the store's
         * version of the section (the previous one, or an older one while a write is pending, so never fewer than the
         * real change). Null when the store does not hold it yet or the noise biomes differ.
         */
        int[] changedCells(dev.farfield.lod.facts.CoreSectionSource next){
            var store=idStore;if(store==null||idWorld==null)return null;
            try{
                var stored=store.get(next.key());if(stored==null)return null;
                var palette=idWorld.palette();int[] noise=next.noiseBiomeIds(palette),old=stored.noise();
                for(int i=0;i<64;i++)if(noise[i]!=(old.length==1?old[0]:old[i]))return null;
                int[] after=next.idCells(palette,changedAfter),before=stored.node().cellsInto(changedBefore);
                int count=0;for(int i=0;i<4096;i++)if(after[i]!=before[i])changedOut[count++]=i;
                return java.util.Arrays.copyOf(changedOut,count);
            }catch(IOException|RuntimeException failure){return null;}
        }
        private final int[] changedAfter=new int[4096],changedBefore=new int[4096],changedOut=new int[4096];
        /** farfield.idStore: the ID section store, opened on first use and closed on the ID lane after its writes. */
        volatile dev.farfield.lod.ids.IdSectionStore idStore;volatile boolean idStoreFailed;volatile long idStoreGeneration=1L,idStoreBatches,idStoreNanos,idStoreBackfilled;
        final java.util.concurrent.atomic.AtomicBoolean idIdleMaintenanceQueued=new java.util.concurrent.atomic.AtomicBoolean();
        /** Sections committed to facts whose newer cells the ID store does not hold yet (added by the owner, removed by the lane). */
        final ConcurrentHashMap<LodNodeKey,Integer> idStorePending=new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long,Integer> idStorePendingAncestors=new ConcurrentHashMap<>();
        final java.util.concurrent.atomic.AtomicInteger idStorePendingUnpacked=new java.util.concurrent.atomic.AtomicInteger();
        final ConcurrentHashMap<LodNodeKey,Integer> coarseWarmupDefers=new ConcurrentHashMap<>();
        /** Owner timing of native core commits (commitNativeCores). */
        volatile long commitNanos,commitCores,saveCoresNanos;
        final AtomicLong idConvertNanos=new AtomicLong();final java.util.concurrent.atomic.AtomicInteger idLanePending=new java.util.concurrent.atomic.AtomicInteger();
        final Object idPrepLock=new Object();
        java.util.concurrent.CompletableFuture<Void> idStoreTail=java.util.concurrent.CompletableFuture.completedFuture(null);
        final java.util.concurrent.ConcurrentLinkedDeque<IdInsertBatch> idInsertQueue=new java.util.concurrent.ConcurrentLinkedDeque<>();
        final java.util.concurrent.atomic.AtomicBoolean idInsertActive=new java.util.concurrent.atomic.AtomicBoolean();
        volatile long idSeed;volatile boolean idSeedKnown;
        /** Owner, farfield.idCoarseDirect: changed ancestors by the time they last changed, oldest first; one build batch at a time. */
        final LinkedHashMap<LodNodeKey,long[]> idDirty=new LinkedHashMap<>();
        final PackedNodeKeySet idAdvertised=new PackedNodeKeySet();
        static final class PackedNodeKeySet {
            private final java.util.concurrent.locks.ReentrantReadWriteLock lock=new java.util.concurrent.locks.ReentrantReadWriteLock();
            private final it.unimi.dsi.fastutil.longs.LongOpenHashSet packed=new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
            private HashSet<LodNodeKey> overflow;
            int tryContains(LodNodeKey key){
                if(key==null)return 0;
                long pk=key.packed();
                var r=lock.readLock();
                if(!r.tryLock())return -1;
                try{return (pk!=LodNodeKey.UNPACKED?packed.contains(pk):(overflow!=null&&overflow.contains(key)))?1:0;}
                finally{r.unlock();}
            }
            boolean contains(LodNodeKey key){
                if(key==null)return false;
                long pk=key.packed();
                var r=lock.readLock();r.lock();
                try{return pk!=LodNodeKey.UNPACKED?packed.contains(pk):(overflow!=null&&overflow.contains(key));}
                finally{r.unlock();}
            }
            boolean add(LodNodeKey key){
                if(key==null)return false;
                long pk=key.packed();
                var w=lock.writeLock();w.lock();
                try{
                    if(pk!=LodNodeKey.UNPACKED)return packed.add(pk);
                    if(overflow==null)overflow=new HashSet<>(4);
                    return overflow.add(key);
                }finally{w.unlock();}
            }
            void addAll(Collection<LodNodeKey> keys){
                if(keys==null||keys.isEmpty())return;
                var w=lock.writeLock();w.lock();
                try{
                    for(var key:keys){
                        if(key==null)continue;
                        long pk=key.packed();
                        if(pk!=LodNodeKey.UNPACKED)packed.add(pk);
                        else{if(overflow==null)overflow=new HashSet<>(4);overflow.add(key);}
                    }
                }finally{w.unlock();}
            }
            void removeIfPacked(java.util.function.LongPredicate packedRemove,java.util.function.Predicate<LodNodeKey> overflowRemove){
                var w=lock.writeLock();w.lock();
                try{
                    var it=packed.iterator();
                    while(it.hasNext())if(packedRemove.test(it.nextLong()))it.remove();
                    if(overflow!=null){overflow.removeIf(overflowRemove);if(overflow.isEmpty())overflow=null;}
                }finally{w.unlock();}
            }
            void removeIf(java.util.function.Predicate<LodNodeKey> filter){
                var w=lock.writeLock();w.lock();
                try{
                    var it=packed.iterator();
                    while(it.hasNext())if(filter.test(LodNodeKey.unpack(it.nextLong())))it.remove();
                    if(overflow!=null){overflow.removeIf(filter);if(overflow.isEmpty())overflow=null;}
                }finally{w.unlock();}
            }
            void clear(){
                var w=lock.writeLock();w.lock();
                try{packed.clear();packed.trim();overflow=null;}
                finally{w.unlock();}
            }
        }
        final HashSet<LodNodeKey> idFillAdvertised=new HashSet<>();
        /** Client thread, OWNER_ONLY_L0: 8-bit known-empty octant mask per 32³ group owner packed key. */
        final it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap directGroupEmptyBits=new it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap();
        Map<LodNodeKey,Byte> directGroupEmptyOverflow;
        int idCoarseBuilding;long idCoarseBatches,idCoarseStored,idCoarseIncomplete,idCoarseLogged,coalescedLogged,idFilled,idFillFailures,idEvicted,idCoarseOnDemandAds,idCoarseOnDemandSkipped,idCoarseStamps;
        /** Owner, farfield.idCoarseDirect: stored sections waiting to enter the ID world; the window last retained against. */
        final java.util.ArrayDeque<LodNodeKey> idFill=new java.util.ArrayDeque<>();StreamingWindow idRetainedWindow,idPrunedWindow;
        final java.util.concurrent.atomic.AtomicInteger idFillInFlight=new java.util.concurrent.atomic.AtomicInteger();
        final Set<LodNodeKey> idFillChecked=new HashSet<>(),idFillMissing=new LinkedHashSet<>();long idFillRepaired,idOnDemand;
        final long[] idStoredByLevel=new long[16],idIncompleteByLevel=new long[16];
        final Object idWarmLock=new Object();
        boolean idWarmAttempted,idDeltaScanned,initialWarmPaletteWarmed;
        volatile boolean idWarmFactsRestored,idWarmRestored;
        volatile boolean idWarmWorldFailed;
        final java.util.concurrent.atomic.AtomicBoolean idWarmSaveQueued=new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.CompletableFuture<Void> idWarmLoadFuture=java.util.concurrent.CompletableFuture.completedFuture(null);
        java.util.concurrent.CompletableFuture<Void> idWarmSaveTail=java.util.concurrent.CompletableFuture.completedFuture(null);
        volatile long idWarmSavedInserts,idWarmIndexedEpoch=-1L,lastWarmIdleCheckInserts=-1L;
        volatile StreamingWindow idWarmCoarseWindow,idWarmL0Window;
        final List<LodNodeKey> idWarmDelta=new ArrayList<>();
        List<LodNodeKey> drainWarmDelta(StreamingWindow w){
            synchronized(idWarmDelta){
                if(idWarmDelta.isEmpty())return List.of();
                var out=new ArrayList<LodNodeKey>();
                for(var it=idWarmDelta.iterator();it.hasNext();){var k=it.next();if(w.includes(k)){out.add(k);it.remove();}}
                return out;
            }
        }
        /** farfield.idCoarse: this session's coarse source for RegionPyramid, or null. */
        java.util.function.Function<LodNodeKey,VoxelTile> idCoarse;
        java.util.function.BiFunction<LodNodeKey,java.util.function.BooleanSupplier,dev.farfield.client.facts.TerrainRebaker.CoarseMeshResult> idCoarseMesh;
        private static dev.farfield.client.facts.TerrainRebaker.IdNeighbours coarseNeighbours(LodNodeKey key,dev.farfield.lod.ids.IdNode[] snap,byte[] drops){
            return new dev.farfield.client.facts.TerrainRebaker.IdNeighbours(){
                @Override public dev.farfield.lod.ids.IdNode node(dev.farfield.lod.hierarchy.LodNodeKey at,int ch){
                    int base=ch==dev.farfield.lod.ids.IdWorld.SOLID?1:8;
                    int dx=at.x()-key.x(),dy=at.y()-key.y(),dz=at.z()-key.z();
                    return snap[base+(dx<0?0:dx>0?1:dy<0?2:dy>0?3:dz<0?4:5)];
                }
                @Override public byte[] fluidDrops(dev.farfield.lod.hierarchy.LodNodeKey at){return drops!=null&&at.equals(key)?drops:null;}
            };
        }
        /** Per-worker 2048-slot direct-mapped noise biome cache persisted across builds while {@code IdWorld.noiseVersion()} stays unchanged. */
        private static final class QuartBiomeCache {
            private static final int SIZE=2048,MASK=SIZE-1;
            private java.lang.ref.WeakReference<dev.farfield.lod.ids.IdWorld> cachedWorldRef;
            private dev.farfield.lod.ids.IdWorld activeWorld;
            private long cachedNoiseVersion=Long.MIN_VALUE;
            private long stamp;
            private boolean anyVaried;
            private final long[] stamps=new long[SIZE];
            private final int[] sxs=new int[SIZE],sys=new int[SIZE],szs=new int[SIZE],uniforms=new int[SIZE];
            private final int[][] arrays=new int[SIZE][];
            private final int[][] variedScratch=new int[1][];
            Session boundSession;
            final TerrainRebaker.IdBiomes asBiomes=new TerrainRebaker.IdBiomes(){
                @Override public String biomeAt(int x,int y,int z){return boundSession.idBiomeAt(x,y,z);}
                @Override public String biomeName(int id){return id<0?null:boundSession.idWorld.palette().biomeName(id);}
                @Override public int quartBiomeId(int x,int y,int z){
                    int qy=Math.clamp(y>>2,boundSession.minY>>2,(int)(((long)boundSession.minY+boundSession.height-1)>>2)),qx=x>>2,qz=z>>2;
                    return noiseBiome(boundSession.idWorld,qx,qy,qz);
                }
                @Override public boolean biomeIdsAround(int x0,int x1,int y,int z0,int z1,int[] out){
                    return boundSession.idSeedKnown&&zoomedBiomeIds(boundSession.idWorld,boundSession.idSeed,boundSession.minY,boundSession.height,x0,x1,y,z0,z1,out);
                }
                @Override public String uniformAround(int x0,int x1,int y,int z0,int z1){
                    if(!boundSession.idSeedKnown)return null;
                    int qy0=Math.clamp((y-2)>>2,boundSession.minY>>2,(int)(((long)boundSession.minY+boundSession.height-1)>>2)),
                        qy1=Math.clamp(((y-2)>>2)+1,boundSession.minY>>2,(int)(((long)boundSession.minY+boundSession.height-1)>>2));
                    int first=-2;
                    for(int qy=qy0;qy<=qy1;qy++)for(int qz=(z0-2)>>2;qz<=((z1-2)>>2)+1;qz++)for(int qx=(x0-2)>>2;qx<=((x1-2)>>2)+1;qx++){
                        int id=noiseBiome(boundSession.idWorld,qx,qy,qz);
                        if(id<0||first!=-2&&id!=first)return null;
                        first=id;
                    }
                    return boundSession.idWorld.palette().biomeName(first);
                }
            };
            void begin(dev.farfield.lod.ids.IdWorld w){
                long nv=w.noiseVersion();
                if(cachedWorldRef==null||cachedWorldRef.get()!=w||cachedNoiseVersion!=nv){
                    cachedWorldRef=new java.lang.ref.WeakReference<>(w);
                    cachedNoiseVersion=nv;
                    if(anyVaried){Arrays.fill(arrays,null);anyVaried=false;}
                    if(++stamp<=0){stamp=1;Arrays.fill(stamps,0L);}
                }
                activeWorld=w;
            }
            int uniformSectionBiome(dev.farfield.lod.ids.IdWorld w,int sx,int sy,int sz){
                int uniform;
                if(stamp>0&&w==activeWorld){
                    int slot=((sx*73856093)^(sy*19349663)^(sz*83492791))&MASK;
                    if(stamps[slot]==stamp&&sxs[slot]==sx&&sys[slot]==sy&&szs[slot]==sz){
                        uniform=uniforms[slot];
                    }else{
                        uniform=w.lookupNoiseSection(sx,sy,sz,variedScratch);
                        int[] noise=variedScratch[0];variedScratch[0]=null;
                        if(noise!=null)anyVaried=true;
                        stamps[slot]=stamp;sxs[slot]=sx;sys[slot]=sy;szs[slot]=sz;uniforms[slot]=uniform;arrays[slot]=noise;
                    }
                }else{
                    uniform=w.lookupNoiseSection(sx,sy,sz,variedScratch);
                    variedScratch[0]=null;
                }
                return uniform>=0?uniform:-1;
            }
            int noiseBiome(dev.farfield.lod.ids.IdWorld w,int qx,int qy,int qz){
                int sx=qx>>2,sy=qy>>2,sz=qz>>2;
                int uniform;
                int[] noise;
                if(stamp>0&&w==activeWorld){
                    int slot=((sx*73856093)^(sy*19349663)^(sz*83492791))&MASK;
                    if(stamps[slot]==stamp&&sxs[slot]==sx&&sys[slot]==sy&&szs[slot]==sz){
                        uniform=uniforms[slot];
                        noise=arrays[slot];
                    }else{
                        uniform=w.lookupNoiseSection(sx,sy,sz,variedScratch);
                        noise=variedScratch[0];variedScratch[0]=null;
                        if(noise!=null)anyVaried=true;
                        stamps[slot]=stamp;sxs[slot]=sx;sys[slot]=sy;szs[slot]=sz;uniforms[slot]=uniform;arrays[slot]=noise;
                    }
                }else{
                    uniform=w.lookupNoiseSection(sx,sy,sz,variedScratch);
                    noise=variedScratch[0];variedScratch[0]=null;
                }
                if(uniform>=0)return uniform;
                if(noise==null)return -1;
                return noise.length==1?noise[0]:noise[(qx&3)+(qz&3)*4+(qy&3)*16];
            }
            void end(){
                boundSession=null;activeWorld=null;variedScratch[0]=null;
            }
        }
        private static final ThreadLocal<QuartBiomeCache> ID_QUART_CACHE=ThreadLocal.withInitial(QuartBiomeCache::new);
        /** Zoomed biomes of the ID world, with the uniform-quart shortcut. */
        final TerrainRebaker.IdBiomes idBiomes=new TerrainRebaker.IdBiomes(){
            @Override public TerrainRebaker.IdBiomes bindThread(){
                var cache=ID_QUART_CACHE.get();cache.boundSession=Session.this;return cache.asBiomes;
            }
            @Override public String biomeAt(int x,int y,int z){return idBiomeAt(x,y,z);}
            @Override public String biomeName(int id){return id<0?null:idWorld.palette().biomeName(id);}
            @Override public int quartBiomeId(int x,int y,int z){
                int qy=Math.clamp(y>>2,minY>>2,(int)(((long)minY+height-1)>>2)),qx=x>>2,qz=z>>2;
                return ID_QUART_CACHE.get().noiseBiome(idWorld,qx,qy,qz);
            }
            @Override public boolean biomeIdsAround(int x0,int x1,int y,int z0,int z1,int[] out){
                return idSeedKnown&&zoomedBiomeIds(idWorld,idSeed,minY,height,x0,x1,y,z0,z1,out);
            }
            @Override public String uniformAround(int x0,int x1,int y,int z0,int z1){
                if(!idSeedKnown)return null;
                // The zoom picks among the quarts at (p, p+1) per axis, p = (coordinate - 2) >> 2.
                int qy0=Math.clamp((y-2)>>2,minY>>2,(int)(((long)minY+height-1)>>2)),qy1=Math.clamp(((y-2)>>2)+1,minY>>2,(int)(((long)minY+height-1)>>2));
                var cache=ID_QUART_CACHE.get();
                int first=-2;
                for(int qy=qy0;qy<=qy1;qy++)for(int qz=(z0-2)>>2;qz<=((z1-2)>>2)+1;qz++)for(int qx=(x0-2)>>2;qx<=((x1-2)>>2)+1;qx++){
                    int id=cache.noiseBiome(idWorld,qx,qy,qz);
                    if(id<0||first!=-2&&id!=first)return null;
                    first=id;
                }
                return idWorld.palette().biomeName(first);
            }
        };
        /** The zoomed biome key of a block in the ID world: vanilla's quart choice over stored noise biomes. */
        String idBiomeAt(int x,int y,int z){
            if(!idSeedKnown)return null;
            int id=zoomedBiomeId(idWorld,idSeed,minY,height,x,y,z);
            return id<0?null:idWorld.palette().biomeName(id);
        }
        final AtomicLong sequence=new AtomicLong(), meshJobs=new AtomicLong(), staleJobs=new AtomicLong(),meshDeferred=new AtomicLong();
        volatile long materialGeneration=MaterialResolver.generation();
        volatile Set<LodNodeKey> buildDesired=Set.of();
        volatile StreamingWindow window; volatile long epoch; volatile boolean cancelled,diagnosticPaused;
        HotTerrainSnapshot.Data hotData;
        volatile HotReadStatus hotRead;
        HierarchyStorage.WindowScan scan;long scanEpoch=-1;
        volatile long predictionEpoch;
        final ConcurrentHashMap<LodNodeKey,Long> speculative=new ConcurrentHashMap<>();
        final ConcurrentHashMap<LodNodeKey,Long> versions=new ConcurrentHashMap<>();
        final ConcurrentHashMap<LodNodeKey,EarlyMesh> earlyMeshes=new ConcurrentHashMap<>();
        /** Owner: views whose queued decision is an eager preview, by neighbourhood stamp. */
        final HashMap<LodNodeKey,Long> previewOnly=new HashMap<>();
        /** Owner, every 250 ms: on-screen L0 views not finished on the live side (see remoteViewWork). */
        volatile int viewWorkOwner;long viewWorkCounted;volatile String viewWorkParts="";
        final dev.farfield.lod.selection.ActiveRebuilds<LodNodeKey> activeRebuilds=new dev.farfield.lod.selection.ActiveRebuilds<>();
        final java.util.concurrent.atomic.AtomicLong supersededRebuilds=new java.util.concurrent.atomic.AtomicLong();
        volatile long rebuildCommitBatches;
        // Only one prepared tree generation encodes at a time; immutable inputs retain existing task leases.
        boolean derivedEncoding;
        final ArrayDeque<List<BakedRebake>> derivedWaiting=new ArrayDeque<>();
        volatile long derivedAsyncStarted,derivedAsyncCommitted,derivedAsyncConflicts,derivedAsyncFallbacks;
        /**
         * Owner only, diagnostics: summed nanoseconds of each asynchronous derived commit round (prepare, wait for an
         * encoding slot, encode, wait for the owner, commit, wait before the next queued batch), rounds, sections.
         */
        final long[] derivedCycleNanos=new long[8];
        final ConcurrentHashMap<LodNodeKey,String> loadStages=new ConcurrentHashMap<>();
        volatile Map<String,Object> ioStats=Map.of(); long changedLeaves;long storageStatsAt;
        dev.farfield.client.facts.TerrainRebaker.CoarseMeshResult meshCoarseIdsFromInputs(
                LodNodeKey key,dev.farfield.lod.ids.IdWorld.CoarseInputs coarse,java.util.function.BooleanSupplier cancelled){
            return meshCoarseIdsFromInputs(key,coarse,cancelled,false);
        }
        dev.farfield.client.facts.TerrainRebaker.CoarseMeshResult meshCoarseIdsFromInputs(
                LodNodeKey key,dev.farfield.lod.ids.IdWorld.CoarseInputs coarse,java.util.function.BooleanSupplier cancelled,boolean skipFast){
            var snap=coarse.nodes();
            var cache=ID_QUART_CACHE.get();
            cache.begin(idWorld);
            try{
                if(!skipFast&&dev.farfield.client.facts.TerrainRebaker.ID_COARSE_DIRECT_MESH&&ID_DIRECT_MESH){
                    var direct=rebaker.meshCoarseIds(key,snap[0],snap[7],idWorld.palette(),idBiomes,
                            coarseNeighbours(key,snap,coarse.fluidDrops()),minY,height,cancelled);
                    if(direct!=null)return direct;
                    if(cancelled!=null&&cancelled.getAsBoolean())return null;
                    if(snap[0]==null||snap[7]==null||dev.farfield.client.facts.TerrainRebaker.unknownInside(key,snap[0],minY,height)
                            ||dev.farfield.client.facts.TerrainRebaker.unknownInside(key,snap[7],minY,height))return null;
                }
                var fallbackTile=skipFast
                        ?rebaker.coarseFromIdsFallback(key,snap[0],snap[7],idWorld.palette(),idBiomes,
                                coarseNeighbours(key,snap,coarse.fluidDrops()),minY,height)
                        :rebaker.coarseFromIds(key,snap[0],snap[7],idWorld.palette(),idBiomes,
                                coarseNeighbours(key,snap,coarse.fluidDrops()),minY,height);
                if(fallbackTile==null)return null;
                if(fallbackTile.isKnownEmpty())return new dev.farfield.client.facts.TerrainRebaker.CoarseMeshResult(dev.farfield.lod.QuadMesh.empty(),0f,true);
                var mesh=cancelled==null
                        ?dev.farfield.lod.TileMesher.quads(dev.farfield.lod.TileMesher.meshSource(fallbackTile))
                        :dev.farfield.lod.TileMesher.quads(dev.farfield.lod.TileMesher.meshSource(fallbackTile),cancelled);
                return new dev.farfield.client.facts.TerrainRebaker.CoarseMeshResult(mesh,fallbackTile.lodError(),false);
            }finally{cache.end();}
        }

        Session(ClientLevel level,Path directory,HierarchyStorage storage,int minY,int height,String resourceSignature,CacheWriterLease lease,
                CacheWriterLease worldLease,WorldFactsStorage facts,DerivedCacheState derived) {
            this.level=level;this.directory=directory;this.storage=storage;this.minY=minY;this.height=height;this.resourceSignature=resourceSignature;
            this.nativeSky=level.dimensionType().hasSkyLight();this.nativeJournal=new dev.farfield.client.facts.NativeCaptureJournal(facts.directory().getParent());this.lease=lease;this.worldLease=worldLease;this.facts=facts;if(dev.farfield.lod.ids.IdSource.ENABLED)facts.changedCells(this::changedCells);this.geometry=new GeometryPageStore(facts.database(),resourceSignature);this.derived=derived;this.rebaker=new TerrainRebaker(level);
            if(ID_COARSE&&idWorld!=null){
                idCoarse=key->{
                    var coarse=idWorld.coarseInputs(key);
                    var snap=coarse.nodes();
                    var cache=ID_QUART_CACHE.get();
                    cache.begin(idWorld);
                    try{
                        return rebaker.coarseFromIds(key,snap[0],snap[7],idWorld.palette(),idBiomes,coarseNeighbours(key,snap,coarse.fluidDrops()),minY,height);
                    }finally{cache.end();}
                };
                idCoarseMesh=(key,cancelled)->meshCoarseIdsFromInputs(key,idWorld.coarseInputs(key),cancelled);
                // Direct mode builds coarse nodes itself; the merge hook stays off so nothing builds them twice. Parents
                // whose ID nodes are incomplete (a restart before the ID world is filled, the edge of known terrain) are
                // rebuilt from their stored children by the coalesced merge queue instead, so they never go stale.
                if(ID_COARSE_DIRECT){
                    storage.coarseFromIds(true);if(dev.farfield.lod.ids.IdSource.DIRECT_L0)storage.directL0(true);storage.coalescedMerges(true);if(ID_LEAF_SKIP||idCoarseOnDemandMode())storage.repairsOff(true);
                    storage.coalescedSkip(key->idWorld.complete(key,minY,height));
                    // A missing parent with a complete ID node goes to the ID builder (build threads), not an owner merge.
                    storage.repairElsewhere(key->{if(idCoarseOnDemandMode())return;long now=System.nanoTime();idDirty.putIfAbsent(key,new long[]{now-ID_COARSE_MAX_DELAY_NANOS,now-ID_COARSE_QUIET_NANOS});});
                }
                else dev.farfield.lod.hierarchy.RegionPyramid.setIdCoarse(idCoarse);
            }
        }
    }
}
