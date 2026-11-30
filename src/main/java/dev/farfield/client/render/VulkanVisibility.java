package dev.farfield.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.*;
import dev.farfield.FarField;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.mixin.FrontendDeviceAccessor;
import dev.farfield.mixin.VulkanDeviceAccessor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.Shaderc;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/** Pinned adapter using the game's device, graphics queue, submission ordering and fences. */
final class VulkanVisibility implements AutoCloseable {
    static final int SOLID_DISCARD = 0, SOLID_ALWAYS = 1, SOLID_DECOR_CULL = 2,
            SOLID_COMPACT_CUTOUT = 3, SOLID_SUBTERRANEAN = 4,
            SOLID_SUBTERRANEAN_CUTOUT = 5, SOLID_SUBTERRANEAN_TRANSLUCENT = 6,
            SOLID_COMPACT_TRANSLUCENT = 7, SOLID_DECOR_CULL_WATER = 8;

    record Candidate(LodNodeKey key, int vertexCount, int firstVertex, int instance,
                     int batch, int batchFirst, int batchCapacity, int errorCode,
                     dev.farfield.diagnostics.SourceTimeline.Receipt sourceReceipt,
                     OpaqueFaceGroups faces, int packedBounds, int solidMode) {
        Candidate(LodNodeKey key, int vertices, int first, int instance, int batch, int batchFirst, int capacity,
                  int error, dev.farfield.diagnostics.SourceTimeline.Receipt receipt, OpaqueFaceGroups faces, int packedBounds,
                  boolean discardFreeSolid) {
            this(key, vertices, first, instance, batch, batchFirst, capacity, error, receipt, faces, packedBounds,
                    discardFreeSolid ? SOLID_ALWAYS : SOLID_DISCARD);
        }
        Candidate(LodNodeKey key, int vertices, int first, int instance, int batch, int batchFirst, int capacity,
                  int error, dev.farfield.diagnostics.SourceTimeline.Receipt receipt, OpaqueFaceGroups faces, int packedBounds) {
            this(key, vertices, first, instance, batch, batchFirst, capacity, error, receipt, faces, packedBounds, SOLID_DISCARD);
        }
        Candidate(LodNodeKey key, int vertices, int first, int instance, int batch, int batchFirst, int capacity,
                  int error, dev.farfield.diagnostics.SourceTimeline.Receipt receipt, OpaqueFaceGroups faces) {
            this(key, vertices, first, instance, batch, batchFirst, capacity, error, receipt, faces, 0, SOLID_DISCARD);
        }
        Candidate(LodNodeKey key, int vertices, int first, int instance, int batch, int batchFirst, int capacity,
                  int error, dev.farfield.diagnostics.SourceTimeline.Receipt receipt) {
            this(key, vertices, first, instance, batch, batchFirst, capacity, error, receipt, null, 0, SOLID_DISCARD);
        }
        Candidate(LodNodeKey key, int vertices, int first, int instance, int batch, int batchFirst, int capacity) {
            this(key, vertices, first, instance, batch, batchFirst, capacity, 0, null, null, 0, SOLID_DISCARD);
        }
    }
    record Counts(long tested, long frustumRejected, long occlusionRejected, long visible,
                  long selectedNodes, long selectedCoarse, long hierarchyRejected, long completeParents) {}
    static final class Frame {
        final Slot slot;
        final int count, nodeCount, batches;
        final double cameraX, cameraY, cameraZ;
        final int visibleDistanceBlocks, nativeRenderDistanceChunks;
        final float zoomFactor, decorCullPx, distantFadeMs;
        final boolean transitionsEnabled, orderedCommandsRequired, cullSubterranean, classicCompactEnabled;
        final int serial,timeMillis;
        final long sceneEpoch;
        final VulkanGpuTimings.Ticket timing;
        boolean dispatched, finalStage, cached, shadowTimed, postTimed,orderedIndexed,orderedCompacted,orderedClassicSplit,progressiveRefresh,feedbackWritten,drawFeedbackWritten,tableUploaded;
        int orderedCount;
        /** Set by the renderer before dispatch: this frame draws its first-stage cut without a prepass. */
        boolean singleStage;
        /**
         * Set by the renderer before dispatch: the first stage draws only nodes that passed their last own-depth test
         * and a late stage culls the rest against the depth those draws wrote. lateDrawn: this frame has late commands
         * to draw (also on reuse of such a frame); drawLate routes drawCount to them while the renderer draws that set.
         */
        boolean temporal,lateDrawn,drawLate;
        NativeBuffer indexedCommands,indexedLate,indexedDiscard,indexedDiscardLate,indexedSplitCounts,indexedCutout,indexedCutoutLate,indexedCutoutCounts,softDraws,softLate,softCounts;
        boolean splitIndexed, packMesh, nativeSolidMesh, packComputeRaster, nativeComputeRaster, lateFoldedThisDraw, useShortIndices;
        Frame(Slot slot, int count, int nodeCount, int batches, double x, double y, double z,
              boolean transitionsEnabled,boolean orderedCommandsRequired,int serial,int timeMillis,
              long sceneEpoch,boolean cached,int visibleDistanceBlocks,int nativeRenderDistanceChunks,
              float zoomFactor,float decorCullPx,float distantFadeMs,boolean cullSubterranean,boolean classicCompactEnabled) {
            this.slot=slot; this.count=count; this.nodeCount=nodeCount; this.batches=batches;
            cameraX=x; cameraY=y; cameraZ=z;
            this.visibleDistanceBlocks=visibleDistanceBlocks;
            this.nativeRenderDistanceChunks=nativeRenderDistanceChunks;
            this.zoomFactor=zoomFactor; this.decorCullPx=decorCullPx; this.distantFadeMs=distantFadeMs;
            this.transitionsEnabled=transitionsEnabled;this.orderedCommandsRequired=orderedCommandsRequired;
            this.cullSubterranean=cullSubterranean;
            this.classicCompactEnabled=classicCompactEnabled;
            this.serial=serial;this.timeMillis=timeMillis;
            this.sceneEpoch=sceneEpoch;this.cached=cached;
            timing=slot.timing;
        }
        GpuBuffer commands() { return slot.commands; }
        GpuBuffer orderedCommands() { return slot.ordered; }
        GpuBuffer sortedCommands() { return slot.sorted; }
        GpuBuffer transitions(){return slot.transitions;}
        VulkanGpuTimings.Ticket timing(){return timing;}
    }
    static final int REQUEST_CAPACITY = 16384;
    private static final int STAT_BYTES = 80, QUEUE_LEVELS = GpuHierarchy.ROOT_LEVEL + 2;
    private Set<LodNodeKey> recentlyDrawn=Set.of();
    /** farfield.drawnUnion (measurement only): every node drawn since start, for drawn-per-level counts. */
    private static final boolean DRAWN_UNION=Boolean.getBoolean("farfield.drawnUnion");
    private final HashSet<LodNodeKey> drawnUnion=new HashSet<>();
    private static String byLevel(Collection<LodNodeKey> keys){int[] n=new int[8];for(var k:keys)if(k.level()>=0&&k.level()<8)n[k.level()]++;return Arrays.toString(n);}
    private final TableImage image=new TableImage();
    private NativeBuffer gpuNodes,gpuCandidates,gpuParts,gpuRoots,gpuQueue;
    private int gpuNodeCapacity,gpuCandidateCapacity,gpuPartCapacity,gpuRootCapacity,gpuQueueCapacity,gpuRootCount;
    private static final long UPLOAD_STAGING_KEEP_MAX=8L*1024*1024;
    static final int MIN_WARM_SLOTS = 2;
    static final long SLOT_IDLE_RECLAIM_NANOS = Math.max(0L, Long.getLong("farfield.visSlotIdleReclaimSec", 15L)) * 1_000_000_000L;
    static final long MODE_IDLE_RECLAIM_NANOS = Math.max(0L, Long.getLong("farfield.visModeIdleReclaimSec", 5L)) * 1_000_000_000L;
    private long gpuTableVersion=-1;
    private boolean gpuTableFull=true;
    private final BitSet gpuDirtyNodes=new BitSet(),gpuDirtyCandidates=new BitSet(),gpuDirtyParts=new BitSet(),gpuDirtyRoots=new BitSet();
    private int[] spanTarget=new int[64],spanSrcWord=new int[64],spanStagingWord=new int[64],spanWords=new int[64];
    private boolean pendingTableCopy;
    private Slot pendingUploadSlot;
    private NativeBuffer pendingOldNodes,pendingOldCandidates,pendingOldParts,pendingOldRoots;
    private int pendingS1,pendingS2,pendingS3,pendingSpanCount,pendingTotalWords;
    private void invalidateSharedTables(){
        image.invalidate();gpuTableFull=true;gpuTableVersion=-1;adaptiveKnownStep=-1;
        gpuDirtyNodes.clear();gpuDirtyCandidates.clear();gpuDirtyParts.clear();gpuDirtyRoots.clear();
    }
    /** Disk membership changes applied per frame (farfield.knownStep, 0 = all at once). */
    private static int knownStep(){return Integer.getInteger("farfield.knownStep",dev.farfield.client.ExecutionDefaults.GPU_DRIVEN?512:(dev.farfield.PipelineOptions.enabledByDefault("farfield.server.localFastStream")?4096:512));}
    /** A larger disk-membership gap is a catch-up (join, teleport, cache reopen) and steps at up to 2x adaptive cap. */
    private static final int KNOWN_CATCH_UP=8192;
    private boolean knownLagging;
    private int adaptiveKnownStep=-1;
    private long knownStepFrames;
    static int nextAdaptiveKnownStep(int currentStep,int baseStep,long topologyNanos,boolean lagging){
        if(baseStep<=0)return 0;
        int cur=(currentStep<=0||currentStep>baseStep)?baseStep:currentStep;
        if(!lagging)return cur;
        if(topologyNanos>2_500_000L)return Math.max(128,cur/2);
        if(topologyNanos<1_000_000L&&cur<baseStep)return Math.min(baseStep,cur+Math.max(64,cur/2));
        return cur;
    }
    static final boolean ASYNC_TOPOLOGY = !"false".equalsIgnoreCase(System.getProperty("farfield.asyncTopology"));
    private boolean topologyInitialized;
    private int appliedNodeSpan,appliedNodeCount;
    private List<Candidate> appliedCandidates=List.of();
    private Set<LodNodeKey> appliedKnown=Set.of();
    private SceneSet<LodNodeKey> appliedTerminalEmpty=SceneSet.empty(),appliedUnderlay=SceneSet.empty();
    private PersistentEmptyMap appliedEmpty=PersistentEmptyMap.EMPTY;
    private long appliedResidentRevision=-1;
    private boolean appliedKnownLagging;
    private long asyncTopoRuns,asyncTopoNonBlock,asyncTopoWaits,asyncTopoWaitNanos,asyncTopoWorkerNanos,asyncTopoApplyNanos;
    private final TopologyWorker topologyWorker = ASYNC_TOPOLOGY ? new TopologyWorker() : null;
    private final BitSet scratchApplyNodes=new BitSet(),scratchApplyIdentity=new BitSet(),scratchApplyCands=new BitSet(),scratchApplyParts=new BitSet(),scratchApplyRoots=new BitSet();

    /** Diagnostic: hierarchy updates over 5 ms and the node records they rewrote. */
    private long topologyUpdateMaxNanos,topologySlowUpdates,topologySlowNodes,topologySlowMaxNodes;
    private static final String[] PREP_BREAKDOWN_NAMES={"poll","knownStep","topologyUpdate","candidateDiff","slotEnsure","tableUpload","syncSubmitted","timingBegin"};
    private final long[] prepBreakdownNanos=new long[PREP_BREAKDOWN_NAMES.length];
    private final long[] prepBreakdownMaxNanos=new long[PREP_BREAKDOWN_NAMES.length];
    private final BitSet scratchChangedCandidates=new BitSet();
    private void recordPrepBreakdown(int idx,long elapsed){
        prepBreakdownNanos[idx]+=elapsed;
        if(elapsed>prepBreakdownMaxNanos[idx])prepBreakdownMaxNanos[idx]=elapsed;
    }
    private Map<String,Object> prepareBreakdownSnapshot(){
        var map=new LinkedHashMap<String,Object>();
        for(int i=0;i<PREP_BREAKDOWN_NAMES.length;i++){
            map.put(PREP_BREAKDOWN_NAMES[i]+"TotalMs",prepBreakdownNanos[i]/1e6);
            map.put(PREP_BREAKDOWN_NAMES[i]+"MaxMs",prepBreakdownMaxNanos[i]/1e6);
        }
        return map;
    }
    String sessionPrepSummary(){
        var sb=new StringBuilder(256);
        sb.append("prepMs=[");
        for(int i=0;i<PREP_BREAKDOWN_NAMES.length;i++){
            if(i>0)sb.append(", ");
            sb.append(PREP_BREAKDOWN_NAMES[i]).append('=')
              .append(String.format(java.util.Locale.ROOT,"%.1f",prepBreakdownNanos[i]/1e6))
              .append(" (max=").append(String.format(java.util.Locale.ROOT,"%.2f",prepBreakdownMaxNanos[i]/1e6)).append(')');
        }
        sb.append("], reuseMiss[slot=").append(reuseMissSlot)
          .append(", handoff=").append(reuseMissHandoff)
          .append(", refresh=").append(reuseMissRefresh)
          .append(", viewport=").append(reuseMissViewport)
          .append("], tables[rebuilds=").append(tableRebuilds)
          .append(", topoUploads=").append(topologyUploads)
          .append(", fullUploads=").append(fullTableUploads)
          .append(", partialUploads=").append(partialTableUploads)
          .append(", uploadMiB=").append(String.format(java.util.Locale.ROOT,"%.1f",tableUploadBytes/(1024.0*1024.0)))
          .append(", dirtyNodes=").append(dirtyNodeRecords)
          .append(", dirtyCandidates=").append(dirtyCandidateRecords)
          .append(", dirtyParts=").append(dirtyPartRecords)
          .append("], slowTopo[count=").append(topologySlowUpdates)
          .append(", nodes=").append(topologySlowNodes)
          .append(", maxNodes=").append(topologySlowMaxNodes)
          .append(", maxMs=").append(String.format(java.util.Locale.ROOT,"%.2f",topologyUpdateMaxNanos/1e6))
          .append(", adaptiveKnownStep=").append(adaptiveKnownStep).append(']');
        if (ASYNC_TOPOLOGY) {
            sb.append(", asyncTopo[runs=").append(asyncTopoRuns)
              .append(", nonBlock=").append(asyncTopoNonBlock)
              .append(", waits=").append(asyncTopoWaits)
              .append(", waitMs=").append(String.format(java.util.Locale.ROOT,"%.1f",asyncTopoWaitNanos/1e6))
              .append(", applyMs=").append(String.format(java.util.Locale.ROOT,"%.1f",asyncTopoApplyNanos/1e6))
              .append(", workerMs=").append(String.format(java.util.Locale.ROOT,"%.1f",asyncTopoWorkerNanos/1e6)).append(']');
        }
        return sb.toString();
    }
    private long drawFeedbackTotal,firstStageQuads,finalStageQuads,lateStageQuads,lateStages;
    private long lastDrawFeedback;
    Set<LodNodeKey> recentlyDrawn(){return recentlyDrawn;}
    private String sectionTimelineReport(){var player=net.minecraft.client.Minecraft.getInstance().player;int cx=player==null?0:player.chunkPosition().x(),cz=player==null?0:player.chunkPosition().z();return dev.farfield.diagnostics.SectionTimeline.report(recentlyDrawn,cx,cz).toString();}
    private String drawnUnionByLevel(){synchronized(drawnUnion){return byLevel(drawnUnion)+" total "+drawnUnion.size();}}
    private final VulkanDevice device;
    private final VulkanCommandEncoder encoder;
    private final ComputePipeline hizPipeline, traversalPipeline, orderedGatherPipeline, orderedCompactPipeline, softExpandPipeline, softExpandPipeline32;
    private final VulkanGpuTimings timings;
    private final VulkanSubmission submissions;
    private final boolean bdaEnabled;
    private final boolean subgroupBallot;
    private VulkanMeshShader meshShader;
    private VulkanAsyncCompute asyncCompute;
    private VulkanVisibilityBuffer visBuffer;
    private VulkanNativeSoftRaster nativeSoftRaster;
    private VulkanQuadIndexing quadIndexing;
    private boolean quadIndexingEnabled,quadIndexingFailed,indexableCandidates,shortIndexableCandidates;
    private final SceneEligibility<Candidate> indexEligibility=new SceneEligibility<>();
    private final SceneEligibility<Candidate> shortIndexEligibility=new SceneEligibility<>();
    private long indexedDraws;
    void setQuadIndexingEnabled(boolean enabled){quadIndexingEnabled=enabled;}
    private final long sampler;
    private final boolean indirectCount;
    private final int maxDrawsPerBatch;
    // Keep enough independent tables for a deep graphics queue without falling
    // back to thousands of CPU submissions while earlier frames are in flight.
    private final Slot[] slots=new Slot[6];
    private final PackedNodeRequestQueue feedback = new PackedNodeRequestQueue(REQUEST_CAPACITY);
    private NativeBuffer pyramid;
    private NativeBuffer history,visibility;
    private int historyCapacity,frameSerial;
    private boolean resetHistory=true;
    private final long clockOrigin=System.nanoTime();
    private boolean transitionsEnabled=true;
    private final boolean diagnosticsEnabled=Boolean.getBoolean("farfield.gpuDiagnostics");
    private final boolean fusedHiZ=Boolean.parseBoolean(System.getProperty("farfield.fusedHiZ","true"));
    private int width,height,levels;
    private Frame currentFrame;
    private List<Candidate> cachedCandidates=List.of();
    private Set<LodNodeKey> cachedKnown=Set.of();
    private SceneSet<LodNodeKey> cachedTerminalEmpty=SceneSet.empty(),cachedUnderlay=SceneSet.empty();
    private PersistentEmptyMap cachedEmpty=PersistentEmptyMap.EMPTY;
    private long cachedInputRevision=-1,cachedResidentRevision=-1;
    private GpuHierarchy.Persistent topology;
    private long tableVersion,topologyUploads,tableRebuilds,dispatches,frames,twoStageFrames,indirectCountDraws;
    private long fullTableUploads,partialTableUploads,tableUploadBytes,dirtyNodeRecords,dirtyCandidateRecords,dirtyPartRecords;
    private long visitedNodes,requestedNodes,readbackRequests,compactedCommands,lodHizRejected;
    private long lastReclaimCheckNanos,lastPackMeshUsedNanos,lastSoftTilesUsedNanos,lastOrderedUsedNanos;
    private long idleSlotsReclaimed,modeBuffersReclaimed;
    private long activeHandoffs,handoffsStarted,hysteresisHolds,throttledRequests;
    private long slotStarvations,reentrantFallbacks;
    private static final long HANDOFF_REFRESH_INTERVAL_NANOS = 33_333_333L;
    private long lastFullDispatchNanos,lastHandoffRefreshNs,cachedFrames,streamingActiveUntil,progressiveRefreshes,cachedCutRefinements;
    private long reuseMissSlot,reuseMissHandoff,reuseMissRefresh,reuseMissViewport;
    private long orderedCompactions, orderedGatherDispatches, orderedGatherCopyCalls, orderedIndexUploads, orderedIndexBytes,orderedGatherReuses;
    private final GpuHierarchy.Changes scratchHierarchyChanges=new GpuHierarchy.Changes(new BitSet(),new BitSet(),new BitSet());
    private final it.unimi.dsi.fastutil.longs.LongArrayList scratchStepDiskAdded=new it.unimi.dsi.fastutil.longs.LongArrayList(1024);
    private final it.unimi.dsi.fastutil.longs.LongArrayList scratchStepDiskRemoved=new it.unimi.dsi.fastutil.longs.LongArrayList(256);
    private final ArrayList<LodNodeKey> scratchStepDiskOverflow=new ArrayList<>();
    private final int[] statScratch=new int[STAT_BYTES/4];
    private Counts counts=new Counts(0,0,0,0,0,0,0,0);
    private String preparationFailure="";
    private boolean failedNodeStructure;
    private List<Candidate> failedCandidates=List.of();
    private Set<LodNodeKey> failedReady=Set.of(),failedKnown=Set.of();
    private PersistentEmptyMap failedEmpty=PersistentEmptyMap.EMPTY;
    private boolean closed;
    static final long MOTION_KNOWN_STEP_INTERVAL_NANOS = Math.max(0L, Long.getLong("farfield.motionKnownStepMs", 16L)) * 1_000_000L;
    static final long STATIONARY_KNOWN_STEP_INTERVAL_NANOS = Math.max(0L, Long.getLong("farfield.stationaryKnownStepMs", 0L)) * 1_000_000L;
    private boolean motionActive;
    private boolean catchUpBurstActive;
    private long lastKnownStepNanos;
    void setMotionActive(boolean active) { this.motionActive = active; }
    void setCatchUpBurstActive(boolean active) { this.catchUpBurstActive = active; }
    static boolean shouldSkipFencePoll(boolean allowSyscall, long submitIndex, long completedSubmitIndex) {
        return !allowSyscall && submitIndex >= 0L && completedSubmitIndex >= 0L && completedSubmitIndex < submitIndex;
    }
    static boolean shouldSkipFencePoll(boolean allowSyscall, long submitIndex, long completedSubmitIndex,
                                       long pendingThreshold) {
        if (submitIndex >= 0L && submitIndex >= pendingThreshold) return true;
        return shouldSkipFencePoll(allowSyscall, submitIndex, completedSubmitIndex);
    }
    static boolean shouldRunKnownStep(boolean firstTopology, boolean motionActive, boolean knownChanged,
                                      boolean otherChanged, long nowNanos, long lastKnownStepNanos,
                                      long motionIntervalNanos) {
        if (!knownChanged) return false;
        if (firstTopology || !motionActive || motionIntervalNanos <= 0L || lastKnownStepNanos == 0L) return true;
        long elapsed = nowNanos - lastKnownStepNanos;
        return otherChanged ? elapsed >= (motionIntervalNanos / 3L) : elapsed >= motionIntervalNanos;
    }
    static boolean shouldRunKnownStep(boolean firstTopology, boolean motionActive, boolean catchUpBurst,
                                      boolean knownChanged, boolean otherChanged, long nowNanos,
                                      long lastKnownStepNanos, long motionIntervalNanos,
                                      long stationaryIntervalNanos) {
        if (!knownChanged) return false;
        if (firstTopology || lastKnownStepNanos == 0L) return true;
        if (motionActive) {
            if (motionIntervalNanos <= 0L) return true;
            long elapsed = nowNanos - lastKnownStepNanos;
            return otherChanged ? elapsed >= (motionIntervalNanos / 3L) : elapsed >= motionIntervalNanos;
        }
        if (otherChanged || catchUpBurst || stationaryIntervalNanos <= 0L) return true;
        return (nowNanos - lastKnownStepNanos) >= stationaryIntervalNanos;
    }
    private float screenPixels=Math.max(8,Math.min(512,Float.parseFloat(System.getProperty("farfield.lodPixels","64"))));
    void setScreenPixels(int pixels) {
        float next=Math.clamp(pixels,8,512);
        if(screenPixels!=next){screenPixels=next;invalidateCachedFrames();}
    }
    private void invalidateCachedFrames(){for(Slot slot:slots)if(slot!=null){slot.cachedSceneEpoch=-1;slot.cachedPackMesh=false;}}

