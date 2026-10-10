package dev.farfield.client;

import dev.farfield.FarField;
import dev.farfield.diagnostics.PerformanceMetrics;
import dev.farfield.client.render.LodRenderer;
import dev.farfield.client.render.RenderTile;
import dev.farfield.client.render.PackedGeometry;
import dev.farfield.client.render.HotGpuTopology;
import dev.farfield.lod.selection.SectionCaptureQueue;
import dev.farfield.lod.selection.StreamingWindow;
import dev.farfield.lod.selection.SnapshotBudget;
import dev.farfield.lod.selection.SnapshotLease;
import dev.farfield.lod.selection.ResidencyAdmission;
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
    private static final int MAX_EMPTY_RESIDENT_TILES = 32768;
    private static final int MAX_TRANSITION_MISSING_TILES = 2048;
    private static final int MAX_TRANSITION_CUT_TILES = 12000;
    private static final long MAX_TRANSITION_PREPARE_NANOS = 8_000_000_000L;
    private static final boolean CACHE_REPLAY = Boolean.getBoolean("farfield.cacheReplay");
    private FarFieldConfig config;
    private final LodRenderer renderer;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), runnable -> {
                var thread = new Thread(runnable, "FarField terrain worker");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.AbortPolicy());
    private final ConcurrentLinkedQueue<Session> retiredSessions=new ConcurrentLinkedQueue<>();
    private final AtomicInteger retiringSessions=new AtomicInteger();
    private final ScheduledExecutorService retentionWorker=Executors.newSingleThreadScheduledExecutor(r->{
        var thread=new Thread(r,"FarField cache retention");thread.setDaemon(true);return thread;
    });
    private volatile CacheRetention.Result diskUsage=new CacheRetention.Result(0,0,0,false);
    private volatile boolean shuttingDown;
    private boolean retentionStarted,maintenanceQueued;
    private static final long DISK_BUDGET_BYTES=Math.clamp(Long.getLong("farfield.diskBudgetMiB",16384L),64L,1048576L)*1024*1024;
    private static final long RETENTION_MILLIS=Math.clamp(Long.getLong("farfield.cacheRetentionDays",30L),1L,3650L)*86400000L;
    private final ConcurrentLinkedQueue<Runnable> completions = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Runnable> essentialIo = new ConcurrentLinkedQueue<>();
    private final SnapshotBudget captureBytes=new SnapshotBudget(64L*1024*1024),meshBytes=new SnapshotBudget(64L*1024*1024);
    private final Set<Long> loaded = new HashSet<>();
    private final SectionCaptureQueue captures = new SectionCaptureQueue();
    private final Set<LodNodeKey> pendingSections = new HashSet<>();
    private final LinkedHashSet<LodNodeKey> gpuRequests = new LinkedHashSet<>();
    private final Set<LodNodeKey> budgetDeferred=new HashSet<>();
    private LodNodeKey admissionCamera;
    private long budgetDeferrals;
    private final Set<LodNodeKey> debugAwaitingFeedback = new HashSet<>();
    private final ThreadPoolExecutor meshWorker = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), runnable -> {
                var thread = new Thread(runnable, "FarField mesh worker"); thread.setDaemon(true); return thread;
            }, new ThreadPoolExecutor.CallerRunsPolicy());
    private Set<LodNodeKey> visibleDiskKeys = Set.of(), visibleRoots = Set.of();
    private long diskRevision, visibleDiskRevision = -1, gpuRequestsReceived, gpuRequestsAlreadyResident,
            gpuRequestsOutsideDesired, preloadNoWorkSkips;
    private final Set<LodNodeKey> pendingJobs = new HashSet<>();
    private final Set<Long> pendingColumns = new HashSet<>();
    private final Map<LodNodeKey, RenderTile> resident = new HashMap<>();
    private final Set<LodNodeKey> diskKeys = new HashSet<>();
    private final Set<LodNodeKey> failedLoads = new HashSet<>();
    private Set<LodNodeKey> desiredKeys = Set.of();
    private Set<LodNodeKey> streamingKeys = Set.of();
    private Set<LodNodeKey> selectedKeys = Set.of();
    private volatile Session session;
    private StreamingWindow window;
    private TreeSet<LodNodeKey> diskPriority;
    private long windowEpoch,metadataOmitted,indexRegions,indexTotalRegions,indexFailedRegions;
    private String indexLastError="";
    private final Map<Long,Boolean> importColumnKnown=new LinkedHashMap<>(128,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<Long,Boolean> e){return size()>512;}
    };
    private final Set<Long> pendingColumnChecks=new HashSet<>();
    private long ticks;
    private boolean hotLoading;
    private long hotLoadingUntilTick;
    private long hotBackgroundResumeTick;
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
    private int submittedChunks;
    private boolean indexQueued;
    private boolean indexReady;
    private long nextIndexTick;
    private int indexFailures;
    private HierarchySelector.Index diskIndex, residentIndex;
    private HierarchySelector.Index feedbackCoverageResidentIndex;
    private Set<LodNodeKey> feedbackCoverageKeys;
    private long feedbackCoverageResidentRevision=-1;
    private boolean feedbackCoverageComplete;
    private HierarchySelector.Index lastPreloadIndex;
    private HierarchySelector.View lastPreloadView;
    private List<LodNodeKey> coarseDiskCover = List.of();
    private Set<LodNodeKey> preloadBootstrapSelected;
    private List<LodNodeKey> preloadBootstrapCoarse;
    private Set<LodNodeKey> preloadBootstrap = Set.of(), preloadProspectiveVisible = Set.of();
    private HierarchySelector.Index lastSelectedIndex;
    private HierarchySelector.View lastSelectedView;
    private long lastSelectedDiskRevision = -1, lastSelectedResidentRevision = -1;
    private HierarchySelector.Index lastResidentCutIndex;
    private HierarchySelector.View lastResidentCutView;
    private long lastResidentCutRevision = -1;
    private ResidentCut residentCut = new ResidentCut(Set.of());
    private LocalWorldImporter importer;
    private LocalWorldImporter.State reportedImportState;
    private long residentBytes;
    private int residentNonEmpty;
    private long completedCaptures;
    private boolean settingsRequested;
    private long nextSessionTick;
    private int sessionOpenFailures;
    private ClientLevel openingLevel;
    private String openingResourceSignature;
    private final LinkedHashSet<LodNodeKey> rebakeKeys=new LinkedHashSet<>();
    private final Set<LodNodeKey> pendingRebakes=new HashSet<>();
    private static final int REBAKE_BATCH_SIZE=8,REBAKE_PREFETCH_LIMIT=16;
    private final TickWorkBudget clientWorkBudget=new TickWorkBudget(4_000_000L);
    private boolean captureFirst=true;
    private final ArrayDeque<TerrainTask> readyBakes=new ArrayDeque<>();
    private TerrainTask activeBake;
    private static final long BAKE_WORK_BYTES=16L*1024*1024;
    private long unchangedCaptures,backgroundBakes,compatibilityBakes;
    private final Set<LodNodeKey> knownFactKeys=new HashSet<>();
    private final Map<LodNodeKey,Long> rebakeAfter=new HashMap<>();
    private final Map<LodNodeKey,Long> captureAfter=new HashMap<>();
    private boolean factsIndexReady,factsIndexQueued;
    private long rebakedSections,nextFactsIndexTick;

    TerrainCache(FarFieldConfig config, LodRenderer renderer) {
        this.config = config;
        this.renderer = renderer;
        renderer.setRenderDistanceBlocks(config.distanceChunks() * 16);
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

    /** Open a prewarmed world before its first draw, then publish completed reads. */
    private void frameStart(RenderFrameEvent.Pre event) {
        if(shuttingDown)return;
        if(dormant())return;
        var mc=Minecraft.getInstance();
        if(mc.level==null||mc.player==null)return;
        renderer.setRenderDistanceBlocks(config.effectiveDistanceChunks(mc.options.getEffectiveRenderDistance())*16);
        if((session==null||session.level!=mc.level)&&!ensureSession(mc))return;
        if(session==null||completions.isEmpty()||!currentSession(mc))return;
        drainCompletions();
    }

    private void tick(ClientTickEvent.Post event) {
        if(shuttingDown)return;
        var mc = Minecraft.getInstance();
        if (settingsRequested) {
            settingsRequested = false;
            mc.gui.setScreen(new FarFieldSettingsScreen(mc.gui.screen() instanceof ChatScreen ? null : mc.gui.screen()));
        }
        if (mc.level == null) {
            if (session != null) reset(null);
            WorldCachePath.forgetLevel();
            nextSessionTick = 0;
            sessionOpenFailures = 0;
            openingLevel = null;
            openingResourceSignature = null;
            drainCompletions();
            maybeMenuPrewarm(mc);
            if(!pendingHotMaterials.isEmpty())pumpHotMaterials();
            return;
        }
        ticks++;
        if(dormant()){
            if(session!=null&&session.level!=mc.level)reset(null);
            return;
        }
        if (!ensureSession(mc)) { drainCompletions(); return; }
        drainCompletions();
        if(!pendingHotMaterials.isEmpty())pumpHotMaterials();
        if(hotLoading&&ticks>=hotBackgroundResumeTick
                &&(renderer.initialUploadComplete()||ticks>=hotLoadingUntilTick))hotLoading=false;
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
        if (mc.player != null) refreshWindow(mc);
        if (!indexQueued && !indexReady && ticks >= nextIndexTick) queueIndex();
        if (mc.player == null) return;
        if(!hotLoading&&!factsIndexQueued&&!factsIndexReady&&ticks>=nextFactsIndexTick&&rebakeKeys.size()+pendingRebakes.size()<128)queueFactsIndex();
        if (ticks % 20 == 0) pruneUnloaded(mc.level);
        if (config.captureEnabled() && !CACHE_REPLAY && ticks % 20 == 0) {
            for (long key : loaded) {
                var pos = ChunkPos.unpack(key);
                for (int y = session.minY >> 4; y < (session.minY + session.height) >> 4; y++) {
                    var section = new LodNodeKey(0, pos.x(), y, pos.z());
                    if (ticks - captures.capturedAt(section) >= config.refreshSeconds() * 20L) captures.enqueue(section, ticks, false);
                }
            }
        }
        clientWorkBudget.nextTick();
        if(!mc.isPaused()){
            // Rotate only when work is allowed: tick parity can lock to an overrun's recovery period.
            boolean liveFirst=captureFirst;
            if(clientWorkBudget.canStart())captureFirst=!captureFirst;
            if(!hotLoading&&liveFirst&&config.captureEnabled()&&!CACHE_REPLAY)capture(mc.level);
            if(!hotLoading)processReadyBakes();
            if(!hotLoading&&enabled&&!CACHE_REPLAY)rebakeSavedTerrain();
            if(!hotLoading&&!liveFirst&&config.captureEnabled()&&!CACHE_REPLAY)capture(mc.level);
        }
        flushCaptures(session,false);
        if(ticks%20==0&&!maintenanceQueued)queueMaintenance();
        if (!enabled) return;
        var cameraSection=new LodNodeKey(0,mc.player.getBlockX()>>4,mc.player.getBlockY()>>4,mc.player.getBlockZ()>>4);
        boolean cameraSectionChanged=!cameraSection.equals(admissionCamera);
        if(cameraSectionChanged){admissionCamera=cameraSection;budgetDeferred.clear();}
        if(!hotLoading) {
            var feedback=renderer.drainStreamingRequests();
            var currentView=feedback.isEmpty()?null:view(mc);
            boolean desiredComplete=!feedback.isEmpty()&&indexReady&&diskIndex()==lastPreloadIndex
                    &&currentView.equals(lastPreloadView)&&allDesiredResident();
            for(var key:feedback) {
                // A completed resident already satisfies this GPU request. Do
                // not promote duplicate readback into a fresh preload tick.
                if(resident.containsKey(key)) {
                    gpuRequests.remove(key);debugAwaitingFeedback.remove(key);gpuRequestsAlreadyResident++;continue;
                }
                // The same completed cut is checked again in preloadMeasured.
                // Discard its unrelated hierarchy hints before they force a
                // redundant preload on every client tick.
                if(desiredComplete&&!desiredKeys.contains(key)) {
                    gpuRequests.remove(key);debugAwaitingFeedback.remove(key);gpuRequestsOutsideDesired++;continue;
                }
                if (!diskKeys.contains(key) || budgetDeferred.contains(key) || !inViewRoot(key,currentView)) continue;
                debugAwaitingFeedback.remove(key);
                if (gpuRequests.size() < 1024 && gpuRequests.add(key)) gpuRequestsReceived++;
            }
        }
        boolean needsRequiredCut=indexReady&&!desiredKeys.isEmpty()&&!allDesiredResident();
        boolean replayNeedsFastLoad=!hotLoading&&CACHE_REPLAY
                &&(!indexReady||desiredKeys.isEmpty()||needsRequiredCut);
        if (needsRequiredCut || !hotLoading&&(replayNeedsFastLoad || ticks % 10 == 0 || !gpuRequests.isEmpty())) preload(mc);
        if (ticks % 10 == 0 || cameraSectionChanged) { evict(mc); select(mc); }
    }

    private void drainCompletions() {
        long deadline=System.nanoTime()+2_000_000L;
        Runnable completion;int count=0;
        while ((completion = completions.poll()) != null) {
            completion.run();if(++count>=128||System.nanoTime()>=deadline)break;
        }
        // Several loads may complete in one tick. Rebuild the resident cut and
        // enforce the memory budget once for the batch, before render selection.
        if (session != null && !withinCpuBudget()) evict(Minecraft.getInstance());
    }

    private boolean currentSession(Minecraft mc) {
        return session != null && session.level == mc.level && session.resourceSignature.equals(ResourceCacheIdentity.current());
    }

    private boolean dormant() { return !enabled && !config.captureEnabled() && importer == null; }

    private boolean ensureSession(Minecraft mc) {
        if(currentSession(mc))return true;
        if(session!=null)reset(null);
        String signature=ResourceCacheIdentity.current();
        if(openingLevel!=mc.level||!Objects.equals(openingResourceSignature,signature)){
            openingLevel=mc.level;openingResourceSignature=signature;
            nextSessionTick=0;sessionOpenFailures=0;
        }
        if(ticks>=nextSessionTick&&retiringSessions.get()==0){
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
        }
        if(mc.player!=null)refreshWindow(mc);
        PreloadedHot preloaded=preloadedHot;
        preloadedHot=null;
        Set<String> transitionMaterials=Set.of();
        if(preloaded!=null && window!=null && session.directory.toAbsolutePath().normalize()
                .equals(preloaded.recent().bakedDirectory())
                && window.equals(preloaded.data().window())
                && Long.parseLong(session.facts.revision())==preloaded.recent().sourceRevision()
                && session.storage.revision()==preloaded.recent().derivedRevision()) {
            var completed=completeMenuHotCut(mc,preloaded.data(),preloaded.topology());
            transitionMaterials=materialKeys(completed.data());
            prewarmMaterials(transitionMaterials,"transition",System.nanoTime());
            applyHotSnapshot(session,windowEpoch,completed.data(),completed.topology(),
                    preloaded.readNanos(),preloaded.topologyNanos(),"menu memory");
        } else {
            var prepared=prepareWorldTransition(mc);
            if(prepared!=null) {
                var completed=completeMenuHotCut(mc,prepared.data(),prepared.topology());
                transitionMaterials=materialKeys(completed.data());
                prewarmMaterials(transitionMaterials,"transition",System.nanoTime());
                applyHotSnapshot(session,windowEpoch,completed.data(),completed.topology(),
                        prepared.readNanos(),prepared.topologyNanos(),prepared.source());
            } else {
                // Larger views continue streaming without holding the world transition.
                queueHotSnapshot();
            }
        }
        if(window!=null&&transitionMaterials.isEmpty()) {
            try {
                var keys=HotTerrainSnapshot.readMaterials(session.directory,Long.parseLong(session.facts.revision()),
                        session.storage.revision(),window);
                long prewarmStarted=System.nanoTime();
                prewarmMaterials(keys,"world",prewarmStarted);
            } catch(IOException|RuntimeException error) {
                FarField.LOGGER.warn("Ignoring invalid FarField hot material manifest",error);
            }
        }
    }

    private record CompletedHot(HotTerrainSnapshot.Data data,HotGpuTopology topology) {}
    private record PreparedWorldCut(HotTerrainSnapshot.Data data,HotGpuTopology topology,
                                    String source,long readNanos,long topologyNanos) {}

    private static Set<String> materialKeys(HotTerrainSnapshot.Data data) {
        var keys=new HashSet<String>();
        for(var tile:data.tiles().values())for(String key:tile.mesh().materialKeys())if(!key.isEmpty())keys.add(key);
        return keys;
    }

    /** Saved derived nodes are read and meshed while entering a bounded, already explored view. */
    private PreparedWorldCut prepareWorldTransition(Minecraft mc) {
        if(!enabled||window==null)return null;
        var current=session;
        var requested=window;
        var targetView=view(mc);
        if(targetView.distanceChunks()>64)return null;
        try {
            long sourceRevision=Long.parseLong(current.facts.revision());
            long derivedRevision=current.storage.revision();
            return worker.submit(()->{
                long started=System.nanoTime();
                try {
                    HotTerrainSnapshot.Data cached=null;
                    try {cached=HotTerrainSnapshot.read(current.directory,sourceRevision,derivedRevision,requested);}
                    catch(IOException|RuntimeException damaged) {
                        FarField.LOGGER.warn("Ignoring invalid FarField hot snapshot during transition",damaged);
                    }
                    if(cached!=null) {
                        long read=System.nanoTime()-started;
                        var topology=HotGpuTopology.build(cached.tiles().keySet(),cached.known());
                        return new PreparedWorldCut(cached,topology,"matched world transition",read,
                                System.nanoTime()-started-read);
                    }
                    var known=new HashSet<LodNodeKey>();
                    try(var scan=current.storage.scanWindow(requested)) {
                        boolean done;
                        do {
                            done=scan.advance(4096);known.addAll(scan.batchKeys());
                            if(System.nanoTime()-started>MAX_TRANSITION_PREPARE_NANOS)return null;
                        } while(!done);
                    }
                    if(known.isEmpty())return null;
                    var needed=HierarchySelector.selectSet(new HierarchySelector.Index(known,MAX_LEVEL),targetView);
                    if(needed.size()>MAX_TRANSITION_CUT_TILES)return null;
                    var tiles=new HashMap<LodNodeKey,RenderTile>();
                    var packed=new HashMap<LodNodeKey,PackedGeometry>();
                    long bytes=0;int nonEmpty=0;
                    for(var key:needed) {
                        if(System.nanoTime()-started>MAX_TRANSITION_PREPARE_NANOS)return null;
                        var voxel=current.storage.load(key);
                        if(voxel.isEmpty())return null;
                        var tile=build(key,voxel.get());
                        tiles.put(key,tile);packed.put(key,PackedGeometry.pack(tile.mesh()));
                        bytes+=meshBytes(tile);
                        if(tile.mesh().quadCount()>0)nonEmpty++;
                        if(bytes>cpuBudget()||nonEmpty>config.maxResidentTiles())return null;
                    }
                    long read=System.nanoTime()-started;
                    var topology=HotGpuTopology.build(tiles.keySet(),known);
                    long topologyNanos=System.nanoTime()-started-read;
                    var snapshot=new HotTerrainSnapshot.Data(requested,known,tiles,packed);
                    try {
                        if(Long.parseLong(current.facts.revision())==sourceRevision
                                &&current.storage.revision()==derivedRevision)
                            HotTerrainSnapshot.write(current.directory,sourceRevision,derivedRevision,snapshot);
                    } catch(IOException|RuntimeException error) {
                        FarField.LOGGER.warn("Cannot persist prepared FarField transition",error);
                    }
                    FarField.LOGGER.info("FarField derived transition prepared: {} known nodes, {} meshes in {} ms",
                            known.size(),tiles.size(),read/1e6);
                    return new PreparedWorldCut(snapshot,
                            topology,"derived transition",read,topologyNanos);
                } finally {recordStorageStats(current);publishStorageChanges(current);}
            }).get();
        } catch(IOException|InterruptedException|ExecutionException|RejectedExecutionException error) {
            if(error instanceof InterruptedException)Thread.currentThread().interrupt();
            FarField.LOGGER.warn("Cannot prepare FarField derived cut during world transition",error);
            return null;
        }
    }

    /** Finish a small camera-cut delta before the first playable frame. Disk work stays on its serial owner. */
    private CompletedHot completeMenuHotCut(Minecraft mc,HotTerrainSnapshot.Data data,HotGpuTopology topology) {
        var needed=HierarchySelector.selectSet(new HierarchySelector.Index(data.known(),MAX_LEVEL),view(mc));
        var missing=new ArrayList<LodNodeKey>();
        for(var key:needed)if(!data.tiles().containsKey(key))missing.add(key);
        hotSnapshotMissing=missing.size();
        hotSnapshotRoute=missing.isEmpty()?"hot-full":"hot-partial";
        if(missing.isEmpty()||missing.size()>MAX_TRANSITION_MISSING_TILES)return new CompletedHot(data,topology);
        var current=session;
        long started=System.nanoTime();
        try {
            var future=worker.submit(()->{
                var tiles=new HashMap<>(data.tiles());
                var packed=new HashMap<>(data.packed());
                int filled=0;
                for(var key:missing) {
                    if(current.cancelled)break;
                    try {
                        var voxel=current.storage.load(key);
                        if(voxel.isEmpty())continue;
                        var built=build(key,voxel.get());
                        tiles.put(key,built);
                        packed.put(key,PackedGeometry.pack(built.mesh()));
                        filled++;
                    } catch(IOException|RuntimeException error) {
                        FarField.LOGGER.warn("Cannot prepare FarField transition tile {}",key,error);
                    }
                }
                recordStorageStats(current);
                publishStorageChanges(current);
                var ready=new HotTerrainSnapshot.Data(data.window(),data.known(),tiles,packed);
                return new CompletedHot(ready,filled==0?topology:HotGpuTopology.build(tiles.keySet(),data.known()));
            });
            var ready=future.get();
            hotSnapshotMissing=(int)needed.stream().filter(key->!ready.data().tiles().containsKey(key)).count();
            hotSnapshotRoute=hotSnapshotMissing==0?"hot-filled":"hot-partial";
            FarField.LOGGER.info("FarField transition cut filled: {} / {} missing tiles in {} ms",
                    missing.size()-hotSnapshotMissing,missing.size(),(System.nanoTime()-started)/1e6);
            return ready;
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch(ExecutionException|RejectedExecutionException failure) {
            FarField.LOGGER.warn("Cannot finish FarField hot cut during world transition",failure);
        }
        return new CompletedHot(data,topology);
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
            var recent=HotTerrainSnapshot.readRecent(cacheRoot,signature);
            if(recent!=null) {
                worker.execute(()->{
                    HotTerrainSnapshot.Data data=null;HotGpuTopology topology=null;
                    long started=System.nanoTime(),readNanos=0,topologyNanos=0;
                    try {
                        data=HotTerrainSnapshot.read(recent.bakedDirectory(),recent.sourceRevision(),
                                recent.derivedRevision(),recent.window());
                        readNanos=System.nanoTime()-started;
                        if(data!=null)topology=HotGpuTopology.build(data.tiles().keySet(),data.known());
                        topologyNanos=System.nanoTime()-started-readNanos;
                    } catch(IOException|RuntimeException error) {
                        FarField.LOGGER.warn("Cannot preload recent FarField terrain",error);
                    }
                    var ready=data;var prepared=topology;long read=readNanos,build=topologyNanos;
                    completions.add(()->{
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
        for(String key:keys)try {
            if(!MaterialResolver.prepare(key))pendingHotMaterials.addLast(key);
        } catch(RuntimeException invalid) {
            FarField.LOGGER.warn("Cannot prewarm FarField material {}",key,invalid);
        }
        if(!keys.isEmpty())FarField.LOGGER.info("FarField {} materials queued: {} keys in {} ms",
                source,keys.size(),(System.nanoTime()-started)/1e6);
    }

    private void pumpHotMaterials() {
        long deadline=System.nanoTime()+2_000_000L;
        int attempts=Math.min(128,pendingHotMaterials.size());
        for(int index=0;index<attempts;index++) {
            String key=pendingHotMaterials.removeFirst();
            try {if(!MaterialResolver.prepare(key))pendingHotMaterials.addLast(key);}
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
            current.storage.flush();recordStorageStats(current);
            completions.add(()->{if(session==current)addDiskKeys(requested.keySet());});
            return null;
        });
    }
    CompletableFuture<String> debugFactsRevision(){return queryStorage(current->current.facts.revision());}
    /** Stationary render diagnostic only: stop terrain work without clearing the current renderer input. */
    void debugFreezeTerrain(){
        if(!(Boolean.getBoolean("farfield.smoke.profileTransparency")
                || Boolean.getBoolean("farfield.smoke.profileSecondPass")
                || Boolean.getBoolean("farfield.smoke.profileFramePayload"))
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
                completions.add(()->{
                    if(session==current){
                        resident.clear();residentBytes=0;residentNonEmpty=0;residentIndex=null;
                        diskKeys.clear();if(diskPriority!=null)diskPriority.clear();diskChanged();
                        selectedKeys=desiredKeys=streamingKeys=Set.of();gpuRequests.clear();renderer.clear();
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
        hotLoading=false;
        window=next;windowEpoch++;session.window=next;session.epoch=windowEpoch;budgetDeferred.clear();
        diskPriority=new TreeSet<>(next.priority());
        diskKeys.removeIf(key->!next.includes(key));diskPriority.addAll(diskKeys);diskChanged();
        failedLoads.retainAll(diskKeys);debugAwaitingFeedback.retainAll(diskKeys);gpuRequests.retainAll(diskKeys);
        captures.setView(next.x(),next.y(),next.z());
        indexReady=false;nextIndexTick=ticks;indexFailures=0;indexFailedRegions=0;indexLastError="";
        factsIndexReady=false;nextFactsIndexTick=ticks;knownFactKeys.removeIf(key->!next.includes(key));
        rebakeKeys.removeIf(key->!next.includes(key));
        rebakeAfter.keySet().removeIf(key->!next.includes(key));
        // Keep resident coarse coverage while the new window is indexed; only evict truly out-of-view geometry.
        var view=view(mc);
        for(var key:List.copyOf(resident.keySet()))if(!inViewRoot(key,view))removeResident(key);
    }
    private void queueIndex() {
        var current=session;var requested=window;long epoch=windowEpoch;
        if(current==null||requested==null)return;
        indexQueued=submit(()->{
            try{
                if(session!=current||current.epoch!=epoch){if(current.cancelled&&current.scan!=null)current.scan.close();completions.add(()->{if(session==current)indexQueued=false;});return;}
                if(current.scanEpoch!=epoch){if(current.scan!=null)current.scan.close();current.scan=current.storage.scanWindow(requested);current.scanEpoch=epoch;}
                boolean done=current.scan.advance(4096);
                var keys=current.scan.batchKeys();long omitted=current.scan.omittedNodes();
                long failures=current.scan.failedRegions();String lastError=current.scan.lastError();
                int scanned=current.scan.scannedRegions(),total=current.scan.totalRegions();
                var invalidated=current.storage.drainInvalidatedKeys();
                invalidateVersions(current,invalidated);
                completions.add(()->{
                    if(session!=current)return;indexQueued=false;
                    invalidateNodes(invalidated);
                    if(windowEpoch!=epoch)return;
                    addDiskKeys(keys);indexReady=done;
                    metadataOmitted=omitted;indexRegions=scanned;indexTotalRegions=total;
                    if(failures>indexFailedRegions)FarField.LOGGER.warn("Skipped {} unreadable FarField regions in current window: {}",failures,lastError);
                    indexFailedRegions=failures;indexLastError=lastError;
                    indexFailures=0;nextIndexTick=ticks+1;
                });
            }catch(IOException|RuntimeException error){
                FarField.LOGGER.warn("Cannot index FarField window; retrying with backoff",error);
                current.scanEpoch=-1;
                completions.add(()->{if(session==current){indexQueued=false;if(windowEpoch==epoch)nextIndexTick=ticks+Math.min(1200,20L<<Math.min(6,indexFailures++));}});
            }
        });
    }
    private void queueHotSnapshot() {
        var current=session;var requested=window;long epoch=windowEpoch;
        if(current==null||requested==null)return;
        indexQueued=submit(()->{
            HotTerrainSnapshot.Data hot=null;long started=System.nanoTime();
            try{hot=HotTerrainSnapshot.read(current.directory,Long.parseLong(current.facts.revision()),
                    current.storage.revision(),requested);}
            catch(IOException|RuntimeException error){FarField.LOGGER.warn("Ignoring invalid FarField hot terrain snapshot",error);}
            long readElapsed=System.nanoTime()-started;
            HotGpuTopology prebuilt=null;
            if(hot!=null)try{prebuilt=HotGpuTopology.build(hot.tiles().keySet(),hot.known());}
            catch(RuntimeException error){FarField.LOGGER.warn("Cannot prebuild FarField GPU hierarchy",error);}
            var restored=hot;var preparedTopology=prebuilt;long topologyElapsed=System.nanoTime()-started-readElapsed;
            completions.add(()->applyHotSnapshot(current,epoch,restored,preparedTopology,
                    readElapsed,topologyElapsed,"world I/O"));
        });
    }

    private void applyHotSnapshot(Session current,long epoch,HotTerrainSnapshot.Data restored,
                                  HotGpuTopology preparedTopology,long readNanos,long topologyNanos,String source) {
        if(session!=current)return;
        indexQueued=false;
        if(windowEpoch!=epoch){queueIndex();return;}
        if(restored==null){
            hotSnapshotRoute="miss";
            FarField.LOGGER.info("FarField hot terrain miss: {}",HotTerrainSnapshot.path(current.directory));
            queueIndex();return;
        }
        addDiskKeys(restored.known());
        resident.putAll(restored.tiles());residentIndex=null;
        residentBytes=0;residentNonEmpty=0;
        for(var tile:restored.tiles().values()){
            residentBytes+=meshBytes(tile);
            if(tile.mesh().quadCount()>0)residentNonEmpty++;
        }
        indexReady=true;indexRegions=indexTotalRegions=restored.known().size();
        // The restored disk index already defines the complete target cut.
        // Publish it now so startup readiness and feedback do not wait for the
        // first periodic preload after the initial GPU upload.
        desiredKeys=HierarchySelector.selectSet(diskIndex(),view(Minecraft.getInstance()));
        if(source.equals("derived transition")) {
            hotSnapshotMissing=(int)desiredKeys.stream().filter(key->!resident.containsKey(key)).count();
            hotSnapshotRoute="derived-prepared";
        } else if(!source.equals("menu memory")) {
            hotSnapshotMissing=(int)desiredKeys.stream().filter(key->!resident.containsKey(key)).count();
            hotSnapshotRoute=hotSnapshotMissing==0?"hot-full":"hot-partial";
        }
        nextFactsIndexTick=ticks+20;
        renderer.prioritizeInitialUpload(restored.tiles(),restored.packed(),preparedTopology);
        hotLoading=true;hotBackgroundResumeTick=ticks+20;hotLoadingUntilTick=ticks+100;
        FarField.LOGGER.info("FarField hot terrain restored from {}: {} known nodes, {} meshes, {} ms read, {} ms GPU topology",
                source,restored.known().size(),restored.tiles().size(),readNanos/1e6,topologyNanos/1e6);
        select(Minecraft.getInstance());
        if(source.equals("menu memory")||source.endsWith("transition"))renderer.preloadHotGeometry();
    }
    private static Set<LodNodeKey> recoveryKeys(Session current)throws IOException {
        if(current.window==null)return Set.of();
        try(var scan=current.storage.scanWindow(current.window)){while(!scan.advance(256)){}return scan.keys();}
    }

    private void reset(Session next) {
        if (importer != null) { importer.close(); importer = null; }
        reportedImportState = null;
        if(session!=null){
            var previous=session;previous.cancelled=true;
            if(indexReady&&window!=null&&lastPreloadView!=null
                    &&StreamingWindow.of(lastPreloadView,previous.minY,previous.height).equals(window)
                    &&!desiredKeys.isEmpty()&&resident.keySet().containsAll(desiredKeys)
                    &&diskKeys.containsAll(resident.keySet())
                    &&previous.bufferedCaptures.isEmpty())
                previous.hotData=new HotTerrainSnapshot.Data(window,diskKeys,resident);
            previous.rebaker.cancelPreparation();
            // Cleanup is queued onto the same I/O owner; if its queue is full the next accepted session job drains it.
            retiringSessions.incrementAndGet();
            retiredSessions.add(previous);
        }
        session = next;
        window=null;diskPriority=null;windowEpoch++;metadataOmitted=indexRegions=indexTotalRegions=0;
        hotSnapshotRoute="pending";hotSnapshotMissing=0;
        hotLoading=false;hotLoadingUntilTick=hotBackgroundResumeTick=0;
        pendingHotMaterials.clear();
        importColumnKnown.clear();pendingColumnChecks.clear();budgetDeferred.clear();admissionCamera=null;budgetDeferrals=0;
        loaded.clear(); captures.clear(); pendingSections.clear(); pendingJobs.clear(); pendingColumns.clear();
        clientWorkBudget.reset();captureFirst=true;
        while(!readyBakes.isEmpty())retireTask(readyBakes.removeFirst());
        if(activeBake!=null){retireTask(activeBake);activeBake=null;}
        rebakeKeys.clear();rebakeAfter.clear();captureAfter.clear();pendingRebakes.clear();knownFactKeys.clear();factsIndexReady=factsIndexQueued=false;rebakedSections=0;nextFactsIndexTick=ticks;
        gpuRequests.clear(); debugAwaitingFeedback.clear(); visibleDiskKeys = Set.of(); visibleRoots = Set.of();
        diskRevision = 0; visibleDiskRevision = -1;
        gpuRequestsReceived = gpuRequestsAlreadyResident = gpuRequestsOutsideDesired = preloadNoWorkSkips = 0;
        completedCaptures = 0;
        unchangedCaptures=backgroundBakes=compatibilityBakes=0;
        resident.clear(); diskKeys.clear(); failedLoads.clear();
        residentBytes = 0; residentNonEmpty = 0;
        desiredKeys = Set.of(); streamingKeys = Set.of();
        selectedKeys = Set.of();
        submittedNodes = submittedChunks = 0;
        indexQueued = false;
        indexReady = false; nextIndexTick = 0; indexFailures = 0;
        diskIndex = residentIndex = lastSelectedIndex = null;
        feedbackCoverageResidentIndex=null;feedbackCoverageKeys=null;
        feedbackCoverageResidentRevision=-1;feedbackCoverageComplete=false;
        lastPreloadIndex = null; lastPreloadView = null; coarseDiskCover = List.of();
        preloadBootstrapSelected=null;preloadBootstrapCoarse=null;
        preloadBootstrap=preloadProspectiveVisible=Set.of();
        lastSelectedView = null;
        lastSelectedDiskRevision = lastSelectedResidentRevision = -1;
        lastResidentCutIndex = null; lastResidentCutView = null; lastResidentCutRevision = -1;
        residentCut = new ResidentCut(Set.of());
        renderer.clear();
        if(!retiredSessions.isEmpty())submit(()->{});
    }

    private void loaded(ChunkEvent.Load event) {
        if (!(event.getLevel() instanceof ClientLevel level)) return;
        // Events can precede the first client tick; begin() scans those chunks.
        if (session == null || session.level != level) return;
        long key = event.getChunk().getPos().pack();
        loaded.add(key);
        if (config.captureEnabled() && !CACHE_REPLAY) enqueueColumn(key, false);
    }

    private void unloaded(ChunkEvent.Unload event) {
        if (session == null || event.getLevel() != session.level) return;
        long key = event.getChunk().getPos().pack();
        loaded.remove(key); var pos = ChunkPos.unpack(key); captures.removeColumn(pos.x(), pos.z());
    }

    private void pruneUnloaded(ClientLevel level) {
        captureAfter.entrySet().removeIf(entry -> entry.getValue() <= ticks
                || !loaded.contains(ChunkPos.pack(entry.getKey().x(), entry.getKey().z())));
        // A view-distance shrink can replace ClientChunkCache storage without Unload events.
        var iterator = loaded.iterator();
        while (iterator.hasNext()) {
            long packed = iterator.next();
            var pos = ChunkPos.unpack(packed);
            if (level.getChunkSource().getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false) == null) {
                iterator.remove(); captures.removeColumn(pos.x(), pos.z());
            }
        }
    }

    private void enqueueColumn(long packed, boolean dirty) {
        var pos = ChunkPos.unpack(packed);
        for (int y = session.minY >> 4; y < (session.minY + session.height) >> 4; y++)
            captures.enqueue(new LodNodeKey(0, pos.x(), y, pos.z()), ticks, dirty);
    }

    void blockChanged(ClientLevel level, BlockPos pos) {
        int x = pos.getX() >> 4, y = pos.getY() >> 4, z = pos.getZ() >> 4;
        // Native AO may inspect block permeability two blocks across a section boundary.
        int minX = (pos.getX() & 15) < 2 ? -1 : 0, maxX = (pos.getX() & 15) >= 14 ? 1 : 0;
        int minY = (pos.getY() & 15) < 2 ? -1 : 0, maxY = (pos.getY() & 15) >= 14 ? 1 : 0;
        int minZ = (pos.getZ() & 15) < 2 ? -1 : 0, maxZ = (pos.getZ() & 15) >= 14 ? 1 : 0;
        for (int dy = minY; dy <= maxY; dy++) for (int dz = minZ; dz <= maxZ; dz++) for (int dx = minX; dx <= maxX; dx++)
            sectionChanged(level, x + dx, y + dy, z + dz);
    }
    void sectionChanged(ClientLevel level, int x, int y, int z) {
        if (CACHE_REPLAY || !config.captureEnabled() || session == null || session.level != level) return;
        if (!loaded.contains(ChunkPos.pack(x,z)) || y < session.minY >> 4 || y >= (session.minY + session.height) >> 4) return;
        captures.enqueue(new LodNodeKey(0,x,y,z), ticks, true);
    }
    void chunkChanged(ClientLevel level, int x, int z) {
        if (CACHE_REPLAY || !config.captureEnabled() || session == null || session.level != level) return;
        long packed = ChunkPos.pack(x,z); if (loaded.contains(packed)) enqueueColumn(packed, true);
    }
    void chunkRangeChanged(ClientLevel level, int minX, int minZ, int maxX, int maxZ) {
        if (CACHE_REPLAY || !config.captureEnabled() || session == null || session.level != level) return;
        for (long packed : loaded) {
            var pos = ChunkPos.unpack(packed);
            if (pos.x() >= minX && pos.x() <= maxX && pos.z() >= minZ && pos.z() <= maxZ) enqueueColumn(packed, true);
        }
    }

    private void capture(ClientLevel level) {
        if(!clientWorkBudget.canStart()||TerrainWorkExecutor.remainingCapacity()<2||session.inFlight.get()>=12
                ||session.bufferedCaptures.size()>=64||captureBytes.used()>captureBytes.limit()-32L*1024*1024)return;
        long workStarted=System.nanoTime(),deadline=workStarted+clientWorkBudget.remainingNanos();
        try(var snapshots=TerrainFactsCapture.newBatch(level)){
            var player=Minecraft.getInstance().player;
            var candidates=captures.select(player.getX(),player.getY(),player.getZ(),config.sectionsPerTick(),ticks,
                    key->loaded.contains(ChunkPos.pack(key.x(),key.z()))&&!pendingSections.contains(key)
                            &&!pendingRebakes.contains(key)&&!pendingColumns.contains(ChunkPos.pack(key.x(),key.z()))
                            &&ticks>=captureAfter.getOrDefault(key,0L)&&TerrainFactsCapture.isLightingReady(level,key.x(),key.z()));
            int accepted=0;
            for(var key:candidates){
                if(accepted>0&&(System.nanoTime()>=deadline||captureBytes.used()>captureBytes.limit()-32L*1024*1024))break;
                var chunk=level.getChunkSource().getChunk(key.x(),key.z(),ChunkStatus.FULL,false);
                if(chunk==null){loaded.remove(ChunkPos.pack(key.x(),key.z()));captures.removeColumn(key.x(),key.z());continue;}
                long started=PerformanceMetrics.start();
                try{
                    var snapshot=snapshots.capture(chunk,key.y());
                    // Reserve conversion input/output overlap, not only the final facts arrays.
                    var lease=SnapshotLease.tryAcquire(captureBytes,Math.addExact(snapshot.estimatedBytes()*3,2L*1024*1024));
                    if(lease==null)break;
                    var task=new TerrainTask(session,key,captures.revision(key),true,lease);
                    pendingSections.add(key);
                    if(!TerrainWorkExecutor.tryExecute(()->{
                        long assembleStarted=PerformanceMetrics.start();
                        try{
                            task.facts=snapshot.assemble();task.facts.contentHash();
                            if(!task.lease.resize(task.facts.estimatedBytes()))throw new IllegalStateException("Facts exceed conversion reservation");
                            submitEssential(()->inspectCapture(task));
                        }catch(Throwable error){failTask(task,error);}
                        finally{PerformanceMetrics.end(PerformanceMetrics.Stage.FACTS_ASSEMBLE,assembleStarted);}
                    })){
                        pendingSections.remove(key);task.close();break;
                    }
                    accepted++;
                }catch(RuntimeException error){
                    captureAfter.put(key,ticks+100);FarField.LOGGER.warn("Cannot snapshot terrain section {}",key,error);
                }finally{PerformanceMetrics.end(PerformanceMetrics.Stage.FACTS_CAPTURE,started);PerformanceMetrics.end(PerformanceMetrics.Stage.CAPTURE,started);}
            }
        }finally{clientWorkBudget.charge(System.nanoTime()-workStarted);}
    }

    /** Metadata preflight happens before expensive resource-dependent work. */
    private void inspectCapture(TerrainTask task){
        if(task.current.cancelled){persistRetired(task);return;}
        try{
            if(task.current.facts.matches(task.facts)&&task.current.storage.contains(task.key)){
                completions.add(()->{
                    if(session==task.current){pendingSections.remove(task.key);captures.complete(task.key,task.revision,ticks);
                        unchangedCaptures++;completedCaptures++;addSourceKeys(List.of(task.key));}
                });
                task.close();return;
            }
            completions.add(()->{
                if(task.current.cancelled||session!=task.current)retireTask(task);
                else readyBakes.addLast(task);
            });
        }catch(Throwable failure){failTask(task,failure);}
    }

    /** Preparation is incremental; prepared CPU work never falls back to caller-runs. */
    private void processReadyBakes(){
        int completed=0;
        while(clientWorkBudget.canStart()&&completed<config.sectionsPerTick()){
            if(activeBake==null)activeBake=readyBakes.pollFirst();
            if(activeBake==null)return;
            var task=activeBake;
            if(task.current.cancelled||session!=task.current){activeBake=null;retireTask(task);continue;}
            if(!task.live&&(!window.includes(task.key)||pendingSections.contains(task.key)
                    ||pendingColumns.contains(ChunkPos.pack(task.key.x(),task.key.z())))){
                activeBake=null;retryRebake(task.current,task.key);task.close();continue;
            }
            long started=PerformanceMetrics.start(),workStarted=System.nanoTime();
            try{
                if(task.prepared==null){
                    if(!ensureBakeRoom(task,task.facts.estimatedBytes()+BAKE_WORK_BYTES))return;
                    task.prepared=task.current.rebaker.prepare(task.facts);
                    if(task.prepared==null){
                        if(task.current.rebaker.preparationWaitingForModels())return;
                        continue;
                    }
                }
                long workBytes=task.facts.estimatedBytes()+task.prepared.estimatedWorkBytes();
                if(workBytes>captureBytes.limit())throw new IllegalStateException("Prepared terrain exceeds snapshot budget");
                if(!ensureBakeRoom(task,workBytes))return;
                if(task.prepared.backgroundSafe()){
                    if(!TerrainWorkExecutor.tryExecute(()->bakeTask(task)))return;
                    backgroundBakes++;
                }else{compatibilityBakes++;bakeTask(task);}
                activeBake=null;completed++;
            }catch(Throwable failure){activeBake=null;failTask(task,failure);}
            finally{PerformanceMetrics.end(PerformanceMetrics.Stage.BAKE_PREPARE,started);clientWorkBudget.charge(System.nanoTime()-workStarted);}
        }
    }

    /** Waiting inputs must not consume all memory needed to advance the head task. */
    private boolean ensureBakeRoom(TerrainTask active,long bytes){
        if(active.lease.resize(bytes))return true;
        while(!readyBakes.isEmpty()){
            var waiting=readyBakes.removeLast();
            if(waiting.live){
                if(waiting.retiring.compareAndSet(false,true))submitEssential(()->{
                    boolean persisted=persistRetired(waiting);
                    completions.add(()->{
                        if(session!=waiting.current)return;
                        pendingSections.remove(waiting.key);
                        // Retain the dirty revision until a later accepted bake can acknowledge it.
                        if(persisted){addSourceKeys(List.of(waiting.key));rebakeKeys.add(waiting.key);}
                    });
                });
            }else{
                waiting.close();pendingRebakes.remove(waiting.key);
                rebakeKeys.add(waiting.key);rebakeAfter.put(waiting.key,ticks+5);
            }
            if(active.lease.resize(bytes))return true;
        }
        return false; // Running conversions/commits settle without waiting for this client.
    }

    private void bakeTask(TerrainTask task){
        long started=PerformanceMetrics.start();
        try{
            if(task.current.cancelled){retireTask(task);return;}
            var tile=task.prepared.bake();task.prepared=null;
            long bytes=task.facts.estimatedBytes()+snapshotBytes(tile);
            if(!task.lease.resize(bytes))throw new IllegalStateException("Baked terrain exceeds reserved snapshot budget");
            if(task.current.cancelled){retireTask(task);return;}
            completions.add(()->{
                if(task.current.cancelled||session!=task.current){retireTask(task);return;}
                if(task.live){
                    if(task.current.bufferedCaptures.isEmpty())task.current.firstBufferedTick=ticks;
                    task.current.bufferedCaptures.put(task.key,new CapturedSection(new CapturedTerrain(List.of(task.facts),tile),task.revision,task));
                }else submitEssential(()->{
                    try{rebakeJob(task.current,List.of(new BakedRebake(task.key,task.revision,tile)));}
                    finally{task.close();}
                });
            });
        }catch(Throwable failure){failTask(task,failure);}
        finally{PerformanceMetrics.end(PerformanceMetrics.Stage.REBAKE,started);}
    }

    private void failTask(TerrainTask task,Throwable failure){
        FarField.LOGGER.warn("Terrain task failed for {}",task.key,failure);
        if(task.live&&task.facts!=null)retireTask(task);else task.close();
        completions.add(()->{
            if(session!=task.current)return;
            if(task.live){pendingSections.remove(task.key);captureAfter.put(task.key,ticks+100);}
            else retryRebake(task.current,task.key);
        });
    }
    private void retireTask(TerrainTask task){
        if(!task.retiring.compareAndSet(false,true))return;
        task.prepared=null;
        if(task.live&&task.facts!=null)submitEssential(()->persistRetired(task));else task.close();
    }
    private boolean persistRetired(TerrainTask task){
        try{
            if(task.live&&task.facts!=null&&!diskUsage.overBudget()){
                var changed=task.current.facts.saveBatch(List.of(task.facts));
                task.current.storage.invalidateSourceChanges(changed);
                task.current.sourceWrites+=changed.size();return true;
            }
            return false;
        }catch(IOException|RuntimeException error){FarField.LOGGER.warn("Cannot preserve accepted terrain facts {}",task.key,error);return false;}
        finally{task.close();}
    }

    private final class TerrainTask implements AutoCloseable {
        final Session current;final LodNodeKey key;final long revision;final boolean live;final SnapshotLease lease;
        final java.util.concurrent.atomic.AtomicBoolean closed=new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicBoolean retiring=new java.util.concurrent.atomic.AtomicBoolean();
        volatile WorldSectionFacts facts;TerrainRebaker.PreparedBake prepared;
        TerrainTask(Session current,LodNodeKey key,long revision,boolean live,SnapshotLease lease){
            this.current=current;this.key=key;this.revision=revision;this.live=live;this.lease=lease;current.inFlight.incrementAndGet();
        }
        @Override public void close(){
            if(!closed.compareAndSet(false,true))return;
            lease.close();current.inFlight.decrementAndGet();if(current.cancelled)submitEssential(()->{});
        }
    }

    /** Scan source metadata incrementally. Existing valid derived leaves need no client-thread rebake. */
    private void queueFactsIndex(){
        var current=session;var requested=window;long epoch=windowEpoch;
        if(current==null||requested==null)return;
        factsIndexQueued=submit(()->{
            try{
                if(current.cancelled||current.epoch!=epoch){completions.add(()->{if(session==current)factsIndexQueued=false;});return;}
                if(current.factsScanEpoch!=epoch){
                    if(current.factsScan!=null)current.factsScan.close();
                    current.factsScan=current.facts.openWindowScan(requested);current.factsScanEpoch=epoch;
                }
                boolean done=current.factsScan.advance(128);
                var discovered=current.factsScan.batchKeys();var missing=new ArrayList<LodNodeKey>();
                for(var key:discovered)if(!CACHE_REPLAY&&!current.storage.contains(key))missing.add(key);
                completions.add(()->{
                    if(session!=current)return;factsIndexQueued=false;
                    if(windowEpoch!=epoch)return;
                    addSourceKeys(discovered);factsIndexReady=done;nextFactsIndexTick=ticks+1;
                    missing.sort(window.priority());rebakeKeys.addAll(missing);
                });
            }catch(IOException|RuntimeException error){
                FarField.LOGGER.warn("Cannot index saved world facts; retrying",error);current.factsScanEpoch=-1;
                completions.add(()->{if(session==current){factsIndexQueued=false;nextFactsIndexTick=ticks+100;}});
            }
        });
    }

    private void addSourceKeys(Collection<LodNodeKey> keys){
        if(window==null)return;
        for(var key:keys)if(window.includes(key))knownFactKeys.add(key);
        if(knownFactKeys.size()>StreamingWindow.MAX_KNOWN_NODES){
            var ordered=new TreeSet<LodNodeKey>(window.priority());ordered.addAll(knownFactKeys);
            while(ordered.size()>StreamingWindow.MAX_KNOWN_NODES)ordered.pollLast();knownFactKeys.retainAll(ordered);
        }
    }

    /** Reads persisted source data on the I/O owner; shared preparation consumes the client budget. */
    private void rebakeSavedTerrain(){
        var current=session;
        if(current==null||diskUsage.overBudget()||worker.getQueue().remainingCapacity()<3
                ||readyBakes.size()>=REBAKE_BATCH_SIZE||pendingRebakes.size()>=REBAKE_PREFETCH_LIMIT
                ||rebakeKeys.isEmpty()||captureBytes.used()>captureBytes.limit()-32L*1024*1024)return;
        var selected=new ArrayList<LodNodeKey>();var iterator=rebakeKeys.iterator();
        int available=Math.min(REBAKE_BATCH_SIZE,REBAKE_PREFETCH_LIMIT-pendingRebakes.size());
        while(iterator.hasNext()&&selected.size()<available){
            var key=iterator.next();
            if(!window.includes(key)){iterator.remove();continue;}
            if(ticks<rebakeAfter.getOrDefault(key,0L))continue;
            if(pendingRebakes.contains(key)||pendingSections.contains(key)||pendingColumns.contains(ChunkPos.pack(key.x(),key.z())))continue;
            iterator.remove();rebakeAfter.remove(key);pendingRebakes.add(key);selected.add(key);
        }
        if(selected.isEmpty())return;
        if(!submit(()->{
            for(var key:selected){
                TerrainTask ready=null;boolean retry=false;long started=PerformanceMetrics.start();
                try{
                    if(wanted(current,key)&&!current.storage.contains(key)){
                        var saved=current.facts.load(key);
                        if(saved.isPresent()){
                            long revision=current.facts.revisionOf(key);
                            var lease=SnapshotLease.tryAcquire(captureBytes,saved.get().estimatedBytes());
                            if(lease!=null){ready=new TerrainTask(current,key,revision,false,lease);ready.facts=saved.get();}
                            else retry=true;
                        }
                    }
                }catch(IOException|RuntimeException failure){FarField.LOGGER.warn("Cannot read saved world facts {}",key,failure);retry=true;}
                finally{PerformanceMetrics.end(PerformanceMetrics.Stage.FACTS_READ,started);}
                TerrainTask result=ready;boolean again=retry;
                completions.add(()->{
                    if(session!=current){if(result!=null)result.close();return;}
                    if(result==null){pendingRebakes.remove(key);if(again)retryRebake(current,key);}
                    else readyBakes.addLast(result);
                });
            }
        })){pendingRebakes.removeAll(selected);rebakeKeys.addAll(selected);}
    }

    private record BakedRebake(LodNodeKey key,long revision,VoxelTile tile){}

    private void rebakeJob(Session current,List<BakedRebake> batch){
        var accepted=new LinkedHashMap<LodNodeKey,VoxelTile>();
        try{
            for(var value:batch){
                var key=value.key();
                if(!wanted(current,key)){completions.add(()->{if(session==current)pendingRebakes.remove(key);});continue;}
                // The same serial owner checks a small revision record immediately before committing.
                // No second read/decompression of the facts payload is needed.
                long latest=current.facts.revisionOf(key);
                if(latest!=value.revision()||latest==0||diskUsage.overBudget()){
                    completions.add(()->{if(session==current){pendingRebakes.remove(key);if(latest!=0)rebakeKeys.add(key);}});continue;
                }
                accepted.put(key,value.tile());
            }
            if(accepted.isEmpty())return;
            var changed=current.storage.updateBricks(accepted.values());
            var invalidated=current.storage.drainInvalidatedKeys();invalidateVersions(current,invalidated);recordStorageStats(current);
            completions.add(()->{if(session==current){invalidateNodes(invalidated);addDiskKeys(changed.keySet());rebakedSections+=accepted.size();}});
            mesh(current,changed,(built,error)->{
                if(session!=current)return;pendingRebakes.removeAll(accepted.keySet());
                if(error!=null)FarField.LOGGER.warn("Cannot mesh rebuilt terrain batch",error);
                built.forEach(this::putResident);failedLoads.removeAll(built.keySet());
            });
        }catch(IOException|RuntimeException failure){
            FarField.LOGGER.warn("Cannot save rebuilt terrain batch",failure);
            completions.add(()->batch.forEach(value->retryRebake(current,value.key())));
        }
    }
    private void retryRebake(Session current,LodNodeKey key){
        if(session!=current)return;pendingRebakes.remove(key);
        if(window!=null&&window.includes(key)){
            if(rebakeKeys.size()<4096){rebakeKeys.add(key);rebakeAfter.put(key,ticks+100);}
            else{factsIndexReady=false;nextFactsIndexTick=ticks+100;current.factsScanEpoch=-1;}
        }
    }
    /** Bound batching to three ticks / 64 sections; snapshots remain charged until the disk job finishes. */
    private void flushCaptures(Session current,boolean force){
        if(current==null||current.bufferedCaptures.isEmpty())return;
        if(!force&&ticks-current.firstBufferedTick<2&&current.bufferedCaptures.size()<64)return;
        var batch=new LinkedHashMap<>(current.bufferedCaptures);
        if(submit(()->{try{captureJob(current,batch);}finally{batch.values().forEach(value->value.owner().close());}})){
            current.bufferedCaptures.clear();
        }
    }
    private void captureJob(Session current, Map<LodNodeKey,CapturedSection> batch) {
        try {
            Map<LodNodeKey,VoxelTile> changed; boolean persisted;
            long start = PerformanceMetrics.start();
            try {
                if(diskUsage.overBudget()){
                    var fresh=new LinkedHashMap<LodNodeKey,VoxelTile>();batch.forEach((key,value)->fresh.put(key,value.tile()));changed=fresh;persisted=false;
                }else{
                    long factsStarted=PerformanceMetrics.start();Set<LodNodeKey> sourceChanges;
                    try{sourceChanges=current.facts.saveBatch(batch.values().stream().flatMap(value->value.captured.facts().stream()).toList());}
                    finally{PerformanceMetrics.end(PerformanceMetrics.Stage.FACTS_WRITE,factsStarted);}
                    current.sourceWrites+=sourceChanges.size();
                    current.storage.invalidateSourceChanges(sourceChanges);
                    changed = current.storage.updateBricks(batch.values().stream().map(CapturedSection::tile).toList());
                    persisted = true;
                }
                current.captureBatches++;
            }
            catch (IOException|RuntimeException error) {
                FarField.LOGGER.warn("Cannot save FarField section batch",error);
                try{current.storage.discardSourceLeaves(batch.keySet());}catch(IOException discard){error.addSuppressed(discard);}
                completions.add(()->batch.keySet().forEach(key->retryRebake(current,key)));
                var fresh = new LinkedHashMap<LodNodeKey,VoxelTile>(); batch.forEach((key,value) -> fresh.put(key,value.tile()));
                changed = fresh; persisted = false;
            } finally { PerformanceMetrics.end(PerformanceMetrics.Stage.HIERARCHY_UPDATE,start); }
            current.changedLeaves += changed.keySet().stream().filter(k -> k.level() == 0).count();
            recordStorageStats(current);
            if(current.cancelled)return;
            // Source and derived batches commit separately. Publish only current derived records on failure.
            Set<LodNodeKey> committed = persisted ? changed.keySet() : recoveryKeys(current);
            var invalidated = current.storage.drainInvalidatedKeys(); invalidateVersions(current, invalidated);
            boolean saved=persisted;
            completions.add(() -> { if (session == current) { invalidateNodes(invalidated); addDiskKeys(committed); if(saved){rebakeKeys.removeAll(batch.keySet());addSourceKeys(batch.keySet());} } });
            mesh(current,changed,(built,error) -> {
                if (session != current) return;
                pendingSections.removeAll(batch.keySet()); completedCaptures += batch.size();
                if (error != null) FarField.LOGGER.warn("FarField section mesh failed", error);
                built.forEach(this::putResident); failedLoads.removeAll(built.keySet());
                for (var entry : batch.entrySet()) {
                    var key = entry.getKey(); captures.complete(key,entry.getValue().revision,ticks);
                }
            });
        } catch (Exception error) {
            FarField.LOGGER.warn("FarField section batch failed",error);
            var invalidated = current.storage.drainInvalidatedKeys(); invalidateVersions(current, invalidated);
            completions.add(() -> {
                if (session != current) return; invalidateNodes(invalidated); pendingSections.removeAll(batch.keySet());
                batch.forEach((key,value) -> captures.complete(key,value.revision,ticks));
            });
        }
    }
    private record CapturedSection(CapturedTerrain captured,long revision,TerrainTask owner) { VoxelTile tile(){return captured.tile();} }
    private static long snapshotBytes(CapturedTerrain captured){
        return snapshotBytes(captured.tile())+captured.facts().stream().mapToLong(WorldSectionFacts::estimatedBytes).sum();
    }

    private void preload(Minecraft mc) {
        long start = PerformanceMetrics.start();
        try { preloadMeasured(mc); }
        finally { PerformanceMetrics.end(PerformanceMetrics.Stage.PRELOAD, start); }
    }

    private void preloadMeasured(Minecraft mc) {
        var view = view(mc);
        var index = diskIndex();
        if (index != lastPreloadIndex || !view.equals(lastPreloadView)) {
            // The disk cut and its ancestors depend only on the camera and disk index.
            // Feedback may request another preload every tick while both are unchanged.
            desiredKeys = HierarchySelector.selectSet(index, view);
            var stream = new HashSet<>(desiredKeys);
            for (var key : desiredKeys) while (key.level() < MAX_LEVEL) {
                key = key.parent(); if (diskKeys.contains(key)) stream.add(key);
            }
            streamingKeys = Set.copyOf(stream);
            coarseDiskCover = HierarchySelector.coarsestCover(index, view);
            lastPreloadIndex = index;
            lastPreloadView = view;
        }
        int limit = worker.getQueue().remainingCapacity()==0?0:Math.min(128,512-pendingJobs.size());
        if (limit == 0) return;
        // The last published cut is at most half a second old while stationary.
        // Recomputing the full octree for every GPU feedback request can consume
        // the entire render thread under continuous capture.
        if(selectedKeys!=preloadBootstrapSelected||coarseDiskCover!=preloadBootstrapCoarse) {
            var coverage=new HashMap<LodNodeKey,Long>();
            for(var node:selectedKeys){var key=node;while(key.level()<MAX_LEVEL){key=key.parent();coverage.merge(key,node.volumeSections(),Long::sum);}}
            var bootstrap=new HashSet<LodNodeKey>();
            for(var coarse:coarseDiskCover){
                boolean covered=false;for(var key=coarse;;key=key.parent()){
                    if(selectedKeys.contains(key)){covered=true;break;}if(key.level()==MAX_LEVEL)break;
                }
                if(!covered&&coverage.getOrDefault(coarse,0L)<coarse.volumeSections())bootstrap.add(coarse);
            }
            preloadBootstrap=Set.copyOf(bootstrap);
            var prospective=new HashSet<>(selectedKeys);prospective.addAll(bootstrap);
            preloadProspectiveVisible=Set.copyOf(prospective);
            preloadBootstrapSelected=selectedKeys;preloadBootstrapCoarse=coarseDiskCover;
        }
        var bootstrap=preloadBootstrap;
        var prospectiveVisible=preloadProspectiveVisible;
        // With the exact desired cut resident and no bootstrap gap, the remaining
        // ancestor hints are discarded below anyway. Avoid rebuilding that work.
        if(gpuRequests.isEmpty()&&bootstrap.isEmpty()&&allDesiredResident()) {
            preloadNoWorkSkips++;
            return;
        }
        boolean nonEmptyFull=residentNonEmpty>=config.maxResidentTiles(),emptyFull=resident.size()-residentNonEmpty>=MAX_EMPTY_RESIDENT_TILES;
        boolean bytesFull=residentBytes>=cpuBudget()*9/10,atCapacity=nonEmptyFull||emptyFull||bytesFull;
        double worst=Double.NEGATIVE_INFINITY;
        if(atCapacity){
            double worstNonEmpty=Double.NEGATIVE_INFINITY,worstEmpty=Double.NEGATIVE_INFINITY,worstAny=Double.NEGATIVE_INFINITY;
            for(var entry:resident.entrySet()){
                double score=retentionPriority(entry.getKey(),prospectiveVisible,view);worstAny=Math.max(worstAny,score);
                if(entry.getValue().mesh().quadCount()==0)worstEmpty=Math.max(worstEmpty,score);
                else worstNonEmpty=Math.max(worstNonEmpty,score);
            }
            worst=ResidencyAdmission.ceiling(nonEmptyFull,worstNonEmpty,emptyFull,worstEmpty,bytesFull,worstAny);
        }
        var candidates = new ArrayList<LodNodeKey>();
        var requests = new HashSet<>(streamingKeys);
        requests.addAll(bootstrap); requests.addAll(gpuRequests);
        boolean desiredResident=allDesiredResident();
        for (var key : requests) {
            if(desiredResident&&!desiredKeys.contains(key)){gpuRequests.remove(key);continue;}
            if (resident.containsKey(key)) { gpuRequests.remove(key); continue; }
            if (pendingJobs.contains(key) || failedLoads.contains(key) || budgetDeferred.contains(key) || debugAwaitingFeedback.contains(key) || session.versions.containsKey(key)) continue;
            if (pendingSections.contains(key)) continue;
            if (key.level() == 0 && pendingColumns.contains(ChunkPos.pack(key.x(), key.z()))) continue;
            // Apply the same priority at admission and eviction. Loading a far
            // bootstrap which would immediately evict itself creates an IO loop.
            if(atCapacity&&!ResidencyAdmission.allows(true,retentionPriority(key,prospectiveVisible,view),worst)){
                budgetDeferred.add(key);gpuRequests.remove(key);budgetDeferrals++;continue;
            }
            candidates.add(key);
        }
        candidates.sort(Comparator.comparingInt((LodNodeKey key) -> bootstrap.contains(key) ? 0 : gpuRequests.contains(key) ? 1 : 2)
                .thenComparingDouble(key -> key.distanceSquaredTo(view.x(), view.y(), view.z()))
                .thenComparing(Comparator.comparingInt(LodNodeKey::level).reversed()));
        var requested=List.copyOf(candidates.subList(0,Math.min(limit,candidates.size())));
        if(requested.isEmpty())return;
        var current=session;
        pendingJobs.addAll(requested);
        if(!submit(()->loadBatchJob(current,requested)))pendingJobs.removeAll(requested);
        else gpuRequests.removeAll(requested);
    }

    private void loadBatchJob(Session current,List<LodNodeKey> requested) {
        var loaded=new LinkedHashMap<LodNodeKey,VoxelTile>();
        var missing=new HashSet<LodNodeKey>();
        var failed=new HashSet<LodNodeKey>();
        for(var key:requested) {
            if(!wanted(current,key)){current.staleJobs.incrementAndGet();continue;}
            try {
                var tile=current.storage.load(key);
                if(!wanted(current,key)){current.staleJobs.incrementAndGet();continue;}
                if(tile.isEmpty())missing.add(key);
                else {validateBrickDimension(key,current);loaded.put(key,tile.get());}
            } catch(IOException|RuntimeException error) {
                failed.add(key);FarField.LOGGER.warn("FarField terrain load failed for {}",key,error);
            }
        }
        recordStorageStats(current);
        var invalidated=new HashSet<>(current.storage.drainInvalidatedKeys());
        invalidated.addAll(failed);invalidateVersions(current,invalidated);
        mesh(current,loaded,(built,error)->{
            if(session!=current)return;
            pendingJobs.removeAll(requested);
            built.forEach(this::putResident);
            if(error!=null){
                FarField.LOGGER.warn("FarField terrain mesh batch failed",error);
                for(var key:loaded.keySet())if(!built.containsKey(key))failed.add(key);
            }
            if(!invalidated.isEmpty())invalidateNodes(invalidated);
            failedLoads.addAll(failed);
            boolean removed=false;
            for(var key:missing)if(diskKeys.remove(key)){diskPriority.remove(key);removed=true;}
            if(removed)diskChanged();
        });
    }
    /** Called only by the serial I/O owner; immutable snapshots never access Minecraft here. */
    private static boolean wanted(Session current,LodNodeKey key){return !current.cancelled&&!current.diagnosticPaused&&current.window!=null&&current.window.includes(key);}
    private void mesh(Session current, Map<LodNodeKey,VoxelTile> tiles, BiConsumer<Map<LodNodeKey,RenderTile>,Throwable> done) {
        var admitted=new LinkedHashMap<LodNodeKey,VoxelTile>();
        tiles.forEach((key,tile)->{if(wanted(current,key))admitted.put(key,tile);else current.staleJobs.incrementAndGet();});
        if(admitted.isEmpty()){completions.add(()->done.accept(Map.of(),null));return;}
        long version=current.sequence.incrementAndGet();var keys=Set.copyOf(admitted.keySet());
        keys.forEach(key->current.versions.put(key,version));
        var groups=new ArrayList<Map<LodNodeKey,VoxelTile>>();var group=new LinkedHashMap<LodNodeKey,VoxelTile>();long bytes=0;
        for(var entry:admitted.entrySet()){
            long weight=snapshotBytes(entry.getValue());
            if(!group.isEmpty()&&(group.size()>=8||bytes+weight>meshBytes.limit())){groups.add(group);group=new LinkedHashMap<>();bytes=0;}
            group.put(entry.getKey(),entry.getValue());bytes+=weight;
        }
        if(!group.isEmpty())groups.add(group);
        var built=new ConcurrentHashMap<LodNodeKey,RenderTile>();var failure=new AtomicReference<Throwable>();var remaining=new AtomicInteger(groups.size());
        for(var part:groups){
            long weight=part.values().stream().mapToLong(TerrainCache::snapshotBytes).sum();
            try{meshBytes.acquire(weight);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("Interrupted mesh backpressure",interrupted);}
            meshWorker.execute(()->{
                try{
                    for(var entry:part.entrySet()){
                        if(!wanted(current,entry.getKey())||!Objects.equals(current.versions.get(entry.getKey()),version)){current.staleJobs.incrementAndGet();continue;}
                        current.meshJobs.incrementAndGet();built.put(entry.getKey(),build(entry.getKey(),entry.getValue()));
                    }
                }catch(Exception error){failure.compareAndSet(null,error);}
                finally{
                    meshBytes.release(weight);
                    if(remaining.decrementAndGet()==0)completions.add(()->{
                        built.keySet().removeIf(key->!wanted(current,key)||!Objects.equals(current.versions.get(key),version));
                        keys.forEach(key->current.versions.remove(key,version));done.accept(built,failure.get());
                    });
                }
            });
        }
    }
    private static long snapshotBytes(VoxelTile tile){return VoxelMemory.estimatedBytes(tile);}
    private static void invalidateVersions(Session current, Set<LodNodeKey> keys) { keys.forEach(current.versions::remove);if(current.scan!=null)current.scan.forget(keys); }
    private static void recordStorageStats(Session current) {
        var stats=new LinkedHashMap<String,Object>(current.storage.storageStats());
        stats.putAll(current.facts.database().storageStats());
        current.facts.storageStats().forEach((name,value)->stats.put("facts"+Character.toUpperCase(name.charAt(0))+name.substring(1),value));
        stats.putAll(Map.of("changedLeaves",current.changedLeaves,"ancestorPatches",current.storage.patchedOctants(),
                "storageReads",current.storage.payloadLoads(),"regionCommits",current.storage.committedBatches(),
                "decodedCacheBytes",current.storage.decodedCacheBytes(),"recoveredTailBytes",current.storage.recoveredTailBytes(),
                "captureBatches",current.captureBatches,"pendingRepairs",current.storage.pendingRepairCount()));
        current.ioStats=Map.copyOf(stats);
    }
    private void diskChanged() { diskIndex = null; diskRevision++; }
    private void addDiskKeys(Collection<LodNodeKey> keys) {
        if(window==null)return;boolean changed=false;
        for(var key:keys)if(window.includes(key)&&diskKeys.add(key)){diskPriority.add(key);changed=true;}
        while(diskKeys.size()>StreamingWindow.MAX_KNOWN_NODES){diskKeys.remove(diskPriority.pollLast());metadataOmitted++;}
        if(changed)diskChanged();
    }

    private void evict(Minecraft mc) {
        if ((withinCpuBudget()) || mc.player == null) return;
        var view = view(mc);
        var visible = residentCut(view).keys();
        var scored = new ArrayList<EvictionCandidate>(resident.size());
        int order = 0;
        for (var key : resident.keySet())
            scored.add(new EvictionCandidate(key, retentionPriority(key, visible, view), order++));
        var victims = new PriorityQueue<>(scored);
        while (!withinCpuBudget() && !victims.isEmpty()) {
            var key = victims.remove().key();
            boolean empty=resident.get(key).mesh().quadCount()==0;
            if(!ResidencyAdmission.relieves(empty,residentNonEmpty>config.maxResidentTiles(),
                    resident.size()-residentNonEmpty>MAX_EMPTY_RESIDENT_TILES,residentBytes>cpuBudget()))continue;
            removeResident(key);
            // This also handles a large mesh which crosses the byte cap from below
            // the preload watermark: feedback must not repeatedly reload its victim.
            budgetDeferred.add(key);gpuRequests.remove(key);budgetDeferrals++;
        }
    }

    private record EvictionCandidate(LodNodeKey key, double priority, int order)
            implements Comparable<EvictionCandidate> {
        @Override public int compareTo(EvictionCandidate other) {
            int score = Double.compare(other.priority, priority);
            return score != 0 ? score : Integer.compare(order, other.order);
        }
    }

    private double retentionPriority(LodNodeKey key, Set<LodNodeKey> visible, HierarchySelector.View view) {
        double distance = key.distanceSquaredTo(view.x(), view.y(), view.z());
        double paddedRadius = (view.distanceChunks() + (1 << MAX_LEVEL)) * 16.0;
        int rank;
        if (distance > paddedRadius * paddedRadius) rank = 4;
        // Current coverage and desired siblings compete by distance. Neither
        // every new child nor a just-loaded fallback should always lose to the other.
        else if (desiredKeys.contains(key) || visible.contains(key)) rank = 0;
        else if (streamingKeys.contains(key)) rank = 1;
        else rank = 3;
        return rank * 1.0e12 + distance;
    }

    private long cpuBudget() { return (long) config.maxCpuMemoryMiB() * 1024 * 1024; }
    private void putResident(LodNodeKey key, RenderTile tile) {
        if(session==null||!wanted(session,key))return;
        if(meshBytes(tile)>cpuBudget()){budgetDeferred.add(key);gpuRequests.remove(key);budgetDeferrals++;return;}
        budgetDeferred.remove(key);
        removeResident(key);
        resident.put(key, tile);
        if (residentIndex != null) residentIndex.add(key);
        residentBytes += meshBytes(tile);
        if (tile.mesh().quadCount() > 0) residentNonEmpty++;
    }
    private void removeResident(LodNodeKey key) {
        var previous = resident.remove(key);
        if (previous != null && residentIndex != null) residentIndex.remove(key);
        if (previous != null) { residentBytes -= meshBytes(previous); if (previous.mesh().quadCount() > 0) residentNonEmpty--; }
    }
    private void invalidateNodes(Set<LodNodeKey> keys) {
        var relevant = new HashSet<LodNodeKey>();
        for (var key : keys) {
            if (resident.containsKey(key) || diskKeys.contains(key)) relevant.add(key);
            removeResident(key); diskKeys.remove(key); if(diskPriority!=null)diskPriority.remove(key); failedLoads.remove(key);
            // Every drain path (scan, capture, import and load) must preserve the recovery request.
            if(session!=null&&!CACHE_REPLAY&&!session.diagnosticPaused&&key.level()==0
                    &&key.originBlockY()>=session.minY&&(long)key.originBlockY()+16<=(long)session.minY+session.height)
                retryRebake(session,key);
        }
        if (!relevant.isEmpty()) { budgetDeferred.clear();diskChanged(); renderer.invalidateNodes(relevant); }
    }
    private static long meshBytes(RenderTile tile) {return VoxelMemory.estimatedBytes(tile.mesh());}
    private int nonEmptyResidentCount() { return residentNonEmpty; }
    private boolean withinCpuBudget() {
        return nonEmptyResidentCount() <= config.maxResidentTiles() && resident.size()-residentNonEmpty <= MAX_EMPTY_RESIDENT_TILES && residentBytes <= cpuBudget();
    }
    private HierarchySelector.Index diskIndex() { if (diskIndex == null) diskIndex = new HierarchySelector.Index(diskKeys, MAX_LEVEL); return diskIndex; }
    private HierarchySelector.Index residentIndex() { if (residentIndex == null) residentIndex = new HierarchySelector.Index(resident.keySet(), MAX_LEVEL); return residentIndex; }
    private boolean allDesiredResident() {
        var index=residentIndex();
        if(feedbackCoverageKeys!=desiredKeys||feedbackCoverageResidentIndex!=index
                ||feedbackCoverageResidentRevision!=index.revision()) {
            feedbackCoverageKeys=desiredKeys;
            feedbackCoverageResidentIndex=index;
            feedbackCoverageResidentRevision=index.revision();
            feedbackCoverageComplete=resident.size()>=desiredKeys.size()
                    &&resident.keySet().containsAll(desiredKeys);
        }
        return feedbackCoverageComplete;
    }
    /** Cheap readiness check for the one-shot production load timing. */
    boolean fullViewReadyForTelemetry() {
        return enabled && session != null && indexReady && !desiredKeys.isEmpty()
                && allDesiredResident() && renderer.initialUploadComplete()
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
        try { selectMeasured(mc); }
        finally { PerformanceMetrics.end(PerformanceMetrics.Stage.SELECTION, start); }
    }

    private void selectMeasured(Minecraft mc) {
        var index = residentIndex();
        var view = view(mc);
        if(index==lastSelectedIndex&&index.revision()==lastSelectedResidentRevision
                &&view.equals(lastSelectedView)&&diskRevision==lastSelectedDiskRevision)return;
        var cut = residentCut(view);
        selectedKeys = cut.keys();
        submittedNodes = selectedKeys.size();
        submittedChunks = (int) Math.min(Integer.MAX_VALUE, selectedKeys.stream().mapToLong(LodNodeKey::volumeSections).sum());
        double radiusSquared = Math.pow(view.distanceChunks() * 16.0, 2);
        var ordered = new ArrayList<SelectionCandidate>(resident.size());
        for (var entry : resident.entrySet()) {
            var key = entry.getKey();
            if (rootOf(key).distanceSquaredTo(view.x(), view.y(), view.z()) <= radiusSquared)
                ordered.add(new SelectionCandidate(key, entry.getValue(), selectedKeys.contains(key) ? 0 : 1,
                        key.distanceSquaredTo(view.x(), view.y(), view.z())));
        }
        ordered.sort(Comparator.comparingInt(SelectionCandidate::rank)
                .thenComparing(Comparator.comparingInt((SelectionCandidate item) -> item.key().level()).reversed())
                .thenComparingDouble(SelectionCandidate::distance)
                .thenComparingInt(item -> item.key().x()).thenComparingInt(item -> item.key().y())
                .thenComparingInt(item -> item.key().z()));
        var candidates = ordered.stream().map(SelectionCandidate::tile).toList();
        if(visibleDiskRevision!=diskRevision){visibleDiskRevision=diskRevision;visibleDiskKeys=Set.copyOf(diskKeys);}
        renderer.setTiles(candidates, selectedKeys, visibleDiskKeys);
        lastSelectedIndex=index;
        lastSelectedView=view;
        lastSelectedResidentRevision=index.revision();
        lastSelectedDiskRevision=diskRevision;
    }

    private record SelectionCandidate(LodNodeKey key, RenderTile tile, int rank, double distance) {}
    private static LodNodeKey rootOf(LodNodeKey key) {
        int shift = MAX_LEVEL-key.level();
        return shift == 0 ? key : new LodNodeKey(MAX_LEVEL,key.x() >> shift,key.y() >> shift,key.z() >> shift);
    }
    private static boolean inViewRoot(LodNodeKey key, HierarchySelector.View view) {
        return rootOf(key).distanceSquaredTo(view.x(),view.y(),view.z()) <= Math.pow(view.distanceChunks()*16.0,2);
    }
    Map<String,Object> debugPipelineStats() {
        var result = new LinkedHashMap<String,Object>(); if(session!=null) { result.putAll(session.ioStats); result.put("meshJobs",session.meshJobs.get()); result.put("staleJobs",session.staleJobs.get()); }
        result.put("nonEmpty",residentNonEmpty);result.put("empty",resident.size()-residentNonEmpty);result.put("cpuBudgetBytes",cpuBudget());
        result.put("ioQueued",worker.getQueue().size());result.put("meshQueued",meshWorker.getQueue().size());
        result.put("cpuQueued",TerrainWorkExecutor.queued());result.put("cpuActive",TerrainWorkExecutor.active());
        result.put("unchangedCaptures",unchangedCaptures);result.put("backgroundBakes",backgroundBakes);result.put("compatibilityBakes",compatibilityBakes);
        result.put("bakeReady",readyBakes.size());result.put("preparingBake",activeBake!=null);
        result.put("inFlightSnapshots",session==null?0:session.inFlight.get());
        result.put("captureSnapshotBytes",captureBytes.used());result.put("meshSnapshotBytes",meshBytes.used());
        result.put("snapshotByteLimit",captureBytes.limit());result.put("indexPending",!indexReady||indexQueued);
        result.put("budgetDeferrals",budgetDeferrals);result.put("budgetDeferredNodes",budgetDeferred.size());
        result.put("knownNodes",diskKeys.size());result.put("knownNodeLimit",StreamingWindow.MAX_KNOWN_NODES);
        result.put("indexFailedRegions",indexFailedRegions);result.put("indexLastError",indexLastError);
        result.put("metadataOmitted",metadataOmitted);result.put("indexRegions",indexRegions);result.put("indexTotalRegions",indexTotalRegions);
        result.put("captureOmitted",captures.omitted());result.put("captureHistory",captures.historySize());
        result.put("residentNodes",resident.size());result.put("residentBytes",residentBytes);result.put("windowEpoch",windowEpoch);
        result.put("sectionCaptures",completedCaptures); result.put("gpuRequests",gpuRequestsReceived);
        result.put("gpuRequestsAlreadyResident",gpuRequestsAlreadyResident);
        result.put("gpuRequestsOutsideDesired",gpuRequestsOutsideDesired);
        result.put("preloadNoWorkSkips",preloadNoWorkSkips);
        result.put("pendingSections",pendingSections.size()); result.put("captureQueue",captures.size());
        result.put("clientWorkDebtNanos",clientWorkBudget.debtNanos());
        result.put("diskCacheBytes",diskUsage.bytes());result.put("diskBudgetBytes",DISK_BUDGET_BYTES);
        result.put("diskWritesPaused",diskUsage.overBudget());result.put("diskReclaimedBytes",diskUsage.reclaimedBytes());
        result.put("sourceSections",knownFactKeys.size());result.put("sourceWrites",session==null?0:session.sourceWrites);
        result.put("rebakedSections",rebakedSections);result.put("rebakePending",rebakeKeys.size()+pendingRebakes.size());
        result.put("factsIndexPending",!factsIndexReady||factsIndexQueued);
        result.put("cacheTier",cacheTier());result.put("hotSnapshotRoute",hotSnapshotRoute);
        result.put("hotSnapshotMissingAtRestore",hotSnapshotMissing);
        result.put("requiredNodesMissing",requiredNodesMissing());
        return Map.copyOf(result);
    }
    private int requiredNodesMissing() {
        if(!indexReady)return -1;
        int missing=0;
        for(var key:desiredKeys)if(!resident.containsKey(key))missing++;
        return missing;
    }
    private String cacheTier() {
        if(session==null)return "closed";
        if(!indexReady)return "indexing";
        if(!diskKeys.isEmpty())return requiredNodesMissing()==0
                ? hotSnapshotRoute.startsWith("hot-")?"hot-ready":"derived-ready"
                : "derived-streaming";
        if(!factsIndexReady)return "checking-facts";
        return knownFactKeys.isEmpty()?"uncaptured":"facts-only";
    }
    long debugNodeRevision(LodNodeKey key) { var tile=resident.get(key); return tile==null ? 0 : tile.mesh().contentHash(); }
    boolean debugEvictCpuNode(LodNodeKey key) {
        if (!diskKeys.contains(key) || pendingJobs.contains(key) || pendingSections.contains(key)) return false;
        removeResident(key); debugAwaitingFeedback.add(key); gpuRequests.remove(key);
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
        for (var key : resident.keySet().stream().filter(k -> k.level() == 0 && k.x() == x && k.z() == z)
                .sorted(Comparator.comparingInt(LodNodeKey::y)).toList()) hash = Long.rotateLeft(hash, 7) ^ resident.get(key).mesh().contentHash() ^ key.y();
        return hash;
    }
    long debugCompletedCaptures() { return completedCaptures; }
    LocalWorldImporter.Progress importProgress() { return !currentSession(Minecraft.getInstance()) || importer == null ? null : importer.progress(); }
    void cancelImport() { if(!Minecraft.getInstance().isSameThread())throw new IllegalStateException("Import cancellation requires client thread");if(currentSession(Minecraft.getInstance())&&importer!=null)importer.cancel(); }
    LocalWorldImporter.Progress debugImportProgress() { return importProgress(); }
    int debugDirtyChunks() { return captures.dirtyCount(); }
    Set<LodNodeKey> debugSelectedNodes() { return selectedKeys; }
    boolean debugTerrainIdle() {
        return session != null && indexReady && !indexQueued && pendingColumns.isEmpty() && pendingColumnChecks.isEmpty() && pendingSections.isEmpty() && pendingJobs.isEmpty() && completions.isEmpty()
                && factsIndexReady&&!factsIndexQueued&&rebakeKeys.isEmpty()&&pendingRebakes.isEmpty()&&readyBakes.isEmpty()&&activeBake==null
                &&session.inFlight.get()==0&&essentialIo.isEmpty()
                && worker.getActiveCount() == 0 && worker.getQueue().isEmpty() && meshWorker.getActiveCount() == 0 && meshWorker.getQueue().isEmpty();
    }
    private static RenderTile build(LodNodeKey key, VoxelTile tile) {
        long start = PerformanceMetrics.start();
        try { return new RenderTile(key, tile.minY(), TileMesher.quads(tile)); }
        finally { PerformanceMetrics.end(PerformanceMetrics.Stage.MESH, start); }
    }
    private boolean submit(Runnable job) {
        try { worker.execute(()->{
            try{job.run();}finally{
                Runnable required;
                while((required=essentialIo.poll())!=null){
                    try{required.run();}catch(Throwable failure){FarField.LOGGER.error("Required terrain completion failed",failure);}
                }
                var current=session;if(current!=null)publishStorageChanges(current);
                if(worker.getQueue().isEmpty())closeRetiredSessions();
            }
        }); return true; }
        catch (RejectedExecutionException ignored) { return false; }
    }
    /** Accepted CPU tasks must be able to settle even when the ordinary I/O queue is full. */
    private void submitEssential(Runnable job){
        essentialIo.add(job);
        submit(()->{}); // A full queue already has an owner which drains required work in finally.
    }
    /** Covers corruption discovered by metadata checks and failed scans as well as normal load/save paths. */
    private void publishStorageChanges(Session current){
        var invalidated=new HashSet<>(current.storage.drainInvalidatedKeys());var repaired=current.storage.drainRepairedKeys();
        if(invalidated.isEmpty()&&repaired.isEmpty())return;
        invalidated.addAll(repaired);invalidateVersions(current,invalidated);
        completions.add(()->{if(session==current){
            invalidateNodes(invalidated);addDiskKeys(repaired);
        }});
    }
    private void closeRetiredSessions(){
        int remaining=retiredSessions.size();Session retired;
        while(remaining-->0&&(retired=retiredSessions.poll())!=null){
            try{
                if(!retired.bufferedCaptures.isEmpty()){
                    var batch=new LinkedHashMap<>(retired.bufferedCaptures);retired.bufferedCaptures.clear();
                    try{captureJob(retired,batch);}finally{batch.values().forEach(value->value.owner().close());}
                }
            }catch(RuntimeException error){FarField.LOGGER.warn("Cannot save retired FarField captures",error);}
            // CPU work and queued main-thread completions still own this database generation.
            if(retired.inFlight.get()!=0){retiredSessions.add(retired);continue;}
            try{
                try{if(retired.scan!=null)retired.scan.close();}catch(IOException error){FarField.LOGGER.warn("Cannot close cache index",error);}
                if(retired.factsScan!=null)retired.factsScan.close();
                if(retired.hotData!=null){
                    try{HotTerrainSnapshot.write(retired.directory,Long.parseLong(retired.facts.revision()),
                            retired.storage.revision(),retired.hotData);}
                    catch(IOException|RuntimeException error){FarField.LOGGER.warn("Cannot save FarField hot terrain snapshot",error);}
                    finally{retired.hotData=null;}
                }
                try{retired.storage.close();retired.lease.touch();}catch(IOException error){FarField.LOGGER.warn("Cannot flush retired FarField cache",error);}
                finally{
                    try{retired.facts.close();}catch(IOException error){FarField.LOGGER.warn("Cannot close world database",error);}
                    try{retired.lease.close();}catch(IOException error){FarField.LOGGER.warn("Cannot release cache writer",error);}
                    try{retired.worldLease.touch();}catch(IOException error){FarField.LOGGER.warn("Cannot touch world facts access marker",error);}
                    try{retired.worldLease.close();}catch(IOException error){FarField.LOGGER.warn("Cannot release world facts writer",error);}
                }
            }finally{retiringSessions.decrementAndGet();}
        }
    }
    private void queueMaintenance(){
        var current=session;
        maintenanceQueued=submit(()->{
            try{
                if(current.cancelled)return;
                current.storage.maintenance();current.lease.touch();current.worldLease.touch();
            }catch(IOException error){FarField.LOGGER.warn("FarField cache maintenance deferred",error);}
            finally{
                var invalidated=new HashSet<>(current.storage.drainInvalidatedKeys());var repaired=current.storage.drainRepairedKeys();
                invalidated.addAll(repaired);
                invalidateVersions(current,invalidated);recordStorageStats(current);
                completions.add(()->{if(session==current){invalidateNodes(invalidated);addDiskKeys(repaired);}});
                completions.add(()->maintenanceQueued=false);
            }
        });
    }
    private void shutdown(){
        if(shuttingDown)return;shuttingDown=true;
        reset(null);TerrainWorkExecutor.shutdown();
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        try{
            // Drain callbacks while the CPU and I/O owners settle accepted tasks. Neither owner waits on the client.
            while(System.nanoTime()<deadline){
                drainCompletions();
                if(retiringSessions.get()==0&&TerrainWorkExecutor.active()==0&&TerrainWorkExecutor.queued()==0&&essentialIo.isEmpty())break;
                Thread.sleep(2);
            }
            worker.shutdown();
            long remaining=Math.max(0,deadline-System.nanoTime());
            if(!worker.awaitTermination(remaining,TimeUnit.NANOSECONDS)||retiringSessions.get()!=0)
                FarField.LOGGER.warn("FarField shutdown timed out; unsaved accepted snapshots need recapture");
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();worker.shutdown();}
        meshWorker.shutdown();retentionWorker.shutdownNow();
    }

    FarFieldConfig config() {
        return new FarFieldConfig(config.distanceChunks(), config.maxResidentTiles(), config.maxCpuMemoryMiB(),
                config.sectionsPerTick(), config.refreshSeconds(), enabled, config.captureEnabled(),
                config.ssaoEnabled(), config.ssaoStrength(), config.gpuBudgetMiB(), config.lodPixels(),config.preferOit());
    }

    void applyConfig(FarFieldConfig next) {
        boolean wasCapturing = config.captureEnabled();
        lastSelectedView = null;
        config = next;budgetDeferred.clear();
        enabled = next.enabled();
        var mc = Minecraft.getInstance();
        renderer.setRenderDistanceBlocks(next.effectiveDistanceChunks(mc.options.getEffectiveRenderDistance()) * 16);
        renderer.setSsao(next.ssaoEnabled(), next.ssaoStrength());
        renderer.setGpuBudgetMiB(next.gpuBudgetMiB());
        renderer.setLodPixels(next.lodPixels());
        if (!enabled) { renderer.clear(); selectedKeys = Set.of(); submittedNodes = submittedChunks = 0; }
        if (!next.captureEnabled()) captures.clearPending();
        else if (!wasCapturing && !CACHE_REPLAY) for (long key : loaded) enqueueColumn(key,false);
        if (session != null && !session.diagnosticPaused && mc.level == session.level && mc.player != null) {
            refreshWindow(mc); evict(mc);
            if (enabled) { preload(mc); select(mc); }
        }
    }

    private LocalWorldImporter.SinkResult importTile(Session current, CapturedTerrain captured, Consumer<Throwable> completion) {
        VoxelTile tile=captured.tile();
        if (session != current) return LocalWorldImporter.SinkResult.SKIPPED;
        long packed = ChunkPos.pack(tile.chunkX(), tile.chunkZ());
        // A live column always wins, even while capture is paused. Partial old caches are only filled, never overwritten.
        if (loaded.contains(packed) || Boolean.TRUE.equals(importColumnKnown.get(packed)) || columnKnown(tile.chunkX(), tile.chunkZ(), current)) return LocalWorldImporter.SinkResult.SKIPPED;
        if (!indexReady || pendingColumns.contains(packed) || worker.getQueue().remainingCapacity() < 4) return LocalWorldImporter.SinkResult.RETRY;
        if(!importColumnKnown.containsKey(packed)){
            if(pendingColumnChecks.add(packed)){
                if(!submit(()->{
                    boolean known=true;try{
                        for(var facts:captured.facts())if(!current.facts.contains(facts.key())){known=false;break;}
                    }
                    catch(IOException ignored){/* Actual accepted write reports a corrupt source cache explicitly. */}
                    boolean result=known;completions.add(()->{if(session==current){pendingColumnChecks.remove(packed);importColumnKnown.put(packed,result);}});
                }))pendingColumnChecks.remove(packed);
            }
            return LocalWorldImporter.SinkResult.RETRY;
        }
        long bytes=snapshotBytes(captured);
        if(bytes>captureBytes.limit())throw new IllegalArgumentException("Imported column facts exceed the snapshot memory budget");
        if(!captureBytes.tryAcquire(bytes))return LocalWorldImporter.SinkResult.RETRY;
        pendingColumns.add(packed);
        if (!submit(() -> {try{importJob(current, packed, captured, completion);}finally{captureBytes.release(bytes);}})) { captureBytes.release(bytes);pendingColumns.remove(packed); return LocalWorldImporter.SinkResult.RETRY; }
        return LocalWorldImporter.SinkResult.ACCEPTED;
    }
    private boolean columnKnown(int x, int z, Session current) {
        int first = current.minY >> 4, last = (current.minY + current.height) >> 4;
        for (int y = first; y < last; y++) if (!diskKeys.contains(new LodNodeKey(0, x, y, z))) return false;
        return true;
    }
    private void importJob(Session current, long packed, CapturedTerrain captured, Consumer<Throwable> completion) {
        var tile=captured.tile();var accepted=new ArrayList<WorldSectionFacts>();
        try {
            if(diskUsage.overBudget())throw new IOException("FarField disk quota reached; increase farfield.diskBudgetMiB or reset an unused cache");
            validateColumnDimension(tile, current);
            for(var facts:captured.facts())if(!current.facts.contains(facts.key()))accepted.add(facts);
            Map<LodNodeKey,VoxelTile> changed=Map.of();
            if(!accepted.isEmpty()){
                var sourceChanges=current.facts.saveBatch(accepted);current.sourceWrites+=sourceChanges.size();
                current.storage.invalidateSourceChanges(sourceChanges);
                var leaves=accepted.stream().map(facts->tile.sliceY(facts.key().y()*16-tile.minY(),16)).toList();
                changed=current.storage.updateBricks(leaves);
            }
            var invalidated = current.storage.drainInvalidatedKeys();
            completions.add(() -> { if (session == current) invalidateNodes(invalidated); });
            invalidateVersions(current,invalidated); recordStorageStats(current);
            var changedKeys=Set.copyOf(changed.keySet());
            completions.add(() -> { if(session==current) { addDiskKeys(changedKeys);rebakeKeys.removeAll(changedKeys);addSourceKeys(accepted.stream().map(WorldSectionFacts::key).toList()); } });
            mesh(current,changed,(built,error) -> {
                if (session == current) {
                    pendingColumns.remove(packed); importColumnKnown.put(packed,true); built.forEach(this::putResident); failedLoads.removeAll(built.keySet());
                }
                completion.accept(error);
            });
        } catch (Exception error) {
            FarField.LOGGER.warn("Cannot import FarField column {}", packed, error);
            if(!accepted.isEmpty()){
                try{current.storage.discardSourceLeaves(accepted.stream().map(WorldSectionFacts::key).toList());}catch(IOException cleanup){error.addSuppressed(cleanup);}
                completions.add(()->accepted.forEach(facts->retryRebake(current,facts.key())));
            }
            var invalidated = current.storage.drainInvalidatedKeys();
            invalidateVersions(current,invalidated);
            Set<LodNodeKey> recovered = Set.of();
            try { recovered = recoveryKeys(current); }
            catch (IOException indexFailure) { error.addSuppressed(indexFailure); }
            Set<LodNodeKey> committed = recovered;
            recordStorageStats(current);
            completions.add(() -> {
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
                            + " | loaded=" + loaded.size() + " cachedNodes=" + resident.size() + " diskNodes=" + diskKeys.size()
                            + " selectedNodes=" + submittedNodes + " coveredBricks=" + submittedChunks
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
                    if (!enabled) { renderer.clear(); selectedKeys = Set.of(); submittedNodes = submittedChunks = 0; }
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
                .then(Commands.literal("metrics").executes(context -> {
                    context.getSource().sendSuccess(() -> Component.literal(PerformanceMetrics.enabled()
                            ? PerformanceMetrics.snapshot().toString() : "Start with -Dfarfield.metrics=true to enable timings"), false);
                    return 1;
                })));
    }
    private static final class Session {
        final ClientLevel level; final Path directory; final HierarchyStorage storage; final int minY,height; final String resourceSignature;
        final CacheWriterLease lease,worldLease;
        final WorldFactsStorage facts;final DerivedCacheState derived;final TerrainRebaker rebaker;
        WorldFactsStorage.WindowScan factsScan;long factsScanEpoch=-1;
        volatile long sourceWrites;
        final LinkedHashMap<LodNodeKey,CapturedSection> bufferedCaptures=new LinkedHashMap<>();
        long firstBufferedTick,captureBatches;
        final AtomicInteger inFlight=new AtomicInteger();
        final AtomicLong sequence=new AtomicLong(), meshJobs=new AtomicLong(), staleJobs=new AtomicLong();
        volatile StreamingWindow window; volatile long epoch; volatile boolean cancelled,diagnosticPaused;
        HotTerrainSnapshot.Data hotData;
        HierarchyStorage.WindowScan scan;long scanEpoch=-1;
        final ConcurrentHashMap<LodNodeKey,Long> versions=new ConcurrentHashMap<>();
        volatile Map<String,Object> ioStats=Map.of(); long changedLeaves;
        Session(ClientLevel level,Path directory,HierarchyStorage storage,int minY,int height,String resourceSignature,CacheWriterLease lease,
                CacheWriterLease worldLease,WorldFactsStorage facts,DerivedCacheState derived) {
            this.level=level;this.directory=directory;this.storage=storage;this.minY=minY;this.height=height;this.resourceSignature=resourceSignature;
            this.lease=lease;this.worldLease=worldLease;this.facts=facts;this.derived=derived;this.rebaker=new TerrainRebaker(level);
        }
    }
}