    static VulkanVisibility create() {
        if (!(RenderSystem.getDevice() instanceof FrontendDeviceAccessor access)
                || !(access.farfield$backend() instanceof VulkanDevice device)) return null;
        var features=device.getDeviceInfo().features();
        if (!features.drawIndirect() || !features.nonZeroFirstInstance()) return null;
        try(MemoryStack stack=MemoryStack.stackPush()) {
            var count=stack.ints(0);
            vkGetPhysicalDeviceQueueFamilyProperties(device.vkDevice().getPhysicalDevice(),count,null);
            var properties=VkQueueFamilyProperties.calloc(count.get(0),stack);
            vkGetPhysicalDeviceQueueFamilyProperties(device.vkDevice().getPhysicalDevice(),count,properties);
            if((properties.get(device.graphicsQueue().queueFamilyIndex()).queueFlags()&VK_QUEUE_COMPUTE_BIT)==0) return null;
        }
        return new VulkanVisibility(device);
    }
    private VulkanVisibility(VulkanDevice device) {
        this.device=device;
        encoder=device.createCommandEncoder();
        int drawLimit=device.getDeviceInfo().limits().maxDrawIndirectDrawCount();
        maxDrawsPerBatch=maxDrawsPerBatch(drawLimit);
        indirectCount=drawLimit!=0 && ((VulkanDeviceAccessor)device).farfield$enabledFeatures().contains(VulkanIndirectCount.FEATURE);
        bdaEnabled=VulkanBda.isEnabled(device);
        subgroupBallot=supportsComputeSubgroupBallot(device);
        ComputePipeline hi=null,traverse=null,gather=null,compact=null,softExpand=null,softExpand32=null;
        long createdSampler=0;
        try {
            hi=new ComputePipeline(device,fusedHiZ?"hiz_fused.comp":"hiz.comp",new int[]{VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},32);
            // Bindings 0-15 of traverse.comp; 14 is per-node visible-last flags, 15 is draw sort keys.
            int[] types=new int[16]; Arrays.fill(types,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
            types[10]=types[11]=VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
            traverse=subgroupBallot
                    ?new ComputePipeline(device,"traverse.comp",types,112,"FARFIELD_SUBGROUP_BALLOT")
                    :new ComputePipeline(device,"traverse.comp",types,112);
            gather=new ComputePipeline(device,"gather_ordered.comp",new int[]{VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                    VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},8);
            int[] compactTypes=new int[5];Arrays.fill(compactTypes,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
            compact=new ComputePipeline(device,"compact_ordered.comp",compactTypes,16);
            int[] softTypes=new int[4];Arrays.fill(softTypes,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
            softExpand=new ComputePipeline(device,"soft_expand_indirect.comp",softTypes,16,"QUADS_PER_SOFT_TILE=64");
            softExpand32=new ComputePipeline(device,"soft_expand_indirect.comp",softTypes,16,"QUADS_PER_SOFT_TILE=32");
            try(MemoryStack stack=MemoryStack.stackPush()) {
                var info=VkSamplerCreateInfo.calloc(stack).sType$Default().magFilter(VK_FILTER_NEAREST).minFilter(VK_FILTER_NEAREST)
                        .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST).addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                        .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0);
                var output=stack.mallocLong(1);
                check(vkCreateSampler(device.vkDevice(),info,null,output),"create depth sampler"); createdSampler=output.get(0);
            }
        } catch(RuntimeException|Error failure) {
            if(hi!=null) hi.destroy(); if(traverse!=null) traverse.destroy(); if(gather!=null) gather.destroy(); if(compact!=null) compact.destroy();
            if(softExpand!=null) softExpand.destroy();
            if(softExpand32!=null) softExpand32.destroy();
            if(createdSampler!=0) vkDestroySampler(device.vkDevice(),createdSampler,null);
            throw failure;
        }
        hizPipeline=hi; traversalPipeline=traverse; orderedGatherPipeline=gather; orderedCompactPipeline=compact; softExpandPipeline=softExpand; softExpandPipeline32=softExpand32; sampler=createdSampler;
        timings=VulkanGpuTimings.create(device,slots.length);
        submissions=VulkanSubmission.create(device,indirectCount,maxDrawsPerBatch);
        meshShader=VulkanMeshShader.create(device,indirectCount,maxDrawsPerBatch);
        asyncCompute=VulkanAsyncCompute.createIfSupported(device);
        visBuffer=(bdaEnabled&&indirectCount&&!Boolean.getBoolean("farfield.disableVisBuffer"))
                ?new VulkanVisibilityBuffer(device,meshShader,asyncCompute,indirectCount,bdaEnabled):null;
        nativeSoftRaster=new VulkanNativeSoftRaster(device,encoder,asyncCompute,indirectCount,bdaEnabled,subgroupBallot);
        FarField.LOGGER.info("FarField persistent GPU tree attached to native queue {}: indirectCount={}, screenPixels={}, bda={}, atomicInt64={}, subgroupBallot={}, meshShader={} ({}), visBuffer={}, computeRaster={}, nativeSoftRaster={}",
                device.graphicsQueue().queueFamilyIndex(),indirectCount,screenPixels,bdaEnabled,VulkanBda.isAtomicInt64Enabled(device),subgroupBallot,meshShader!=null,meshShader==null?"off":meshShader.mode(),visBuffer!=null,visBuffer!=null&&visBuffer.computeRasterCapable(),nativeSoftRaster.isActive());
    }

    private static boolean supportsComputeSubgroupBallot(VulkanDevice device) {
        if (Boolean.getBoolean("farfield.disableSubgroupBallot")) return false;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var subgroup = VkPhysicalDeviceSubgroupProperties.calloc(stack).sType$Default();
            var props2 = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(subgroup.address());
            vkGetPhysicalDeviceProperties2(device.vkDevice().getPhysicalDevice(), props2);
            int requiredOps = VK_SUBGROUP_FEATURE_BASIC_BIT | VK_SUBGROUP_FEATURE_BALLOT_BIT;
            return subgroup.subgroupSize() >= 4
                    && (subgroup.supportedStages() & VK_SHADER_STAGE_COMPUTE_BIT) != 0
                    && (subgroup.supportedOperations() & requiredOps) == requiredOps;
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }
    Frame prepare(List<Candidate> candidates,Set<LodNodeKey> ready,Set<LodNodeKey> known,SceneSet<LodNodeKey> terminalEmpty,SceneSet<LodNodeKey> underlay,int batches,
                   SceneMap<LodNodeKey,List<Integer>> owners,
                   long inputRevision,long residentRevision,double cameraX,double cameraY,double cameraZ,
                   boolean orderedCommandsRequired,long sceneEpoch,int targetWidth,int targetHeight,
                   boolean allowReuse,int visibleDistanceBlocks) {
        return prepare(candidates,ready,PersistentEmptyMap.EMPTY,known,terminalEmpty,underlay,batches,owners,inputRevision,residentRevision,
                cameraX,cameraY,cameraZ,orderedCommandsRequired,sceneEpoch,targetWidth,targetHeight,allowReuse,visibleDistanceBlocks,-1);
    }
    Frame prepare(List<Candidate> candidates,Set<LodNodeKey> ready,PersistentEmptyMap emptyReady,Set<LodNodeKey> known,
                   SceneSet<LodNodeKey> underlay,int batches,SceneMap<LodNodeKey,List<Integer>> owners,
                   long inputRevision,long residentRevision,double cameraX,double cameraY,double cameraZ,
                   boolean orderedCommandsRequired,long sceneEpoch,int targetWidth,int targetHeight,
                   boolean allowReuse,int visibleDistanceBlocks) {
        return prepare(candidates,ready,emptyReady,known,SceneSet.empty(),underlay,batches,owners,inputRevision,residentRevision,
                cameraX,cameraY,cameraZ,orderedCommandsRequired,sceneEpoch,targetWidth,targetHeight,allowReuse,visibleDistanceBlocks,-1);
    }
    Frame prepare(List<Candidate> candidates,Set<LodNodeKey> ready,PersistentEmptyMap emptyReady,Set<LodNodeKey> known,
                   SceneSet<LodNodeKey> underlay,int batches,SceneMap<LodNodeKey,List<Integer>> owners,
                   long inputRevision,long residentRevision,double cameraX,double cameraY,double cameraZ,
                   boolean orderedCommandsRequired,long sceneEpoch,int targetWidth,int targetHeight,
                   boolean allowReuse,int visibleDistanceBlocks,int nativeRenderDistanceChunks) {
        return prepare(candidates,ready,emptyReady,known,SceneSet.empty(),underlay,batches,owners,inputRevision,residentRevision,
                cameraX,cameraY,cameraZ,orderedCommandsRequired,sceneEpoch,targetWidth,targetHeight,allowReuse,visibleDistanceBlocks,nativeRenderDistanceChunks);
    }
    Frame prepare(List<Candidate> candidates,Set<LodNodeKey> ready,PersistentEmptyMap emptyReady,Set<LodNodeKey> known,SceneSet<LodNodeKey> terminalEmpty,SceneSet<LodNodeKey> underlay,int batches,
                   SceneMap<LodNodeKey,List<Integer>> owners,
                   long inputRevision,long residentRevision,double cameraX,double cameraY,double cameraZ,
                   boolean orderedCommandsRequired,long sceneEpoch,int targetWidth,int targetHeight,
                   boolean allowReuse,int visibleDistanceBlocks,int nativeRenderDistanceChunks) {
        return prepare(candidates,ready,emptyReady,known,terminalEmpty,underlay,batches,owners,inputRevision,residentRevision,
                cameraX,cameraY,cameraZ,orderedCommandsRequired,sceneEpoch,targetWidth,targetHeight,allowReuse,
                visibleDistanceBlocks,nativeRenderDistanceChunks,1.0f);
    }
    Frame prepare(List<Candidate> candidates,Set<LodNodeKey> ready,PersistentEmptyMap emptyReady,Set<LodNodeKey> known,SceneSet<LodNodeKey> terminalEmpty,SceneSet<LodNodeKey> underlay,int batches,
                   SceneMap<LodNodeKey,List<Integer>> owners,
                   long inputRevision,long residentRevision,double cameraX,double cameraY,double cameraZ,
                   boolean orderedCommandsRequired,long sceneEpoch,int targetWidth,int targetHeight,
                   boolean allowReuse,int visibleDistanceBlocks,int nativeRenderDistanceChunks,float zoomFactor) {
        return prepare(candidates,ready,emptyReady,known,terminalEmpty,underlay,batches,owners,inputRevision,residentRevision,
                cameraX,cameraY,cameraZ,orderedCommandsRequired,sceneEpoch,targetWidth,targetHeight,allowReuse,
                visibleDistanceBlocks,nativeRenderDistanceChunks,zoomFactor,false);
    }
    Frame prepare(List<Candidate> candidates,Set<LodNodeKey> ready,PersistentEmptyMap emptyReady,Set<LodNodeKey> known,SceneSet<LodNodeKey> terminalEmpty,SceneSet<LodNodeKey> underlay,int batches,
                   SceneMap<LodNodeKey,List<Integer>> owners,
                   long inputRevision,long residentRevision,double cameraX,double cameraY,double cameraZ,
                   boolean orderedCommandsRequired,long sceneEpoch,int targetWidth,int targetHeight,
                   boolean allowReuse,int visibleDistanceBlocks,int nativeRenderDistanceChunks,float zoomFactor,boolean cullSubterranean) {
        if(!preparationFailure.isEmpty() && failedReady.equals(ready) && failedEmpty==emptyReady && failedKnown.equals(known)
                && (failedNodeStructure || failedCandidates.equals(candidates))) return null;
        try {
            Frame frame=prepareInternal(candidates,ready,emptyReady,known,terminalEmpty,underlay,batches,owners,inputRevision,residentRevision,
                    cameraX,cameraY,cameraZ,orderedCommandsRequired,sceneEpoch,targetWidth,targetHeight,allowReuse,
                    visibleDistanceBlocks,nativeRenderDistanceChunks,zoomFactor,cullSubterranean);
            if(frame!=null) preparationFailure="";
            return frame;
        } catch(RuntimeException failure) {
            // An unsupported table size/allocation must not crash terrain rendering or
            // rebuild/log the same rejected scene each frame. Retry only a new structure.
            preparationFailure=failure.toString(); failedReady=Set.copyOf(ready); failedEmpty=emptyReady; failedKnown=PersistentKeySet.copyOf(known);
            failedNodeStructure=failure instanceof IllegalArgumentException && failure.getMessage()!=null
                    && failure.getMessage().startsWith("GPU node table exceeds");
            failedCandidates=candidates; topology=null; currentFrame=null;resetHistory=true;
            topologyInitialized=false; appliedNodeSpan=0; appliedNodeCount=0;
            appliedCandidates=List.of(); appliedEmpty=PersistentEmptyMap.EMPTY; appliedTerminalEmpty=SceneSet.empty(); appliedUnderlay=SceneSet.empty(); appliedKnown=Set.of();
            appliedResidentRevision=-1; appliedKnownLagging=false;
            if(topologyWorker!=null) topologyWorker.reset();
            cachedEmpty=PersistentEmptyMap.EMPTY; cachedTerminalEmpty=SceneSet.empty(); cachedUnderlay=SceneSet.empty(); cachedKnown=Set.of();
            for(Slot slot:slots) if(slot!=null) slot.fullSubmittedUpload=true;
            clearPendingTableUpload();
            invalidateSharedTables();
            gpuRootCount=0;
            for(int i=0;i<slots.length;i++) if(slots[i]!=null && slots[i].fence==null) {
                if(quadIndexing!=null){quadIndexing.remove(slots[i]);quadIndexing.remove(slots[i].lateKey);}
                slots[i].close(); slots[i]=null;
            }
            FarField.LOGGER.warn("FarField GPU table unavailable for this scene; retaining CPU coverage: {}",preparationFailure);
            return null;
        }
    }

    void primeTopology(HotGpuTopology prepared,Set<LodNodeKey> ready,Set<LodNodeKey> known,
                       long residentRevision) {
        primeTopology(prepared,ready,PersistentEmptyMap.EMPTY,known,residentRevision);
    }
    void primeTopology(HotGpuTopology prepared,Set<LodNodeKey> ready,PersistentEmptyMap empty,Set<LodNodeKey> known,
                       long residentRevision) {
        if(topology!=null||topologyInitialized||prepared==null)return;
        boolean exact=prepared.matches(ready,empty,known);
        if(!exact&&(!prepared.ready().isEmpty()||!prepared.empty().isEmpty()))return;
        if(topologyWorker!=null) {
            TopologyResult primed=topologyWorker.prime(prepared.topology(),exact?known:prepared.known(),exact?empty:prepared.empty(),exact?residentRevision:Long.MIN_VALUE,!exact);
            applyTopologyResult(primed);
            resetHistory=true;
            return;
        }
        topology=prepared.topology();topologyInitialized=true;
        appliedNodeSpan=topology.nodeSpan();appliedNodeCount=topology.nodeCount();
        resetHistory=true;invalidateSharedTables();
        knownLagging=!exact;
        cachedKnown=exact?known:prepared.known();
        cachedEmpty=exact?empty:prepared.empty();
        cachedResidentRevision=exact?residentRevision:Long.MIN_VALUE;
        appliedKnown=cachedKnown;appliedEmpty=cachedEmpty;appliedResidentRevision=cachedResidentRevision;appliedKnownLagging=knownLagging;
        tableRebuilds++;
        tableVersion++;
    }
    void kickAsyncTopology(List<Candidate> candidates,Set<LodNodeKey> ready,PersistentEmptyMap emptyReady,Set<LodNodeKey> known,
                           SceneSet<LodNodeKey> terminalEmpty,SceneSet<LodNodeKey> underlay,SceneMap<LodNodeKey,List<Integer>> owners,long residentRevision) {
        if(closed||topologyWorker==null||candidates.isEmpty()||!preparationFailure.isEmpty()) return;
        drainCompletedTopology();
        boolean urgentParts=!topologyInitialized||appliedCandidates!=candidates;
        boolean needWork=urgentParts||appliedResidentRevision!=residentRevision
                ||appliedEmpty!=emptyReady||appliedTerminalEmpty!=terminalEmpty||appliedUnderlay!=underlay
                ||appliedKnown!=known||appliedKnownLagging;
        if(!needWork) return;
        topologyWorker.trySubmit(new TopologyTask(
                candidates,SceneSet.copyOf(ready),emptyReady,known,terminalEmpty,underlay,owners,
                residentRevision,motionActive,catchUpBurstActive,urgentParts&&topologyInitialized,knownStep(),System.nanoTime()));
    }
    private boolean drainCompletedTopology() {
        if(topologyWorker==null) return false;
        TopologyResult result=topologyWorker.pollCompleted();
        if(result==null) return false;
        applyTopologyResult(result);
        return true;
    }
    private void applyTopologyResult(TopologyResult r) {
        if(r==null) return;
        if(r.failure!=null) throw r.failure;
        long applyStart=System.nanoTime();
        asyncTopoRuns++;
        asyncTopoWorkerNanos+=r.totalWorkerNanos;
        topologyUpdateMaxNanos=Math.max(topologyUpdateMaxNanos,r.topologyNanos);
        adaptiveKnownStep=r.adaptiveKnownStep;
        if(r.slowTopo){topologySlowUpdates++;topologySlowNodes+=r.slowTopoNodes;topologySlowMaxNodes=Math.max(topologySlowMaxNodes,r.slowTopoNodes);}
        if(r.fullReset){
            tableRebuilds++;
            invalidateSharedTables();
        }
        BitSet applyNodes=scratchApplyNodes,applyIdentity=scratchApplyIdentity,applyCands=scratchApplyCands,applyParts=scratchApplyParts,applyRoots=scratchApplyRoots;
        applyNodes.clear();applyIdentity.clear();applyCands.clear();applyParts.clear();applyRoots.clear();
        image.applyDelta(r,applyNodes,applyCands,applyParts,applyRoots,applyIdentity);
        boolean anyDelta=!applyNodes.isEmpty()||!applyCands.isEmpty()||!applyParts.isEmpty()||!applyRoots.isEmpty();
        if(anyDelta||r.fullReset) {
            for(Slot pending:slots) if(pending!=null) pending.markSubmitted(applyIdentity,applyCands);
            if(!applyNodes.isEmpty())gpuDirtyNodes.or(applyNodes);
            if(!applyParts.isEmpty())gpuDirtyParts.or(applyParts);
            if(!applyRoots.isEmpty())gpuDirtyRoots.or(applyRoots);
            if(!applyCands.isEmpty())gpuDirtyCandidates.or(applyCands);
            tableVersion++;
            image.version=tableVersion;
        } else {
            image.version=tableVersion;
        }
        topologyInitialized=true;
        appliedNodeSpan=r.nodeSpan;
        appliedNodeCount=r.nodeCount;
        appliedCandidates=r.appliedCandidates;
        appliedKnown=r.appliedKnown;
        appliedEmpty=r.appliedEmpty;
        appliedTerminalEmpty=r.appliedTerminalEmpty;
        appliedUnderlay=r.appliedUnderlay;
        appliedResidentRevision=r.appliedResidentRevision;
        appliedKnownLagging=r.knownLagging;
        cachedCandidates=r.appliedCandidates;
        cachedKnown=r.appliedKnown;
        cachedEmpty=r.appliedEmpty;
        cachedTerminalEmpty=r.appliedTerminalEmpty;
        cachedUnderlay=r.appliedUnderlay;
        cachedResidentRevision=r.appliedResidentRevision;
        knownLagging=r.knownLagging;
        long applyElapsed=System.nanoTime()-applyStart;
        asyncTopoApplyNanos+=applyElapsed;
        recordPrepBreakdown(2,applyElapsed);
    }
    private Frame prepareInternal(List<Candidate> candidates,Set<LodNodeKey> ready,PersistentEmptyMap emptyReady,Set<LodNodeKey> known,SceneSet<LodNodeKey> terminalEmpty,SceneSet<LodNodeKey> underlay,int batches,
                   SceneMap<LodNodeKey,List<Integer>> owners,
                   long inputRevision,long residentRevision,double cameraX,double cameraY,double cameraZ,
                   boolean orderedCommandsRequired,long sceneEpoch,int targetWidth,int targetHeight,
                   boolean allowReuse,int visibleDistanceBlocks,int nativeRenderDistanceChunks,float zoomFactor,boolean cullSubterranean) {
        if(closed || candidates.isEmpty()) return null;
        if(currentFrame!=null) { reentrantFallbacks++; return null; }
        long now=System.nanoTime();
        boolean periodicSyscall=((frameSerial&3)==0);
        poll(periodicSyscall);
        recordPrepBreakdown(0,System.nanoTime()-now);
        if(topologyWorker!=null) {
            drainCompletedTopology();
            boolean urgentParts=!topologyInitialized || appliedCandidates!=candidates;
            if(urgentParts) {
                if(topologyWorker.isBusy()||topologyWorker.hasCompleted()) {
                    long waitStart=System.nanoTime();
                    TopologyResult inFlight=topologyWorker.awaitAndDrain();
                    long waitElapsed=System.nanoTime()-waitStart;
                    if(inFlight!=null) {
                        asyncTopoWaits++;
                        asyncTopoWaitNanos+=waitElapsed;
                        recordPrepBreakdown(2,waitElapsed);
                        applyTopologyResult(inFlight);
                    }
                }
                if(!topologyInitialized || appliedCandidates!=candidates) {
                    long waitStart=System.nanoTime();
                    TopologyResult urgentResult=topologyWorker.submitAndAwait(new TopologyTask(
                            candidates,SceneSet.copyOf(ready),emptyReady,known,terminalEmpty,underlay,owners,
                            residentRevision,motionActive,catchUpBurstActive,topologyInitialized,knownStep(),now));
                    long waitElapsed=System.nanoTime()-waitStart;
                    asyncTopoWaits++;
                    asyncTopoWaitNanos+=waitElapsed;
                    recordPrepBreakdown(2,waitElapsed);
                    applyTopologyResult(urgentResult);
                }
            }
            if(appliedKnown!=known || appliedKnownLagging || appliedResidentRevision!=residentRevision
                    || appliedEmpty!=emptyReady || appliedTerminalEmpty!=terminalEmpty || appliedUnderlay!=underlay) {
                boolean kicked=topologyWorker.trySubmit(new TopologyTask(
                        candidates,SceneSet.copyOf(ready),emptyReady,known,terminalEmpty,underlay,owners,
                        residentRevision,motionActive,catchUpBurstActive,false,knownStep(),now));
                if(kicked && !urgentParts) asyncTopoNonBlock++;
            } else if(!urgentParts) {
                asyncTopoNonBlock++;
            }
        } else {
        // Camera movement changes push constants, never persistent node/candidate tables.
        // The renderer revisions cover immutable input, resident membership and geometry.
        // Camera-only frames update push constants without scanning every node and part.
        boolean firstTopology=topology==null;
        boolean readyChanged=firstTopology || cachedResidentRevision!=residentRevision;
        // The published disk set and candidate list are immutable. Their identity
        // survives unrelated cut revisions, so those large tables need no scan.
        boolean knownChanged=firstTopology || cachedKnown!=known || knownLagging;
        boolean partsChanged=firstTopology || cachedCandidates!=candidates;
        boolean emptyChanged=firstTopology || cachedEmpty!=emptyReady || cachedTerminalEmpty!=terminalEmpty || cachedUnderlay!=underlay;
        boolean otherChanged=readyChanged || partsChanged || emptyChanged;
        boolean runKnownStep=shouldRunKnownStep(firstTopology, motionActive, catchUpBurstActive,
                knownChanged, otherChanged, now, lastKnownStepNanos,
                MOTION_KNOWN_STEP_INTERVAL_NANOS, STATIONARY_KNOWN_STEP_INTERVAL_NANOS);
        if(otherChanged || runKnownStep) {
            if(firstTopology) { topology=GpuHierarchy.Persistent.forLiveScene(); tableRebuilds++; invalidateSharedTables(); }
            long ksStart=System.nanoTime();
            int baseStep=runKnownStep?knownStep():0;
            if(baseStep>0&&catchUpBurstActive&&!motionActive){
                baseStep=Math.max(baseStep,2048);
            }
            PersistentKeySet knownStep;
            scratchStepDiskAdded.clear();
            scratchStepDiskRemoved.clear();
            scratchStepDiskOverflow.clear();
            boolean usedSteppedDelta=!runKnownStep;
            if(!runKnownStep){
                knownStep=topology.known();
            }else{
                lastKnownStepNanos=now;
                var knownTarget=PersistentKeySet.copyOf(known);knownStep=knownTarget;
                // Adaptive budgeted stepping keeps disk-only known-key catch-up under ~2.5 ms/frame while ready geometry stays immediate.
                if(baseStep>0){
                    if(adaptiveKnownStep<=0||adaptiveKnownStep>baseStep)adaptiveKnownStep=baseStep;
                    int gap=Math.abs(knownTarget.size()-topology.known().size());
                    int limit=(firstTopology||gap>KNOWN_CATCH_UP)?Math.min(adaptiveKnownStep*2,baseStep*2):adaptiveKnownStep;
                    if(motionActive&&!firstTopology)limit=Math.min(limit,512);
                    if(knownTarget!=topology.known()){
                        knownStep=topology.known().stepToward(knownTarget,limit,
                                (pk,present)->{if(present)scratchStepDiskAdded.add(pk);else scratchStepDiskRemoved.add(pk);},
                                (key,present)->scratchStepDiskOverflow.add(key));
                        usedSteppedDelta=true;
                    }
                }
                knownLagging=knownStep!=knownTarget;if(knownLagging)knownStepFrames++;
            }
            long topologyStarted=System.nanoTime();
            recordPrepBreakdown(1,topologyStarted-ksStart);
            var changes=usedSteppedDelta
                    ?topology.updateIntoWithDiskDelta(SceneSet.copyOf(ready),emptyReady,knownStep,
                            scratchStepDiskAdded.elements(),scratchStepDiskAdded.size(),
                            scratchStepDiskRemoved.elements(),scratchStepDiskRemoved.size(),
                            scratchStepDiskOverflow,owners,scratchHierarchyChanges)
                    :topology.updateInto(SceneSet.copyOf(ready),emptyReady,knownStep,owners,scratchHierarchyChanges);
            if(scratchStepDiskAdded.size()>32768)scratchStepDiskAdded.trim(4096);
            if(scratchStepDiskRemoved.size()>32768)scratchStepDiskRemoved.trim(4096);
            scratchStepDiskAdded.clear();scratchStepDiskRemoved.clear();scratchStepDiskOverflow.clear();
            cachedEmpty=emptyReady;
            long topologyNanos=System.nanoTime()-topologyStarted;topologyUpdateMaxNanos=Math.max(topologyUpdateMaxNanos,topologyNanos);
            if(baseStep>0)adaptiveKnownStep=nextAdaptiveKnownStep(adaptiveKnownStep,baseStep,topologyNanos,knownLagging);
            if(topologyNanos>=5_000_000L){topologySlowUpdates++;topologySlowNodes+=changes.nodes().cardinality();
                topologySlowMaxNodes=Math.max(topologySlowMaxNodes,changes.nodes().cardinality());}
            if(cachedTerminalEmpty!=terminalEmpty){topology.terminalEmpty(terminalEmpty,changes);cachedTerminalEmpty=terminalEmpty;}
            if(cachedUnderlay!=underlay){topology.underlay(underlay,changes);cachedUnderlay=underlay;}
            long candStart=System.nanoTime();
            recordPrepBreakdown(2,candStart-topologyStarted);
            BitSet changedCandidates=scratchChangedCandidates;
            changedCandidates.clear();
            if(partsChanged) {
                if(candidates instanceof SceneList<Candidate> scene)scene.changesFrom(cachedCandidates,changedCandidates::set);
                else for(int i=0;i<candidates.size();i++)
                    if(i>=cachedCandidates.size() || !java.util.Objects.equals(candidates.get(i),cachedCandidates.get(i))) changedCandidates.set(i);
                for(int i=changedCandidates.nextSetBit(0);i>=0;i=changedCandidates.nextSetBit(i+1)){
                    Candidate c=i<candidates.size()?candidates.get(i):null;
                    if(c!=null) {
                        topology.error(c.key(),c.errorCode(),changes);
                        topology.tightBounds(c.key(),c.packedBounds(),changes);
                    }
                }
            }
            if(!changes.empty() || !changedCandidates.isEmpty()) {
                BitSet changedNodes=changes.nodes(),changedIdentity=changes.identityNodes(),changedParts=changes.parts(),changedRoots=changes.roots();
                for(Slot pending:slots) if(pending!=null) pending.markSubmitted(changedIdentity,changedCandidates);
                image.mark(changes,changedCandidates);
                if(!changedNodes.isEmpty())gpuDirtyNodes.or(changedNodes);
                if(!changedParts.isEmpty())gpuDirtyParts.or(changedParts);
                if(!changedRoots.isEmpty())gpuDirtyRoots.or(changedRoots);
                if(!changedCandidates.isEmpty())gpuDirtyCandidates.or(changedCandidates);
                tableVersion++;
            }
            if(partsChanged)cachedCandidates=candidates;
            if(runKnownStep)cachedKnown=known;
            appliedNodeSpan=topology.nodeSpan();appliedNodeCount=topology.nodeCount();topologyInitialized=true;
            recordPrepBreakdown(3,System.nanoTime()-candStart);
        }
        }
        cachedInputRevision=inputRevision; if(topologyWorker==null) cachedResidentRevision=residentRevision;
        int curNodeSpan=topologyWorker!=null?appliedNodeSpan:topology.nodeSpan();
        long slotStart=System.nanoTime();
        int slotIndex = selectReusableSlot(allowReuse, sceneEpoch, periodicSyscall);
        Slot slot = slotIndex >= 0 ? slots[slotIndex] : null;
        if(slot==null) { recordPrepBreakdown(4,System.nanoTime()-slotStart); slotStarvations++; return null; } // no host wait: complete CPU fallback
        slot.lastUsedNanos = now;
        boolean nativeWorld=ShaderPackBridge.nativeWorldFrame();
        boolean wantComputeRaster=nativeWorld&&packComputeRasterActive();
        boolean wantNativeSoft=!nativeWorld&&!Boolean.getBoolean("farfield.legacyInlineSsao")&&nativeSoftRasterActive();
        boolean wantSplitMesh=meshShader!=null&&bdaEnabled&&(nativeWorld?meshShader.packActive():meshShader.nativeSolidActive());
        boolean wantSoftTiles=wantComputeRaster||wantNativeSoft;
        if(wantSplitMesh)lastPackMeshUsedNanos=now;
        if(wantSoftTiles)lastSoftTilesUsedNanos=now;
        if(orderedCommandsRequired)lastOrderedUsedNanos=now;
        reclaimIdleSlotsAndModeBuffers(now,slot,wantSplitMesh,wantSoftTiles,orderedCommandsRequired);
        slot.ensure(candidates.size(),curNodeSpan,batches);
        if(orderedCommandsRequired)slot.ensureOrderedSource();
        if(slot.submission!=null)slot.submission.used=false;
        long slotEnsureAcc=System.nanoTime()-slotStart;
        boolean tableUploaded=false;
        if(gpuTableVersion!=tableVersion||gpuNodes==null) {
            long upStart=System.nanoTime();
            if(image.version!=tableVersion){
                if(topology==null) throw new IllegalStateException("TableImage version mismatch without synchronous topology");
                image.update(topology,cachedCandidates);image.version=tableVersion;
            }
            tableUploaded=uploadSharedTables(slot);
            gpuTableVersion=tableVersion;
            gpuRootCount=image.rootCount;
            recordPrepBreakdown(5,System.nanoTime()-upStart);
        }
        if(slot.version!=tableVersion) {
            long syncStart=System.nanoTime();
            if(image.version!=tableVersion){
                if(topology==null) throw new IllegalStateException("TableImage version mismatch without synchronous topology");
                image.update(topology,cachedCandidates);image.version=tableVersion;
            }
            slot.syncSubmitted(image);
            slot.version=tableVersion;slot.cachedSceneEpoch=-1;slot.cachedPackMesh=false;
            recordPrepBreakdown(6,System.nanoTime()-syncStart);
        }
        long histStart=System.nanoTime();
        ensureHistory(curNodeSpan);
        ensureSharedQueue(curNodeSpan);
        slotEnsureAcc+=System.nanoTime()-histStart;
        long tbFrameStart=System.nanoTime();
        slot.timing=timings==null?null:timings.beginFrame(slotIndex);
        long qiStart=System.nanoTime();
        long timingAcc=qiStart-tbFrameStart;
        NativeBuffer indexed=null,indexedLate=null,indexedDiscard=null,indexedDiscardLate=null,indexedSplitCounts=null,indexedCutout=null,indexedCutoutLate=null,indexedCutoutCounts=null,softDraws=null,softLate=null,softCounts=null;
        boolean wantCompactCutout=true;
        if(quadIndexingEnabled&&indirectCount&&!quadIndexingFailed) {
            indexableCandidates=indexEligibility.update(cachedCandidates,
                    candidate->VulkanQuadIndexing.supported(candidate.vertexCount,candidate.firstVertex));
            shortIndexableCandidates=indexableCandidates&&shortIndexEligibility.update(cachedCandidates,
                    candidate->VulkanQuadIndexing.supportedShort(candidate.vertexCount,candidate.firstVertex));
            if(indexableCandidates)try {
                if(quadIndexing==null)quadIndexing=new VulkanQuadIndexing(device);
                indexed=quadIndexing.storage(slot,candidates.size());
                indexedLate=quadIndexing.storage(slot.lateKey,candidates.size());
                indexedDiscard=quadIndexing.storageDiscard(slot,candidates.size());
                indexedDiscardLate=quadIndexing.storageDiscard(slot.lateKey,candidates.size());
                indexedSplitCounts=quadIndexing.splitCounts(slot,slot.batchCapacity);
                if(wantCompactCutout) {
                    indexedCutout=quadIndexing.storageCutout(slot,candidates.size());
                    indexedCutoutLate=quadIndexing.storageCutout(slot.lateKey,candidates.size());
                    indexedCutoutCounts=quadIndexing.cutoutCounts(slot,slot.batchCapacity);
                }
                if(wantComputeRaster||wantNativeSoft) {
                    softDraws=quadIndexing.storageSoft(slot,candidates.size());
                    softLate=quadIndexing.storageSoft(slot.lateKey,candidates.size());
                    softCounts=quadIndexing.softCounts(slot,slot.batchCapacity);
                }
            } catch(RuntimeException|LinkageError failure) {
                quadIndexingFailed=true;
                FarField.LOGGER.warn("FarField indexed quad adapter unavailable; retaining triangle commands",failure);
            }
        }
        slotEnsureAcc+=System.nanoTime()-qiStart;
        recordPrepBreakdown(4,slotEnsureAcc);
        float resolvedZoom=Math.max(1.0f,zoomFactor);
        float decorCullPx=decorCullPixels();
        float distantFade=distantFadeMs();
        boolean classicCompact=orderedCommandsRequired&&!DISABLE_COMPACTION&&!Boolean.getBoolean("farfield.disableClassicCompactIo");
        boolean cached=false,progressive=false;
        if(allowReuse) {
            // A completed command set is reusable as soon as its exact scene
            // epoch matches and no LOD handoff is active. A fixed warmup delay
            // only repeated full depth/traversal work during chunk startup.
            if(slot.cachedSceneEpoch!=sceneEpoch || slot.cachedOrdered!=orderedCommandsRequired
                    ||slot.cachedIndexed!=(indexed!=null)
                    ||(wantSplitMesh!=slot.cachedPackMesh)
                    ||(wantComputeRaster!=slot.cachedComputeRaster)
                    ||(wantNativeSoft!=slot.cachedNativeComputeRaster)
                    ||(slot.cachedCullSubterranean!=cullSubterranean)
                    ||(slot.cachedClassicCompact!=classicCompact)
                    ||Float.compare(slot.cachedDecorCullPx,decorCullPx)!=0
                    ||Float.compare(slot.cachedZoomFactor,resolvedZoom)!=0
                    ||Float.compare(slot.cachedDistantFadeMs,distantFade)!=0)reuseMissSlot++;
            else if(activeHandoffs!=0 && now-lastHandoffRefreshNs>=HANDOFF_REFRESH_INTERVAL_NANOS){reuseMissHandoff++;lastHandoffRefreshNs=now;}
            else if(width!=targetWidth || height!=targetHeight)reuseMissViewport++;
            else if(now-lastFullDispatchNanos>=(now<streamingActiveUntil?120_000_000L:(slot.cachedFinal?2_000_000_000L:500_000_000L))) {
                reuseMissRefresh++;
                progressive=!Boolean.getBoolean("farfield.disableProgressiveRefresh");
            }
            else cached=true;
        }
        currentFrame=new Frame(slot,candidates.size(),curNodeSpan,batches,cameraX,cameraY,cameraZ,
                transitionsEnabled,orderedCommandsRequired,++frameSerial,(int)((now-clockOrigin)/1_000_000L),
                sceneEpoch,cached,visibleDistanceBlocks,nativeRenderDistanceChunks,resolvedZoom,decorCullPx,distantFade,cullSubterranean,classicCompact);
        currentFrame.tableUploaded=tableUploaded;
        currentFrame.indexedCommands=indexed;currentFrame.indexedLate=indexed==null?null:indexedLate;
        currentFrame.useShortIndices=indexed!=null&&shortIndexableCandidates;
        currentFrame.indexedDiscard=indexed==null?null:indexedDiscard;
        currentFrame.indexedDiscardLate=indexed==null?null:indexedDiscardLate;
        currentFrame.indexedSplitCounts=indexed==null?null:indexedSplitCounts;
        currentFrame.indexedCutout=indexed==null?null:indexedCutout;
        currentFrame.indexedCutoutLate=indexed==null?null:indexedCutoutLate;
        currentFrame.indexedCutoutCounts=indexed==null?null:indexedCutoutCounts;
        currentFrame.softDraws=softDraws;currentFrame.softLate=softDraws==null?null:softLate;
        currentFrame.softCounts=softCounts;
        currentFrame.splitIndexed=indexed!=null&&batches>0&&batches<=65535&&candidates.size()%batches==0
                &&!Boolean.getBoolean("farfield.fullCommandConversion");
        currentFrame.packMesh=wantSplitMesh&&currentFrame.splitIndexed&&currentFrame.indexedSplitCounts!=null
                &&slot.packMeshIndirect!=null&&slot.packFlatMeshlets!=null;
        currentFrame.nativeSolidMesh=currentFrame.packMesh&&!nativeWorld;
        currentFrame.packComputeRaster=wantComputeRaster&&currentFrame.splitIndexed&&softDraws!=null&&softCounts!=null
                &&slot.softIndirect!=null&&slot.softTiles!=null;
        currentFrame.nativeComputeRaster=wantNativeSoft&&currentFrame.splitIndexed&&softDraws!=null&&softCounts!=null
                &&slot.softIndirect!=null&&slot.softTiles!=null;
        currentFrame.progressiveRefresh=progressive;
        slot.feedbackFrameStarted=now;
        if(currentFrame.timing()!=null) {
            long tbSpanStart=System.nanoTime();
            VkCommandBuffer shared=VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
            var command=shared!=null?shared:encoder.allocateAndBeginTransientCommandBuffer();
            currentFrame.timing().beginSpan(command,VulkanGpuTimings.Stage.WORLD_FRAME_SPAN);
            if(shared==null){check(vkEndCommandBuffer(command),"begin frame timing");encoder.execute(command);}
            timingAcc+=System.nanoTime()-tbSpanStart;
        }
        if(timingAcc>0)recordPrepBreakdown(7,timingAcc);
        return currentFrame;
    }
    boolean hasLateCommands(Frame frame) {
        return frame != null && frame.slot.lateValid;
    }
    boolean canReuse(Frame frame,GpuTextureView depth) {
        if(frame==null||frame!=currentFrame||!frame.cached||pendingTableCopy||!(depth instanceof VulkanGpuTextureView view)
                ||view.getWidth(0)!=width||view.getHeight(0)!=height) {
            if(frame!=null)frame.cached=false;
            return false;
        }
        frame.dispatched=true;frame.finalStage=frame.slot.cachedFinal;frame.lateDrawn=frame.slot.lateValid;cachedFrames++;
        return true;
    }
    boolean dispatch(Frame frame,GpuTextureView depth,GpuBufferSlice projection,GpuBufferSlice transform) {
        if(frame!=null)frame.cached=false;
        if(frame!=null&&frame.slot.fence!=null)return false;
        return execute(frame,depth,projection,transform,FIRST_STAGE);
    }
    boolean dispatchFinal(Frame frame,GpuTextureView depth,GpuBufferSlice projection,GpuBufferSlice transform) {
        return frame.dispatched && execute(frame,depth,projection,transform,FINAL_STAGE);
    }
    /** Late stage of a temporal frame: cull the rest of its first-stage cut against the depth its first draws wrote. */
    boolean dispatchLate(Frame frame,GpuTextureView depth,GpuBufferSlice projection,GpuBufferSlice transform) {
        return frame.dispatched && frame.temporal && !frame.finalStage && execute(frame,depth,projection,transform,LATE_STAGE);
    }
    /** The temporal split draws its two command sets with GPU-written counts only. */
    boolean temporalSupported(){return indirectCount;}
    boolean supportsSubmissions(){return submissions!=null;}
    boolean sortTranslucency(Frame frame,byte[] centers,int count,org.joml.Matrix4f view) {
        if(submissions==null||frame==null||frame!=currentFrame||!frame.dispatched
                ||!frame.orderedCommandsRequired||frame.slot.fence!=null||!VulkanSubmission.sortSize(count)
                ||!VulkanSubmission.finite(view,frame.cameraX,frame.cameraY,frame.cameraZ))return false;
        if(frame.slot.submission==null)frame.slot.submission=submissions.slot();
        return submissions.sort(frame.slot.submission,frame.slot.ordered,centers,count,view,frame.cameraX,frame.cameraY,frame.cameraZ,frame.timing());
    }
    int drawSorted(Frame frame,RenderPass pass,int count){return submissions.drawSorted(frame.slot.submission,pass,count);}
    boolean shadowCommands(Frame frame,SceneList<VulkanSubmission.Caster> casters,net.minecraft.world.phys.AABB bounds,float exclusion) {
        if(submissions==null||frame==null||frame!=currentFrame||frame.slot.fence!=null||gpuCandidates==null)return false;
        if(pendingTableCopy)flushPendingTableUploadStandalone();
        if(frame.slot.submission==null)frame.slot.submission=submissions.slot();
        return submissions.shadow(frame.slot.submission,gpuCandidates,gpuTableVersion,casters,frame.count,frame.batches,bounds,
                frame.cameraX,frame.cameraZ,exclusion,frame.shadowTimed?null:frame.timing());
    }
    int drawShadow(Frame frame,RenderPass pass,int batch,int first,int count){return submissions.drawShadow(frame.slot.submission,pass,batch,first,count);}
    Map<String,Object> submissionDiagnostics(){return submissions==null?Map.of("gpuSubmissionSupported",false):submissions.diagnostics();}
    void beginPostTiming(Frame frame) {
        if(frame==null||frame.timing()==null||frame.postTimed)return;
        VkCommandBuffer shared=VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
        var command=shared!=null?shared:encoder.allocateAndBeginTransientCommandBuffer();
        frame.timing().beginSpan(command,VulkanGpuTimings.Stage.POST_FRAME_SPAN);
        if(shared==null){check(vkEndCommandBuffer(command),"begin post-translucent timing");encoder.execute(command);}
        frame.postTimed=true;
    }
    /** Gather GPU-selected commands into view-depth order without reading visibility back to the CPU. */
    boolean gatherOrdered(Frame frame,int[] instances,boolean compute) {
        return gatherOrdered(frame,instances,compute,false);
    }
    boolean gatherOrdered(Frame frame,int[] instances,boolean compute,boolean indexed) {
        return gatherOrdered(frame,instances,compute,indexed,null);
    }
    /**
     * With {@code ranges} (first,end pairs that cover the order in sequence, one per bound bank), only
     * visible commands are kept, compacted to the front of each range for {@link #drawOrderedCount}.
     * Without indirect-count support the full ordered list is gathered as before.
     */
    boolean gatherOrdered(Frame frame,int[] instances,boolean compute,boolean indexed,int[] ranges) {
        if (closed || frame == null || frame != currentFrame || !frame.dispatched
                || !frame.orderedCommandsRequired || instances.length == 0 || frame.slot.fence != null) return false;
        if (instances.length > frame.count) throw new IllegalArgumentException("Sorted draw list exceeds candidate count");
        indexed=indexed&&compute&&frame.indexedCommands!=null;
        if(ranges!=null&&!(compute&&indirectCount&&instances.length<=maxDrawsPerBatch&&!DISABLE_COMPACTION
                &&validRanges(ranges,instances.length)))ranges=null;
        boolean splitClassic=ranges!=null&&indexed&&frame.classicCompactEnabled;
        frame.slot.ensureSorted(instances.length,indexed,splitClassic);
        if(ranges!=null)frame.slot.ensureCompaction(ranges.length/2,instances.length,splitClassic);
        if(!Boolean.getBoolean("farfield.disableOrderedReuse")
                &&frame.slot.orderedCache.matches(frame.cached,frame.sceneEpoch,instances,instances.length,indexed,ranges,splitClassic)){
            frame.orderedIndexed=indexed;frame.orderedCompacted=ranges!=null;frame.orderedClassicSplit=splitClassic;frame.orderedCount=instances.length;
            orderedGatherReuses++;return true;
        }
        if (frame.slot.submittedOrder != instances || frame.slot.submittedOrderCount != frame.count) {
            for (int instance : instances) if (instance < 0 || instance >= frame.count)
                throw new IllegalArgumentException("Sorted draw instance out of range");
            // The immutable order is shared by the renderer and each fenced slot.
            // Visibility still comes from this frame's GPU-generated commands.
            if (compute) {
                frame.slot.sortedIndices.putInts(0, instances, 0, instances.length);
                frame.slot.submittedOrder = instances;
                frame.slot.submittedOrderCount = frame.count;
                orderedIndexUploads++;
                orderedIndexBytes += instances.length * 4L;
            }
        }
        boolean result=ranges!=null?gatherOrderedCompacted(frame,instances.length,indexed,splitClassic,ranges)
                :compute?gatherOrderedCompute(frame,instances.length,indexed):gatherOrderedCopy(frame,instances);
        if(result){frame.orderedIndexed=indexed;frame.orderedCompacted=ranges!=null;frame.orderedClassicSplit=splitClassic;frame.orderedCount=instances.length;
            frame.slot.orderedCache.publish(frame.sceneEpoch,instances,instances.length,indexed,ranges,splitClassic);}
        return result;
    }
    /** farfield.alwaysDescendUnderlay restores drawing every ready descendant below an underlay regardless of its screen size. */
    private static final boolean ALWAYS_DESCEND_UNDERLAY=Boolean.getBoolean("farfield.alwaysDescendUnderlay");
    /**
     * farfield.hizBias (default 2, 0 = previous mip choice): how many mips finer than the node's screen span the
     * occlusion test reads. The coarse mip let a buried node's rectangle reach ground far behind it or sky, so an
     * offline replay of two real views culled 33% of drawn quads at 0 and 48-51% at 2. In game (still camera, paired):
     * final quads 2.46M -> 2.00M, opaque GPU p50 0.743 -> 0.631 ms, traversal unchanged. Read per dispatch for A/B.
     */
    static float hizBias(){return Math.clamp(Integer.getInteger("farfield.hizBias",4),0,4);}
    static float decorCullPixels(){
        String raw=System.getProperty("farfield.decorCullPixels");
        if(raw==null||raw.isBlank())return 1.0f;
        try{return Math.max(0.0f,Float.parseFloat(raw));}
        catch(NumberFormatException ignored){return 1.0f;}
    }
    static float distantFadeMs(){
        String raw=System.getProperty("farfield.distantFadeMs");
        if(raw==null||raw.isBlank())return 350.0f;
        try{return Math.clamp(Float.parseFloat(raw),0.0f,2000.0f);}
        catch(NumberFormatException ignored){return 350.0f;}
    }
    static boolean zoomAwareStreaming(){return !"false".equalsIgnoreCase(System.getProperty("farfield.zoomAwareStreaming"));}
    private long singleStageFrames;
    private static final boolean DISABLE_COMPACTION=Boolean.getBoolean("farfield.disableOrderedCompaction");
    /** Ranges are first,end pairs: non-empty, contiguous and covering [0,count). Anything else is gathered uncompacted. */
    static boolean validRanges(int[] ranges,int count) {
        if(ranges.length==0||ranges.length%2!=0)return false;
        int expected=0;
        for(int i=0;i<ranges.length;i+=2) {
            if(ranges[i]!=expected||ranges[i+1]<=ranges[i])return false;
            expected=ranges[i+1];
        }
        return expected==count;
    }
    private boolean gatherOrderedCompacted(Frame frame,int count,boolean indexed,boolean splitClassic,int[] ranges) {
        int rangeCount=ranges.length/2;
        int indexedMode=(indexed?1:0)|(splitClassic?2:0);
        frame.slot.ranges.putInts(0,ranges,0,ranges.length);
        VkCommandBuffer shared=VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
        VkCommandBuffer command=shared!=null?shared:encoder.allocateAndBeginTransientCommandBuffer();
        try(MemoryStack stack=MemoryStack.stackPush()) {
            barrier(command,VK_PIPELINE_STAGE_HOST_BIT|VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                    VK_ACCESS_HOST_WRITE_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
            if(frame.timing()!=null)frame.timing().beginCompute(command,VulkanGpuTimings.Stage.ORDERED_GATHER);
            vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_COMPUTE,orderedCompactPipeline.pipeline);
            var writes=VkWriteDescriptorSet.calloc(5,stack);
            bufferDescriptor(writes.get(0),0,frame.slot.ordered,0,frame.slot.ordered.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            bufferDescriptor(writes.get(1),1,frame.slot.sortedIndices,0,count*4L,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            bufferDescriptor(writes.get(2),2,frame.slot.sorted,0,count*(indexed?(splitClassic?60L:20L):16L),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            bufferDescriptor(writes.get(3),3,frame.slot.ranges,0,ranges.length*4L,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            bufferDescriptor(writes.get(4),4,frame.slot.compaction,0,frame.slot.compaction.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command,VK_PIPELINE_BIND_POINT_COMPUTE,orderedCompactPipeline.layout,0,writes);
            int groups=(count+255)/256,groupsX=Math.min(65535,groups);
            for(int stage=0;stage<3;stage++) {
                vkCmdPushConstants(command,orderedCompactPipeline.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,stack.ints(count,indexedMode,rangeCount,stage));
                if(stage==1)vkCmdDispatch(command,1,1,1);
                else vkCmdDispatch(command,groupsX,(groups+groupsX-1)/groupsX,1);
                if(stage<2)barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
            }
            barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,VK_ACCESS_INDIRECT_COMMAND_READ_BIT,stack);
            if(frame.timing()!=null)frame.timing().endCompute(command,VulkanGpuTimings.Stage.ORDERED_GATHER);
            if(shared==null)check(vkEndCommandBuffer(command),"finish compacted ordered command gather");
        }
        if(shared==null)encoder.execute(command);
        orderedGatherDispatches++;orderedCompactions++;
        return true;
    }
    /** Draws one range of a compacted gather; its GPU-written count leaves out hidden parts. */
    void drawOrderedCount(Frame frame,RenderPass pass,int range,int first,int maximum,boolean indexed) {
        if(!frame.orderedCompacted||indexed!=frame.orderedIndexed)throw new IllegalStateException("Ordered commands were not compacted in this layout");
        if(indexed)VulkanIndirectCount.drawIndexed(pass,frame.slot.sorted.slice(first*20L,maximum*20L),maximum,frame.slot.compaction,range*4L);
        else VulkanIndirectCount.draw(pass,frame.slot.sorted.slice(first*16L,maximum*16L),maximum,frame.slot.compaction,range*4L);
        indirectCountDraws++;
    }
    /** Draws one slice (0=prefix general, 1=middle compact, 2=suffix general) of a split classic range in exact order. */
    void drawOrderedCountSplit(Frame frame,RenderPass pass,int range,int first,int maximum,int slice) {
        if(!frame.orderedCompacted||!frame.orderedClassicSplit||!frame.orderedIndexed||slice<0||slice>2)
            throw new IllegalStateException("Ordered commands were not compacted in split classic layout");
        long cmdByteOffset=((long)slice*frame.orderedCount+first)*20L;
        long countByteOffset=((long)range*6L+slice)*4L;
        VulkanIndirectCount.drawIndexed(pass,frame.slot.sorted.slice(cmdByteOffset,(long)maximum*20L),maximum,frame.slot.compaction,countByteOffset);
        indirectCountDraws++;
    }
    private boolean gatherOrderedCompute(Frame frame,int count,boolean indexed) {
        VkCommandBuffer shared = VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
        VkCommandBuffer command = shared != null ? shared : encoder.allocateAndBeginTransientCommandBuffer();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            barrier(command,VK_PIPELINE_STAGE_HOST_BIT|VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                    VK_ACCESS_HOST_WRITE_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
            if(frame.timing()!=null)frame.timing().beginCompute(command,VulkanGpuTimings.Stage.ORDERED_GATHER);
            vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_COMPUTE,orderedGatherPipeline.pipeline);
            var writes=VkWriteDescriptorSet.calloc(3,stack);
            bufferDescriptor(writes.get(0),0,frame.slot.ordered,0,frame.slot.ordered.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            bufferDescriptor(writes.get(1),1,frame.slot.sortedIndices,0,count*4L,VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            bufferDescriptor(writes.get(2),2,frame.slot.sorted,0,count*(indexed?20L:16L),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command,VK_PIPELINE_BIND_POINT_COMPUTE,
                    orderedGatherPipeline.layout,0,writes);
            vkCmdPushConstants(command,orderedGatherPipeline.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,stack.ints(count,indexed?1:0));
            int groups=(count+63)/64, groupsX=Math.min(65535,groups);
            vkCmdDispatch(command,groupsX,(groups+groupsX-1)/groupsX,1);
            barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,VK_ACCESS_INDIRECT_COMMAND_READ_BIT,stack);
            if(frame.timing()!=null)frame.timing().endCompute(command,VulkanGpuTimings.Stage.ORDERED_GATHER);
            if(shared==null)check(vkEndCommandBuffer(command),"finish ordered indirect command gather");
        }
        if(shared==null)encoder.execute(command);
        orderedGatherDispatches++;
        return true;
    }
    /** Reference path retained for a bounded same-scene cost comparison. */
    private boolean gatherOrderedCopy(Frame frame,int[] instances) {
        VkCommandBuffer shared = VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
        VkCommandBuffer command = shared != null ? shared : encoder.allocateAndBeginTransientCommandBuffer();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_INDIRECT_COMMAND_READ_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_READ_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,stack);
            // Keep the native stack bounded even for the largest allowed scene.
            // LWJGL's thread-local MemoryStack is typically 64 KiB. Vulkan's
            // VkBufferCopy is 24 bytes, so 4096 regions overflow it even when
            // a nested stack frame is pushed. Keep each call comfortably below
            // the stack limit; the recorded commands remain one ordered copy.
            for (int start = 0; start < instances.length; start += 256) {
                int count = Math.min(256, instances.length - start);
                try (MemoryStack copyStack = MemoryStack.stackPush()) {
                    var copies = VkBufferCopy.calloc(count,copyStack);
                    for (int i = 0; i < count; i++)
                        copies.get(i).srcOffset((long) instances[start + i] * 16)
                                .dstOffset((long) (start + i) * 16).size(16);
                    vkCmdCopyBuffer(command,frame.slot.ordered.vkBuffer(),frame.slot.sorted.vkBuffer(),copies);
                    orderedGatherCopyCalls++;
                }
            }
            barrier(command,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,VK_ACCESS_INDIRECT_COMMAND_READ_BIT,stack);
            if(shared==null)check(vkEndCommandBuffer(command),"finish sorted indirect command copy");
        }
        if(shared==null)encoder.execute(command);
        return true;
    }
    void setTransitionsEnabled(boolean enabled){
        if(transitionsEnabled!=enabled){transitionsEnabled=enabled;invalidateCachedFrames();}
    }
    /** traverse.comp stages (push constant options.y): full traversal, own-depth refinement of a drawn cut, temporal late cull. */
    private static final int FIRST_STAGE=0,FINAL_STAGE=1,LATE_STAGE=2;
    private boolean execute(Frame frame,GpuTextureView depth,GpuBufferSlice projection,GpuBufferSlice transform,int stage) {
        if(closed || frame==null || !(depth instanceof VulkanGpuTextureView view)
                || !(projection.buffer() instanceof VulkanGpuBuffer) || !(transform.buffer() instanceof VulkanGpuBuffer)) return false;
        // Both later stages read depth this frame's own draws wrote and re-test only the queued first-stage cut.
        boolean second=stage!=FIRST_STAGE,late=stage==LATE_STAGE;
        int w=view.getWidth(0),h=view.getHeight(0); if(w<=0 || h<=0) return false;
        frame.slot.orderedCache.clear();
        ensurePyramid(w,h);
        VkCommandBuffer shared=VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
        VkCommandBuffer command=shared!=null?shared:encoder.allocateAndBeginTransientCommandBuffer();
        boolean hadPendingTableUpload;
        try(MemoryStack stack=MemoryStack.stackPush()) {
            hadPendingTableUpload=pendingTableCopy;
            if(hadPendingTableUpload)recordPendingTableUpload(command,stack);
            // Per-slot fences already retire the preceding frame. Synchronize
            // only resources used by this dispatch instead of draining the
            // entire graphics queue before every Hi-Z build.
            if(second) barrier(command,
                    VK_PIPELINE_STAGE_TRANSFER_BIT|VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                            |VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT|VK_PIPELINE_STAGE_VERTEX_INPUT_BIT
                            |VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT|VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
                            |(meshShader!=null&&(meshShader.isActive()||frame.packMesh)?((meshShader.usesTaskShader()?EXTMeshShader.VK_PIPELINE_STAGE_TASK_SHADER_BIT_EXT:0)|EXTMeshShader.VK_PIPELINE_STAGE_MESH_SHADER_BIT_EXT):0),
                    VK_ACCESS_TRANSFER_WRITE_BIT|VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT
                            |VK_ACCESS_INDIRECT_COMMAND_READ_BIT|VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT
                            |VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,stack);
            else barrier(command,
                    VK_PIPELINE_STAGE_HOST_BIT|VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT
                            |VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                            |VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
                    VK_ACCESS_HOST_WRITE_BIT|VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT
                            |VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,stack);
            if(!second) {
                frame.drawFeedbackWritten=(System.nanoTime()-lastDrawFeedback)>=(motionActive?1_000_000_000L:250_000_000L);
                frame.slot.drawFeedbackWritten=frame.drawFeedbackWritten;
                vkCmdFillBuffer(command,frame.slot.deviceStats.vkBuffer(),0,STAT_BYTES,0);
                vkCmdFillBuffer(command,frame.slot.transitions.vkBuffer(),0,(long)frame.count*LodRenderer.TRANSITION_BYTES,0);
                ByteBuffer headers=stack.calloc(QUEUE_LEVELS*16).order(ByteOrder.nativeOrder());
                for(int i=0;i<QUEUE_LEVELS;i++) { headers.putInt(i*16+4,1); headers.putInt(i*16+8,1); }
                int roots=gpuRootCount;
                headers.putInt(0,(roots+63)/64); headers.putInt(12,roots);
                vkCmdUpdateBuffer(command,frame.slot.control.vkBuffer(),0,headers);
                if(roots>0) vkCmdCopyBuffer(command,gpuRoots.vkBuffer(),gpuQueue.vkBuffer(),
                        VkBufferCopy.calloc(1,stack).srcOffset(0).dstOffset(0).size((long)roots*4L));
            } else if(!late) {
                // Preserve native-depth pruning counters and the exact selected queue.
                // Only final visible/compacted totals replace their pre-depth values.
                vkCmdFillBuffer(command,frame.slot.deviceStats.vkBuffer(),12,4,0);
                vkCmdFillBuffer(command,frame.slot.deviceStats.vkBuffer(),40,4,0);
                vkCmdFillBuffer(command,frame.slot.deviceStats.vkBuffer(),64,4,0);
            }
            // The late stage appends to this frame's first-stage commands, ordered entries and feedback.
            // Every other dispatch restarts both command sets; a refined cut leaves no late commands.
            if(!late) {
                vkCmdFillBuffer(command,frame.slot.control.vkBuffer(),QUEUE_LEVELS*16L,(long)frame.batches*4,0);
                vkCmdFillBuffer(command,frame.slot.control.vkBuffer(),lateCountOffset(frame.slot,0),(long)frame.batches*4,0);
                if(frame.packMesh&&frame.slot.packMeshIndirect!=null)
                    vkCmdFillBuffer(command,frame.slot.packMeshIndirect.vkBuffer(),0,16,0);
                if((frame.packComputeRaster||frame.nativeComputeRaster)&&frame.slot.softIndirect!=null)
                    vkCmdFillBuffer(command,frame.slot.softIndirect.vkBuffer(),0,16,0);
                // Indirect-count draws consume only the compact prefix written by
                // traversal. The zero-command fallback still needs a full clear.
                if(!indirectCount) vkCmdFillBuffer(command,frame.slot.commands.vkBuffer(),0,(long)frame.count*16,0);
                if(frame.orderedCommandsRequired)
                    vkCmdFillBuffer(command,frame.slot.ordered.vkBuffer(),0,(long)frame.count*16,0);
            }
            barrier(command,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                    VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_INDIRECT_COMMAND_READ_BIT,stack);
            VulkanGpuTimings.Ticket timing=frame.timing();
            VulkanGpuTimings.Stage hiStage=late?VulkanGpuTimings.Stage.LATE_HIZ:second?VulkanGpuTimings.Stage.FINAL_HIZ:VulkanGpuTimings.Stage.INITIAL_HIZ;
            VulkanGpuTimings.Stage treeStage=late?VulkanGpuTimings.Stage.LATE_TRAVERSAL:second?VulkanGpuTimings.Stage.FINAL_TRAVERSAL:VulkanGpuTimings.Stage.INITIAL_TRAVERSAL;
            if(timing!=null) timing.beginCompute(command,hiStage);
            buildHiZ(command,view,stack);
            if(timing!=null) {
                timing.endCompute(command,hiStage);
                timing.beginCompute(command,treeStage);
            }
            vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_COMPUTE,traversalPipeline.pipeline);
            var writes=VkWriteDescriptorSet.calloc(16,stack);
            NativeBuffer[] buffers={gpuNodes,gpuCandidates,gpuParts,gpuQueue,
                    frame.slot.control,late?frame.slot.lateCommands:frame.slot.commands,frame.slot.ordered,frame.slot.deviceStats,frame.slot.requests,pyramid};
            for(int i=0;i<10;i++) bufferDescriptor(writes.get(i),i,buffers[i],0,buffers[i].size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            bufferDescriptor(writes.get(10),10,(VulkanGpuBuffer)projection.buffer(),projection.offset(),64,VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,stack);
            bufferDescriptor(writes.get(11),11,(VulkanGpuBuffer)transform.buffer(),transform.offset(),64,VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,stack);
            bufferDescriptor(writes.get(12),12,history,0,history.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            bufferDescriptor(writes.get(13),13,frame.slot.transitions,0,frame.slot.transitions.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            bufferDescriptor(writes.get(14),14,visibility,0,visibility.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            NativeBuffer keysBuf=late?frame.slot.lateCommandKeys:frame.slot.commandKeys;
            bufferDescriptor(writes.get(15),15,keysBuf,0,keysBuf.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command,VK_PIPELINE_BIND_POINT_COMPUTE,traversalPipeline.layout,0,writes);
            int first=second?GpuHierarchy.ROOT_LEVEL+1:0,last=second?first:GpuHierarchy.ROOT_LEVEL;
            for(int level=first;level<=last;level++) {
                int cx=(int)Math.floor(frame.cameraX),cy=(int)Math.floor(frame.cameraY),cz=(int)Math.floor(frame.cameraZ);
                float reqInterval=(zoomAwareStreaming()&&frame.zoomFactor>1.5f)?40.0f:LodHandoff.REQUEST_INTERVAL_MILLIS;
                ByteBuffer push=stack.malloc(112).order(ByteOrder.nativeOrder());
                push.putInt(frame.nodeCount).putInt(w).putInt(h).putInt(levels)
                        .putInt(cx).putInt(cy).putInt(cz).putInt(level)
                        .putFloat((float)(frame.cameraX-cx)).putFloat((float)(frame.cameraY-cy)).putFloat((float)(frame.cameraZ-cz))
                        .putFloat(screenPixels*screenPixels/((float)w*h))
                        .putInt((diagnosticsEnabled?1:0)|(frame.orderedCommandsRequired?2:0)
                                |(Boolean.getBoolean("farfield.disableOpaqueFacing")?4:0)|(ALWAYS_DESCEND_UNDERLAY?8:0)
                                |(frame.temporal&&stage==FIRST_STAGE?16:0)
                                |(dev.farfield.client.ExecutionDefaults.GPU_DRIVEN?32:0)
                                |(Boolean.getBoolean("farfield.disableTightBounds")?64:0)
                                |(Boolean.getBoolean("farfield.legacyHizEpsilon")?128:0)|(QUEUE_LEVELS<<8)
                                |(Boolean.getBoolean("farfield.disableCoarseTightArea")?65536:0)
                                |((frame.packMesh||frame.packComputeRaster||frame.nativeComputeRaster||(meshShader!=null&&meshShader.isActive()))?131072:0)
                                |(frame.cullSubterranean?262144:0)
                                |(frame.classicCompactEnabled?524288:0)
                                |(frame.nativeComputeRaster?1048576:0)
                                |(frame.drawFeedbackWritten?2097152:0)
                                |((!late&&frame.nativeComputeRaster&&!frame.packComputeRaster
                                    &&frame.indexedCutout!=null&&frame.indexedCutoutCounts!=null
                                    &&VulkanNativeSoftRaster.softDecorEnabled())?4194304:0))
                        .putInt(stage).putInt(frame.timeMillis).putInt(frame.serial)
                        .putFloat(frame.transitionsEnabled?LodHandoff.SPLIT_AREA_FACTOR:1)
                        .putFloat(frame.transitionsEnabled?LodHandoff.MERGE_AREA_FACTOR:1)
                        .putFloat(frame.transitionsEnabled?LodHandoff.DURATION_MILLIS:0)
                        .putFloat(reqInterval)
                        .putFloat(frame.visibleDistanceBlocks).putFloat(hizBias()).putFloat(frame.slot.batchCapacity)
                        .putFloat((frame.nativeRenderDistanceChunks<0||Boolean.getBoolean("farfield.disableEarlyZSolid"))
                                ?-1.0f:frame.nativeRenderDistanceChunks*16.0f+40.0f)
                        .putFloat(frame.decorCullPx).putFloat((!late&&frame.packComputeRaster)?softRasterMaxCellPx():((!late&&frame.nativeComputeRaster)?VulkanNativeSoftRaster.maxCellPx():0.0f)).putFloat(frame.zoomFactor).putFloat(frame.distantFadeMs).flip();
                vkCmdPushConstants(command,traversalPipeline.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,push);
                vkCmdDispatchIndirect(command,frame.slot.control.vkBuffer(),level*16L);
                barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                        VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_INDIRECT_COMMAND_READ_BIT,stack);
            }
            boolean splitCutout=frame.indexedCutout!=null&&frame.indexedCutoutCounts!=null;
            boolean anySoft=frame.packComputeRaster||frame.nativeComputeRaster;
            if(late){if(frame.indexedLate!=null)quadIndexing.convert(command,frame.slot.lateCommands,frame.slot.lateCommandKeys,
                    frame.indexedLate,frame.indexedDiscardLate,frame.indexedSplitCounts,
                    frame.softLate,frame.softCounts,false,
                    frame.indexedCutoutLate,frame.indexedCutoutCounts,splitCutout,
                    frame.count,frame.slot.control,frame.batches,(int)(lateCountOffset(frame.slot,0)/4),frame.slot.batchCapacity,stack);}
            else if(frame.indexedCommands!=null)quadIndexing.convert(command,frame.slot.commands,frame.slot.commandKeys,
                    frame.indexedCommands,frame.indexedDiscard,frame.indexedSplitCounts,
                    frame.softDraws,frame.softCounts,anySoft,
                    frame.indexedCutout,frame.indexedCutoutCounts,splitCutout,
                    frame.count,frame.slot.control,frame.batches,(int)(drawCountOffset(0)/4),0,stack);
            if(!late&&anySoft&&softExpandPipeline!=null&&frame.slot.softIndirect!=null&&frame.slot.softTiles!=null) {
                NativeBuffer sSoft=late?frame.softLate:frame.softDraws;
                if(sSoft!=null&&frame.softCounts!=null) {
                    boolean useSoft32=(frame.nativeComputeRaster&&nativeSoftRaster!=null&&nativeSoftRaster.tileSize()==32)
                            ||(frame.packComputeRaster&&visBuffer!=null&&visBuffer.softTileSize()==32);
                    ComputePipeline expandPipe=(useSoft32&&softExpandPipeline32!=null)
                            ?softExpandPipeline32:softExpandPipeline;
                    expandSoftIndirect(command,expandPipe,sSoft,frame.softCounts,frame.slot.softIndirect,frame.slot.softTiles,
                            frame.count,frame.batches,late?frame.slot.batchCapacity:0,frame.slot.softTileCapacity,stack);
                }
            }
            if(frame.packMesh&&meshShader!=null&&frame.slot.packMeshIndirect!=null&&frame.slot.packFlatMeshlets!=null) {
                NativeBuffer sDraws=late?frame.indexedLate:frame.indexedCommands;
                NativeBuffer dDraws=late?frame.indexedDiscardLate:frame.indexedDiscard;
                NativeBuffer cDraws=(!frame.nativeSolidMesh&&visBuffer!=null&&visBuffer.cutoutVisActive())
                        ?(late?frame.indexedCutoutLate:frame.indexedCutout):null;
                NativeBuffer cCounts=cDraws!=null?frame.indexedCutoutCounts:null;
                if(sDraws!=null&&dDraws!=null) {
                    meshShader.convertSplitIndirect(command,sDraws,dDraws,frame.indexedSplitCounts,
                            cDraws,cCounts,
                            frame.slot.packMeshIndirect,frame.slot.packFlatMeshlets,
                            frame.count,frame.batches,late?frame.slot.batchCapacity:0,
                            frame.slot.batchCapacity*4,frame.slot.packMeshletCapacity,
                            frame.nativeSolidMesh,stack);
                }
            }
            if(meshShader!=null&&meshShader.isActive()) {
                if(meshShader.nativeUsesTaskShader()) {
                    if(frame.slot.meshIndirect!=null) {
                        meshShader.dispatchIndirect(command,frame.slot.control,frame.slot.meshIndirect,frame.batches,
                                late?(int)(lateCountOffset(frame.slot,0)/4):(int)(drawCountOffset(0)/4),
                                late?frame.slot.batchCapacity:0,stack);
                    }
                } else {
                    NativeBuffer srcCmd=late?frame.slot.lateCommands:frame.slot.commands;
                    NativeBuffer dstInd=late?frame.slot.lateMeshIndirect:frame.slot.meshIndirect;
                    if(srcCmd!=null&&dstInd!=null) {
                        meshShader.convertIndirect(command,srcCmd,dstInd,frame.count,frame.slot.control,frame.batches,
                                late?(int)(lateCountOffset(frame.slot,0)/4):(int)(drawCountOffset(0)/4),stack);
                    }
                }
            }
            barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_READ_BIT,stack);
            vkCmdCopyBuffer(command,frame.slot.deviceStats.vkBuffer(),frame.slot.stats.vkBuffer(),
                    VkBufferCopy.calloc(1,stack).srcOffset(0).dstOffset(0).size(STAT_BYTES));
            barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT|VK_PIPELINE_STAGE_HOST_BIT
                            |VK_PIPELINE_STAGE_VERTEX_INPUT_BIT
                            |VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT|VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
                            |(meshShader!=null&&(meshShader.isActive()||frame.packMesh)?((meshShader.usesTaskShader()?EXTMeshShader.VK_PIPELINE_STAGE_TASK_SHADER_BIT_EXT:0)|EXTMeshShader.VK_PIPELINE_STAGE_MESH_SHADER_BIT_EXT):0),
                    VK_ACCESS_INDIRECT_COMMAND_READ_BIT|VK_ACCESS_HOST_READ_BIT
                            |VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT|VK_ACCESS_INDEX_READ_BIT
                            |VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT|VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
                            |(meshShader!=null&&(meshShader.isActive()||frame.packMesh)?VK_ACCESS_SHADER_READ_BIT:0),stack);
            if(timing!=null) timing.endCompute(command,treeStage);
            if(shared==null)check(vkEndCommandBuffer(command),"finish tree command buffer");
        }
        if(shared==null)encoder.execute(command);
        if(hadPendingTableUpload)clearPendingTableUpload();
        dispatches+=(fusedHiZ?(levels+3)/4:levels)+(second?1:GpuHierarchy.ROOT_LEVEL+1);
        if(late) {
            // Same published cut, now with late commands: reuse draws both until a refinement replaces them.
            frame.lateDrawn=true;frame.slot.lateValid=true;frame.feedbackWritten=true;lateStages++;
            return true;
        }
        frame.slot.lateValid=false;frame.lateDrawn=false;
        frame.dispatched=true; frame.finalStage=second;frame.feedbackWritten=true;
        if(!second)frame.slot.requestsReady=true;
        // A single-stage frame is drawn from this cut. Publish it (cachedFinal=false) so a still camera reuses
        // it and refines it once against its own depth; otherwise every such frame missed the cache.
        if(second||frame.progressiveRefresh||frame.singleStage) {
            if(second){twoStageFrames++;if(frame.cached)cachedCutRefinements++;}
            else if(frame.progressiveRefresh)progressiveRefreshes++;
            else singleStageFrames++;
            frame.slot.cachedSceneEpoch=frame.sceneEpoch;
            frame.slot.cachedOrdered=frame.orderedCommandsRequired;
            frame.slot.cachedIndexed=frame.indexedCommands!=null;
            frame.slot.cachedPackMesh=frame.packMesh;
            frame.slot.cachedComputeRaster=frame.packComputeRaster;
            frame.slot.cachedNativeComputeRaster=frame.nativeComputeRaster;
            frame.slot.cachedCullSubterranean=frame.cullSubterranean;
            frame.slot.cachedClassicCompact=frame.classicCompactEnabled;
            frame.slot.cachedFinal=second;
            frame.slot.cachedDecorCullPx=frame.decorCullPx;
            frame.slot.cachedZoomFactor=frame.zoomFactor;
            frame.slot.cachedDistantFadeMs=frame.distantFadeMs;
            lastFullDispatchNanos=System.nanoTime();
        }
        if(!second)frames++;
        return true;
    }
    private void buildHiZ(VkCommandBuffer command,VulkanGpuTextureView view,MemoryStack stack) {
        vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_COMPUTE,hizPipeline.pipeline);
        var image=VkDescriptorImageInfo.calloc(1,stack).sampler(sampler).imageView(view.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
        var writes=VkWriteDescriptorSet.calloc(2,stack);
        writes.get(0).sType$Default().dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(image);
        bufferDescriptor(writes.get(1),1,pyramid,0,pyramid.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command,VK_PIPELINE_BIND_POINT_COMPUTE,hizPipeline.layout,0,writes);
        int src=0,dst=0,sw=width,sh=height,w=width,h=height;
        for(int level=0;level<levels;) {
            int extra=fusedHiZ?Math.min(3,levels-level-1):0;
            ByteBuffer push=stack.malloc(32).order(ByteOrder.nativeOrder());
            push.putInt(src).putInt(dst).putInt(sw).putInt(sh).putInt(w).putInt(h).putInt(level==0?1:0).putInt(extra).flip();
            vkCmdPushConstants(command,hizPipeline.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,push);
            vkCmdDispatch(command,(w+7)/8,(h+7)/8,1);
            barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
            for(int i=0;i<=extra;i++){src=dst;dst+=w*h;sw=w;sh=h;w=(w+1)/2;h=(h+1)/2;level++;}
        }
    }
    static float softRasterMaxCellPx() {
        String raw = System.getProperty("farfield.softRasterMaxPx");
        if (raw == null || raw.isBlank()) return 9.5f;
        try { return Math.max(0.0f, Float.parseFloat(raw)); }
        catch (NumberFormatException ignored) { return 2.0f; }
    }
    private void expandSoftIndirect(VkCommandBuffer command,ComputePipeline expandPipe,NativeBuffer softDraws,NativeBuffer softCounts,
                                    NativeBuffer softIndirect,NativeBuffer softTiles,
                                    int count,int batches,int splitOffset,int maxTiles,MemoryStack stack) {
        if(batches<=0||maxTiles<=0||count<=0) return;
        int capacity=batches<=65535&&count%batches==0?count/batches:0;
        if(capacity<=0) return;
        barrier(command,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
        vkCmdBindPipeline(command,VK_PIPELINE_BIND_POINT_COMPUTE,expandPipe.pipeline);
        var writes=VkWriteDescriptorSet.calloc(4,stack);
        bufferDescriptor(writes.get(0),0,softDraws,0,softDraws.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        bufferDescriptor(writes.get(1),1,softCounts,0,softCounts.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        bufferDescriptor(writes.get(2),2,softIndirect,0,softIndirect.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        bufferDescriptor(writes.get(3),3,softTiles,0,softTiles.size(),VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,stack);
        KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command,VK_PIPELINE_BIND_POINT_COMPUTE,expandPipe.layout,0,writes);
        vkCmdPushConstants(command,expandPipe.layout,VK_SHADER_STAGE_COMPUTE_BIT,0,
                stack.ints(capacity,batches,splitOffset,maxTiles));
        vkCmdDispatch(command,batches,1,1);
    }
    boolean meshShaderActive(){return meshShader!=null&&meshShader.isActive();}
    boolean packMeshShaderActive(){return meshShader!=null&&meshShader.packActive();}
    boolean nativeSolidMeshActive(){return meshShader!=null&&bdaEnabled&&meshShader.nativeSolidActive();}
    boolean packVisBufferActive(){return visBuffer!=null&&visBuffer.isActive();}
    boolean packVisCutoutActive(){return visBuffer!=null&&visBuffer.cutoutVisActive();}
    boolean packComputeRasterActive(){return visBuffer!=null&&visBuffer.computeRasterActive();}
    boolean nativeSoftRasterActive(){return nativeSoftRaster!=null&&nativeSoftRaster.isActive();}
    boolean dispatchNativeSoftRaster(Frame frame,List<LodRenderer.Batch> batches,PagedGeometryStore pagedGeometry,
                                     GpuBuffer instancesBuf,long instanceByteOffset,
                                     GpuBuffer readinessBuf,GpuBuffer materialBuf,
                                     GpuTextureView bakeAtlasView,GpuTextureView lightmapView,
                                     GpuTextureView nativeDepthView,GpuTextureView nativeDepthSnapshot,
                                     GpuBufferSlice projection,GpuBufferSlice transform) {
        if(nativeSoftRaster==null||frame==null||!frame.nativeComputeRaster) return false;
        return nativeSoftRaster.dispatchCompute(frame,batches,pagedGeometry,instancesBuf,instanceByteOffset,
                readinessBuf,materialBuf,bakeAtlasView,lightmapView,nativeDepthView,nativeDepthSnapshot,projection,transform);
    }
    boolean dispatchNativeSoftRaster(Frame frame,List<LodRenderer.Batch> batches,PagedGeometryStore pagedGeometry,
                                     GpuBuffer instancesBuf,long instanceByteOffset,
                                     GpuBuffer readinessBuf,GpuBuffer materialBuf,
                                     GpuTextureView bakeAtlasView,GpuTextureView lightmapView,
                                     GpuTextureView nativeDepthView,GpuBufferSlice projection,GpuBufferSlice transform) {
        return dispatchNativeSoftRaster(frame,batches,pagedGeometry,instancesBuf,instanceByteOffset,
                readinessBuf,materialBuf,bakeAtlasView,lightmapView,nativeDepthView,null,projection,transform);
    }
    void waitPendingNativeSoftAsync() {
        if(nativeSoftRaster!=null) nativeSoftRaster.waitPendingAsync();
    }
    int drawNativeSoftSpillAndMerge(Frame frame,RenderPass pass,List<LodRenderer.Batch> batches,
                                    PagedGeometryStore pagedGeometry,GpuBuffer instancesBuf,long instanceByteOffset) {
        if(nativeSoftRaster==null||frame==null||!frame.nativeComputeRaster) return 0;
        return nativeSoftRaster.drawSpillAndMerge(pass,frame,batches,pagedGeometry,quadIndexing,instancesBuf,instanceByteOffset);
    }

    int drawNativeSoftCutoutSpill(Frame frame,RenderPass pass,List<LodRenderer.Batch> batches,
                                  PagedGeometryStore pagedGeometry,GpuBuffer instancesBuf,long instanceByteOffset) {
        if(nativeSoftRaster==null||frame==null||!frame.nativeComputeRaster) return 0;
        return nativeSoftRaster.drawCutoutSpill(pass,frame,batches,pagedGeometry,quadIndexing,instancesBuf,instanceByteOffset);
    }
    long cachedFramesCount(){return cachedFrames;}
    long visResolvesCount(){return visBuffer==null?0L:visBuffer.resolves();}
    long packVisCutoutDrawsCount(){return visBuffer==null?0L:visBuffer.cutoutVisDraws();}
    long softDispatchesCount(){return visBuffer==null?0L:visBuffer.softDispatches();}
    long nativeSolidMeshDrawsCount(){return meshShader==null?0L:meshShader.nativeSolidDraws();}
    String sessionGpuTimingsSummary(){return timings==null?"disabled":timings.compactSummary();}
    int drawPackVisSolidAndResolve(RenderPass pass,String meshSource,int colorVkFormat,int depthVkFormat,
                                   boolean runSoftRaster,
                                   java.util.function.IntSupplier solidBatchDrawer,
                                   Runnable softBatchDispatcher){
        return drawPackVisSolidAndResolve(null,pass,meshSource,colorVkFormat,depthVkFormat,runSoftRaster,solidBatchDrawer,null,null,softBatchDispatcher);
    }
    int drawPackVisSolidAndResolve(Frame frame,RenderPass pass,String meshSource,int colorVkFormat,int depthVkFormat,
                                   boolean runSoftRaster,
                                   java.util.function.IntSupplier solidBatchDrawer,
                                   Runnable softBatchDispatcher){
        return drawPackVisSolidAndResolve(frame,pass,meshSource,colorVkFormat,depthVkFormat,runSoftRaster,solidBatchDrawer,null,null,softBatchDispatcher);
    }
    int drawPackVisSolidAndResolve(Frame frame,RenderPass pass,String meshSource,int colorVkFormat,int depthVkFormat,
                                   boolean runSoftRaster,
                                   java.util.function.IntSupplier solidBatchDrawer,
                                   java.util.function.IntSupplier cutoutBatchDrawer,
                                   boolean[] cutoutHandledOut,
                                   Runnable softBatchDispatcher){
        if(visBuffer==null)return -1;
        return visBuffer.executeSolidAndResolve(pass,meshSource,colorVkFormat,depthVkFormat,runSoftRaster,
                frame==null?null:frame.timing(),solidBatchDrawer,cutoutBatchDrawer,cutoutHandledOut,softBatchDispatcher);
    }
    boolean drawPackIndexedCutoutVisSplit(Frame frame,RenderPass pass,String meshSource,int depthVkFormat,
                                          int batch,int first,int maximum,GpuBuffer instancesBuf,long instanceByteOffset) {
        if(visBuffer==null||!visBuffer.cutoutVisActive()||quadIndexing==null||frame==null||!frame.dispatched
                ||!frame.splitIndexed||frame.indexedCutout==null||frame.indexedCutoutCounts==null) return false;
        if(!(instancesBuf instanceof VulkanGpuBuffer vkInstances)) return false;
        boolean late=frame.drawLate;
        if(late&&!frame.lateDrawn)throw new IllegalStateException("No late commands for this frame");
        NativeBuffer commands=late?frame.indexedCutoutLate:frame.indexedCutout;
        if(commands==null) return false;
        long counter=((late?(long)frame.slot.batchCapacity:0L)+batch)*4L;
        boolean ok=visBuffer.drawIndexedVisSplitBatch(pass,meshSource,depthVkFormat,true,quadIndexing,
                commands,frame.indexedCutoutCounts,frame.slot.transitions,vkInstances,instanceByteOffset,first,maximum,counter);
        if(ok){indexedDraws++;indirectCountDraws++;}
        return ok;
    }
    boolean drawPackMeshCutoutVisSplit(Frame frame,RenderPass pass,String meshSource,
                                       int colorVkFormat,int depthVkFormat,
                                       int batch,GpuBuffer instancesBuf,long instanceByteOffset) {
        if(meshShader==null||!meshShader.packActive()||visBuffer==null||!visBuffer.cutoutVisActive()
                ||frame==null||!frame.dispatched||!frame.packMesh||!frame.splitIndexed
                ||frame.indexedCutout==null||frame.indexedCutoutCounts==null
                ||frame.slot.packMeshIndirect==null||frame.slot.packFlatMeshlets==null) return false;
        if(!(instancesBuf instanceof VulkanGpuBuffer vkInstances)) return false;
        boolean late=frame.drawLate;
        if(late&&!frame.lateDrawn)throw new IllegalStateException("No late commands for this frame");
        int batchSlot=frame.slot.batchCapacity*4+(late?frame.slot.batchCapacity:0)+batch;
        boolean ok=meshShader.drawPackSplitBatch(pass,meshSource,true,true,true,colorVkFormat,depthVkFormat,
                frame.slot.packMeshIndirect,frame.slot.packFlatMeshlets,frame.slot.transitions,
                vkInstances,instanceByteOffset,batchSlot);
        if(ok)indirectCountDraws++;
        return ok;
    }
    boolean drawPackIndexedVisSplit(Frame frame,RenderPass pass,String meshSource,int depthVkFormat,
                                    int batch,int first,int maximum,GpuBuffer instancesBuf,long instanceByteOffset) {
        if(visBuffer==null||!visBuffer.isActive()||quadIndexing==null||frame==null||!frame.dispatched
                ||!frame.splitIndexed||frame.indexedSplitCounts==null) return false;
        if(!(instancesBuf instanceof VulkanGpuBuffer vkInstances)) return false;
        boolean late=frame.drawLate;
        if(late&&!frame.lateDrawn)throw new IllegalStateException("No late commands for this frame");
        NativeBuffer commands=late?frame.indexedLate:frame.indexedCommands;
        if(commands==null) return false;
        long splitWord=(late?(long)frame.slot.batchCapacity:0L)+batch;
        long counter=(splitWord*2L)*4L;
        boolean ok=visBuffer.drawIndexedVisSplitBatch(pass,meshSource,depthVkFormat,quadIndexing,
                commands,frame.indexedSplitCounts,frame.slot.transitions,vkInstances,instanceByteOffset,first,maximum,counter);
        if(ok){indexedDraws++;indirectCountDraws++;}
        return ok;
    }
    boolean dispatchPackSoftRasterSplit(Frame frame,RenderPass pass,String meshSource,
                                        int batch,GpuBuffer instancesBuf,long instanceByteOffset) {
        if(visBuffer==null||!visBuffer.computeRasterActive()||frame==null||!frame.dispatched||!frame.packComputeRaster
                ||frame.slot.softIndirect==null||frame.slot.softTiles==null) return false;
        if(!(instancesBuf instanceof VulkanGpuBuffer vkInstances)) return false;
        boolean late=frame.drawLate;
        if(late&&!frame.lateDrawn)throw new IllegalStateException("No late commands for this frame");
        int batchSlot=(late?frame.slot.batchCapacity:0)+batch;
        return visBuffer.dispatchSoftRasterBatch(pass,meshSource,frame.slot.softIndirect,frame.slot.softTiles,
                frame.slot.transitions,vkInstances,instanceByteOffset,batchSlot);
    }
    boolean drawMeshBatch(Frame frame,RenderPass pass,boolean preDepth,int batch,int first,int maximum,GpuBuffer instancesBuf) {
        if(meshShader==null||!meshShader.isActive()||frame==null||!frame.dispatched) return false;
        if(!(instancesBuf instanceof VulkanGpuBuffer vkInstances)) return false;
        boolean late=frame.drawLate;
        if(late&&!frame.lateDrawn)throw new IllegalStateException("No late commands for this frame");
        int controlWord=(int)((late?lateCountOffset(frame.slot,batch):drawCountOffset(batch))/4);
        long taskIndirectOffset=((long)(late?frame.slot.batchCapacity+batch:batch))*16L;
        var commands=late?frame.slot.lateCommands:frame.slot.commands;
        var indirect=meshShader.usesTaskShader()?frame.slot.meshIndirect:(late?frame.slot.lateMeshIndirect:frame.slot.meshIndirect);
        return meshShader.drawBatch(pass,preDepth,commands,frame.slot.transitions,
                frame.slot.control,indirect,taskIndirectOffset,
                vkInstances,first,maximum,controlWord);
    }
    boolean drawPackMeshSplit(Frame frame,RenderPass pass,String meshSource,boolean solid,
                              int colorVkFormat,int depthVkFormat,
                              int batch,int first,int maximum,GpuBuffer instancesBuf,long instanceByteOffset) {
        return drawPackMeshSplit(frame,pass,meshSource,solid,false,colorVkFormat,depthVkFormat,batch,first,maximum,instancesBuf,instanceByteOffset);
    }
    boolean drawPackMeshSplit(Frame frame,RenderPass pass,String meshSource,boolean solid,boolean visBuffer,
                              int colorVkFormat,int depthVkFormat,
                              int batch,int first,int maximum,GpuBuffer instancesBuf,long instanceByteOffset) {
        if(meshShader==null||!meshShader.packActive()||frame==null||!frame.dispatched
                ||!frame.packMesh||!frame.splitIndexed||frame.indexedSplitCounts==null
                ||frame.slot.packMeshIndirect==null||frame.slot.packFlatMeshlets==null) return false;
        if(!(instancesBuf instanceof VulkanGpuBuffer vkInstances)) return false;
        boolean late=frame.drawLate;
        if(late&&!frame.lateDrawn)throw new IllegalStateException("No late commands for this frame");
        int batchSlot=(int)(((late?(long)frame.slot.batchCapacity:0L)+batch)*2L+(solid?0L:1L));
        boolean ok=meshShader.drawPackSplitBatch(pass,meshSource,solid,visBuffer,colorVkFormat,depthVkFormat,
                frame.slot.packMeshIndirect,frame.slot.packFlatMeshlets,frame.slot.transitions,
                vkInstances,instanceByteOffset,batchSlot);
        if(ok)indirectCountDraws++;
        return ok;
    }
    boolean drawNativeSolidMeshSplit(Frame frame,RenderPass pass,boolean preDepth,
                                     int batch,GpuBuffer instancesBuf,long instanceByteOffset) {
        if(meshShader==null||!bdaEnabled||!meshShader.nativeSolidActive()||frame==null||!frame.dispatched
                ||!frame.packMesh||!frame.splitIndexed||frame.indexedSplitCounts==null
                ||frame.slot.packMeshIndirect==null||frame.slot.packFlatMeshlets==null) return false;
        if(!(instancesBuf instanceof VulkanGpuBuffer vkInstances)) return false;
        boolean late=frame.drawLate;
        if(late&&!frame.lateDrawn)throw new IllegalStateException("No late commands for this frame");
        int batchSlot=(int)(((late?(long)frame.slot.batchCapacity:0L)+batch)*2L);
        boolean ok=meshShader.drawNativeSolidSplitBatch(pass,preDepth,
                frame.slot.packMeshIndirect,frame.slot.packFlatMeshlets,frame.slot.transitions,
                vkInstances,instanceByteOffset,batchSlot);
        if(ok)indirectCountDraws++;
        return ok;
    }
    void restoreMeshPass(RenderPass pass){if(meshShader!=null)meshShader.restorePass(pass);}
    boolean drawCount(Frame frame,RenderPass pass,int batch,int first,int maximum) {
        return drawCount(frame,pass,batch,first,maximum,false);
    }
    boolean drawIndexedCutout(Frame frame,RenderPass pass,int batch,int first,int maximum) {
        if(!indirectCount||maximum>maxDrawsPerBatch||!frame.splitIndexed
                ||frame.indexedCutout==null||frame.indexedCutoutCounts==null)return false;
        boolean late=frame.drawLate;
        if(late&&!frame.lateDrawn)throw new IllegalStateException("No late commands for this frame");
        NativeBuffer commands=late?frame.indexedCutoutLate:frame.indexedCutout;
        if(commands==null)return false;
        long counter=((late?(long)frame.slot.batchCapacity:0L)+batch)*4L;
        VulkanIndirectCount.drawIndexed(pass,commands.slice(first*20L,maximum*20L),maximum,frame.indexedCutoutCounts,counter);
        indexedDraws++;indirectCountDraws++;
        return true;
    }
    boolean drawIndexedSplit(Frame frame,RenderPass pass,int batch,int first,int maximum,boolean solid) {
        if(!indirectCount||maximum>maxDrawsPerBatch||!frame.splitIndexed||frame.indexedSplitCounts==null)return false;
        boolean late=frame.drawLate;
        if(late&&!frame.lateDrawn)throw new IllegalStateException("No late commands for this frame");
        NativeBuffer commands=solid?(late?frame.indexedLate:frame.indexedCommands):(late?frame.indexedDiscardLate:frame.indexedDiscard);
        if(commands==null)throw new IllegalStateException("Missing indexed commands");
        long splitWord=(late?(long)frame.slot.batchCapacity:0L)+batch;
        long counter=(splitWord*2L+(solid?0L:1L))*4L;
        VulkanIndirectCount.drawIndexed(pass,commands.slice(first*20L,maximum*20L),maximum,frame.indexedSplitCounts,counter);
        indexedDraws++;indirectCountDraws++;
        return true;
    }
    boolean drawCount(Frame frame,RenderPass pass,int batch,int first,int maximum,boolean indexed) {
        if(!indirectCount || maximum>maxDrawsPerBatch) return false;
        boolean late=frame.drawLate;
        if(late&&!frame.lateDrawn)throw new IllegalStateException("No late commands for this frame");
        long counter=late?lateCountOffset(frame.slot,batch):drawCountOffset(batch);
        if(indexed) {
            if(frame.splitIndexed&&frame.indexedSplitCounts!=null) {
                drawIndexedSplit(frame,pass,batch,first,maximum,true);
                drawIndexedSplit(frame,pass,batch,first,maximum,false);
                return true;
            }
            NativeBuffer commands=late?frame.indexedLate:frame.indexedCommands;
            if(commands==null)throw new IllegalStateException("Missing indexed commands");
            VulkanIndirectCount.drawIndexed(pass,commands.slice(first*20L,maximum*20L),maximum,frame.slot.control,counter);indexedDraws++;
        } else VulkanIndirectCount.draw(pass,(late?frame.slot.lateCommands:frame.slot.commands).slice(first*16L,maximum*16L),maximum,
                frame.slot.control,counter);
        indirectCountDraws++; return true;
    }
    /** Late-stage visible counters follow the first-stage block, one batch capacity further. */
    static long lateCountOffset(Slot slot,int batch){return drawCountOffset(batch)+slot.batchCapacity*4L;}
    void bindQuadIndices(RenderPass pass){quadIndexing.bind(pass,false);}
    void bindQuadIndices(RenderPass pass,Frame frame){quadIndexing.bind(pass,frame!=null&&frame.useShortIndices);}
    /** The visible counters follow every traversal/selected-cut dispatch header. */
    static long drawCountOffset(int batch) {
        if(batch<0)throw new IllegalArgumentException("Negative draw batch");
        return QUEUE_LEVELS*16L+batch*4L;
    }
    /** Vulkan reports a uint32 limit; a negative Java int means at least 2^31 draws. */
    static int maxDrawsPerBatch(int rawLimit) {
        return rawLimit<0?Integer.MAX_VALUE:Math.max(1,rawLimit);
    }
    void endFrame() {
        if(pendingTableCopy)flushPendingTableUploadStandalone();
        if(currentFrame!=null&&currentFrame.timing()!=null) {
            VkCommandBuffer shared=VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
            var command=shared!=null?shared:encoder.allocateAndBeginTransientCommandBuffer();
            if(currentFrame.postTimed)currentFrame.timing().endSpan(command,VulkanGpuTimings.Stage.POST_FRAME_SPAN);
            currentFrame.timing().endSpan(command,VulkanGpuTimings.Stage.WORLD_FRAME_SPAN);
            if(shared==null){check(vkEndCommandBuffer(command),"finish frame timing");encoder.execute(command);}
        }
        if(currentFrame!=null && (currentFrame.dispatched
                || currentFrame.tableUploaded
                || currentFrame.slot.submission!=null && currentFrame.slot.submission.used
                || currentFrame.timing()!=null && currentFrame.timing().hasQueries())) {
            currentFrame.slot.statsReady=currentFrame.feedbackWritten;
            currentFrame.slot.submitIndex=VulkanCommandEncoderAccess.currentSubmitIndex(encoder);
            currentFrame.slot.fence=RenderSystem.getDevice().createCommandEncoder().createFence();
        }
        currentFrame=null;
    }
    List<LodNodeKey> drainStreamingRequests() {
        return drainStreamingRequests(Integer.MAX_VALUE);
    }
    List<LodNodeKey> drainStreamingRequests(int maximum) {
        return feedback.drainWithPriority(Math.max(0,maximum),REQUEST_CAPACITY);
    }
    int drainStreamingRequestsPacked(int maximum,
                                     java.util.function.LongConsumer packedConsumer,
                                     java.util.function.Consumer<LodNodeKey> overflowConsumer) {
        return drainStreamingRequestsPacked(maximum, REQUEST_CAPACITY, packedConsumer, overflowConsumer);
    }
    int drainStreamingRequestsPacked(int maximum, int highMaximum,
                                     java.util.function.LongConsumer packedConsumer,
                                     java.util.function.Consumer<LodNodeKey> overflowConsumer) {
        return feedback.drainWithPriorityPacked(Math.max(0, maximum), Math.max(0, highMaximum), packedConsumer, overflowConsumer);
    }
    private int selectReusableSlot(boolean allowReuse, long sceneEpoch, boolean periodicSyscall) {
        if (allowReuse && gpuTableVersion == tableVersion) {
            int matchingInFlight = -1;
            for (int i = 0; i < slots.length; i++) {
                Slot s = slots[i];
                if (s != null && s.version == tableVersion && s.cachedSceneEpoch == sceneEpoch) {
                    if (s.fence == null) return i;
                    matchingInFlight = i;
                }
            }
            if (matchingInFlight >= 0 && !periodicSyscall) {
                poll(true);
                Slot s = slots[matchingInFlight];
                if (s != null && s.fence == null) return matchingInFlight;
                for (int i = 0; i < slots.length; i++) {
                    Slot c = slots[i];
                    if (c != null && c.fence == null && c.version == tableVersion && c.cachedSceneEpoch == sceneEpoch) {
                        return i;
                    }
                }
            }
        }
        for (int i = 0; i < slots.length; i++) {
            if (slots[i] == null) slots[i] = new Slot();
            if (slots[i].fence == null) return i;
        }
        if (!periodicSyscall) {
            poll(true);
            for (int i = 0; i < slots.length; i++) {
                if (slots[i] != null && slots[i].fence == null) return i;
            }
        }
        return -1;
    }

    private void poll(boolean allowSyscall) {
        long completed=allowSyscall?-1L:VulkanCommandEncoderAccess.completedSubmitIndex(encoder);
        long pendingThreshold=Long.MAX_VALUE;
        for(Slot slot:slots) if(slot!=null && slot.fence!=null) {
            if(shouldSkipFencePoll(allowSyscall,slot.submitIndex,completed,pendingThreshold)) continue;
            if(!slot.fence.awaitCompletion(0)) {
                if(slot.submitIndex>=0L && slot.submitIndex<pendingThreshold) {
                    pendingThreshold=slot.submitIndex;
                }
                continue;
            }
            if(submissions!=null&&slot.submission!=null)submissions.completed(slot.submission);
            if(slot.statsReady) readFeedback(slot);
            if(timings!=null) timings.complete(slot.timing);
            slot.timing=null;
            slot.statsReady=false;
            slot.submitIndex=-1L;
            slot.fence.close(); slot.fence=null;
            slot.lastUsedNanos = System.nanoTime();
            if(pendingUploadSlot!=slot&&slot.uploadStaging!=null&&slot.uploadStaging.size()>UPLOAD_STAGING_KEEP_MAX) {
                slot.uploadStaging.close();
                slot.uploadStaging=null;
            }
        }
    }

    static boolean shouldReclaimSurplusSlot(int slotIndex, int minWarmSlots, boolean isFree,
                                            boolean isPendingUpload, boolean isActiveSlot,
                                            long lastUsedNanos, long nowNanos, long thresholdNanos) {
        return thresholdNanos > 0L && slotIndex >= minWarmSlots && isFree && !isPendingUpload && !isActiveSlot
                && (nowNanos - lastUsedNanos) >= thresholdNanos;
    }

    static boolean shouldReclaimModeBuffers(boolean modeActive, long lastModeUsedNanos,
                                            long nowNanos, long thresholdNanos) {
        return thresholdNanos > 0L && !modeActive && lastModeUsedNanos != 0L
                && (nowNanos - lastModeUsedNanos) >= thresholdNanos;
    }

    private void reclaimIdleSlotsAndModeBuffers(long now, Slot activeSlot, boolean wantSplitMesh,
                                                boolean wantSoftTiles, boolean wantOrdered) {
        if ((now - lastReclaimCheckNanos) < 1_000_000_000L) return;
        lastReclaimCheckNanos = now;

        for (int i = MIN_WARM_SLOTS; i < slots.length; i++) {
            Slot s = slots[i];
            if (s == null) continue;
            if (shouldReclaimSurplusSlot(i, MIN_WARM_SLOTS, s.fence == null, pendingUploadSlot == s,
                    activeSlot == s, s.lastUsedNanos, now, SLOT_IDLE_RECLAIM_NANOS)) {
                if (quadIndexing != null) {
                    quadIndexing.remove(s);
                    quadIndexing.remove(s.lateKey);
                }
                s.close();
                slots[i] = null;
                idleSlotsReclaimed++;
            }
        }

        boolean reclaimPackMesh = shouldReclaimModeBuffers(wantSplitMesh, lastPackMeshUsedNanos, now, MODE_IDLE_RECLAIM_NANOS);
        boolean reclaimSoftTiles = shouldReclaimModeBuffers(wantSoftTiles, lastSoftTilesUsedNanos, now, MODE_IDLE_RECLAIM_NANOS);
        boolean reclaimOrdered = shouldReclaimModeBuffers(wantOrdered, lastOrderedUsedNanos, now, MODE_IDLE_RECLAIM_NANOS);
        boolean anyReclaimed = false;
        for (Slot s : slots) {
            if (s == null || s.fence != null) continue;
            if (reclaimPackMesh) anyReclaimed |= s.reclaimPackMeshBuffers();
            if (reclaimSoftTiles) {
                anyReclaimed |= s.reclaimSoftTileBuffers();
                if (quadIndexing != null) {
                    quadIndexing.removeSoft(s);
                    quadIndexing.removeSoft(s.lateKey);
                }
            }
            if (reclaimOrdered) anyReclaimed |= s.reclaimOrderedBuffers();
            if (pendingUploadSlot != s && s.uploadStaging != null && SLOT_IDLE_RECLAIM_NANOS > 0L
                    && (now - s.lastStagingUsedNanos) >= SLOT_IDLE_RECLAIM_NANOS) {
                s.uploadStaging.close();
                s.uploadStaging = null;
                anyReclaimed = true;
            }
        }
        if (anyReclaimed) modeBuffersReclaimed++;
        if (visBuffer != null) visBuffer.reclaimIdleTargets(now, MODE_IDLE_RECLAIM_NANOS);
        if (nativeSoftRaster != null) nativeSoftRaster.reclaimIdleResources(now, MODE_IDLE_RECLAIM_NANOS);
    }
    private void recordRequestedId(Slot slot,int id) {
        // The ID belongs to the submitted frame's snapshot, which is
        // never mutated until this completed fence has been consumed.
        long pk = slot.submitted.keyPacked(id);
        if (pk != LodNodeKey.UNPACKED) {
            if (LodNodeKey.unpackLevel(pk) == 0 && feedback.isPendingFull()) return;
            if (feedback.addPacked(pk)) readbackRequests++;
        } else {
            var key = slot.submitted.overflowKey(id);
            if (key == null) return;
            if (key.level() == 0 && feedback.isPendingFull()) return;
            if (feedback.add(key)) readbackRequests++;
        }
    }
    private void recordDrawnId(Slot slot,int id,Set<LodNodeKey> used) {
        var key=slot.submitted.key(id);
        if(key!=null){
            used.add(key);
            var receipt=slot.submitted.receipt(id);
            if(receipt!=null){
                long elapsed=receipt.select(slot.feedbackFrameStarted);
                if(elapsed>=0)dev.farfield.diagnostics.PerformanceMetrics.elapsed(dev.farfield.diagnostics.PerformanceMetrics.Stage.FACTS_TO_GPU_SELECTION,elapsed);
            }
        }
    }
    private void readFeedback(Slot slot) {
        int[] st=statScratch;
        long statsPtr=slot.stats.mappedAddress();
        if(statsPtr!=0L) {
            int statWords=diagnosticsEnabled?st.length:17;
            for(int i=0;i<statWords;i++)st[i]=MemoryUtil.memGetInt(statsPtr+i*4L);
        } else try(var mapped=slot.stats.map(0,STAT_BYTES,true,false)) {
            mapped.data().order(ByteOrder.nativeOrder()).asIntBuffer().get(st,0,st.length);
        }
        counts=new Counts(Integer.toUnsignedLong(st[0]),Integer.toUnsignedLong(st[1]),
                Integer.toUnsignedLong(st[2]),Integer.toUnsignedLong(st[3]),Integer.toUnsignedLong(st[4]),
                Integer.toUnsignedLong(st[5]),Integer.toUnsignedLong(st[6]),Integer.toUnsignedLong(st[7]));
        visitedNodes=Integer.toUnsignedLong(st[8]);
        int requested=Integer.min(REQUEST_CAPACITY,st[9]);
        if(slot.requestsReady)requestedNodes+=Integer.toUnsignedLong(st[9]);
        compactedCommands=Integer.toUnsignedLong(st[10]);
        lodHizRejected=Integer.toUnsignedLong(st[11]);
        activeHandoffs=Integer.toUnsignedLong(st[12]);
        if(slot.requestsReady){handoffsStarted+=Integer.toUnsignedLong(st[13]);
            hysteresisHolds=Integer.toUnsignedLong(st[14]);throttledRequests+=Integer.toUnsignedLong(st[15]);}
        drawFeedbackTotal=Integer.toUnsignedLong(st[16]);
        if(diagnosticsEnabled){firstStageQuads=Integer.toUnsignedLong(st[17]);finalStageQuads=Integer.toUnsignedLong(st[18]);
            lateStageQuads=Integer.toUnsignedLong(st[19]);}
        int drawn=(int)Math.min(drawFeedbackTotal,slot.nodeCapacity);
        long reqPtr=slot.requests.mappedAddress();
        if(requested>0&&slot.requestsReady)streamingActiveUntil=System.nanoTime()+2_000_000_000L;
        if(requested>0&&slot.requestsReady&&!feedback.isFull()&&!(motionActive&&feedback.size()>=2048)) {
            if(reqPtr!=0L) {
                for(int i=0;i<requested&&!feedback.isFull();i++)recordRequestedId(slot,MemoryUtil.memGetInt(reqPtr+(long)i*4L));
            } else try(var mapped=slot.requests.map(0,requested*4L,true,false)) {
                ByteBuffer b=mapped.data().order(ByteOrder.nativeOrder());
                for(int i=0;i<requested&&!feedback.isFull();i++)recordRequestedId(slot,b.getInt());
            }
        }
        slot.requestsReady=false;
        if(!slot.drawFeedbackWritten)return;
        slot.drawFeedbackWritten=false;
        long now=System.nanoTime();
        long drawFeedbackInterval=motionActive?1_000_000_000L:250_000_000L;
        if(now-lastDrawFeedback<drawFeedbackInterval)return;lastDrawFeedback=now;
        // Sized up front: growing from the default capacity rehashed tens of thousands of keys every 250 ms.
        var used=new it.unimi.dsi.fastutil.objects.ObjectOpenHashSet<LodNodeKey>(Math.max(16,drawn));
        if(drawn>0) {
            if(reqPtr!=0L) {
                long basePtr=reqPtr+REQUEST_CAPACITY*4L;
                for(int i=0;i<drawn;i++)recordDrawnId(slot,MemoryUtil.memGetInt(basePtr+(long)i*4L),used);
            } else try(var mapped=slot.requests.map(REQUEST_CAPACITY*4L,drawn*4L,true,false)){
                var data=mapped.data().order(ByteOrder.nativeOrder());
                for(int i=0;i<drawn;i++)recordDrawnId(slot,data.getInt(),used);
            }
        }
        recentlyDrawn=Collections.unmodifiableSet(used);
        if(DRAWN_UNION)synchronized(drawnUnion){drawnUnion.addAll(used);}
    }
    long dispatches(){return dispatches;} long frames(){return frames;} Counts counts(){return counts;}
    void resetTimings(){if(timings!=null)timings.reset();}
    String preparationFailure(){return preparationFailure;}
    long pyramidBytes(){return pyramid==null?0:pyramid.size();}
    private long lastMemorySample;
    private Map<String,Long> memorySample=Map.of();
    private Map<String,Long> memoryDiagnostics() {
        long now=System.nanoTime();
        if(now-lastMemorySample<1_000_000_000L)return memorySample;
        long tables=0;
        for(NativeBuffer b:new NativeBuffer[]{gpuNodes,gpuCandidates,gpuParts,gpuRoots,gpuQueue})
            if(b!=null&&!b.isClosed())tables+=b.size();
        for(Slot slot:slots)if(slot!=null)for(NativeBuffer b:new NativeBuffer[]{slot.uploadStaging,
                slot.control,slot.commands,slot.lateCommands,slot.commandKeys,slot.lateCommandKeys,
                slot.meshIndirect,slot.lateMeshIndirect,slot.packMeshIndirect,slot.packFlatMeshlets,
                slot.softIndirect,slot.softTiles,slot.ordered,slot.sorted,slot.sortedIndices,
                slot.stats,slot.deviceStats,slot.requests,slot.transitions,slot.ranges,slot.compaction})
            if(b!=null&&!b.isClosed())tables+=b.size();
        if(quadIndexing!=null)tables+=quadIndexing.bytes();
        long allocations=0,blocks=0,deviceUsage=0,deviceBudget=0;
        try(var stack=MemoryStack.stackPush()) {
            var heaps=VkPhysicalDeviceMemoryProperties.calloc(stack);
            vkGetPhysicalDeviceMemoryProperties(device.vkDevice().getPhysicalDevice(),heaps);
            var budgets=org.lwjgl.util.vma.VmaBudget.calloc(VK_MAX_MEMORY_HEAPS,stack);
            Vma.vmaGetHeapBudgets(device.vma(),budgets);
            for(int i=0;i<heaps.memoryHeapCount();i++) {
                var b=budgets.get(i);allocations+=b.statistics().allocationBytes();blocks+=b.statistics().blockBytes();
                if((heaps.memoryHeaps(i).flags()&VK_MEMORY_HEAP_DEVICE_LOCAL_BIT)!=0){deviceUsage+=b.usage();deviceBudget+=b.budget();}
            }
        }
        memorySample=Map.of("farfieldTableBytes",tables,"farfieldHistoryBytes",history==null?0:history.size(),
                "minecraftAllocatorBytes",allocations,"minecraftAllocatorReservedBytes",blocks,
                "deviceLocalHeapUsageBytes",deviceUsage,"deviceLocalHeapBudgetBytes",deviceBudget);
        lastMemorySample=now;return memorySample;
    }
    Map<String,Object> diagnostics() {
        return Map.ofEntries(Map.entry("topologyUploads",topologyUploads),Map.entry("tableRebuilds",tableRebuilds),
                Map.entry("memory",memoryDiagnostics()),
                Map.entry("frames",frames),Map.entry("visitedNodes",visitedNodes),Map.entry("streamingRequests",requestedNodes),
                Map.entry("readbackRequests",readbackRequests),Map.entry("compactedCommands",compactedCommands),
                Map.entry("indirectCountSupported",indirectCount),Map.entry("indirectCountDraws",indirectCountDraws),
                Map.entry("indexedQuadDraws",indexedDraws),Map.entry("quadIndexBytes",quadIndexing==null?0:quadIndexing.bytes()),
                Map.entry("quadIndexConversions",quadIndexing==null?0:quadIndexing.conversions()),
                Map.entry("diagnosticsEnabled",diagnosticsEnabled),
                Map.entry("fusedHiZ",fusedHiZ),
                Map.entry("lodHizRejected",lodHizRejected),
                Map.entry("twoStageDepthFrames",twoStageFrames),Map.entry("nodeTableSize",appliedNodeCount),
                Map.entry("cachedFrames",cachedFrames),
                Map.entry("recentlyDrawnNodes",recentlyDrawn.size()),Map.entry("drawnByLevel",byLevel(recentlyDrawn)),Map.entry("drawnUnionByLevel",DRAWN_UNION?drawnUnionByLevel():"off"),Map.entry("sectionTimeline",dev.farfield.diagnostics.SectionTimeline.ENABLED?sectionTimelineReport():"off"),Map.entry("firstStageQuads",firstStageQuads),Map.entry("finalStageQuads",finalStageQuads),Map.entry("drawFeedbackTotal",drawFeedbackTotal),
                Map.entry("drawFeedbackTruncated",drawFeedbackTotal>appliedNodeSpan),Map.entry("contentLod",false),
                Map.entry("queuedStreamingRequests",feedback.size()),Map.entry("requestCapacity",REQUEST_CAPACITY),
                Map.entry("progressiveRefreshes",progressiveRefreshes),Map.entry("singleStageFrames",singleStageFrames),Map.entry("cachedCutRefinements",cachedCutRefinements),
                Map.entry("lateStages",lateStages),Map.entry("topologyUpdateMaxMs",topologyUpdateMaxNanos/1e6),
                Map.entry("topologySlowUpdates",topologySlowUpdates),Map.entry("topologySlowNodes",topologySlowNodes),
                Map.entry("topologySlowMaxNodes",topologySlowMaxNodes),Map.entry("topologyKnownStepFrames",knownStepFrames),Map.entry("lateStageQuads",lateStageQuads),
                Map.entry("refinementMetric","projected-node-area"),
                Map.entry("reuseMissSlot",reuseMissSlot),Map.entry("reuseMissHandoff",reuseMissHandoff),
                Map.entry("reuseMissRefresh",reuseMissRefresh),
                Map.entry("reuseMissViewport",reuseMissViewport),
                Map.entry("orderedGatherDispatches",orderedGatherDispatches),Map.entry("orderedCompactions",orderedCompactions),Map.entry("orderedGatherCopyCalls",orderedGatherCopyCalls),Map.entry("orderedGatherReuses",orderedGatherReuses),
                Map.entry("orderedIndexUploads",orderedIndexUploads),Map.entry("orderedIndexBytes",orderedIndexBytes),
                Map.entry("nodeTableSlots",appliedNodeSpan),Map.entry("tableVersions",tableVersion),
                Map.entry("fullTableUploads",fullTableUploads),Map.entry("partialTableUploads",partialTableUploads),
                Map.entry("tableUploadBytes",tableUploadBytes),Map.entry("dirtyNodeRecords",dirtyNodeRecords),
                Map.entry("dirtyCandidateRecords",dirtyCandidateRecords),Map.entry("dirtyPartRecords",dirtyPartRecords),
                Map.entry("lodScreenPixels",screenPixels),Map.entry("preparationFailure",preparationFailure),
                Map.entry("transitionsEnabled",transitionsEnabled),Map.entry("activeHandoffs",activeHandoffs),
                 Map.entry("handoffsStarted",handoffsStarted),Map.entry("hysteresisHolds",hysteresisHolds),
                 Map.entry("throttledRequests",throttledRequests),Map.entry("handoffMillis",LodHandoff.DURATION_MILLIS),
                 Map.entry("slotStarvations",slotStarvations),Map.entry("reentrantFallbacks",reentrantFallbacks),
                 Map.entry("idleSlotsReclaimed",idleSlotsReclaimed),Map.entry("modeBuffersReclaimed",modeBuffersReclaimed),
                 Map.entry("meshShaderSupported",((VulkanDeviceAccessor)device).farfield$enabledFeatures().contains(VulkanMeshShader.FEATURE)),
                 Map.entry("meshShaderActive",meshShaderActive()),
                 Map.entry("packMeshShaderActive",packMeshShaderActive()),
                 Map.entry("packVisBufferActive",packVisBufferActive()),
                 Map.entry("packVisBufferResolves",visBuffer==null?0L:visBuffer.resolves()),
                 Map.entry("packVisCutoutDraws",packVisCutoutDrawsCount()),
                 Map.entry("packVisBufferIndexedDraws",visBuffer==null?0L:visBuffer.indexedVisDraws()),
                 Map.entry("packVisBufferBytes",visBuffer==null?0L:visBuffer.visBytes()),
                 Map.entry("packComputeRasterActive",packComputeRasterActive()),
                 Map.entry("packComputeRasterDispatches",visBuffer==null?0L:visBuffer.softDispatches()),
                 Map.entry("packComputeRasterBytes",visBuffer==null?0L:visBuffer.softBytes()),
                 Map.entry("packAsyncSoftCompute",visBuffer!=null&&visBuffer.asyncSoftComputeActive()),
                 Map.entry("packAsyncSoftOverlaps",visBuffer==null?0L:visBuffer.asyncOverlaps()),
                 Map.entry("packAsyncSoftFallbacks",visBuffer==null?0L:visBuffer.asyncFallbacks()),
                 Map.entry("nativeSoftRasterActive",nativeSoftRasterActive()),
                 Map.entry("nativeSoftRasterDispatches",nativeSoftRaster==null?0L:(long)nativeSoftRaster.diagnostics().get("nativeSoftRasterDispatches")),
                 Map.entry("nativeSoftSpillDraws",nativeSoftRaster==null?0L:(long)nativeSoftRaster.diagnostics().get("nativeSoftSpillDraws")),
                 Map.entry("nativeSoftMerges",nativeSoftRaster==null?0L:(long)nativeSoftRaster.diagnostics().get("nativeSoftMerges")),
                 Map.entry("nativeSoftRasterBytes",nativeSoftRaster==null?0L:nativeSoftRaster.bytes()),
                 Map.entry("nativeSoftRasterFailure",nativeSoftRaster==null?"":(String)nativeSoftRaster.diagnostics().get("nativeSoftRasterFailure")),
                 Map.entry("nativeSoftTileSize",nativeSoftRaster==null?0:nativeSoftRaster.tileSize()),
                 Map.entry("nativeSoftNativeDepthCull",VulkanNativeSoftRaster.nativeDepthCullEnabled()),
                 Map.entry("nativeSoftMaxTexBbox",VulkanNativeSoftRaster.maxTexBboxPx()),
                 Map.entry("nativeAsyncSoftCompute",nativeSoftRaster!=null&&nativeSoftRaster.asyncActive()),
                 Map.entry("nativeAsyncOverlaps",nativeSoftRaster==null?0L:(long)nativeSoftRaster.diagnostics().get("nativeAsyncOverlaps")),
                 Map.entry("nativeAsyncFallbacks",nativeSoftRaster==null?0L:(long)nativeSoftRaster.diagnostics().get("nativeAsyncFallbacks")),
                 Map.entry("meshShaderMode",meshShader==null?"off":meshShader.mode()),
                 Map.entry("meshShaderDraws",meshShader==null?0L:meshShader.draws()),
                 Map.entry("meshShaderQuadsPerMeshlet",meshShader==null?0:meshShader.quadsPerMeshlet()),
                 Map.entry("meshShaderFailure",meshShader==null?"":meshShader.failure()),
                 Map.entry("prepareBreakdown",prepareBreakdownSnapshot()),
                 Map.entry("gpuTimings",timings==null?Map.of("enabled",false):timings.snapshot()));
    }
    static int nextTableCapacity(int required,int floor){
        int min=Math.max(floor,Math.max(1,required));
        if(min<=131_072) return Math.max(floor,Integer.highestOneBit(Math.max(1,min-1))<<1);
        long withHeadroom=(long)min+(min>>>3);
        long aligned=(withHeadroom+131_071L)&~131_071L;
        if(min<=2_097_152&&aligned>2_097_152L) aligned=2_097_152L;
        return (int)Math.min(Integer.MAX_VALUE-8,aligned);
    }
    private void ensureSharedQueue(int nodes){
        if(gpuQueue!=null&&gpuQueueCapacity>=nodes) return;
        int cap=nextTableCapacity(nodes,4096);
        NativeBuffer next=NativeBuffer.create(device,(long)cap*QUEUE_LEVELS*4L,GpuBuffer.USAGE_COPY_DST,false);
        if(gpuQueue!=null) gpuQueue.close();
        gpuQueue=next;
        gpuQueueCapacity=cap;
    }
    /** Ensure handoff history and visibility bit/word buffers together in one GPU transfer submission. */
    private void ensureHistory(int nodes){
        boolean growHistory=history==null||historyCapacity<nodes;
        int capacity=growHistory?nextTableCapacity(nodes,4096):historyCapacity;
        long visibilityBytes=capacity*4L;
        boolean growVisibility=visibility==null||visibility.size()<visibilityBytes;
        if(!growHistory&&!growVisibility&&!resetHistory)return;
        boolean updateVisibility=growVisibility||resetHistory;
        boolean updateHistory=growHistory||resetHistory;
        NativeBuffer previousVisibility=visibility;
        NativeBuffer previousHistory=history;
        NativeBuffer nextVisibility=visibility;
        NativeBuffer nextHistory=history;
        try {
            if(growVisibility) nextVisibility=NativeBuffer.create(device,visibilityBytes,GpuBuffer.USAGE_COPY_SRC|GpuBuffer.USAGE_COPY_DST,false);
            if(growHistory) nextHistory=NativeBuffer.create(device,capacity*48L,GpuBuffer.USAGE_COPY_SRC|GpuBuffer.USAGE_COPY_DST,false);
            VkCommandBuffer shared=VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
            VkCommandBuffer command=shared!=null?shared:encoder.allocateAndBeginTransientCommandBuffer();
            try(MemoryStack stack=MemoryStack.stackPush()){
                barrier(command,VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,VK_ACCESS_MEMORY_WRITE_BIT,
                        VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_READ_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,stack);
                if(updateVisibility){
                    long preservedVis=previousVisibility==null||resetHistory||previousVisibility==nextVisibility?0:previousVisibility.size();
                    vkCmdFillBuffer(command,nextVisibility.vkBuffer(),preservedVis,nextVisibility.size()-preservedVis,0);
                    if(preservedVis>0){
                        vkCmdCopyBuffer(command,previousVisibility.vkBuffer(),nextVisibility.vkBuffer(),
                                VkBufferCopy.calloc(1,stack).srcOffset(0).dstOffset(0).size(preservedVis));
                    }
                }
                if(updateHistory){
                    long preservedHist=previousHistory==null||resetHistory?0:previousHistory.size();
                    vkCmdFillBuffer(command,nextHistory.vkBuffer(),preservedHist,nextHistory.size()-preservedHist,0);
                    if(preservedHist>0){
                        vkCmdCopyBuffer(command,previousHistory.vkBuffer(),nextHistory.vkBuffer(),
                                VkBufferCopy.calloc(1,stack).srcOffset(0).dstOffset(0).size(preservedHist));
                    }
                }
                barrier(command,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
                if(shared==null)check(vkEndCommandBuffer(command),"initialize handoff history and visibility");
            }
            if(shared==null)encoder.execute(command);
        }catch(RuntimeException|Error failure){
            if(nextVisibility!=null&&nextVisibility!=previousVisibility)nextVisibility.close();
            if(nextHistory!=null&&nextHistory!=previousHistory)nextHistory.close();
            throw failure;
        }
        visibility=nextVisibility;
        history=nextHistory;
        historyCapacity=capacity;
        resetHistory=false;
        if(previousVisibility!=null&&previousVisibility!=nextVisibility)previousVisibility.close();
        if(previousHistory!=null&&previousHistory!=nextHistory)previousHistory.close();
    }
    private void ensurePyramid(int w,int h) {
        if(pyramid!=null && width==w && height==h) return;
        long pixels=0; int mw=w,mh=h; levels=0;
        do { pixels=Math.addExact(pixels,(long)mw*mh); levels++; if(mw==1 && mh==1) break; mw=(mw+1)/2;mh=(mh+1)/2; } while(true);
        if(pixels*4>128L*1024*1024) throw new IllegalArgumentException("HiZ exceeds 128 MiB safety limit");
        if(pyramid!=null){pyramid.close();pyramid=null;}
        width=0;height=0;
        pyramid=NativeBuffer.create(device,pixels*4,GpuBuffer.USAGE_COPY_DST,false); width=w;height=h;
    }
    static void bufferDescriptor(VkWriteDescriptorSet write,int binding,VulkanGpuBuffer buffer,long offset,long size,int type,MemoryStack stack) {
        var info=VkDescriptorBufferInfo.calloc(1,stack).buffer(buffer.vkBuffer()).offset(offset).range(size);
        write.sType$Default().dstBinding(binding).descriptorType(type).descriptorCount(1).pBufferInfo(info);
    }
    static void barrier(VkCommandBuffer command,int sourceStage,int sourceAccess,int targetStage,int targetAccess,MemoryStack stack) {
        var memory=VkMemoryBarrier.calloc(1,stack).sType$Default().srcAccessMask(sourceAccess).dstAccessMask(targetAccess);
        vkCmdPipelineBarrier(command,sourceStage,targetStage,0,memory,null,null);
    }
    static void check(int result,String operation) {
        if(result!=VK_SUCCESS) throw new IllegalStateException("FarField Vulkan failed to "+operation+": "+result);
    }
    @Override public void close() {
        if(topologyWorker!=null){topologyWorker.close();}
        if(visBuffer!=null){visBuffer.close();visBuffer=null;}
        if(nativeSoftRaster!=null){nativeSoftRaster.close();nativeSoftRaster=null;}
        if(asyncCompute!=null){asyncCompute.close();asyncCompute=null;}
        if(quadIndexing!=null){quadIndexing.close();quadIndexing=null;}
        if(meshShader!=null){meshShader.close();meshShader=null;}
        if(closed) return; closed=true; feedback.clear();
        clearPendingTableUpload();
        for(Slot slot:slots) if(slot!=null) slot.close();
        if(gpuNodes!=null){gpuNodes.close();gpuNodes=null;}
        if(gpuCandidates!=null){gpuCandidates.close();gpuCandidates=null;}
        if(gpuParts!=null){gpuParts.close();gpuParts=null;}
        if(gpuRoots!=null){gpuRoots.close();gpuRoots=null;}
        if(gpuQueue!=null){gpuQueue.close();gpuQueue=null;}
        gpuQueueCapacity=0;
        if(timings!=null)timings.close();
        if(submissions!=null)submissions.close();
        if(pyramid!=null) pyramid.close();
        if(history!=null)history.close();
        if(visibility!=null)visibility.close();
        encoder.queueForDestroy(()->{hizPipeline.destroy();traversalPipeline.destroy();orderedGatherPipeline.destroy();orderedCompactPipeline.destroy();softExpandPipeline.destroy();softExpandPipeline32.destroy();vkDestroySampler(device.vkDevice(),sampler,null);});
    }
    private int collectDirtySpans(BitSet dirty,int span,int wordsPerRecord,int maxGapRecords,int targetId,int[] cursor) {
        int count=0,spanIdx=cursor[0],stagingWord=cursor[1];
        int first=dirty.nextSetBit(0);
        while(first>=0&&first<span) {
            int end=Math.min(span,dirty.nextClearBit(first));
            count+=end-first;
            while(true) {
                int next=dirty.nextSetBit(end);
                if(next<0||next>=span||next-end>maxGapRecords) break;
                int nextEnd=Math.min(span,dirty.nextClearBit(next));
                count+=nextEnd-next;
                end=nextEnd;
            }
            if(spanIdx>=spanTarget.length) {
                int newCap=spanTarget.length*2;
                spanTarget=Arrays.copyOf(spanTarget,newCap);
                spanSrcWord=Arrays.copyOf(spanSrcWord,newCap);
                spanStagingWord=Arrays.copyOf(spanStagingWord,newCap);
                spanWords=Arrays.copyOf(spanWords,newCap);
            }
            int wordLen=(end-first)*wordsPerRecord;
            spanTarget[spanIdx]=targetId;
            spanSrcWord[spanIdx]=first*wordsPerRecord;
            spanStagingWord[spanIdx]=stagingWord;
            spanWords[spanIdx]=wordLen;
            spanIdx++;
            stagingWord+=wordLen;
            first=dirty.nextSetBit(end);
        }
        cursor[0]=spanIdx;
        cursor[1]=stagingWord;
        return count;
    }
    private void clearPendingTableUpload() {
        if(pendingOldNodes!=null){pendingOldNodes.close();pendingOldNodes=null;}
        if(pendingOldCandidates!=null){pendingOldCandidates.close();pendingOldCandidates=null;}
        if(pendingOldParts!=null){pendingOldParts.close();pendingOldParts=null;}
        if(pendingOldRoots!=null){pendingOldRoots.close();pendingOldRoots=null;}
        pendingTableCopy=false;pendingUploadSlot=null;
        pendingS1=pendingS2=pendingS3=pendingSpanCount=pendingTotalWords=0;
    }
    private void recordPendingTableUpload(VkCommandBuffer command,MemoryStack stack) {
        if(!pendingTableCopy) return;
        boolean anyOldCopy=pendingOldNodes!=null||pendingOldCandidates!=null||pendingOldParts!=null||pendingOldRoots!=null;
        barrier(command,
                VK_PIPELINE_STAGE_HOST_BIT|VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_HOST_WRITE_BIT|VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_TRANSFER_READ_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_READ_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,stack);
        if(pendingOldNodes!=null) vkCmdCopyBuffer(command,pendingOldNodes.vkBuffer(),gpuNodes.vkBuffer(),VkBufferCopy.calloc(1,stack).srcOffset(0).dstOffset(0).size(pendingOldNodes.size()));
        if(pendingOldCandidates!=null) vkCmdCopyBuffer(command,pendingOldCandidates.vkBuffer(),gpuCandidates.vkBuffer(),VkBufferCopy.calloc(1,stack).srcOffset(0).dstOffset(0).size(pendingOldCandidates.size()));
        if(pendingOldParts!=null) vkCmdCopyBuffer(command,pendingOldParts.vkBuffer(),gpuParts.vkBuffer(),VkBufferCopy.calloc(1,stack).srcOffset(0).dstOffset(0).size(pendingOldParts.size()));
        if(pendingOldRoots!=null) vkCmdCopyBuffer(command,pendingOldRoots.vkBuffer(),gpuRoots.vkBuffer(),VkBufferCopy.calloc(1,stack).srcOffset(0).dstOffset(0).size(pendingOldRoots.size()));
        if(anyOldCopy&&pendingTotalWords>0) {
            barrier(command,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,stack);
        }
        if(pendingTotalWords>0) {
            int[] ends={pendingS1,pendingS2,pendingS3,pendingSpanCount};
            NativeBuffer[] dstBufs={gpuNodes,gpuCandidates,gpuParts,gpuRoots};
            int startIdx=0;
            for(int t=0;t<4;t++) {
                int endIdx=ends[t];
                NativeBuffer dst=dstBufs[t];
                for(int off=startIdx;off<endIdx;off+=256) {
                    int batch=Math.min(256,endIdx-off);
                    try(MemoryStack copyStack=MemoryStack.stackPush()) {
                        var copies=VkBufferCopy.calloc(batch,copyStack);
                        for(int j=0;j<batch;j++) {
                            int si=off+j;
                            copies.get(j).srcOffset((long)spanStagingWord[si]*4L)
                                    .dstOffset((long)spanSrcWord[si]*4L).size((long)spanWords[si]*4L);
                        }
                        vkCmdCopyBuffer(command,pendingUploadSlot.uploadStaging.vkBuffer(),dst.vkBuffer(),copies);
                    }
                }
                startIdx=endIdx;
            }
        }
        barrier(command,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT|VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_TRANSFER_READ_BIT|VK_ACCESS_TRANSFER_WRITE_BIT,stack);
    }
    private void flushPendingTableUploadStandalone() {
        if(!pendingTableCopy) return;
        VkCommandBuffer shared=VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
        VkCommandBuffer command=shared!=null?shared:encoder.allocateAndBeginTransientCommandBuffer();
        try(MemoryStack stack=MemoryStack.stackPush()) {
            recordPendingTableUpload(command,stack);
            if(shared==null)check(vkEndCommandBuffer(command),"upload GPU visibility tables");
        }
        if(shared==null)encoder.execute(command);
        clearPendingTableUpload();
    }
    private boolean uploadSharedTables(Slot slot) {
        if(pendingTableCopy)flushPendingTableUploadStandalone();
        int nextNodeCap=gpuNodes!=null&&gpuNodeCapacity>=image.nodeSpan?gpuNodeCapacity
                :nextTableCapacity(image.nodeSpan,4096);
        int nextCandCap=gpuCandidates!=null&&gpuCandidateCapacity>=image.candidateCount?gpuCandidateCapacity
                :nextTableCapacity(image.candidateCount,4096);
        int nextPartCap=gpuParts!=null&&gpuPartCapacity>=image.partSpan?gpuPartCapacity
                :nextTableCapacity(image.partSpan,4096);
        int nextRootCap=gpuRoots!=null&&gpuRootCapacity>=image.rootCount?gpuRootCapacity
                :nextTableCapacity(image.rootCount,64);
        if((long)nextCandCap*32L>128L*1024*1024||(long)nextNodeCap*64L>128L*1024*1024
                ||(long)nextPartCap*4L>128L*1024*1024||(long)nextRootCap*4L>128L*1024*1024)
            throw new IllegalArgumentException("GPU table exceeds portable storage-buffer range");
        if(gpuTableFull) {
            gpuDirtyNodes.set(0,image.nodeSpan);gpuDirtyCandidates.set(0,image.candidateCount);
            gpuDirtyParts.set(0,image.partSpan);gpuDirtyRoots.set(0,image.rootCount);
            gpuTableFull=false;fullTableUploads++;
        } else partialTableUploads++;
        int[] cursor={0,0};
        int nNodes=gpuDirtyNodes.isEmpty()?0:collectDirtySpans(gpuDirtyNodes,image.nodeSpan,TableImage.NODE_WORDS,8,0,cursor);
        int s1=cursor[0];
        int nCands=gpuDirtyCandidates.isEmpty()?0:collectDirtySpans(gpuDirtyCandidates,image.candidateCount,TableImage.CANDIDATE_WORDS,16,1,cursor);
        int s2=cursor[0];
        int nParts=gpuDirtyParts.isEmpty()?0:collectDirtySpans(gpuDirtyParts,image.partSpan,1,64,2,cursor);
        int s3=cursor[0];
        if(!gpuDirtyRoots.isEmpty())collectDirtySpans(gpuDirtyRoots,image.rootCount,1,64,3,cursor);
        int spanCount=cursor[0],totalWords=cursor[1];
        NativeBuffer oldNodes=null,oldCandidates=null,oldParts=null,oldRoots=null;
        boolean growNodes=gpuNodes==null||gpuNodeCapacity<image.nodeSpan;
        boolean growCands=gpuCandidates==null||gpuCandidateCapacity<image.candidateCount;
        boolean growParts=gpuParts==null||gpuPartCapacity<image.partSpan;
        boolean growRoots=gpuRoots==null||gpuRootCapacity<image.rootCount;
        boolean anyOldCopy=(growNodes&&gpuNodes!=null)||(growCands&&gpuCandidates!=null)||(growParts&&gpuParts!=null)||(growRoots&&gpuRoots!=null);
        if(totalWords==0&&!anyOldCopy&&!growNodes&&!growCands&&!growParts&&!growRoots) {
            clearGpuDirtyBits();
            return false;
        }
        try {
            if(growNodes){oldNodes=gpuNodes;gpuNodeCapacity=nextNodeCap;gpuNodes=NativeBuffer.create(device,nextNodeCap*64L,GpuBuffer.USAGE_COPY_SRC|GpuBuffer.USAGE_COPY_DST,false);}
            if(growCands){oldCandidates=gpuCandidates;gpuCandidateCapacity=nextCandCap;gpuCandidates=NativeBuffer.create(device,nextCandCap*32L,GpuBuffer.USAGE_COPY_SRC|GpuBuffer.USAGE_COPY_DST,false);}
            if(growParts){oldParts=gpuParts;gpuPartCapacity=nextPartCap;gpuParts=NativeBuffer.create(device,nextPartCap*4L,GpuBuffer.USAGE_COPY_SRC|GpuBuffer.USAGE_COPY_DST,false);}
            if(growRoots){oldRoots=gpuRoots;gpuRootCapacity=nextRootCap;gpuRoots=NativeBuffer.create(device,nextRootCap*4L,GpuBuffer.USAGE_COPY_SRC|GpuBuffer.USAGE_COPY_DST,false);}
            if(totalWords>0) {
                slot.ensureUploadStaging((long)totalWords*4L);
                NativeBuffer staging=slot.uploadStaging;
                int[] nodesArr=image.nodes,candsArr=image.candidates,partsArr=image.parts,rootsArr=image.roots;
                for(int i=0;i<spanCount;i++) {
                    int[] src=switch(spanTarget[i]){case 0->nodesArr;case 1->candsArr;case 2->partsArr;default->rootsArr;};
                    staging.putInts(spanStagingWord[i],src,spanSrcWord[i],spanWords[i]);
                }
                dirtyNodeRecords+=nNodes;dirtyCandidateRecords+=nCands;dirtyPartRecords+=nParts;
                tableUploadBytes+=(long)totalWords*4L;
                topologyUploads++;
            }
        } catch(RuntimeException|Error failure) {
            if(oldNodes!=null)oldNodes.close();
            if(oldCandidates!=null)oldCandidates.close();
            if(oldParts!=null)oldParts.close();
            if(oldRoots!=null)oldRoots.close();
            throw failure;
        }
        if(anyOldCopy||totalWords>0) {
            pendingTableCopy=true;pendingUploadSlot=slot;
            pendingOldNodes=oldNodes;pendingOldCandidates=oldCandidates;pendingOldParts=oldParts;pendingOldRoots=oldRoots;
            pendingS1=s1;pendingS2=s2;pendingS3=s3;pendingSpanCount=spanCount;pendingTotalWords=totalWords;
        }
        clearGpuDirtyBits();
        return anyOldCopy||totalWords>0;
    }
    private void clearGpuDirtyBits() {
        if(!gpuDirtyNodes.isEmpty())gpuDirtyNodes.clear();
        if(!gpuDirtyCandidates.isEmpty())gpuDirtyCandidates.clear();
        if(!gpuDirtyParts.isEmpty())gpuDirtyParts.clear();
        if(!gpuDirtyRoots.isEmpty())gpuDirtyRoots.clear();
    }
    final class Slot implements AutoCloseable {
        VulkanSubmission.Slot submission;
        NativeBuffer uploadStaging,control,commands,lateCommands,commandKeys,lateCommandKeys,meshIndirect,lateMeshIndirect,packMeshIndirect,packFlatMeshlets,softIndirect,softTiles,ordered,sorted,sortedIndices,stats,deviceStats,requests,transitions,ranges,compaction;
        /** Identity of this slot's late indexed command storage in the shared quad-index adapter. */
        final Object lateKey=new Object();
        /** The cut last published from this slot also has late commands (a temporal frame not yet refined). */
        boolean lateValid;
        int[] submittedOrder;
        int submittedOrderCount;
        final OrderedDrawCache orderedCache=new OrderedDrawCache();
        GpuFence fence;
        long submitIndex=-1L;
        boolean statsReady,requestsReady,drawFeedbackWritten;
        VulkanGpuTimings.Ticket timing;
        final SubmittedNodes submitted=new SubmittedNodes();
        long feedbackFrameStarted;
        long lastUsedNanos;
        long lastStagingUsedNanos;
        final BitSet dirtyNodes=new BitSet(),dirtyCandidates=new BitSet();
        boolean fullSubmittedUpload=true;
        long version=-1,cachedSceneEpoch=-1;
        boolean cachedOrdered,cachedIndexed,cachedPackMesh,cachedComputeRaster,cachedNativeComputeRaster,cachedCullSubterranean,cachedClassicCompact,cachedFinal;
        float cachedDecorCullPx=Float.NaN,cachedZoomFactor=Float.NaN,cachedDistantFadeMs=Float.NaN;
        int nodeCapacity,partCapacity,batchCapacity,packMeshletCapacity,packIndirectBatchCap,softTileCapacity,softIndirectBatchCap;
        void markSubmitted(BitSet changedNodes,BitSet changedCandidates) {
            if(!changedNodes.isEmpty())dirtyNodes.or(changedNodes);
            if(!changedCandidates.isEmpty())dirtyCandidates.or(changedCandidates);
        }
        void ensureUploadStaging(long bytes) {
            lastStagingUsedNanos=System.nanoTime();
            long needed=Math.max(4096L,bytes);
            if(uploadStaging!=null&&uploadStaging.size()>=needed&&!(uploadStaging.size()>UPLOAD_STAGING_KEEP_MAX&&needed<=4L*1024*1024)) return;
            long cap=Math.max(4096L,Long.highestOneBit(Math.max(1L,needed-1L))<<1);
            if(uploadStaging!=null){uploadStaging.close();uploadStaging=null;}
            uploadStaging=NativeBuffer.create(device,cap,GpuBuffer.USAGE_COPY_SRC|GpuBuffer.USAGE_MAP_WRITE,true);
        }
        void ensure(int count,int nodeCount,int batches) {
            if(fence!=null) throw new IllegalStateException("Cannot update an in-flight GPU table slot");
            int nextNodeCap=nextTableCapacity(nodeCount,4096);
            int nextPartCap=nextTableCapacity(count,4096);
            int nextBatchCap=nextTableCapacity(batches,16);
            if(nextPartCap*32L>128L*1024*1024 || nextNodeCap*64L>128L*1024*1024)
                throw new IllegalArgumentException("GPU table exceeds portable storage-buffer range");
            if(stats==null) stats=NativeBuffer.create(device,STAT_BYTES,GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_MAP_READ,true);
            if(deviceStats==null) deviceStats=NativeBuffer.create(device,STAT_BYTES,GpuBuffer.USAGE_COPY_SRC|GpuBuffer.USAGE_COPY_DST,false);
            if(requests==null || nodeCapacity<nodeCount) {
                if(requests!=null){requests.close();requests=null;}
                nodeCapacity=nextNodeCap;
                requests=NativeBuffer.create(device,(REQUEST_CAPACITY+nodeCapacity)*4L,GpuBuffer.USAGE_MAP_READ,true);
            }
            if(commands==null || partCapacity<count) {
                if(commands!=null){commands.close();commands=null;}
                if(lateCommands!=null){lateCommands.close();lateCommands=null;}
                if(commandKeys!=null){commandKeys.close();commandKeys=null;}
                if(lateCommandKeys!=null){lateCommandKeys.close();lateCommandKeys=null;}
                if(transitions!=null){transitions.close();transitions=null;}
                if(meshShader!=null&&meshShader.nativeUsesMeshIndirect()) {
                    if(meshIndirect!=null){meshIndirect.close();meshIndirect=null;}
                    if(lateMeshIndirect!=null){lateMeshIndirect.close();lateMeshIndirect=null;}
                }
                if(ordered!=null){ordered.close();ordered=null;}
                partCapacity=nextPartCap;
                lateValid=false;cachedSceneEpoch=-1;cachedPackMesh=false;orderedCache.clear();
                commands=NativeBuffer.create(device,partCapacity*16L,GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_INDIRECT_PARAMETERS,false);
                lateCommands=NativeBuffer.create(device,partCapacity*16L,GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_INDIRECT_PARAMETERS,false);
                commandKeys=NativeBuffer.create(device,partCapacity*4L,GpuBuffer.USAGE_COPY_DST,false);
                lateCommandKeys=NativeBuffer.create(device,partCapacity*4L,GpuBuffer.USAGE_COPY_DST,false);
                transitions=NativeBuffer.create(device,(long)partCapacity*LodRenderer.TRANSITION_BYTES,GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_VERTEX,false,bdaEnabled);
                ordered=NativeBuffer.create(device,64,GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_COPY_SRC|GpuBuffer.USAGE_INDIRECT_PARAMETERS,false);
                if(meshShader!=null&&meshShader.nativeUsesMeshIndirect()) {
                    meshIndirect=NativeBuffer.create(device,partCapacity*16L,GpuBuffer.USAGE_INDIRECT_PARAMETERS|GpuBuffer.USAGE_COPY_DST,false);
                    lateMeshIndirect=NativeBuffer.create(device,partCapacity*16L,GpuBuffer.USAGE_INDIRECT_PARAMETERS|GpuBuffer.USAGE_COPY_DST,false);
                }
            }
            if(control==null || batchCapacity<batches) {
                if(control!=null){control.close();control=null;}
                if(meshShader!=null&&meshShader.nativeUsesTaskShader()&&meshIndirect!=null){meshIndirect.close();meshIndirect=null;}
                batchCapacity=nextBatchCap;
                lateValid=false;cachedSceneEpoch=-1;cachedPackMesh=false;orderedCache.clear();
                control=NativeBuffer.create(device,QUEUE_LEVELS*16L+batchCapacity*8L,GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_INDIRECT_PARAMETERS,false);
                if(meshShader!=null&&meshShader.nativeUsesTaskShader()) {
                    meshIndirect=NativeBuffer.create(device,batchCapacity*2L*16L,GpuBuffer.USAGE_INDIRECT_PARAMETERS|GpuBuffer.USAGE_COPY_DST,false);
                }
            }
            if(meshShader!=null&&bdaEnabled&&(ShaderPackBridge.nativeWorldFrame()?meshShader.packActive():meshShader.nativeSolidActive())) {
                int nextMeshletCap=(int)Math.min(4_000_000L,Math.max(524_288L,(long)nextPartCap*8L));
                long needFlatBytes=(long)nextMeshletCap*8L;
                long needIndirectBytes=Math.max(4096L,(1L+nextBatchCap*12L)*16L);
                if(packFlatMeshlets==null||packFlatMeshlets.size()<needFlatBytes) {
                    if(packFlatMeshlets!=null){packFlatMeshlets.close();packFlatMeshlets=null;}
                    packFlatMeshlets=NativeBuffer.create(device,needFlatBytes,GpuBuffer.USAGE_COPY_DST,false,true);
                    packMeshletCapacity=nextMeshletCap;
                    lateValid=false;cachedSceneEpoch=-1;cachedPackMesh=false;
                }
                if(packMeshIndirect==null||packMeshIndirect.size()<needIndirectBytes) {
                    if(packMeshIndirect!=null){packMeshIndirect.close();packMeshIndirect=null;}
                    packMeshIndirect=NativeBuffer.create(device,needIndirectBytes,
                            GpuBuffer.USAGE_INDIRECT_PARAMETERS|GpuBuffer.USAGE_COPY_DST,false,true);
                    packIndirectBatchCap=nextBatchCap;
                    lateValid=false;cachedSceneEpoch=-1;cachedPackMesh=false;
                }
            }
            if(((ShaderPackBridge.nativeWorldFrame()&&packComputeRasterActive())||nativeSoftRasterActive())&&bdaEnabled) {
                boolean tile32=(nativeSoftRasterActive()&&nativeSoftRaster.tileSize()==32)
                        ||(ShaderPackBridge.nativeWorldFrame()&&packComputeRasterActive()&&visBuffer!=null&&visBuffer.softTileSize()==32);
                int nextTileCap=tile32
                        ?(int)Math.min(2_097_152L,Math.max(65_536L,(long)nextPartCap*8L))
                        :(int)Math.min(1_048_576L,Math.max(65_536L,(long)nextPartCap*4L));
                long needTileBytes=(long)nextTileCap*8L;
                long needSoftIndirectBytes=Math.max(4096L,(1L+nextBatchCap*4L)*16L);
                if(softTiles==null||softTiles.size()<needTileBytes) {
                    if(softTiles!=null){softTiles.close();softTiles=null;}
                    softTiles=NativeBuffer.create(device,needTileBytes,GpuBuffer.USAGE_COPY_DST,false,true);
                    softTileCapacity=nextTileCap;
                    lateValid=false;cachedSceneEpoch=-1;cachedComputeRaster=false;cachedNativeComputeRaster=false;
                }
                if(softIndirect==null||softIndirect.size()<needSoftIndirectBytes) {
                    if(softIndirect!=null){softIndirect.close();softIndirect=null;}
                    softIndirect=NativeBuffer.create(device,needSoftIndirectBytes,
                            GpuBuffer.USAGE_INDIRECT_PARAMETERS|GpuBuffer.USAGE_COPY_DST,false,true);
                    softIndirectBatchCap=nextBatchCap;
                    lateValid=false;cachedSceneEpoch=-1;cachedComputeRaster=false;cachedNativeComputeRaster=false;
                }
            }
            if(sorted==null) sorted=NativeBuffer.create(device,64,GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_INDIRECT_PARAMETERS,false);
            if(sortedIndices==null) sortedIndices=NativeBuffer.create(device,64,GpuBuffer.USAGE_MAP_WRITE,true);
        }
        void ensureOrderedSource(){
            long bytes=partCapacity*16L;if(ordered!=null&&ordered.size()>=bytes)return;
            if(ordered!=null){ordered.close();ordered=null;}
            ordered=NativeBuffer.create(device,bytes,GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_COPY_SRC|GpuBuffer.USAGE_INDIRECT_PARAMETERS,false);
            orderedCache.clear();
        }
        void ensureSorted(int count,boolean indexed){ensureSorted(count,indexed,false);}
        void ensureSorted(int count,boolean indexed,boolean splitClassic){
            long capacity=Math.max(64,Integer.highestOneBit(Math.max(1,count-1))<<1);
            long bytes=capacity*(indexed?(splitClassic?60L:20L):16L);
            if(sorted==null||sorted.size()<bytes){if(sorted!=null){sorted.close();sorted=null;}sorted=NativeBuffer.create(device,bytes,GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_INDIRECT_PARAMETERS,false);orderedCache.clear();}
            if(sortedIndices==null||sortedIndices.size()<capacity*4){if(sortedIndices!=null){sortedIndices.close();sortedIndices=null;}sortedIndices=NativeBuffer.create(device,capacity*4,GpuBuffer.USAGE_MAP_WRITE,true);submittedOrder=null;orderedCache.clear();}
        }
        /** Host range table and device counts/bases/group sums for compact_ordered.comp. */
        void ensureCompaction(int rangeCount,int count){ensureCompaction(rangeCount,count,false);}
        void ensureCompaction(int rangeCount,int count,boolean splitClassic){
            long rangeBytes=Math.max(64,Long.highestOneBit(Math.max(1,rangeCount*8L-1))<<1);
            if(ranges==null||ranges.size()<rangeBytes){if(ranges!=null){ranges.close();ranges=null;}ranges=NativeBuffer.create(device,rangeBytes,GpuBuffer.USAGE_MAP_WRITE,true);orderedCache.clear();}
            long groups=(count+255L)/256L;
            long words=splitClassic?(6L*rangeCount+6L*groups):(2L*rangeCount+groups);
            long bytes=Math.max(64,Long.highestOneBit(Math.max(1,words*4-1))<<1);
            if(compaction==null||compaction.size()<bytes){if(compaction!=null){compaction.close();compaction=null;}
                compaction=NativeBuffer.create(device,bytes,GpuBuffer.USAGE_INDIRECT_PARAMETERS,false);orderedCache.clear();}
        }
        /** Syncs CPU-side node identity and receipt mirror from the shared TableImage without touching GPU buffers. */
        void syncSubmitted(TableImage image) {
            if(fullSubmittedUpload) {
                dirtyNodes.set(0,image.nodeSpan); dirtyCandidates.set(0,image.candidateCount);
                fullSubmittedUpload=false;
            }
            submitted.resize(image.nodeSpan);
            if(!dirtyNodes.isEmpty()) {
                for(int start=dirtyNodes.nextSetBit(0);start>=0&&start<image.nodeSpan;) {
                    int end=Math.min(image.nodeSpan,dirtyNodes.nextClearBit(start));
                    submitted.copyFrom(image.submitted,start,end);start=dirtyNodes.nextSetBit(end);
                }
                dirtyNodes.clear();
            }
            if(!dirtyCandidates.isEmpty()) {
                for(int i=dirtyCandidates.nextSetBit(0);i>=0&&i<image.candidateCount;i=dirtyCandidates.nextSetBit(i+1)) {
                    int node=image.candidateNodes[i];if(node>=0&&node<image.nodeSpan)submitted.receipt(node,image.submitted.receipt(node));
                }
                dirtyCandidates.clear();
            }
        }
        boolean reclaimPackMeshBuffers() {
            boolean freed=false;
            if(packFlatMeshlets!=null){packFlatMeshlets.close();packFlatMeshlets=null;freed=true;}
            if(packMeshIndirect!=null){packMeshIndirect.close();packMeshIndirect=null;freed=true;}
            packMeshletCapacity=0;packIndirectBatchCap=0;cachedPackMesh=false;
            return freed;
        }
        boolean reclaimSoftTileBuffers() {
            boolean freed=false;
            if(softTiles!=null){softTiles.close();softTiles=null;freed=true;}
            if(softIndirect!=null){softIndirect.close();softIndirect=null;freed=true;}
            softTileCapacity=0;softIndirectBatchCap=0;cachedComputeRaster=false;cachedNativeComputeRaster=false;
            return freed;
        }
        boolean reclaimOrderedBuffers() {
            boolean freed=false;
            if(ordered!=null&&ordered.size()>64L){ordered.close();ordered=null;freed=true;}
            if(sorted!=null&&sorted.size()>64L){sorted.close();sorted=null;freed=true;}
            if(sortedIndices!=null&&sortedIndices.size()>64L){sortedIndices.close();sortedIndices=null;freed=true;}
            if(ranges!=null){ranges.close();ranges=null;freed=true;}
            if(compaction!=null){compaction.close();compaction=null;freed=true;}
            submittedOrder=null;submittedOrderCount=0;orderedCache.clear();cachedOrdered=false;
            return freed;
        }
        void closeBuffers() {
            submittedOrder=null;
            orderedCache.clear();
            if(submission!=null){submission.close();submission=null;}
            for(NativeBuffer b:new NativeBuffer[]{uploadStaging,control,commands,lateCommands,commandKeys,lateCommandKeys,meshIndirect,lateMeshIndirect,packMeshIndirect,packFlatMeshlets,softIndirect,softTiles,ordered,sorted,sortedIndices,stats,deviceStats,requests,transitions,ranges,compaction}) if(b!=null)b.close();
            uploadStaging=control=commands=lateCommands=commandKeys=lateCommandKeys=meshIndirect=lateMeshIndirect=packMeshIndirect=packFlatMeshlets=softIndirect=softTiles=ordered=sorted=sortedIndices=stats=deviceStats=requests=transitions=ranges=compaction=null;
            lateValid=false;cachedPackMesh=false;cachedComputeRaster=false;cachedNativeComputeRaster=false;cachedSceneEpoch=-1;fullSubmittedUpload=true;
            nodeCapacity=partCapacity=batchCapacity=packMeshletCapacity=packIndirectBatchCap=softTileCapacity=softIndirectBatchCap=0;
        }
        @Override public void close(){if(fence!=null){fence.close();fence=null;}submitIndex=-1L;closeBuffers();}
    }
    /**
     * Serialized node, candidate, part and root tables shared by every slot. A changed record is written
     * here once; each slot then copies its own dirty ranges in bulk, so a slot whose buffers grew copies
     * the image instead of serializing every record again (100 ms stalls while a large scene streamed in).
     */
    static final class TableImage {
        static final int NODE_WORDS=16,CANDIDATE_WORDS=8;
        int[] nodes=new int[0],candidates=new int[0],parts=new int[0],roots=new int[0],candidateNodes=new int[0];
        final SubmittedNodes submitted=new SubmittedNodes();
        final BitSet dirtyNodes=new BitSet(),dirtyIdentityNodes=new BitSet(),dirtyCandidates=new BitSet(),dirtyParts=new BitSet(),dirtyRoots=new BitSet();
        boolean full=true;
        long version=-1;
        int nodeSpan,candidateCount,partSpan,rootCount;
        void mark(GpuHierarchy.Changes changes,BitSet changedCandidates) {
            BitSet nodes=changes.nodes(),identity=changes.identityNodes(),parts=changes.parts(),roots=changes.roots();
            if(!nodes.isEmpty())dirtyNodes.or(nodes);
            if(!identity.isEmpty())dirtyIdentityNodes.or(identity);
            if(!parts.isEmpty())dirtyParts.or(parts);
            if(!roots.isEmpty())dirtyRoots.or(roots);
            if(!changedCandidates.isEmpty())dirtyCandidates.or(changedCandidates);
        }
        void invalidate(){full=true;version=-1;}
        private static int[] fit(int[] array,int count,int floor){
            if(array.length>=count)return array;
            return Arrays.copyOf(array,nextTableCapacity(count,floor));
        }
        static void writeCandidateWords(Candidate c,int[] out,int at) {
            if(c==null){Arrays.fill(out,at,at+CANDIDATE_WORDS,0);return;}
            out[at]=c.vertexCount;out[at+1]=c.faces==null?1:c.faces.first();
            out[at+2]=c.faces==null?c.firstVertex:c.faces.second();out[at+3]=c.instance;
            int modeBits=switch(c.solidMode) {
                case SOLID_ALWAYS -> 0x80000000;
                case SOLID_SUBTERRANEAN -> 0xA0000000;
                case SOLID_DECOR_CULL, SOLID_DECOR_CULL_WATER -> 0x40000000;
                case SOLID_COMPACT_CUTOUT -> 0x20000000;
                case SOLID_SUBTERRANEAN_CUTOUT -> 0x60000000;
                case SOLID_SUBTERRANEAN_TRANSLUCENT -> 0xC0000000;
                case SOLID_COMPACT_TRANSLUCENT -> 0xE0000000;
                default -> 0;
            };
            out[at+4]=(c.batch&0x1fffffff)|modeBits;
            out[at+5]=c.batchFirst;out[at+6]=c.batchCapacity;
            int waterDecorBit=c.solidMode==SOLID_DECOR_CULL_WATER?0x40000000:0;
            out[at+7]=(c.faces==null?0:c.faces.third()|OpaqueFaceGroups.TAG)|waterDecorBit;
        }
        void applyDelta(TopologyResult r,BitSet dirtyNodesOut,BitSet dirtyCandsOut,BitSet dirtyPartsOut,BitSet dirtyRootsOut,BitSet dirtyIdentityOut) {
            nodeSpan=r.nodeSpan;candidateCount=r.candidateCount;partSpan=r.partSpan;rootCount=r.rootCount;
            full=false;
            dirtyNodes.clear();dirtyIdentityNodes.clear();dirtyCandidates.clear();dirtyParts.clear();dirtyRoots.clear();
            if(nodes.length<nodeSpan*NODE_WORDS) nodes=Arrays.copyOf(nodes,nextTableCapacity(nodeSpan,4096)*NODE_WORDS);
            if(candidates.length<candidateCount*CANDIDATE_WORDS) candidates=Arrays.copyOf(candidates,nextTableCapacity(candidateCount,4096)*CANDIDATE_WORDS);
            candidateNodes=fit(candidateNodes,candidateCount,4096);parts=fit(parts,partSpan,4096);roots=fit(roots,rootCount,64);
            if(r.fullReset){
                Arrays.fill(nodes,0,nodeSpan*NODE_WORDS,0);
                Arrays.fill(candidates,0,candidateCount*CANDIDATE_WORDS,0);
                Arrays.fill(candidateNodes,0,candidateCount,-1);
                Arrays.fill(parts,0,partSpan,0);
                Arrays.fill(roots,0,rootCount,0);
                dirtyNodesOut.set(0,nodeSpan);
                dirtyIdentityOut.set(0,nodeSpan);
                dirtyCandsOut.set(0,candidateCount);
                dirtyPartsOut.set(0,partSpan);
                dirtyRootsOut.set(0,rootCount);
            }
            submitted.resize(nodeSpan);
            for(int j=0;j<r.identityIds.length;j++){
                int id=r.identityIds[j];
                if(id<0||id>=nodeSpan)continue;
                submitted.keyPacked(id,r.identityPacked[j],r.identityUnpacked[j]);
                if(r.identityClearReceipt[j])submitted.receipt(id,null);
                dirtyIdentityOut.set(id);
            }
            for(int j=0;j<r.nodeIds.length;j++){
                int id=r.nodeIds[j];
                if(id<0||id>=nodeSpan)continue;
                System.arraycopy(r.nodeWords,j*NODE_WORDS,nodes,id*NODE_WORDS,NODE_WORDS);
                dirtyNodesOut.set(id);
            }
            for(int j=0;j<r.candIds.length;j++){
                int cid=r.candIds[j];
                if(cid<0||cid>=candidateCount)continue;
                int node=r.candNodes[j];
                candidateNodes[cid]=node;
                if(node>=0&&node<nodeSpan)submitted.receipt(node,r.candReceipts[j]);
                System.arraycopy(r.candWords,j*CANDIDATE_WORDS,candidates,cid*CANDIDATE_WORDS,CANDIDATE_WORDS);
                dirtyCandsOut.set(cid);
            }
            for(int j=0;j<r.partIds.length;j++){
                int pid=r.partIds[j];
                if(pid>=0&&pid<partSpan){parts[pid]=r.partValues[j];dirtyPartsOut.set(pid);}
            }
            for(int j=0;j<r.rootIds.length;j++){
                int rid=r.rootIds[j];
                if(rid>=0&&rid<rootCount){roots[rid]=r.rootValues[j];dirtyRootsOut.set(rid);}
            }
        }
        void update(GpuHierarchy.Persistent data,List<Candidate> draws) {
            nodeSpan=data.nodeSpan();candidateCount=draws.size();partSpan=data.partSpan();rootCount=data.rootCount();
            if(full) {
                dirtyNodes.set(0,nodeSpan); dirtyIdentityNodes.set(0,nodeSpan); dirtyCandidates.set(0,candidateCount);
                dirtyParts.set(0,partSpan); dirtyRoots.set(0,rootCount); full=false;
            }
            if(nodes.length<nodeSpan*NODE_WORDS) nodes=Arrays.copyOf(nodes,nextTableCapacity(nodeSpan,4096)*NODE_WORDS);
            if(candidates.length<candidateCount*CANDIDATE_WORDS) candidates=Arrays.copyOf(candidates,nextTableCapacity(candidateCount,4096)*CANDIDATE_WORDS);
            candidateNodes=fit(candidateNodes,candidateCount,4096);parts=fit(parts,partSpan,4096);roots=fit(roots,rootCount,64);
            submitted.resize(nodeSpan);
            if(!dirtyNodes.isEmpty()) {
                boolean hasIdentity=!dirtyIdentityNodes.isEmpty();
                for(int i=dirtyNodes.nextSetBit(0);i>=0&&i<nodeSpan;i=dirtyNodes.nextSetBit(i+1)) {
                    data.writeTableNode(i, nodes, i * NODE_WORDS, submitted, hasIdentity && dirtyIdentityNodes.get(i));
                }
                dirtyNodes.clear();
                if (hasIdentity) dirtyIdentityNodes.clear();
            } else if (!dirtyIdentityNodes.isEmpty()) {
                dirtyIdentityNodes.clear();
            }
            if(!dirtyCandidates.isEmpty()) {
                for(int i=dirtyCandidates.nextSetBit(0);i>=0&&i<candidateCount;i=dirtyCandidates.nextSetBit(i+1)) {
                    Candidate c=draws.get(i);int at=i*CANDIDATE_WORDS;
                    if(c==null){Arrays.fill(candidates,at,at+CANDIDATE_WORDS,0);candidateNodes[i]=-1;continue;}
                    int node=data.id(c.key());candidateNodes[i]=node;if(node>=0)submitted.receipt(node,c.sourceReceipt());
                    writeCandidateWords(c,candidates,at);
                }
                dirtyCandidates.clear();
            }
            if(!dirtyParts.isEmpty()) {
                for(int i=dirtyParts.nextSetBit(0);i>=0&&i<partSpan;i=dirtyParts.nextSetBit(i+1))parts[i]=data.part(i);
                dirtyParts.clear();
            }
            if(!dirtyRoots.isEmpty()) {
                for(int i=dirtyRoots.nextSetBit(0);i>=0&&i<rootCount;i=dirtyRoots.nextSetBit(i+1))roots[i]=data.root(i);
                dirtyRoots.clear();
            }
        }
    }

    record TopologyTask(List<Candidate> candidates,SceneSet<LodNodeKey> ready,PersistentEmptyMap emptyReady,
                        Set<LodNodeKey> known,SceneSet<LodNodeKey> terminalEmpty,SceneSet<LodNodeKey> underlay,
                        SceneMap<LodNodeKey,List<Integer>> owners,long residentRevision,
                        boolean motionActive,boolean catchUpBurstActive,boolean urgentPartsOnly,
                        int baseKnownStep,long nowNanos) {}

    record TopologyResult(RuntimeException failure,boolean fullReset,int nodeSpan,int nodeCount,
                          int candidateCount,int partSpan,int rootCount,
                          int[] nodeIds,int[] nodeWords,
                          int[] identityIds,long[] identityPacked,LodNodeKey[] identityUnpacked,boolean[] identityClearReceipt,
                          int[] candIds,int[] candWords,int[] candNodes,dev.farfield.diagnostics.SourceTimeline.Receipt[] candReceipts,
                          int[] partIds,int[] partValues,int[] rootIds,int[] rootValues,
                          List<Candidate> appliedCandidates,Set<LodNodeKey> appliedKnown,PersistentEmptyMap appliedEmpty,
                          SceneSet<LodNodeKey> appliedTerminalEmpty,SceneSet<LodNodeKey> appliedUnderlay,
                          long appliedResidentRevision,boolean knownLagging,
                          long topologyNanos,long totalWorkerNanos,boolean slowTopo,int slowTopoNodes,int adaptiveKnownStep) {}

    static final class TopologyWorker implements AutoCloseable {
        private static final int[] EMPTY_INTS=new int[0];
        private static final long[] EMPTY_LONGS=new long[0];
        private static final LodNodeKey[] EMPTY_KEYS=new LodNodeKey[0];
        private static final boolean[] EMPTY_BOOLS=new boolean[0];
        private static final dev.farfield.diagnostics.SourceTimeline.Receipt[] EMPTY_RECEIPTS=new dev.farfield.diagnostics.SourceTimeline.Receipt[0];

        private final Object lock=new Object();
        private final Thread thread;
        private TopologyTask pending;
        private TopologyResult completed;
        private boolean busy;
        private boolean closed;

        // Exclusive worker state — never mutated outside the worker thread (or prime/reset when idle).
        private GpuHierarchy.Persistent topology;
        private List<Candidate> cachedCandidates=List.of();
        private Set<LodNodeKey> cachedKnown=Set.of();
        private SceneSet<LodNodeKey> cachedTerminalEmpty=SceneSet.empty(),cachedUnderlay=SceneSet.empty();
        private PersistentEmptyMap cachedEmpty=PersistentEmptyMap.EMPTY;
        private long cachedResidentRevision=-1;
        private boolean knownLagging;
        private int adaptiveKnownStep=-1;
        private long lastKnownStepNanos;
        private final GpuHierarchy.Changes scratchChanges=new GpuHierarchy.Changes(new BitSet(),new BitSet(),new BitSet());
        private final BitSet scratchChangedCandidates=new BitSet();
        private final it.unimi.dsi.fastutil.longs.LongArrayList scratchStepDiskAdded=new it.unimi.dsi.fastutil.longs.LongArrayList(1024);
        private final it.unimi.dsi.fastutil.longs.LongArrayList scratchStepDiskRemoved=new it.unimi.dsi.fastutil.longs.LongArrayList(256);
        private final ArrayList<LodNodeKey> scratchStepDiskOverflow=new ArrayList<>();

        TopologyWorker() {
            this.thread=new Thread(this::runLoop,"FarField-Topology-Worker");
            this.thread.setDaemon(true);
            this.thread.start();
        }

        private void runLoop() {
            while(true) {
                TopologyTask task;
                synchronized(lock) {
                    while(pending==null&&!closed) {
                        try{lock.wait();}catch(InterruptedException ignored){if(closed)return;}
                    }
                    if(closed)return;
                    task=pending;
                    pending=null;
                }
                TopologyResult result;
                try {
                    result=execute(task);
                } catch(RuntimeException failure) {
                    result=new TopologyResult(failure,false,0,0,0,0,0,EMPTY_INTS,EMPTY_INTS,
                            EMPTY_INTS,EMPTY_LONGS,EMPTY_KEYS,EMPTY_BOOLS,EMPTY_INTS,EMPTY_INTS,EMPTY_INTS,EMPTY_RECEIPTS,
                            EMPTY_INTS,EMPTY_INTS,EMPTY_INTS,EMPTY_INTS,
                            cachedCandidates,cachedKnown,cachedEmpty,cachedTerminalEmpty,cachedUnderlay,cachedResidentRevision,knownLagging,
                            0L,0L,false,0,adaptiveKnownStep);
                }
                synchronized(lock) {
                    completed=result;
                    busy=false;
                    lock.notifyAll();
                }
            }
        }

        boolean isBusy(){synchronized(lock){return busy;}}
        boolean hasCompleted(){synchronized(lock){return completed!=null;}}

        TopologyResult pollCompleted() {
            synchronized(lock) {
                TopologyResult r=completed;
                completed=null;
                return r;
            }
        }

        boolean trySubmit(TopologyTask task) {
            synchronized(lock) {
                if(closed||busy||completed!=null) return false;
                pending=task;
                busy=true;
                lock.notifyAll();
                return true;
            }
        }

        TopologyResult awaitAndDrain() {
            synchronized(lock) {
                while(busy&&!closed) {
                    try{lock.wait();}catch(InterruptedException ignored){Thread.currentThread().interrupt();break;}
                }
                TopologyResult r=completed;
                completed=null;
                return r;
            }
        }

        TopologyResult submitAndAwait(TopologyTask task) {
            synchronized(lock) {
                while(busy&&!closed) {
                    try{lock.wait();}catch(InterruptedException ignored){Thread.currentThread().interrupt();return null;}
                }
                if(closed) return null;
                pending=task;
                busy=true;
                lock.notifyAll();
                while(busy&&!closed) {
                    try{lock.wait();}catch(InterruptedException ignored){Thread.currentThread().interrupt();return null;}
                }
                TopologyResult r=completed;
                completed=null;
                return r;
            }
        }

        void reset() {
            synchronized(lock) {
                while(busy&&!closed) {
                    try{lock.wait();}catch(InterruptedException ignored){Thread.currentThread().interrupt();break;}
                }
                pending=null;completed=null;
                topology=null;cachedCandidates=List.of();cachedKnown=Set.of();
                cachedTerminalEmpty=SceneSet.empty();cachedUnderlay=SceneSet.empty();
                cachedEmpty=PersistentEmptyMap.EMPTY;cachedResidentRevision=-1;
                knownLagging=false;adaptiveKnownStep=-1;lastKnownStepNanos=0L;
            }
        }

        TopologyResult prime(GpuHierarchy.Persistent primed,Set<LodNodeKey> known,PersistentEmptyMap empty,long residentRevision,boolean lagging) {
            synchronized(lock) {
                while(busy&&!closed) {
                    try{lock.wait();}catch(InterruptedException ignored){Thread.currentThread().interrupt();break;}
                }
                pending=null;completed=null;
                this.topology=primed;
                this.cachedCandidates=List.of();
                this.cachedKnown=known;
                this.cachedEmpty=empty;
                this.cachedTerminalEmpty=SceneSet.empty();
                this.cachedUnderlay=SceneSet.empty();
                this.cachedResidentRevision=residentRevision;
                this.knownLagging=lagging;
                this.adaptiveKnownStep=-1;
                this.lastKnownStepNanos=0L;
                int nSpan=primed.nodeSpan(),pSpan=primed.partSpan(),rCount=primed.rootCount();
                BitSet fullNodes=new BitSet(nSpan);fullNodes.set(0,nSpan);
                BitSet fullParts=new BitSet(pSpan);fullParts.set(0,pSpan);
                BitSet fullRoots=new BitSet(rCount);fullRoots.set(0,rCount);
                BitSet emptyCands=new BitSet();
                return buildResult(true,fullNodes,fullNodes,emptyCands,fullParts,fullRoots,0L,0L,false,0);
            }
        }

        @Override public void close() {
            synchronized(lock) {
                closed=true;
                pending=null;
                lock.notifyAll();
            }
            if(Thread.currentThread()!=thread) {
                try{thread.join(2000);}catch(InterruptedException ignored){Thread.currentThread().interrupt();}
            }
        }

        TopologyResult execute(TopologyTask task) {
            long workerStart=System.nanoTime();
            boolean firstTopology=topology==null;
            boolean readyChanged=firstTopology||cachedResidentRevision!=task.residentRevision();
            boolean knownChanged=firstTopology||cachedKnown!=task.known()||knownLagging;
            boolean partsChanged=firstTopology||cachedCandidates!=task.candidates();
            boolean emptyChanged=firstTopology||cachedEmpty!=task.emptyReady()
                    ||cachedTerminalEmpty!=task.terminalEmpty()||cachedUnderlay!=task.underlay();
            boolean otherChanged=readyChanged||partsChanged||emptyChanged;
            boolean allowKnown=!task.urgentPartsOnly()||firstTopology;
            boolean runKnownStep=allowKnown&&shouldRunKnownStep(firstTopology,task.motionActive(),task.catchUpBurstActive(),
                    knownChanged,otherChanged,task.nowNanos(),lastKnownStepNanos,
                    MOTION_KNOWN_STEP_INTERVAL_NANOS,STATIONARY_KNOWN_STEP_INTERVAL_NANOS);
            if(!otherChanged&&!runKnownStep) {
                return null;
            }
            if(firstTopology) {
                topology=GpuHierarchy.Persistent.forLiveScene();
                adaptiveKnownStep=-1;
            }
            int baseStep=runKnownStep?task.baseKnownStep():0;
            if(baseStep>0&&task.catchUpBurstActive()&&!task.motionActive()) {
                baseStep=Math.max(baseStep,2048);
            }
            PersistentKeySet knownStep;
            scratchStepDiskAdded.clear();scratchStepDiskRemoved.clear();scratchStepDiskOverflow.clear();
            boolean usedSteppedDelta=!runKnownStep;
            if(!runKnownStep) {
                knownStep=topology.known();
            } else {
                lastKnownStepNanos=task.nowNanos();
                var knownTarget=PersistentKeySet.copyOf(task.known());
                knownStep=knownTarget;
                if(baseStep>0) {
                    if(adaptiveKnownStep<=0||adaptiveKnownStep>baseStep) adaptiveKnownStep=baseStep;
                    int gap=Math.abs(knownTarget.size()-topology.known().size());
                    int limit=(firstTopology||gap>KNOWN_CATCH_UP)?Math.min(adaptiveKnownStep*2,baseStep*2):adaptiveKnownStep;
                    if(task.motionActive()&&!firstTopology) limit=Math.min(limit,512);
                    if(!firstTopology&&!task.urgentPartsOnly()) limit=Math.min(limit,1024);
                    if(knownTarget!=topology.known()) {
                        knownStep=topology.known().stepToward(knownTarget,limit,
                                (pk,present)->{if(present)scratchStepDiskAdded.add(pk);else scratchStepDiskRemoved.add(pk);},
                                (key,present)->scratchStepDiskOverflow.add(key));
                        usedSteppedDelta=true;
                    }
                }
                knownLagging=knownStep!=knownTarget;
            }
            long topologyStarted=System.nanoTime();
            var changes=usedSteppedDelta
                    ?topology.updateIntoWithDiskDelta(task.ready(),task.emptyReady(),knownStep,
                            scratchStepDiskAdded.elements(),scratchStepDiskAdded.size(),
                            scratchStepDiskRemoved.elements(),scratchStepDiskRemoved.size(),
                            scratchStepDiskOverflow,task.owners(),scratchChanges)
                    :topology.updateInto(task.ready(),task.emptyReady(),knownStep,task.owners(),scratchChanges);
            if(scratchStepDiskAdded.size()>32768)scratchStepDiskAdded.trim(4096);
            if(scratchStepDiskRemoved.size()>32768)scratchStepDiskRemoved.trim(4096);
            scratchStepDiskAdded.clear();scratchStepDiskRemoved.clear();scratchStepDiskOverflow.clear();
            cachedEmpty=task.emptyReady();
            cachedResidentRevision=task.residentRevision();
            long topologyNanos=System.nanoTime()-topologyStarted;
            if(baseStep>0&&runKnownStep) adaptiveKnownStep=nextAdaptiveKnownStep(adaptiveKnownStep,baseStep,topologyNanos,knownLagging);
            int slowNodes=changes.nodes().cardinality();
            boolean isSlow=topologyNanos>=5_000_000L;
            if(cachedTerminalEmpty!=task.terminalEmpty()){topology.terminalEmpty(task.terminalEmpty(),changes);cachedTerminalEmpty=task.terminalEmpty();}
            if(cachedUnderlay!=task.underlay()){topology.underlay(task.underlay(),changes);cachedUnderlay=task.underlay();}
            BitSet changedCandidates=scratchChangedCandidates;
            changedCandidates.clear();
            if(partsChanged) {
                List<Candidate> draws=task.candidates();
                if(draws instanceof SceneList<Candidate> scene) scene.changesFrom(cachedCandidates,changedCandidates::set);
                else for(int i=0;i<draws.size();i++)
                    if(i>=cachedCandidates.size()||!java.util.Objects.equals(draws.get(i),cachedCandidates.get(i))) changedCandidates.set(i);
                for(int i=changedCandidates.nextSetBit(0);i>=0;i=changedCandidates.nextSetBit(i+1)) {
                    Candidate c=i<draws.size()?draws.get(i):null;
                    if(c!=null) {
                        topology.error(c.key(),c.errorCode(),changes);
                        topology.tightBounds(c.key(),c.packedBounds(),changes);
                    }
                }
                cachedCandidates=draws;
            }
            if(runKnownStep) cachedKnown=task.known();
            long totalWorkerNanos=System.nanoTime()-workerStart;
            return buildResult(firstTopology,changes.nodes(),changes.identityNodes(),changedCandidates,
                    changes.parts(),changes.roots(),topologyNanos,totalWorkerNanos,isSlow,slowNodes);
        }

        private TopologyResult buildResult(boolean fullReset,BitSet changedNodes,BitSet changedIdentity,BitSet changedCandidates,
                                           BitSet changedParts,BitSet changedRoots,long topologyNanos,long totalWorkerNanos,
                                           boolean slowTopo,int slowTopoNodes) {
            int nSpan=topology.nodeSpan(),nCount=topology.nodeCount();
            int cCount=cachedCandidates.size(),pSpan=topology.partSpan(),rCount=topology.rootCount();
            int nodeCountDelta=0;
            for(int i=changedNodes.nextSetBit(0);i>=0&&i<nSpan;i=changedNodes.nextSetBit(i+1)) nodeCountDelta++;
            int[] nodeIds=nodeCountDelta==0?EMPTY_INTS:new int[nodeCountDelta];
            int[] nodeWords=nodeCountDelta==0?EMPTY_INTS:new int[nodeCountDelta*TableImage.NODE_WORDS];
            int ni=0;
            for(int i=changedNodes.nextSetBit(0);i>=0&&i<nSpan;i=changedNodes.nextSetBit(i+1)) {
                nodeIds[ni]=i;
                topology.writeTableNode(i,nodeWords,ni*TableImage.NODE_WORDS,null,false);
                ni++;
            }
            int idCount=0;
            for(int i=changedIdentity.nextSetBit(0);i>=0&&i<nSpan;i=changedIdentity.nextSetBit(i+1)) {
                if(fullReset||changedNodes.get(i)) idCount++;
            }
            int[] identityIds=idCount==0?EMPTY_INTS:new int[idCount];
            long[] identityPacked=idCount==0?EMPTY_LONGS:new long[idCount];
            LodNodeKey[] identityUnpacked=idCount==0?EMPTY_KEYS:new LodNodeKey[idCount];
            boolean[] identityClear=idCount==0?EMPTY_BOOLS:new boolean[idCount];
            int ii=0;
            for(int i=changedIdentity.nextSetBit(0);i>=0&&i<nSpan;i=changedIdentity.nextSetBit(i+1)) {
                if(!fullReset&&!changedNodes.get(i))continue;
                identityIds[ii]=i;
                if(!topology.isOccupied(i)) {
                    identityPacked[ii]=LodNodeKey.UNPACKED;identityUnpacked[ii]=null;identityClear[ii]=true;
                } else {
                    long pk=topology.packedKeyAt(i);
                    identityPacked[ii]=pk;
                    identityUnpacked[ii]=pk==LodNodeKey.UNPACKED?topology.unpackedKeyAt(i):null;
                    identityClear[ii]=topology.outPartCountAt(i)==0;
                }
                ii++;
            }
            int cDelta=0;
            for(int i=changedCandidates.nextSetBit(0);i>=0&&i<cCount;i=changedCandidates.nextSetBit(i+1)) cDelta++;
            int[] candIds=cDelta==0?EMPTY_INTS:new int[cDelta];
            int[] candWords=cDelta==0?EMPTY_INTS:new int[cDelta*TableImage.CANDIDATE_WORDS];
            int[] candNodes=cDelta==0?EMPTY_INTS:new int[cDelta];
            var candReceipts=cDelta==0?EMPTY_RECEIPTS:new dev.farfield.diagnostics.SourceTimeline.Receipt[cDelta];
            int ci=0;
            for(int i=changedCandidates.nextSetBit(0);i>=0&&i<cCount;i=changedCandidates.nextSetBit(i+1)) {
                candIds[ci]=i;
                Candidate c=cachedCandidates.get(i);
                if(c==null){candNodes[ci]=-1;candReceipts[ci]=null;}
                else{candNodes[ci]=topology.id(c.key());candReceipts[ci]=c.sourceReceipt();}
                TableImage.writeCandidateWords(c,candWords,ci*TableImage.CANDIDATE_WORDS);
                ci++;
            }
            int pDelta=0;
            for(int i=changedParts.nextSetBit(0);i>=0&&i<pSpan;i=changedParts.nextSetBit(i+1)) pDelta++;
            int[] partIds=pDelta==0?EMPTY_INTS:new int[pDelta];
            int[] partValues=pDelta==0?EMPTY_INTS:new int[pDelta];
            int pi=0;
            for(int i=changedParts.nextSetBit(0);i>=0&&i<pSpan;i=changedParts.nextSetBit(i+1)){partIds[pi]=i;partValues[pi]=topology.part(i);pi++;}
            int rDelta=0;
            for(int i=changedRoots.nextSetBit(0);i>=0&&i<rCount;i=changedRoots.nextSetBit(i+1)) rDelta++;
            int[] rootIds=rDelta==0?EMPTY_INTS:new int[rDelta];
            int[] rootValues=rDelta==0?EMPTY_INTS:new int[rDelta];
            int ri=0;
            for(int i=changedRoots.nextSetBit(0);i>=0&&i<rCount;i=changedRoots.nextSetBit(i+1)){rootIds[ri]=i;rootValues[ri]=topology.root(i);ri++;}
            return new TopologyResult(null,fullReset,nSpan,nCount,cCount,pSpan,rCount,
                    nodeIds,nodeWords,identityIds,identityPacked,identityUnpacked,identityClear,
                    candIds,candWords,candNodes,candReceipts,partIds,partValues,rootIds,rootValues,
                    cachedCandidates,cachedKnown,cachedEmpty,cachedTerminalEmpty,cachedUnderlay,
                    cachedResidentRevision,knownLagging,topologyNanos,totalWorkerNanos,slowTopo,slowTopoNodes,adaptiveKnownStep);
        }
    }

    /** Storage usage is missing in the public API; this native buffer adds only that usage bit. */
    static final class NativeBuffer extends VulkanGpuBuffer implements VulkanTexelViewAccess {
        private final VulkanDevice device;
        private final long allocation;
        private final long bda;
        private final long mappedPtr;
        private final java.nio.IntBuffer mappedInts;
        private TexelBufferViews views;
        private boolean closed;
        private NativeBuffer(VulkanDevice device, long handle, long allocation, long size, int usage, long bda, long mappedPtr) {
            super(handle, usage, size); this.device = device; this.allocation = allocation; this.bda = bda;
            this.mappedPtr = mappedPtr;
            this.mappedInts = mappedPtr != 0L && size > 0 && size <= Integer.MAX_VALUE
                    ? MemoryUtil.memByteBuffer(mappedPtr, (int) size).order(ByteOrder.nativeOrder()).asIntBuffer() : null;
        }
        static NativeBuffer create(VulkanDevice device, long size, int usage, boolean host) {
            return create(device, size, usage, host, false);
        }
        static NativeBuffer create(VulkanDevice device, long size, int usage, boolean host, boolean deviceAddress) {
            return createInternal(device, size, usage, host, deviceAddress, true, -1, -1);
        }
        static NativeBuffer createConcurrent(VulkanDevice device, long size, int usage, boolean host, int familyA, int familyB) {
            return createInternal(device, size, usage, host, false, true, familyA, familyB);
        }
        static NativeBuffer createMappedRing(VulkanDevice device, long size, int usage) {
            NativeBuffer buf = createInternal(device, size, usage, true, true, false, -1, -1);
            if (buf.mappedAddress() == 0L) {
                buf.close();
                throw new IllegalStateException("Persistent ring buffer allocation returned null mapped pointer");
            }
            return buf;
        }
        private static NativeBuffer createInternal(VulkanDevice device, long size, int usage, boolean host,
                                                   boolean deviceAddress, boolean storageBuffer, int familyA, int familyB) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                int nativeUsage = VulkanConst.bufferUsageToVk(usage)
                        | (storageBuffer ? VK_BUFFER_USAGE_STORAGE_BUFFER_BIT : 0);
                boolean withBda = deviceAddress && VulkanBda.isEnabled(device);
                if (withBda) nativeUsage |= VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT;
                var info = VkBufferCreateInfo.calloc(stack).sType$Default().size(size).usage(nativeUsage);
                if (familyA < 0 || familyB < 0 || familyA == familyB) {
                    int[] fams = VulkanAsyncCompute.concurrentFamilies(device);
                    if (fams != null) {
                        familyA = fams[0];
                        familyB = fams[1];
                    }
                }
                if (familyA >= 0 && familyB >= 0 && familyA != familyB) {
                    info.sharingMode(VK_SHARING_MODE_CONCURRENT).pQueueFamilyIndices(stack.ints(familyA, familyB));
                } else {
                    info.sharingMode(VK_SHARING_MODE_EXCLUSIVE);
                }
                var alloc = VmaAllocationCreateInfo.calloc(stack).usage(Vma.VMA_MEMORY_USAGE_AUTO);
                VmaAllocationInfo allocInfo = null;
                if (host) {
                    alloc.requiredFlags(VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)
                            .flags(Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT
                                    | ((usage & GpuBuffer.USAGE_MAP_READ) != 0
                                            ? Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT
                                            : Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT));
                    allocInfo = VmaAllocationInfo.calloc(stack);
                }
                var handle = stack.mallocLong(1); var allocation = stack.mallocPointer(1);
                check(Vma.vmaCreateBuffer(device.vma(), info, alloc, handle, allocation, allocInfo), "allocate compute storage buffer");
                long addr = withBda ? VulkanBda.deviceAddress(device, handle.get(0)) : 0L;
                long mapped = allocInfo != null ? allocInfo.pMappedData() : 0L;
                return new NativeBuffer(device, handle.get(0), allocation.get(0), size, usage, addr, mapped);
            }
        }
        long deviceAddress() { return bda; }
        long mappedAddress() { return mappedPtr; }
        void putInts(int dstWordOffset, int[] src, int srcOffset, int length) {
            if (length <= 0) return;
            if (closed) throw new IllegalStateException("NativeBuffer is closed");
            if (mappedInts != null) {
                mappedInts.put(dstWordOffset, src, srcOffset, length);
                return;
            }
            try (var view = map((long) dstWordOffset * 4L, (long) length * 4L, false, true)) {
                view.data().order(ByteOrder.nativeOrder()).asIntBuffer().put(src, srcOffset, length);
            }
        }
        void getInts(int srcWordOffset, int[] dst, int dstOffset, int length) {
            if (length <= 0) return;
            if (closed) throw new IllegalStateException("NativeBuffer is closed");
            if (mappedInts != null) {
                mappedInts.get(srcWordOffset, dst, dstOffset, length);
                return;
            }
            try (var view = map((long) srcWordOffset * 4L, (long) length * 4L, true, false)) {
                view.data().order(ByteOrder.nativeOrder()).asIntBuffer().get(dst, dstOffset, length);
            }
        }
        @Override public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
            if (closed || offset < 0 || length < 0 || offset + length > size() || length > Integer.MAX_VALUE
                    || (!read && !write) || (read && (usage() & USAGE_MAP_READ) == 0) || (write && (usage() & USAGE_MAP_WRITE) == 0))
                throw new IllegalArgumentException("Invalid native storage-buffer mapping");
            if (mappedPtr != 0L) {
                var data = MemoryUtil.memByteBuffer(mappedPtr + offset, (int) length);
                return new GpuBufferSlice.MappedView(slice(offset, length), data, () -> {});
            }
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var pointer = stack.mallocPointer(1);
                check(Vma.vmaMapMemory(device.vma(), allocation, pointer), "map compute storage buffer");
                var data = MemoryUtil.memByteBuffer(pointer.get(0) + offset, (int) length);
                return new GpuBufferSlice.MappedView(slice(offset, length), data, () -> Vma.vmaUnmapMemory(device.vma(), allocation));
            }
        }
        @Override public TexelBufferViews farfield$texelViews() { if (views == null) views = new TexelBufferViews(); return views; }
        @Override public boolean isClosed() { return closed; }
        @Override public void close() { if (!closed) { closed = true; device.createCommandEncoder().queueForDestroy(this); } }
        @Override public void destroy() {
            if (views != null) views.destroy(handle -> {
                VK12.vkDestroyBufferView(device.vkDevice(), handle, null);
                TexelBufferViews.destroyed();
            });
            Vma.vmaDestroyBuffer(device.vma(), vkBuffer(), allocation);
        }
    }

    static final class ComputePipeline {
        private final VulkanDevice device;
        private long descriptors;
        long layout, pipeline;
        ComputePipeline(VulkanDevice device, String resource, int[] types, int pushBytes, String... defines) {
            this.device = device;
            long module = 0;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var bindings = VkDescriptorSetLayoutBinding.calloc(types.length, stack);
                for (int i = 0; i < types.length; i++) bindings.get(i).binding(i).descriptorType(types[i]).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                var descriptorInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                        .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(bindings);
                var handle = stack.mallocLong(1);
                check(vkCreateDescriptorSetLayout(device.vkDevice(), descriptorInfo, null, handle), "create compute descriptor layout");
                descriptors = handle.get(0);
                var push = VkPushConstantRange.calloc(1, stack).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(pushBytes);
                var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(descriptors)).pPushConstantRanges(push);
                check(vkCreatePipelineLayout(device.vkDevice(), layoutInfo, null, handle), "create compute pipeline layout");
                layout = handle.get(0);
                module = shader(device, resource, defines);
                var pipelineInfo = VkComputePipelineCreateInfo.calloc(1, stack).sType$Default().layout(layout);
                pipelineInfo.stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
                check(vkCreateComputePipelines(device.vkDevice(), VK_NULL_HANDLE, pipelineInfo, null, handle), "create " + resource + " pipeline");
                pipeline = handle.get(0);
            } catch (RuntimeException | Error failure) {
                destroy(); throw failure;
            } finally { if (module != 0) vkDestroyShaderModule(device.vkDevice(), module, null); }
        }
        void destroy() {
            if (pipeline != 0) vkDestroyPipeline(device.vkDevice(), pipeline, null);
            if (layout != 0) vkDestroyPipelineLayout(device.vkDevice(), layout, null);
            if (descriptors != 0) vkDestroyDescriptorSetLayout(device.vkDevice(), descriptors, null);
            pipeline = layout = descriptors = 0;
        }
        private static long shader(VulkanDevice device, String name, String... defines) {
            String source;
            try (var input = VulkanVisibility.class.getResourceAsStream("/assets/farfield/shaders/compute/" + name)) {
                if (input == null) throw new IOException("Missing compute shader " + name);
                source = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException failure) { throw new IllegalStateException(failure); }
            long compiler = Shaderc.shaderc_compiler_initialize(), options = Shaderc.shaderc_compile_options_initialize();
            long result = 0;
            ByteBuffer sourceBuf = null;
            try {
                Shaderc.shaderc_compile_options_set_target_env(options, Shaderc.shaderc_target_env_vulkan, Shaderc.shaderc_env_version_vulkan_1_2);
                Shaderc.shaderc_compile_options_set_optimization_level(options, Shaderc.shaderc_optimization_level_performance);
                if(dev.farfield.lod.selection.ContentLod.FORCED_LEVEL>=0)
                    Shaderc.shaderc_compile_options_add_macro_definition(options,"FARFIELD_FORCE_LOD",Integer.toString(dev.farfield.lod.selection.ContentLod.FORCED_LEVEL));
                for (String def : defines) {
                    if (def == null || def.isEmpty()) continue;
                    int eq = def.indexOf('=');
                    if (eq > 0) {
                        Shaderc.shaderc_compile_options_add_macro_definition(options, def.substring(0, eq), def.substring(eq + 1));
                    } else {
                        Shaderc.shaderc_compile_options_add_macro_definition(options, def, "1");
                    }
                }
                sourceBuf = MemoryUtil.memUTF8(source, false);
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    result = Shaderc.shaderc_compile_into_spv(
                            compiler, sourceBuf, Shaderc.shaderc_compute_shader, stack.UTF8(name), stack.UTF8("main"), options);
                }
                if (Shaderc.shaderc_result_get_compilation_status(result) != Shaderc.shaderc_compilation_status_success)
                    throw new IllegalStateException("FarField " + name + ": " + Shaderc.shaderc_result_get_error_message(result));
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    var info = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(Shaderc.shaderc_result_get_bytes(result));
                    var output = stack.mallocLong(1);
                    check(vkCreateShaderModule(device.vkDevice(), info, null, output), "create compute shader module");
                    return output.get(0);
                }
            } finally {
                if (sourceBuf != null) MemoryUtil.memFree(sourceBuf);
                if (result != 0) Shaderc.shaderc_result_release(result);
                Shaderc.shaderc_compile_options_release(options); Shaderc.shaderc_compiler_release(compiler);
            }
        }
    }
}
