package dev.farfield.client.render;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.backend.vulkan.*;
import dev.farfield.FarField;
import dev.farfield.client.facts.TerrainRebaker;
import dev.farfield.client.material.MaterialResolver;
import dev.farfield.lod.QuadMesh;
import dev.farfield.lod.TileMesher;
import dev.farfield.lod.VoxelTile;
import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.ids.IdNode;
import dev.farfield.lod.ids.IdPalette;
import dev.farfield.lod.ids.IdWorld;
import dev.farfield.mixin.FrontendDeviceAccessor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Zero-readback async compute mesher ({@code id_mesh.comp} for 32^3 L0 groups,
 * {@code id_mesh_coarse.comp} for 16^3 L1..L5 coarse bricks).
 * Produces DIRECT_8B (format 82) + drop/boundary RECT (format 1) + translucent RECT (format 1)
 * directly in device-local VRAM and installs via GPU-to-GPU copyFromBuffer into PagedGeometryStore.
 */
public final class VulkanIdMesher implements AutoCloseable {
    public static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("farfield.gpuIdMesh"));
    public static final boolean AO_PATCH_ENABLED = !"false".equalsIgnoreCase(System.getProperty("farfield.aoPatch", "true"));
    public static final int CHECK_EVERY = Integer.getInteger("farfield.gpuIdMeshCheck", 0);
    public static final int IN_FLIGHT_LIMIT = Math.max(16, Integer.getInteger("farfield.gpuIdMeshInFlight", 256));

    public static final boolean COARSE_ENABLED = ENABLED
            && !"false".equalsIgnoreCase(System.getProperty("farfield.gpuIdCoarseMesh"));
    public static final int COARSE_CHECK_EVERY = Integer.getInteger("farfield.gpuIdCoarseMeshCheck", CHECK_EVERY);
    public static final int COARSE_IN_FLIGHT_LIMIT = Math.max(32, Integer.getInteger("farfield.gpuIdCoarseMeshInFlight", 768));
    private static final boolean SYNC_PACK = Boolean.getBoolean("farfield.syncIdMeshPack");
    private static final boolean DISABLE_MOTION_COALESCE = Boolean.getBoolean("farfield.disableMotionCoalesce");
    static final long LIVE_POLL_INTERVAL_NANOS = Math.max(0L, Long.getLong("farfield.idMeshLivePollMs", 16L)) * 1_000_000L;

    static final int BATCH = 16;
    static final int SLOTS = 6;
    static final long COALESCE_NANOS = 1_500_000L;
    static final long LIVE_COALESCE_NANOS = Math.max(COALESCE_NANOS, Long.getLong("farfield.idMeshLiveCoalesceMs", 8L) * 1_000_000L);
    static final long MOTION_POLL_INTERVAL_NANOS = Math.max(LIVE_POLL_INTERVAL_NANOS, Long.getLong("farfield.idMeshMotionPollMs", 24L) * 1_000_000L);
    static final long MOTION_SUBMIT_INTERVAL_NANOS = Math.max(LIVE_COALESCE_NANOS, Long.getLong("farfield.idMeshMotionSubmitMs", 20L) * 1_000_000L);
    static final long IDLE_RECLAIM_NANOS = Math.max(0L, Long.getLong("farfield.idMeshIdleReclaimSec", 15L)) * 1_000_000_000L;
    public static final int WINDOW34_INTS = 39_304;
    public static final int BIOME_QUARTS_INTS = 512;
    static final int JOB_INPUT_WORDS = 39_824;
    static final int JOB_OUT_WORDS = 88_512;
    static final int R1_WORD_OFFSET = 36_608;
    static final int R3_WORD_OFFSET = 45_056;
    static final int R2_WORD_OFFSET = 65_536;
    static final int R4_WORD_OFFSET = 67_840;
    static final int JOB_FLAG_AO_PATCH = 128;

    public static final int COARSE_BATCH = 64;
    static final int COARSE_SLOTS = 6;
    static final long COARSE_COALESCE_NANOS = 1_000_000L;
    public static final int COARSE_SOLID_OFF = 8;
    public static final int COARSE_SOLID_AROUND_OFF = 4_104;
    public static final int COARSE_FLUID_OFF = 5_640;
    public static final int COARSE_FLUID_AROUND_OFF = 9_736;
    public static final int COARSE_DROPS_OFF = 11_272;
    public static final int COARSE_BIOMES_OFF = 12_296;
    public static final int COARSE_INPUT_WORDS = 14_344;
    static final int COARSE_OUT_WORDS = 39_136;
    static final int COARSE_R1_WORD_OFFSET = 17_536;
    static final int COARSE_R2_WORD_OFFSET = 23_680;
    static final int COARSE_R3_WORD_OFFSET = 25_728;
    static final int COARSE_R4_WORD_OFFSET = 29_824;
    static final int COARSE_FLAG_SKY = 1;
    static final int COARSE_FLAG_HAS_SOLID = 128;
    static final int COARSE_FLAG_HAS_FLUID = 256;
    static final int COARSE_FLAG_HAS_DROPS = 512;
    static final int COARSE_FLAG_SINGLE_BIOME = 1024;
    static final int COARSE_FLAG_AO_PATCH = 2048;

    private static final int HEADER_INTS = 28;
    private static final int HEADER_BYTES = HEADER_INTS * 4;
    private static final int COARSE_HEADER_INTS = 28;
    private static final int COARSE_HEADER_BYTES = COARSE_HEADER_INTS * 4;
    private static final int ID_TABLE_WORDS = 16;

    static final int STATUS_OK = 0;
    static final int STATUS_EMPTY = 1;
    static final int STATUS_FALLBACK_CPU = 2;

    static final int FLAG_SKIP = 1;
    static final int FLAG_SOLID = 2;
    static final int FLAG_FULL_OPAQUE = 4;
    static final int FLAG_FLUID = 8;
    static final int FLAG_SOLID_TINTED = 16;
    static final int FLAG_FLUID_TINTED = 32;
    static final int FLAG_UNSUPPORTED = 64;
    static final int FLAG_PROXY = 128;

    private static final int REASON_VRAM_BUDGET = 7;

    /** Shared metadata and completion callbacks for async GPU ID mesh jobs (L0 and coarse). */
    public interface BaseWork {
        LodNodeKey owner();
        int[] uniqueBiomes();
        int uniqueBiomeCount();
        long sourceStamp();
        long derivedVer();
        TerrainRebaker rebaker();
        IdPalette palette();
        boolean isStale();
        void onGpuComplete(RenderTile gpuTile, boolean emptyBuilt);
    }

    /** Zero-readback GPU L0 group job submitted by TerrainCache on mesh workers and drained on the render thread. */
    public interface Work extends BaseWork {
        int[] window34();
        int[][] octantNoise();
        int[] biomeQuarts512();
        boolean sky();
        void onFallbackCpu(int[] window34, int[][] octantNoise, Runnable releaseBuffers);
    }

    /** Zero-readback GPU L1..L5 coarse brick job submitted by TerrainCache on mesh workers. */
    public interface CoarseWork extends BaseWork {
        int[] inputWords();
        IdWorld.CoarseInputs coarseInputs();
        void onFallbackCpu(IdWorld.CoarseInputs inputs);
        Supplier<TerrainRebaker.CoarseMeshResult> cpuCheckSupplier();
    }

    static final class ResultHeader {
        boolean exposed;
        boolean r0DiscardFree;
        boolean r1DiscardFree;
        boolean r1Direct;
        boolean r2Direct;
        boolean r1Subterranean;
        boolean r2Subterranean;
        boolean r3Subterranean;
        boolean r3UnderwaterOnly;
        int skyExitMask;
        int opaqueCount, opaqueTintCount, of0, of1, of2;
        int rectCount, rf0, rf1, rf2;
        int decorCount, df0, df1, df2;
        int darkCount, dkf0, dkf1, dkf2;
        int transCount, tf0, tf1, tf2;
        int minX, minY, minZ, maxX, maxY, maxZ;
        int tMinX, tMinY, tMinZ, tMaxX, tMaxY, tMaxZ;
        int cutoutQuads, texturedQuads;
        int aoPatchWords;

        private void unpackCommon(int[] h, int base) {
            opaqueCount = h[base + 1];
            opaqueTintCount = h[base + 2];
            of0 = h[base + 3];
            of1 = h[base + 4];
            of2 = h[base + 5];
            rectCount = h[base + 6];
            rf0 = h[base + 7];
            rf1 = h[base + 8];
            rf2 = h[base + 9];
            transCount = h[base + 10];
            int packedCounts = h[base + 15];
            cutoutQuads = packedCounts & 0xffff;
            texturedQuads = packedCounts >>> 16;
            r2Subterranean = (h[base] & 0x200000) != 0;
            r1Subterranean = (h[base] & 0x400000) != 0;
            r3Subterranean = (h[base] & 0x800000) != 0;
            r3UnderwaterOnly = (h[base] & 0x1000000) != 0;
            skyExitMask = (h[base] >>> 25) & 63;
            decorCount = h[base + 16];
            df0 = h[base + 17];
            df1 = h[base + 18];
            df2 = h[base + 19];
            darkCount = h[base + 20];
            dkf0 = h[base + 21];
            dkf1 = h[base + 22];
            dkf2 = h[base + 23];
            tf0 = h[base + 24];
            tf1 = h[base + 25];
            tf2 = h[base + 26];
            aoPatchWords = h[base + 27];
        }

        void unpack(int[] h, int base) {
            exposed = false;
            r0DiscardFree = true;
            r1DiscardFree = false;
            r1Direct = false;
            r2Direct = false;
            unpackCommon(h, base);
            int bMin = h[base + 11], bMax = h[base + 12];
            minX = bMin & 255;
            minY = (bMin >>> 8) & 255;
            minZ = (bMin >>> 16) & 255;
            maxX = bMax & 255;
            maxY = (bMax >>> 8) & 255;
            maxZ = (bMax >>> 16) & 255;
            int tbMin = h[base + 13], tbMax = h[base + 14];
            tMinX = tbMin & 255;
            tMinY = (tbMin >>> 8) & 255;
            tMinZ = (tbMin >>> 16) & 255;
            tMaxX = tbMax & 255;
            tMaxY = (tbMax >>> 8) & 255;
            tMaxZ = (tbMax >>> 16) & 255;
        }

        void unpackCoarse(int[] h, int base) {
            exposed = (h[base] & 0x10000) != 0;
            r0DiscardFree = (h[base] & 0x20000) != 0;
            r1DiscardFree = (h[base] & 0x40000) != 0;
            r1Direct = (h[base] & 0x80000) != 0;
            r2Direct = (h[base] & 0x100000) != 0;
            unpackCommon(h, base);
            int bMin = h[base + 11], bMax = h[base + 12];
            int bShift = bMax >>> 30;
            minX = (bMin & 1023) << bShift;
            minY = ((bMin >>> 10) & 1023) << bShift;
            minZ = ((bMin >>> 20) & 1023) << bShift;
            maxX = (bMax & 1023) << bShift;
            maxY = ((bMax >>> 10) & 1023) << bShift;
            maxZ = ((bMax >>> 20) & 1023) << bShift;
            int tbMin = h[base + 13], tbMax = h[base + 14];
            int tbShift = tbMax >>> 30;
            tMinX = (tbMin & 1023) << tbShift;
            tMinY = ((tbMin >>> 10) & 1023) << tbShift;
            tMinZ = ((tbMin >>> 20) & 1023) << tbShift;
            tMaxX = (tbMax & 1023) << tbShift;
            tMaxY = ((tbMax >>> 10) & 1023) << tbShift;
            tMaxZ = ((tbMax >>> 20) & 1023) << tbShift;
        }
    }

    private enum SlotState { FREE, PACKING, COMPUTING, COPYING }

    private static final class SharedFence {
        private final GpuFence fence;
        private final long submitIndex;
        private int refs;
        private boolean signaled;

        SharedFence(GpuFence fence, long submitIndex, int refs) {
            this.fence = fence;
            this.submitIndex = submitIndex;
            this.refs = refs;
        }

        boolean isReady() {
            if (!signaled && fence.awaitCompletion(0)) {
                signaled = true;
            }
            return signaled;
        }

        boolean isReady(VulkanCommandEncoder encoder, boolean allowSyscall) {
            if (signaled) return true;
            if (VulkanVisibility.shouldSkipFencePoll(allowSyscall, submitIndex,
                    VulkanCommandEncoderAccess.completedSubmitIndex(encoder))) {
                return false;
            }
            if (fence.awaitCompletion(0)) {
                signaled = true;
            }
            return signaled;
        }

        void release() {
            if (--refs == 0) {
                fence.close();
            }
        }
    }

    private static final class Slot {
        SlotState state = SlotState.FREE;
        VulkanVisibility.NativeBuffer inputStaging;
        VulkanVisibility.NativeBuffer inputWindows;
        VulkanVisibility.NativeBuffer outputGeometries;
        VulkanVisibility.NativeBuffer outputHeaders;
        long idleSinceNanos;
        boolean hasBuffers() { return inputStaging != null; }
        List<? extends BaseWork> batch;
        SharedFence fence;
        VkCommandBuffer computeCmd;
        long computeFence;
        TerrainRebaker packRebaker;
        IdPalette packPalette;
        long packCopyBytes;
        boolean packCoarse;
        volatile boolean packDone;
        volatile Throwable packError;
        Future<?> packFuture;
    }

    private static final ConcurrentLinkedQueue<Work> WORK = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<CoarseWork> COARSE_WORK = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<int[]> WINDOW_POOL = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<int[]> BIOME_POOL = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<int[]> COARSE_INPUT_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger WINDOW_POOL_COUNT = new AtomicInteger();
    private static final AtomicInteger BIOME_POOL_COUNT = new AtomicInteger();
    private static final AtomicInteger COARSE_INPUT_POOL_COUNT = new AtomicInteger();
    private static final AtomicInteger WORK_IN_FLIGHT = new AtomicInteger();
    private static final AtomicInteger COARSE_WORK_IN_FLIGHT = new AtomicInteger();
    private static final AtomicInteger CHECK_SEQUENCE = new AtomicInteger();
    private static final AtomicInteger COARSE_CHECK_SEQUENCE = new AtomicInteger();

    private static final LongAdder SUBMITTED = new LongAdder();
    private static final LongAdder COMPLETED = new LongAdder();
    private static final LongAdder EMPTY = new LongAdder();
    private static final LongAdder CPU_FALLBACK = new LongAdder();
    private static final LongAdder STALE = new LongAdder();
    private static final LongAdder DISPATCHES = new LongAdder();
    private static final LongAdder DISPATCH_NANOS = new LongAdder();
    private static final LongAdder COPY_BYTES = new LongAdder();
    private static final LongAdder COPY_NANOS = new LongAdder();
    private static final LongAdder TABLE_SYNC_NANOS = new LongAdder();
    private static final LongAdder ASYNC_PACKED_BATCHES = new LongAdder();
    private static final LongAdder CHECKED = new LongAdder();
    private static final LongAdder CHECK_MISMATCHED = new LongAdder();
    private static final LongAdder SLOTS_ALLOCATED = new LongAdder();
    private static final LongAdder SLOTS_RECLAIMED = new LongAdder();
    private static final LongAdder[] FALLBACK_REASONS = new LongAdder[16];

    private static final LongAdder COARSE_SUBMITTED = new LongAdder();
    private static final LongAdder COARSE_COMPLETED = new LongAdder();
    private static final LongAdder COARSE_EMPTY = new LongAdder();
    private static final LongAdder COARSE_CPU_FALLBACK = new LongAdder();
    private static final LongAdder COARSE_STALE = new LongAdder();
    private static final LongAdder COARSE_DISPATCHES = new LongAdder();
    private static final LongAdder COARSE_DISPATCH_NANOS = new LongAdder();
    private static final LongAdder COARSE_COPY_BYTES = new LongAdder();
    private static final LongAdder COARSE_COPY_NANOS = new LongAdder();
    private static final LongAdder COARSE_CHECKED = new LongAdder();
    private static final LongAdder COARSE_CHECK_MISMATCHED = new LongAdder();
    private static final LongAdder[] COARSE_FALLBACK_REASONS = new LongAdder[16];
    static {
        for (int i = 0; i < FALLBACK_REASONS.length; i++) {
            FALLBACK_REASONS[i] = new LongAdder();
            COARSE_FALLBACK_REASONS[i] = new LongAdder();
        }
    }
    private static volatile boolean active;
    private static volatile boolean asyncQueueActive;
    private static volatile String failure = "";

    public static boolean isGpuAvailable() {
        return ENABLED && active && failure.isEmpty();
    }

    public static boolean isCoarseGpuAvailable() {
        return COARSE_ENABLED && active && failure.isEmpty();
    }

    public static int l0RemainingCapacity() {
        return isGpuAvailable() ? Math.max(0, IN_FLIGHT_LIMIT - WORK_IN_FLIGHT.get()) : Integer.MAX_VALUE;
    }

    public static int coarseRemainingCapacity() {
        return isCoarseGpuAvailable() ? Math.max(0, COARSE_IN_FLIGHT_LIMIT - COARSE_WORK_IN_FLIGHT.get()) : Integer.MAX_VALUE;
    }

    public static int totalInFlight() {
        return WORK_IN_FLIGHT.get() + COARSE_WORK_IN_FLIGHT.get();
    }

    static boolean shouldDrainLiveIdMesh(boolean liveCoalesce, boolean anyRingFull, long nowNanos,
                                         long lastDrainNanos, long intervalNanos) {
        return !liveCoalesce || anyRingFull || intervalNanos <= 0L
                || lastDrainNanos == 0L || (nowNanos - lastDrainNanos) >= intervalNanos;
    }

    static int selectPreferredFreeSlotIndex(boolean[] isFree, boolean[] hasBuffers) {
        for (int i = 0; i < isFree.length; i++) {
            if (isFree[i] && hasBuffers[i]) return i;
        }
        for (int i = 0; i < isFree.length; i++) {
            if (isFree[i]) return i;
        }
        return -1;
    }

    static boolean shouldReclaimIdleSlot(boolean isFree, boolean hasBuffers, long idleSinceNanos,
                                         long nowNanos, long reclaimThresholdNanos) {
        return reclaimThresholdNanos > 0L && isFree && hasBuffers
                && (nowNanos - idleSinceNanos) >= reclaimThresholdNanos;
    }

    public static boolean accepting() {
        return isGpuAvailable() && WORK_IN_FLIGHT.get() < IN_FLIGHT_LIMIT;
    }

    public static boolean acceptingCoarse() {
        return isCoarseGpuAvailable() && COARSE_WORK_IN_FLIGHT.get() < COARSE_IN_FLIGHT_LIMIT;
    }

    public static void submit(Work work) {
        WORK_IN_FLIGHT.incrementAndGet();
        SUBMITTED.increment();
        WORK.add(work);
        if (!active || !failure.isEmpty()) drainFailed();
    }

    public static void submitCoarse(CoarseWork work) {
        COARSE_WORK_IN_FLIGHT.incrementAndGet();
        COARSE_SUBMITTED.increment();
        COARSE_WORK.add(work);
        if (!active || !failure.isEmpty()) drainFailed();
    }

    private static void drainFailed() {
        for (Work work; (work = WORK.poll()) != null; ) {
            WORK_IN_FLIGHT.decrementAndGet();
            fallbackWork(work, 0);
        }
        for (CoarseWork work; (work = COARSE_WORK.poll()) != null; ) {
            COARSE_WORK_IN_FLIGHT.decrementAndGet();
            fallbackCoarseWork(work, 0);
        }
    }

    public static int[] borrowWindow34() {
        int[] pooled = WINDOW_POOL.poll();
        if (pooled != null) {
            WINDOW_POOL_COUNT.decrementAndGet();
            return pooled;
        }
        return new int[WINDOW34_INTS];
    }

    public static int[] borrowBiomes512() {
        int[] pooled = BIOME_POOL.poll();
        if (pooled != null) {
            BIOME_POOL_COUNT.decrementAndGet();
            return pooled;
        }
        return new int[BIOME_QUARTS_INTS];
    }

    public static int[] borrowCoarseInput() {
        int[] pooled = COARSE_INPUT_POOL.poll();
        if (pooled != null) {
            COARSE_INPUT_POOL_COUNT.decrementAndGet();
            return pooled;
        }
        return new int[COARSE_INPUT_WORDS];
    }

    public static void releaseWindow34(int[] window34) {
        if (window34 != null && window34.length == WINDOW34_INTS && WINDOW_POOL_COUNT.get() < IN_FLIGHT_LIMIT + 16) {
            WINDOW_POOL_COUNT.incrementAndGet();
            WINDOW_POOL.offer(window34);
        }
    }

    private static void releaseBiomes512(int[] biomes512) {
        if (biomes512 != null && BIOME_POOL_COUNT.get() < IN_FLIGHT_LIMIT + 16) {
            BIOME_POOL_COUNT.incrementAndGet();
            BIOME_POOL.offer(biomes512);
        }
    }

    public static void releaseCoarseInput(int[] input) {
        if (input != null && input.length == COARSE_INPUT_WORDS && COARSE_INPUT_POOL_COUNT.get() < COARSE_IN_FLIGHT_LIMIT + 16) {
            COARSE_INPUT_POOL_COUNT.incrementAndGet();
            COARSE_INPUT_POOL.offer(input);
        }
    }

    private static void releaseBuffers(int[] window34, int[] biomes512) {
        releaseWindow34(window34);
        releaseBiomes512(biomes512);
    }

    /**
     * Flattens 8 octants of quart biome arrays into a single 8x8x8 index array matching
     * {@code BinaryIdMesher.windowBiomeAt} and deduplicates unique biome IDs into {@code uniqueOut}.
     */
    public static int flattenBiomes(int[][] octantNoise, int[] out512, int[] uniqueOut) {
        int uniqueCount = 0;
        for (int o = 0; o < 8; o++) {
            int[] n = octantNoise == null ? null : octantNoise[o];
            int qxBase = (o & 1) << 2;
            int qyBase = ((o >>> 1) & 1) << 2;
            int qzBase = ((o >>> 2) & 1) << 2;
            if (n == null || n.length == 1) {
                int biome = n == null ? -1 : n[0];
                uniqueCount = addUniqueBiome(uniqueOut, uniqueCount, biome);
                for (int ly = 0; ly < 4; ly++) {
                    int yOff = (qyBase + ly) * 64;
                    for (int lz = 0; lz < 4; lz++) {
                        int zOff = yOff + (qzBase + lz) * 8 + qxBase;
                        Arrays.fill(out512, zOff, zOff + 4, biome);
                    }
                }
            } else {
                for (int ly = 0; ly < 4; ly++) {
                    int yOff = (qyBase + ly) * 64;
                    int srcY = ly * 16;
                    for (int lz = 0; lz < 4; lz++) {
                        int dst = yOff + (qzBase + lz) * 8 + qxBase;
                        int src = srcY + lz * 4;
                        for (int lx = 0; lx < 4; lx++) {
                            int biome = n[src + lx];
                            out512[dst + lx] = biome;
                            uniqueCount = addUniqueBiome(uniqueOut, uniqueCount, biome);
                        }
                    }
                }
            }
        }
        return uniqueCount;
    }

    private static int addUniqueBiome(int[] uniqueOut, int count, int biome) {
        for (int i = 0; i < count; i++) {
            if (uniqueOut[i] == biome) return count;
        }
        uniqueOut[count] = biome;
        return count + 1;
    }

    public static Map<String, Object> stats() {
        var map = new LinkedHashMap<String, Object>();
        map.put("enabled", ENABLED);
        map.put("active", active);
        map.put("asyncQueue", asyncQueueActive);
        map.put("submitted", SUBMITTED.sum());
        map.put("completed", COMPLETED.sum());
        map.put("empty", EMPTY.sum());
        map.put("cpuFallback", CPU_FALLBACK.sum());
        map.put("stale", STALE.sum());
        map.put("inFlight", (long) WORK_IN_FLIGHT.get());
        map.put("dispatches", DISPATCHES.sum());
        map.put("dispatchNanos", DISPATCH_NANOS.sum());
        map.put("copyBytes", COPY_BYTES.sum());
        map.put("copyNanos", COPY_NANOS.sum());
        map.put("tableSyncNanos", TABLE_SYNC_NANOS.sum());
        map.put("asyncPackedBatches", ASYNC_PACKED_BATCHES.sum());
        if (CHECK_EVERY > 0) {
            map.put("checked", CHECKED.sum());
            map.put("checkMismatched", CHECK_MISMATCHED.sum());
        }
        String[] names = {"other", "oobState", "unsupportedState", "opaqueOverflow",
                "rectOverflow", "transOverflow", "tintOverflow", "vramBudget"};
        var reasons = new LinkedHashMap<String, Long>();
        for (int i = 0; i < names.length; i++) {
            long count = FALLBACK_REASONS[i].sum();
            if (count > 0) reasons.put(names[i], count);
        }
        map.put("fallbackReasons", reasons);
        map.put("coarseEnabled", COARSE_ENABLED);
        map.put("coarseSubmitted", COARSE_SUBMITTED.sum());
        map.put("coarseCompleted", COARSE_COMPLETED.sum());
        map.put("coarseEmpty", COARSE_EMPTY.sum());
        map.put("coarseCpuFallback", COARSE_CPU_FALLBACK.sum());
        map.put("coarseStale", COARSE_STALE.sum());
        map.put("coarseInFlight", (long) COARSE_WORK_IN_FLIGHT.get());
        map.put("coarseDispatches", COARSE_DISPATCHES.sum());
        map.put("coarseDispatchNanos", COARSE_DISPATCH_NANOS.sum());
        map.put("coarseCopyBytes", COARSE_COPY_BYTES.sum());
        map.put("coarseCopyNanos", COARSE_COPY_NANOS.sum());
        if (COARSE_CHECK_EVERY > 0) {
            map.put("coarseChecked", COARSE_CHECKED.sum());
            map.put("coarseCheckMismatched", COARSE_CHECK_MISMATCHED.sum());
        }
        var coarseReasons = new LinkedHashMap<String, Long>();
        for (int i = 0; i < names.length; i++) {
            long count = COARSE_FALLBACK_REASONS[i].sum();
            if (count > 0) coarseReasons.put(names[i], count);
        }
        map.put("coarseFallbackReasons", coarseReasons);
        map.put("slotsAllocated", SLOTS_ALLOCATED.sum());
        map.put("slotsReclaimed", SLOTS_RECLAIMED.sum());
        map.put("failure", failure);
        return map;
    }

    static VulkanIdMesher create() {
        if (!ENABLED) return null;
        if (!(RenderSystem.getDevice() instanceof FrontendDeviceAccessor access)
                || !(access.farfield$backend() instanceof VulkanDevice device)) {
            failure = "no Vulkan device";
            drainFailed();
            return null;
        }
        try {
            var mesher = new VulkanIdMesher(device);
            failure = "";
            active = true;
            return mesher;
        } catch (RuntimeException | Error error) {
            failure = error.toString();
            FarField.LOGGER.warn("FarField GPU ID mesher unavailable; falling back to CPU meshing", error);
            drainFailed();
            return null;
        }
    }

    private final VulkanDevice device;
    private final VulkanCommandEncoder encoder;
    private final VulkanQueue computeQueue;
    private final boolean asyncQueue;
    private final int computeFamily;
    private final int graphicsFamily;
    private long computeCommandPool;
    private final VulkanVisibility.ComputePipeline pipeline;
    private final VulkanVisibility.ComputePipeline coarsePipeline;
    private final Slot[] slots = new Slot[SLOTS];
    private final Slot[] coarseSlots = new Slot[COARSE_SLOTS];
    private final int[] hostHeaders = new int[Math.max(BATCH * HEADER_INTS, COARSE_BATCH * COARSE_HEADER_INTS)];
    private final ResultHeader headerScratch = new ResultHeader();
    private final TerrainRebaker.GpuStateOut stateScratch = new TerrainRebaker.GpuStateOut();
    private final int[] syncTailScratch = new int[BIOME_QUARTS_INTS + 8];
    private final int[] asyncTailScratch = new int[BIOME_QUARTS_INTS + 8];
    private final long[] copiedOutScratch = new long[1];
    private final ExecutorService packExecutor;

    static final class TintSyncTracker {
        private int[] colMaterializedRows = new int[256];

        void reset() {
            Arrays.fill(colMaterializedRows, 0);
        }

        int beginColumn(int col, int tintRowCount) {
            if (col >= colMaterializedRows.length) {
                int cap = Math.max(col + 1, colMaterializedRows.length * 2);
                colMaterializedRows = Arrays.copyOf(colMaterializedRows, cap);
            }
            return Math.min(colMaterializedRows[col], tintRowCount);
        }

        void finishColumn(int col, int tintRowCount) {
            if (col >= colMaterializedRows.length) {
                int cap = Math.max(col + 1, colMaterializedRows.length * 2);
                colMaterializedRows = Arrays.copyOf(colMaterializedRows, cap);
            }
            colMaterializedRows[col] = tintRowCount;
        }

        int colMaterializedRowCount(int col) {
            return col >= 0 && col < colMaterializedRows.length ? colMaterializedRows[col] : 0;
        }
    }

    private IdPalette syncedPalette;
    private TerrainRebaker syncedRebaker;
    private long syncedResGen = -1L;
    private int syncedStates;
    private int[] cpuIdTable = new int[0];
    private int idTableCap;
    private int[] tintRowByStateChan = new int[0];
    private int[] tintRowStateChan = new int[256];
    private int tintRowCount;
    private int biomeStride = 64;
    private int[] cpuTintTable = new int[256 * 64];
    private final TintSyncTracker tintSync = new TintSyncTracker();
    private int[] batchUniqueBiomes = new int[64];
    private int[] batchUniqueCols = new int[64];
    private final BitSet batchSeenCols = new BitSet();
    private final BitSet pendingStates = new BitSet();
    private final int[] syncMatsScratch = new int[6];
    private int lastPendingResourcesVersion = -1;
    private long lastPendingPublishedProjections = -1L;
    private int pendingPauseFrames;
    private boolean needsFullTintUpload;
    private int idDirtyMin;
    private int idDirtyMax;
    private boolean tintFullUploadPending;
    private int[] dirtyTintCells = new int[256];
    private int dirtyTintCellCount;
    private long coalesceSinceNanos;
    private long coarseCoalesceSinceNanos;
    private long lastLivePollDrainNanos;
    private long lastLiveSubmitNanos;
    private long lastIdleCheckNanos;
    private final ByteBuffer updateScratch = ByteBuffer.allocateDirect(65536).order(ByteOrder.nativeOrder());
    private VulkanVisibility.NativeBuffer idTableBuf;
    private VulkanVisibility.NativeBuffer tintTableBuf;
    private boolean closed;

    private VulkanIdMesher(VulkanDevice device) {
        this.device = device;
        this.encoder = device.createCommandEncoder();
        VulkanQueue gfx = device.graphicsQueue();
        VulkanQueue cmp = device.computeQueue();
        this.asyncQueue = cmp != null && cmp.vkQueue().address() != gfx.vkQueue().address();
        this.computeQueue = asyncQueue ? cmp : gfx;
        this.graphicsFamily = gfx.queueFamilyIndex();
        this.computeFamily = computeQueue.queueFamilyIndex();
        int[] bindings = new int[]{
                VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
        };
        this.pipeline = new VulkanVisibility.ComputePipeline(device, "id_mesh.comp", bindings, 16);
        VulkanVisibility.ComputePipeline builtCoarse = null;
        try {
            builtCoarse = new VulkanVisibility.ComputePipeline(device, "id_mesh_coarse.comp", bindings, 16);
            if (asyncQueue) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    var pLong = stack.mallocLong(1);
                    var poolInfo = VkCommandPoolCreateInfo.calloc(stack)
                            .sType$Default()
                            .queueFamilyIndex(computeFamily)
                            .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT);
                    VulkanVisibility.check(vkCreateCommandPool(device.vkDevice(), poolInfo, null, pLong), "create id_mesh compute pool");
                    computeCommandPool = pLong.get(0);

                    int totalCmds = SLOTS + COARSE_SLOTS;
                    var allocInfo = VkCommandBufferAllocateInfo.calloc(stack)
                            .sType$Default()
                            .commandPool(computeCommandPool)
                            .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                            .commandBufferCount(totalCmds);
                    var cmds = stack.mallocPointer(totalCmds);
                    VulkanVisibility.check(vkAllocateCommandBuffers(device.vkDevice(), allocInfo, cmds), "allocate id_mesh compute cmds");
                    var fenceInfo = VkFenceCreateInfo.calloc(stack).sType$Default();
                    for (int i = 0; i < SLOTS; i++) {
                        slots[i] = new Slot();
                        slots[i].computeCmd = new VkCommandBuffer(cmds.get(i), device.vkDevice());
                        VulkanVisibility.check(vkCreateFence(device.vkDevice(), fenceInfo, null, pLong), "create id_mesh compute fence");
                        slots[i].computeFence = pLong.get(0);
                    }
                    for (int i = 0; i < COARSE_SLOTS; i++) {
                        coarseSlots[i] = new Slot();
                        coarseSlots[i].computeCmd = new VkCommandBuffer(cmds.get(SLOTS + i), device.vkDevice());
                        VulkanVisibility.check(vkCreateFence(device.vkDevice(), fenceInfo, null, pLong), "create id_mesh coarse compute fence");
                        coarseSlots[i].computeFence = pLong.get(0);
                    }
                }
            } else {
                for (int i = 0; i < SLOTS; i++) slots[i] = new Slot();
                for (int i = 0; i < COARSE_SLOTS; i++) coarseSlots[i] = new Slot();
            }
            idTableBuf = VulkanVisibility.NativeBuffer.create(device, 64L * ID_TABLE_WORDS * 4L, GpuBuffer.USAGE_COPY_DST, false);
            idTableCap = 64;
            tintTableBuf = VulkanVisibility.NativeBuffer.create(device, 256L * biomeStride * 4L, GpuBuffer.USAGE_COPY_DST, false);
        } catch (RuntimeException | Error error) {
            destroySlotRing(slots);
            destroySlotRing(coarseSlots);
            if (computeCommandPool != 0L) {
                vkDestroyCommandPool(device.vkDevice(), computeCommandPool, null);
                computeCommandPool = 0L;
            }
            if (idTableBuf != null) idTableBuf.close();
            if (tintTableBuf != null) tintTableBuf.close();
            if (builtCoarse != null) builtCoarse.destroy();
            pipeline.destroy();
            throw error;
        }
        this.coarsePipeline = builtCoarse;
        this.packExecutor = SYNC_PACK ? null : Executors.newSingleThreadExecutor(task -> {
            var thread = new Thread(task, "FarField GPU mesh packer");
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        });
        asyncQueueActive = asyncQueue;
        FarField.LOGGER.info("FarField GPU ID mesher initialized: asyncComputeQueue={} (computeFamily={}, graphicsFamily={}), coarseEnabled={}",
                asyncQueue, computeFamily, graphicsFamily, COARSE_ENABLED);
    }

    private void ensureSlotBuffers(Slot slot, boolean coarse) {
        if (slot.hasBuffers()) return;
        if (coarse) {
            initSlotBuffers(slot, COARSE_BATCH, COARSE_INPUT_WORDS, COARSE_OUT_WORDS, COARSE_HEADER_BYTES);
        } else {
            initSlotBuffers(slot, BATCH, JOB_INPUT_WORDS, JOB_OUT_WORDS, HEADER_BYTES);
        }
        slot.idleSinceNanos = System.nanoTime();
        SLOTS_ALLOCATED.increment();
    }

    private void releaseSlotBuffers(Slot slot) {
        boolean released = false;
        if (slot.inputStaging != null) { slot.inputStaging.close(); slot.inputStaging = null; released = true; }
        if (slot.inputWindows != null) { slot.inputWindows.close(); slot.inputWindows = null; released = true; }
        if (slot.outputGeometries != null) { slot.outputGeometries.close(); slot.outputGeometries = null; released = true; }
        if (slot.outputHeaders != null) { slot.outputHeaders.close(); slot.outputHeaders = null; released = true; }
        if (released) SLOTS_RECLAIMED.increment();
    }

    private void reclaimIdleSlots(long nowNanos) {
        if (IDLE_RECLAIM_NANOS <= 0L || (nowNanos - lastIdleCheckNanos) < 1_000_000_000L) return;
        lastIdleCheckNanos = nowNanos;
        for (var slot : slots) {
            if (slot != null && shouldReclaimIdleSlot(
                    slot.state == SlotState.FREE, slot.hasBuffers(), slot.idleSinceNanos, nowNanos, IDLE_RECLAIM_NANOS)) {
                releaseSlotBuffers(slot);
            }
        }
        for (var slot : coarseSlots) {
            if (slot != null && shouldReclaimIdleSlot(
                    slot.state == SlotState.FREE, slot.hasBuffers(), slot.idleSinceNanos, nowNanos, IDLE_RECLAIM_NANOS)) {
                releaseSlotBuffers(slot);
            }
        }
    }

    private void initSlotBuffers(Slot slot, int maxBatch, int inputWords, int outWords, int headerBytes) {
        slot.inputStaging = VulkanVisibility.NativeBuffer.create(
                device, (long) maxBatch * inputWords * 4L, GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, true);
        slot.inputWindows = VulkanVisibility.NativeBuffer.create(
                device, (long) maxBatch * inputWords * 4L, GpuBuffer.USAGE_COPY_DST, false);
        slot.outputGeometries = VulkanVisibility.NativeBuffer.createConcurrent(
                device, (long) maxBatch * outWords * 4L, GpuBuffer.USAGE_COPY_SRC, false, graphicsFamily, computeFamily);
        slot.outputHeaders = VulkanVisibility.NativeBuffer.create(
                device, (long) maxBatch * headerBytes, GpuBuffer.USAGE_MAP_READ, true);
    }

    private void destroySlotRing(Slot[] ring) {
        for (var slot : ring) {
            if (slot != null) {
                if (slot.inputStaging != null) { slot.inputStaging.close(); slot.inputStaging = null; }
                if (slot.inputWindows != null) { slot.inputWindows.close(); slot.inputWindows = null; }
                if (slot.outputGeometries != null) { slot.outputGeometries.close(); slot.outputGeometries = null; }
                if (slot.outputHeaders != null) { slot.outputHeaders.close(); slot.outputHeaders = null; }
                if (slot.computeFence != 0L) {
                    vkDestroyFence(device.vkDevice(), slot.computeFence, null);
                    slot.computeFence = 0L;
                }
                slot.computeCmd = null;
            }
        }
    }

    private void waitComputeIdle() {
        if (!asyncQueue) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var fences = stack.mallocLong(SLOTS + COARSE_SLOTS);
            int count = 0;
            for (var slot : slots) {
                if (slot != null && slot.state == SlotState.COMPUTING && slot.computeFence != 0L) {
                    fences.put(slot.computeFence);
                    count++;
                }
            }
            for (var slot : coarseSlots) {
                if (slot != null && slot.state == SlotState.COMPUTING && slot.computeFence != 0L) {
                    fences.put(slot.computeFence);
                    count++;
                }
            }
            if (count > 0) {
                fences.flip();
                VulkanVisibility.check(vkWaitForFences(device.vkDevice(), fences, true, Long.MAX_VALUE), "wait async compute mesher");
            }
        }
    }

    void pollFinished(LodRenderer renderer) {
        pollFinished(renderer, false, false, false);
    }

    void pollFinished(LodRenderer renderer, boolean liveCoalesce) {
        pollFinished(renderer, liveCoalesce, false, false);
    }

    void pollFinished(LodRenderer renderer, boolean liveCoalesce, boolean motionActive) {
        pollFinished(renderer, liveCoalesce, motionActive, false);
    }

    void pollFinished(LodRenderer renderer, boolean liveCoalesce, boolean motionActive, boolean burst) {
        if (closed) return;
        releaseFinishedCopying(slots, false);
        if (findFreeSlot(slots) == null) releaseFinishedCopying(slots, true);
        releaseFinishedCopying(coarseSlots, false);
        if (findFreeSlot(coarseSlots) == null) releaseFinishedCopying(coarseSlots, true);
        boolean ringFull = findFreeSlot(slots) == null || findFreeSlot(coarseSlots) == null;
        boolean effectiveBurst = burst && !motionActive;
        boolean coalesce = liveCoalesce && !effectiveBurst && !DISABLE_MOTION_COALESCE;
        boolean pacedMotion = coalesce && motionActive;
        boolean steadyCoalesce = coalesce && renderer.residentTileCount() >= 2048;
        long now = System.nanoTime();
        reclaimIdleSlots(now);
        boolean effectiveRingFull = ringFull && (!pacedMotion || (now - lastLivePollDrainNanos) >= 12_000_000L);
        long pollInterval = pacedMotion
                ? MOTION_POLL_INTERVAL_NANOS
                : (steadyCoalesce ? Math.max(LIVE_POLL_INTERVAL_NANOS, 24_000_000L) : LIVE_POLL_INTERVAL_NANOS);
        if (!shouldDrainLiveIdMesh(coalesce, effectiveRingFull,
                now, lastLivePollDrainNanos, pollInterval)) {
            return;
        }
        final VkCommandBuffer[] copyCmd = {null};
        final boolean[] sharedCopyCmd = {false};
        Supplier<VkCommandBuffer> copyCmdSupplier = () -> {
            if (copyCmd[0] == null) {
                VkCommandBuffer shared = VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
                if (shared != null) {
                    copyCmd[0] = shared;
                    sharedCopyCmd[0] = true;
                } else {
                    copyCmd[0] = encoder.allocateAndBeginTransientCommandBuffer();
                }
            }
            return copyCmd[0];
        };
        try {
            int maxDrainSlots = pacedMotion ? 2 : Integer.MAX_VALUE;
            boolean drained = pollSlotRing(renderer, slots, false, copyCmdSupplier, maxDrainSlots);
            drained |= pollSlotRing(renderer, coarseSlots, true, copyCmdSupplier, maxDrainSlots);
            if (drained) lastLivePollDrainNanos = now;
            if (copyCmd[0] != null) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    VulkanVisibility.barrier(
                            copyCmd[0],
                            VK_PIPELINE_STAGE_TRANSFER_BIT,
                            VK_ACCESS_TRANSFER_WRITE_BIT,
                            VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                            VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_TRANSFER_READ_BIT,
                            stack);
                }
                if (!sharedCopyCmd[0]) {
                    VulkanVisibility.check(vkEndCommandBuffer(copyCmd[0]), "finish id_mesh geometry copy");
                    encoder.execute(copyCmd[0]);
                }
            }
        } catch (RuntimeException | Error error) {
            if (copyCmd[0] != null && !sharedCopyCmd[0]) {
                vkEndCommandBuffer(copyCmd[0]);
            }
            failure = error.toString();
            FarField.LOGGER.warn("FarField GPU ID mesher failed; remaining work uses CPU meshing", error);
            active = false;
            abandonAll();
        }
    }

    private void releaseFinishedCopying(Slot[] ring, boolean allowSyscall) {
        for (var slot : ring) {
            if (slot.state == SlotState.COPYING && slot.fence != null && slot.fence.isReady(encoder, allowSyscall)) {
                slot.fence.release();
                slot.fence = null;
                slot.state = SlotState.FREE;
                slot.idleSinceNanos = System.nanoTime();
            }
        }
    }

    private boolean pollSlotRing(LodRenderer renderer, Slot[] ring, boolean coarse, Supplier<VkCommandBuffer> copyCmdSupplier, int maxSlots) {
        boolean drainedAny = false;
        int drainedSlots = 0;
        int outWords = coarse ? COARSE_OUT_WORDS : JOB_OUT_WORDS;
        int headerInts = coarse ? COARSE_HEADER_INTS : HEADER_INTS;
        int headerBytes = headerInts * 4;
        for (var slot : ring) {
            if (slot.state != SlotState.COMPUTING) continue;
            if (asyncQueue) {
                if (vkGetFenceStatus(device.vkDevice(), slot.computeFence) != VK_SUCCESS) continue;
            } else {
                if (slot.fence == null || !slot.fence.isReady()) continue;
                slot.fence.release();
                slot.fence = null;
            }
            drainedAny = true;
            var batch = slot.batch;
            slot.batch = null;
            boolean anyCopy = false;
            if (batch != null && !batch.isEmpty()) {
                slot.outputHeaders.getInts(0, hostHeaders, 0, batch.size() * headerInts);
                try (MemoryStack copyStack = MemoryStack.stackPush()) {
                renderer.beginGpuInstallBatch();
                boolean batchFlushed = false;
                try {
                for (int j = 0; j < batch.size(); j++) {
                    BaseWork job = batch.get(j);
                    if (coarse) COARSE_WORK_IN_FLIGHT.decrementAndGet();
                    else WORK_IN_FLIGHT.decrementAndGet();

                    if (job.isStale()) {
                        if (coarse) {
                            COARSE_STALE.increment();
                            releaseCoarseInput(((CoarseWork) job).inputWords());
                        } else {
                            STALE.increment();
                            Work lw = (Work) job;
                            releaseBuffers(lw.window34(), lw.biomeQuarts512());
                        }
                        job.onGpuComplete(null, false);
                        continue;
                    }
                    int hBase = j * headerInts;
                    int statusWord = hostHeaders[hBase];
                    int status = statusWord & 255;
                    if (status == STATUS_EMPTY) {
                        if (coarse) {
                            COARSE_EMPTY.increment();
                            releaseCoarseInput(((CoarseWork) job).inputWords());
                        } else {
                            EMPTY.increment();
                            Work lw = (Work) job;
                            releaseBuffers(lw.window34(), lw.biomeQuarts512());
                        }
                        job.onGpuComplete(null, true);
                        continue;
                    }
                    if (status == STATUS_OK) {
                        if (coarse) headerScratch.unpackCoarse(hostHeaders, hBase);
                        else headerScratch.unpack(hostHeaders, hBase);
                        long copyStart = System.nanoTime();
                        copiedOutScratch[0] = 0L;
                        RenderTile tile = renderer.installGpuResident(
                                copyCmdSupplier,
                                slot.outputGeometries,
                                (long) j * outWords * 4L,
                                headerScratch,
                                job,
                                coarse,
                                copiedOutScratch,
                                copyStack);
                        if (tile != null) {
                            if (coarse) {
                                COARSE_COPY_BYTES.add(copiedOutScratch[0]);
                                COARSE_COPY_NANOS.add(System.nanoTime() - copyStart);
                                COARSE_COMPLETED.increment();
                                anyCopy = true;
                                CoarseWork cw = (CoarseWork) job;
                                if (COARSE_CHECK_EVERY > 0 && COARSE_CHECK_SEQUENCE.incrementAndGet() % COARSE_CHECK_EVERY == 0) {
                                    scheduleCoarseEquivalenceCheck(cw, headerScratch);
                                }
                                releaseCoarseInput(cw.inputWords());
                            } else {
                                COPY_BYTES.add(copiedOutScratch[0]);
                                COPY_NANOS.add(System.nanoTime() - copyStart);
                                COMPLETED.increment();
                                anyCopy = true;
                                Work lw = (Work) job;
                                if (CHECK_EVERY > 0 && CHECK_SEQUENCE.incrementAndGet() % CHECK_EVERY == 0) {
                                    scheduleEquivalenceCheck(lw, headerScratch);
                                }
                                releaseBuffers(lw.window34(), lw.biomeQuarts512());
                            }
                            job.onGpuComplete(tile, false);
                            continue;
                        }
                        if (coarse) {
                            COARSE_FALLBACK_REASONS[REASON_VRAM_BUDGET].increment();
                            fallbackCoarseWork((CoarseWork) job, -1);
                        } else {
                            FALLBACK_REASONS[REASON_VRAM_BUDGET].increment();
                            fallbackWork((Work) job, -1);
                        }
                        continue;
                    }
                    int reason = (statusWord >>> 8) & 255;
                    if (coarse) {
                        COARSE_FALLBACK_REASONS[reason < COARSE_FALLBACK_REASONS.length ? reason : 0].increment();
                        fallbackCoarseWork((CoarseWork) job, -1);
                    } else {
                        FALLBACK_REASONS[reason < FALLBACK_REASONS.length ? reason : 0].increment();
                        fallbackWork((Work) job, -1);
                    }
                }
                if (anyCopy) {
                    long flushStart = System.nanoTime();
                    renderer.flushPagedCopies(copyCmdSupplier, slot.outputGeometries, copyStack);
                    long flushNanos = System.nanoTime() - flushStart;
                    if (coarse) COARSE_COPY_NANOS.add(flushNanos);
                    else COPY_NANOS.add(flushNanos);
                }
                batchFlushed = true;
                } finally {
                    if (!batchFlushed) renderer.discardPagedCopies();
                    renderer.endGpuInstallBatch();
                }
                }
            }
            if (anyCopy) {
                slot.fence = null;
                slot.state = SlotState.COPYING;
            } else {
                slot.state = SlotState.FREE;
                slot.idleSinceNanos = System.nanoTime();
            }
            if (++drainedSlots >= maxSlots) break;
        }
        return drainedAny;
    }

    void submitPending(LodRenderer renderer) {
        submitPending(renderer, false, false, false);
    }

    void submitPending(LodRenderer renderer, boolean liveCoalesce) {
        submitPending(renderer, liveCoalesce, false, false);
    }

    void submitPending(LodRenderer renderer, boolean liveCoalesce, boolean motionActive) {
        submitPending(renderer, liveCoalesce, motionActive, false);
    }

    void submitPending(LodRenderer renderer, boolean liveCoalesce, boolean motionActive, boolean burst) {
        if (closed || !failure.isEmpty()) return;
        try {
            boolean effectiveBurst = burst && !motionActive;
            boolean coalesce = liveCoalesce && !effectiveBurst && !DISABLE_MOTION_COALESCE;
            boolean pacedMotion = coalesce && motionActive;
            boolean steadyCoalesce = coalesce && renderer.residentTileCount() >= 2048;
            long now = System.nanoTime();
            long submitIntervalNs = pacedMotion
                    ? MOTION_SUBMIT_INTERVAL_NANOS
                    : (steadyCoalesce ? Math.max(LIVE_COALESCE_NANOS, 16_000_000L) : 16_000_000L);
            if (pacedMotion && lastLiveSubmitNanos != 0L && (now - lastLiveSubmitNanos) < submitIntervalNs) {
                return;
            }
            if (!pendingStates.isEmpty() && syncedRebaker != null && (!WORK.isEmpty() || !COARSE_WORK.isEmpty())) {
                if (MaterialResolver.needsPump()) MaterialResolver.pumpWarmup();
                int rv = syncedRebaker.resourcesVersion();
                long pp = MaterialResolver.publishedProjections();
                if ((rv != lastPendingResourcesVersion || pp != lastPendingPublishedProjections)
                        && anySlotComputing() && pendingPauseFrames < 8) {
                    pendingPauseFrames++;
                    return;
                }
            }
            boolean flushedAny = flushPackedSlots(renderer, slots, false);
            flushedAny |= flushPackedSlots(renderer, coarseSlots, true);
            if (!pacedMotion && coalesce && (now - lastLiveSubmitNanos) < submitIntervalNs
                    && WORK.size() < BATCH * 2 && COARSE_WORK.size() < COARSE_BATCH * 2) {
                if (flushedAny) lastLiveSubmitNanos = now;
                return;
            }
            long l0CoalesceNs = pacedMotion
                    ? MOTION_SUBMIT_INTERVAL_NANOS
                    : (effectiveBurst ? 250_000L : (steadyCoalesce ? submitIntervalNs : (coalesce ? LIVE_COALESCE_NANOS : COALESCE_NANOS)));
            long coarseCoalesceNs = pacedMotion
                    ? MOTION_SUBMIT_INTERVAL_NANOS
                    : (effectiveBurst ? 250_000L : (steadyCoalesce ? submitIntervalNs : (coalesce ? LIVE_COALESCE_NANOS : COARSE_COALESCE_NANOS)));
            boolean submittedAny = false;
            if (effectiveBurst) {
                while (submitL0Pending(renderer, l0CoalesceNs)) submittedAny = true;
                while (submitCoarsePending(renderer, coarseCoalesceNs)) submittedAny = true;
            } else {
                if (submitL0Pending(renderer, l0CoalesceNs)) {
                    submittedAny = true;
                    if (WORK.size() >= BATCH) submitL0Pending(renderer, l0CoalesceNs);
                }
                if (submitCoarsePending(renderer, coarseCoalesceNs)) {
                    submittedAny = true;
                    if (COARSE_WORK.size() >= COARSE_BATCH) submitCoarsePending(renderer, coarseCoalesceNs);
                }
            }
            if (flushedAny || submittedAny) lastLiveSubmitNanos = now;
        } catch (RuntimeException | Error error) {
            failure = error.toString();
            FarField.LOGGER.warn("FarField GPU ID mesher dispatch failed; remaining work uses CPU meshing", error);
            active = false;
            abandonAll();
        }
    }

    private Slot findFreeSlot(Slot[] ring) {
        for (var slot : ring) {
            if (slot.state == SlotState.FREE && slot.hasBuffers()) return slot;
        }
        for (var slot : ring) {
            if (slot.state == SlotState.FREE) return slot;
        }
        return null;
    }

    private boolean submitL0Pending(LodRenderer renderer, long coalesceNanos) {
        if (WORK.isEmpty()) {
            coalesceSinceNanos = 0L;
            return false;
        }
        Slot freeSlot = findFreeSlot(slots);
        if (freeSlot == null) return false;
        if (WORK.size() < BATCH) {
            long now = System.nanoTime();
            if (coalesceSinceNanos == 0L) {
                coalesceSinceNanos = now;
                return false;
            }
            if (now - coalesceSinceNanos < coalesceNanos) return false;
        }
        coalesceSinceNanos = 0L;

        var batch = new ArrayList<Work>(BATCH);
        var deferred = new ArrayList<Work>();
        IdPalette targetPalette = null;
        TerrainRebaker targetRebaker = null;
        for (Work work; batch.size() < BATCH && (work = WORK.poll()) != null; ) {
            if (work.isStale()) {
                WORK_IN_FLIGHT.decrementAndGet();
                STALE.increment();
                releaseBuffers(work.window34(), work.biomeQuarts512());
                work.onGpuComplete(null, false);
                continue;
            }
            if (!work.rebaker().hasCurrentResources()) {
                WORK_IN_FLIGHT.decrementAndGet();
                fallbackWork(work, 0);
                continue;
            }
            if (targetPalette == null) {
                targetPalette = work.palette();
                targetRebaker = work.rebaker();
            }
            if (work.palette() == targetPalette && work.rebaker() == targetRebaker) {
                batch.add(work);
            } else {
                deferred.add(work);
            }
        }
        if (!deferred.isEmpty()) WORK.addAll(deferred);
        if (batch.isEmpty()) return false;

        dispatchBatch(renderer, freeSlot, batch, targetRebaker, targetPalette);
        return true;
    }

    private boolean submitCoarsePending(LodRenderer renderer, long coalesceNanos) {
        if (COARSE_WORK.isEmpty()) {
            coarseCoalesceSinceNanos = 0L;
            return false;
        }
        Slot freeSlot = findFreeSlot(coarseSlots);
        if (freeSlot == null) return false;
        if (COARSE_WORK.size() < COARSE_BATCH) {
            long now = System.nanoTime();
            if (coarseCoalesceSinceNanos == 0L) {
                coarseCoalesceSinceNanos = now;
                return false;
            }
            if (now - coarseCoalesceSinceNanos < coalesceNanos) return false;
        }
        coarseCoalesceSinceNanos = 0L;

        var batch = new ArrayList<CoarseWork>(COARSE_BATCH);
        var deferred = new ArrayList<CoarseWork>();
        IdPalette targetPalette = null;
        TerrainRebaker targetRebaker = null;
        for (CoarseWork work; batch.size() < COARSE_BATCH && (work = COARSE_WORK.poll()) != null; ) {
            if (work.isStale()) {
                COARSE_WORK_IN_FLIGHT.decrementAndGet();
                COARSE_STALE.increment();
                releaseCoarseInput(work.inputWords());
                work.onGpuComplete(null, false);
                continue;
            }
            if (!work.rebaker().hasCurrentResources()) {
                COARSE_WORK_IN_FLIGHT.decrementAndGet();
                fallbackCoarseWork(work, 0);
                continue;
            }
            if (targetPalette == null) {
                targetPalette = work.palette();
                targetRebaker = work.rebaker();
            }
            if (work.palette() == targetPalette && work.rebaker() == targetRebaker) {
                batch.add(work);
            } else {
                deferred.add(work);
            }
        }
        if (!deferred.isEmpty()) COARSE_WORK.addAll(deferred);
        if (batch.isEmpty()) return false;

        dispatchCoarseBatch(renderer, freeSlot, batch, targetRebaker, targetPalette);
        return true;
    }

    private boolean needsFrameFence(Slot slot) {
        return slot.fence == null && (slot.state == SlotState.COPYING || (!asyncQueue && slot.state == SlotState.COMPUTING));
    }

    void endFrame() {
        if (closed) return;
        int needFence = 0;
        for (var slot : slots) if (needsFrameFence(slot)) needFence++;
        for (var slot : coarseSlots) if (needsFrameFence(slot)) needFence++;
        if (needFence == 0) return;
        long submitIndex = VulkanCommandEncoderAccess.currentSubmitIndex(encoder);
        var shared = new SharedFence(RenderSystem.getDevice().createCommandEncoder().createFence(), submitIndex, needFence);
        for (var slot : slots) if (needsFrameFence(slot)) slot.fence = shared;
        for (var slot : coarseSlots) if (needsFrameFence(slot)) slot.fence = shared;
    }

    private void cmdUpdateInts(VkCommandBuffer cmd, long vkBuffer, long byteOffset, int[] src, int srcIntOffset, int intCount) {
        int done = 0;
        while (done < intCount) {
            int chunk = Math.min(16384, intCount - done);
            updateScratch.clear();
            updateScratch.asIntBuffer().put(src, srcIntOffset + done, chunk);
            updateScratch.position(0).limit(chunk * 4);
            vkCmdUpdateBuffer(cmd, vkBuffer, byteOffset + (long) done * 4L, updateScratch);
            done += chunk;
        }
    }

    static void packL0Tail(int[] biomes512, boolean sky, int jobFlags, int[] tailOut) {
        for (int i = 0; i < BIOME_QUARTS_INTS; i++) {
            tailOut[i] = biomeCol(biomes512[i]);
        }
        tailOut[BIOME_QUARTS_INTS] = sky ? (jobFlags | 1) : (jobFlags & ~1);
        for (int p = 1; p < 8; p++) tailOut[BIOME_QUARTS_INTS + p] = 0;
    }

    private static void packL0BatchToStaging(VulkanVisibility.NativeBuffer staging, List<Work> batch, int jobFlags, int[] tailScratch) {
        for (int j = 0, n = batch.size(); j < n; j++) {
            Work job = batch.get(j);
            int base = j * JOB_INPUT_WORDS;
            staging.putInts(base, job.window34(), 0, WINDOW34_INTS);
            packL0Tail(job.biomeQuarts512(), job.sky(), jobFlags, tailScratch);
            staging.putInts(base + WINDOW34_INTS, tailScratch, 0, BIOME_QUARTS_INTS + 8);
        }
    }

    private static void packCoarseBatchToStaging(VulkanVisibility.NativeBuffer staging, List<CoarseWork> batch) {
        for (int j = 0, n = batch.size(); j < n; j++) {
            staging.putInts(j * COARSE_INPUT_WORDS, batch.get(j).inputWords(), 0, COARSE_INPUT_WORDS);
        }
    }

    private boolean flushPackedSlots(LodRenderer renderer, Slot[] ring, boolean coarse) {
        boolean flushed = false;
        for (var slot : ring) {
            if (slot.state != SlotState.PACKING || !slot.packDone) continue;
            slot.packFuture = null;
            slot.packDone = false;
            Throwable error = slot.packError;
            slot.packError = null;
            if (error != null) {
                slot.packRebaker = null;
                slot.packPalette = null;
                if (error instanceof RuntimeException rt) throw rt;
                if (error instanceof Error err) throw err;
                throw new RuntimeException(error);
            }
            var rebaker = slot.packRebaker;
            var palette = slot.packPalette;
            slot.packRebaker = null;
            slot.packPalette = null;
            var batch = slot.batch;
            long syncStart = System.nanoTime();
            syncTables(renderer.materialTable(), rebaker, palette, batch);
            TABLE_SYNC_NANOS.add(System.nanoTime() - syncStart);
            long dispatchStart = System.nanoTime();
            recordAndSubmitCompute(slot, batch, slot.packCopyBytes, coarse ? coarsePipeline : pipeline);
            if (coarse) {
                COARSE_DISPATCHES.increment();
                COARSE_DISPATCH_NANOS.add(System.nanoTime() - dispatchStart);
            } else {
                DISPATCHES.increment();
                DISPATCH_NANOS.add(System.nanoTime() - dispatchStart);
            }
            flushed = true;
        }
        return flushed;
    }

    private void dispatchBatch(LodRenderer renderer, Slot slot, List<Work> batch, TerrainRebaker rebaker, IdPalette palette) {
        ensureSlotBuffers(slot, false);
        int jobFlags = packJobFlags(
                true,
                TileMesher.usesGridBoundaryCover(),
                TileMesher.fluidSeamsEnabled(),
                TileMesher.emptyFaceCullingEnabled(),
                OpaqueFaceGroups.ENABLED,
                VoxelTile.MERGE_IGNORE_TINT,
                VoxelTile.MERGE_IGNORE_LIGHT)
                | (AO_PATCH_ENABLED ? JOB_FLAG_AO_PATCH : 0);
        long copyBytes = (long) batch.size() * JOB_INPUT_WORDS * 4L;

        if (!SYNC_PACK && packExecutor != null && slot.inputStaging.mappedAddress() != 0L) {
            long dispatchStart = System.nanoTime();
            slot.batch = batch;
            slot.packRebaker = rebaker;
            slot.packPalette = palette;
            slot.packCopyBytes = copyBytes;
            slot.packCoarse = false;
            slot.packDone = false;
            slot.packError = null;
            slot.state = SlotState.PACKING;
            final VulkanVisibility.NativeBuffer staging = slot.inputStaging;
            slot.packFuture = packExecutor.submit(() -> {
                try {
                    packL0BatchToStaging(staging, batch, jobFlags, asyncTailScratch);
                    ASYNC_PACKED_BATCHES.increment();
                } catch (Throwable error) {
                    slot.packError = error;
                } finally {
                    slot.packDone = true;
                }
            });
            DISPATCH_NANOS.add(System.nanoTime() - dispatchStart);
            return;
        }

        long syncStart = System.nanoTime();
        syncTables(renderer.materialTable(), rebaker, palette, batch);
        TABLE_SYNC_NANOS.add(System.nanoTime() - syncStart);

        long dispatchStart = System.nanoTime();
        packL0BatchToStaging(slot.inputStaging, batch, jobFlags, syncTailScratch);
        recordAndSubmitCompute(slot, batch, copyBytes, pipeline);
        DISPATCHES.increment();
        DISPATCH_NANOS.add(System.nanoTime() - dispatchStart);
    }

    private void dispatchCoarseBatch(LodRenderer renderer, Slot slot, List<CoarseWork> batch, TerrainRebaker rebaker, IdPalette palette) {
        ensureSlotBuffers(slot, true);
        long copyBytes = (long) batch.size() * COARSE_INPUT_WORDS * 4L;
        if (!SYNC_PACK && packExecutor != null && slot.inputStaging.mappedAddress() != 0L) {
            long dispatchStart = System.nanoTime();
            slot.batch = batch;
            slot.packRebaker = rebaker;
            slot.packPalette = palette;
            slot.packCopyBytes = copyBytes;
            slot.packCoarse = true;
            slot.packDone = false;
            slot.packError = null;
            slot.state = SlotState.PACKING;
            final VulkanVisibility.NativeBuffer staging = slot.inputStaging;
            slot.packFuture = packExecutor.submit(() -> {
                try {
                    packCoarseBatchToStaging(staging, batch);
                    ASYNC_PACKED_BATCHES.increment();
                } catch (Throwable error) {
                    slot.packError = error;
                } finally {
                    slot.packDone = true;
                }
            });
            COARSE_DISPATCH_NANOS.add(System.nanoTime() - dispatchStart);
            return;
        }

        long syncStart = System.nanoTime();
        syncTables(renderer.materialTable(), rebaker, palette, batch);
        TABLE_SYNC_NANOS.add(System.nanoTime() - syncStart);

        long dispatchStart = System.nanoTime();
        packCoarseBatchToStaging(slot.inputStaging, batch);
        recordAndSubmitCompute(slot, batch, copyBytes, coarsePipeline);
        COARSE_DISPATCHES.increment();
        COARSE_DISPATCH_NANOS.add(System.nanoTime() - dispatchStart);
    }

    private void recordAndSubmitCompute(Slot slot, List<? extends BaseWork> batch, long inputBytes, VulkanVisibility.ComputePipeline targetPipeline) {
        VkCommandBuffer command;
        VkCommandBuffer sharedGraphicsCmd = null;
        if (asyncQueue) {
            VulkanVisibility.check(vkResetFences(device.vkDevice(), slot.computeFence), "reset id_mesh fence");
            command = slot.computeCmd;
            VulkanVisibility.check(vkResetCommandBuffer(command, 0), "reset id_mesh cmd");
            try (MemoryStack beginStack = MemoryStack.stackPush()) {
                var beginInfo = VkCommandBufferBeginInfo.calloc(beginStack)
                        .sType$Default()
                        .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
                VulkanVisibility.check(vkBeginCommandBuffer(command, beginInfo), "begin id_mesh compute");
            }
        } else {
            sharedGraphicsCmd = VulkanCommandEncoderAccess.sharedCommandBuffer(encoder);
            command = sharedGraphicsCmd != null ? sharedGraphicsCmd : encoder.allocateAndBeginTransientCommandBuffer();
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VulkanVisibility.barrier(
                    command,
                    VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_HOST_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
                    stack);
            var copy = VkBufferCopy.calloc(1, stack)
                    .srcOffset(0L)
                    .dstOffset(0L)
                    .size(inputBytes);
            vkCmdCopyBuffer(command, slot.inputStaging.vkBuffer(), slot.inputWindows.vkBuffer(), copy);
            if (idDirtyMax >= idDirtyMin && syncedStates > 0) {
                cmdUpdateInts(command, idTableBuf.vkBuffer(), (long) idDirtyMin * ID_TABLE_WORDS * 4L,
                        cpuIdTable, idDirtyMin * ID_TABLE_WORDS, (idDirtyMax - idDirtyMin + 1) * ID_TABLE_WORDS);
            }
            if (tintFullUploadPending && tintRowCount > 0) {
                cmdUpdateInts(command, tintTableBuf.vkBuffer(), 0L, cpuTintTable, 0, tintRowCount * biomeStride);
            } else if (dirtyTintCellCount > 0 && tintRowCount > 0) {
                Arrays.sort(dirtyTintCells, 0, dirtyTintCellCount);
                int runStart = dirtyTintCells[0];
                int runEnd = runStart;
                for (int i = 1; i < dirtyTintCellCount; i++) {
                    int c = dirtyTintCells[i];
                    if (c == runEnd || c == runEnd + 1) {
                        runEnd = c;
                    } else {
                        cmdUpdateInts(command, tintTableBuf.vkBuffer(), (long) runStart * 4L,
                                cpuTintTable, runStart, runEnd - runStart + 1);
                        runStart = c;
                        runEnd = c;
                    }
                }
                cmdUpdateInts(command, tintTableBuf.vkBuffer(), (long) runStart * 4L,
                        cpuTintTable, runStart, runEnd - runStart + 1);
            }
            VulkanVisibility.barrier(
                    command,
                    VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT,
                    stack);
            vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_COMPUTE, targetPipeline.pipeline);
            var writes = VkWriteDescriptorSet.calloc(5, stack);
            VulkanVisibility.bufferDescriptor(writes.get(0), 0, slot.inputWindows, 0, slot.inputWindows.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            VulkanVisibility.bufferDescriptor(writes.get(1), 1, idTableBuf, 0, idTableBuf.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            VulkanVisibility.bufferDescriptor(writes.get(2), 2, tintTableBuf, 0, tintTableBuf.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            VulkanVisibility.bufferDescriptor(writes.get(3), 3, slot.outputGeometries, 0, slot.outputGeometries.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            VulkanVisibility.bufferDescriptor(writes.get(4), 4, slot.outputHeaders, 0, slot.outputHeaders.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command, VK_PIPELINE_BIND_POINT_COMPUTE, targetPipeline.layout, 0, writes);

            ByteBuffer push = stack.malloc(16).order(ByteOrder.nativeOrder());
            push.putInt(batch.size())
                    .putInt(syncedStates)
                    .putInt(biomeStride)
                    .putInt(tintRowCount * biomeStride)
                    .flip();
            vkCmdPushConstants(command, targetPipeline.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            vkCmdDispatch(command, batch.size(), 1, 1);
            VulkanVisibility.barrier(
                    command,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_HOST_BIT,
                    VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_HOST_READ_BIT,
                    stack);
        }
        if (sharedGraphicsCmd == null) {
            VulkanVisibility.check(vkEndCommandBuffer(command), "finish id_mesh dispatch");
        }
        if (asyncQueue) {
            try (MemoryStack submitStack = MemoryStack.stackPush()) {
                var submit = VkSubmitInfo.calloc(submitStack)
                        .sType$Default()
                        .pCommandBuffers(submitStack.pointers(command));
                VulkanVisibility.check(vkQueueSubmit(computeQueue.vkQueue(), submit, slot.computeFence), "submit id_mesh compute");
            }
        } else if (sharedGraphicsCmd == null) {
            encoder.execute(command);
        }
        slot.batch = batch;
        slot.fence = null;
        slot.state = SlotState.COMPUTING;
    }

    private boolean anySlotComputing() {
        for (var slot : slots) {
            if (slot.state == SlotState.COMPUTING) return true;
        }
        for (var slot : coarseSlots) {
            if (slot.state == SlotState.COMPUTING) return true;
        }
        return false;
    }

    private void syncTables(MaterialTable materials, TerrainRebaker rebaker, IdPalette palette, List<? extends BaseWork> batch) {
        idDirtyMin = Integer.MAX_VALUE;
        idDirtyMax = -1;
        tintFullUploadPending = false;
        dirtyTintCellCount = 0;

        long resGen = rebaker.idBakeResourceGeneration();
        if (palette != syncedPalette || rebaker != syncedRebaker || resGen != syncedResGen) {
            syncedPalette = palette;
            syncedRebaker = rebaker;
            syncedResGen = resGen;
            syncedStates = 0;
            tintRowCount = 0;
            Arrays.fill(tintRowByStateChan, -1);
            tintSync.reset();
            pendingStates.clear();
            lastPendingResourcesVersion = rebaker.resourcesVersion();
            lastPendingPublishedProjections = MaterialResolver.publishedProjections();
            pendingPauseFrames = 0;
            waitComputeIdle();
            if (idTableBuf != null) {
                idTableBuf.close();
                idTableBuf = null;
            }
            if (tintTableBuf != null) {
                tintTableBuf.close();
                tintTableBuf = null;
            }
            needsFullTintUpload = true;
        }

        int totalStates = rebaker.ensureIdBakePalette(palette);
        int uCount = 0;
        int maxBiomeCol = 0;
        batchSeenCols.clear();
        for (int j = 0; j < batch.size(); j++) {
            BaseWork job = batch.get(j);
            int[] u = job.uniqueBiomes();
            int n = job.uniqueBiomeCount();
            for (int i = 0; i < n; i++) {
                int biomeId = u[i];
                int col = biomeCol(biomeId);
                if (col > maxBiomeCol) maxBiomeCol = col;
                if (!batchSeenCols.get(col)) {
                    batchSeenCols.set(col);
                    if (uCount == batchUniqueBiomes.length) {
                        int nextLen = batchUniqueBiomes.length * 2;
                        batchUniqueBiomes = Arrays.copyOf(batchUniqueBiomes, nextLen);
                        batchUniqueCols = Arrays.copyOf(batchUniqueCols, nextLen);
                    }
                    batchUniqueBiomes[uCount] = biomeId;
                    batchUniqueCols[uCount] = col;
                    uCount++;
                }
            }
        }
        if (maxBiomeCol >= biomeStride) {
            int nextStride = biomeStride;
            while (nextStride <= maxBiomeCol) nextStride *= 2;
            int[] grown = new int[tintRowStateChan.length * nextStride];
            for (int r = 0; r < tintRowCount; r++) {
                System.arraycopy(cpuTintTable, r * biomeStride, grown, r * nextStride, biomeStride);
            }
            cpuTintTable = grown;
            biomeStride = nextStride;
            if (tintTableBuf != null) {
                waitComputeIdle();
                tintTableBuf.close();
                tintTableBuf = null;
            }
            needsFullTintUpload = true;
        }

        boolean canPatchExisting = !anySlotComputing();
        if (canPatchExisting) {
            boolean needsPump = MaterialResolver.needsPump();
            if (needsPump && !pendingStates.isEmpty()) MaterialResolver.pumpWarmup();
            int rv = rebaker.resourcesVersion();
            long pp = MaterialResolver.publishedProjections();
            boolean pendingChanged = rv != lastPendingResourcesVersion || pp != lastPendingPublishedProjections || needsPump;
            lastPendingResourcesVersion = rv;
            lastPendingPublishedProjections = pp;
            pendingPauseFrames = 0;
            if (pendingChanged && !pendingStates.isEmpty()) {
                for (int id = pendingStates.nextSetBit(0); id >= 0 && id < syncedStates; id = pendingStates.nextSetBit(id + 1)) {
                    if (syncOneState(materials, rebaker, palette, id)) {
                        idDirtyMin = Math.min(idDirtyMin, id);
                        idDirtyMax = Math.max(idDirtyMax, id);
                    }
                }
            }
        }

        if (totalStates > syncedStates) {
            if (cpuIdTable.length < totalStates * ID_TABLE_WORDS) {
                int nextCap = Math.max(64, Integer.highestOneBit(Math.max(1, totalStates * 2 - 1)) << 1);
                cpuIdTable = Arrays.copyOf(cpuIdTable, nextCap * ID_TABLE_WORDS);
            }
            if (tintRowByStateChan.length < totalStates * 2) {
                int prevLen = tintRowByStateChan.length;
                tintRowByStateChan = Arrays.copyOf(tintRowByStateChan, totalStates * 2);
                Arrays.fill(tintRowByStateChan, prevLen, tintRowByStateChan.length, -1);
            }
            int start = syncedStates;
            for (int id = start; id < totalStates; id++) {
                syncOneState(materials, rebaker, palette, id);
            }
            syncedStates = totalStates;
            idDirtyMin = Math.min(idDirtyMin, start);
            idDirtyMax = Math.max(idDirtyMax, totalStates - 1);
        }

        if (idTableBuf == null || totalStates > idTableCap) {
            int nextCap = Math.max(2048, Math.max(idTableCap, Integer.highestOneBit(Math.max(1, totalStates - 1)) << 1));
            if (idTableBuf != null) {
                waitComputeIdle();
                idTableBuf.close();
            }
            idTableBuf = VulkanVisibility.NativeBuffer.create(device, (long) nextCap * ID_TABLE_WORDS * 4L, GpuBuffer.USAGE_COPY_DST, false);
            idTableCap = nextCap;
            idDirtyMin = 0;
            idDirtyMax = syncedStates - 1;
        }

        if (tintRowCount > 0 && uCount > 0) {
            for (int i = 0; i < uCount; i++) {
                int col = batchUniqueCols[i];
                int fromRow = tintSync.beginColumn(col, tintRowCount);
                if (fromRow >= tintRowCount) continue;
                int biomeId = batchUniqueBiomes[i];
                int needed = dirtyTintCellCount + (tintRowCount - fromRow);
                if (needed > dirtyTintCells.length) {
                    dirtyTintCells = Arrays.copyOf(dirtyTintCells, Math.max(needed, dirtyTintCells.length * 2));
                }
                rebaker.resolveGpuTintsForBiome(palette, tintRowStateChan, fromRow, tintRowCount, biomeId, cpuTintTable, col, biomeStride);
                for (int row = fromRow; row < tintRowCount; row++) {
                    dirtyTintCells[dirtyTintCellCount++] = row * biomeStride + col;
                }
                tintSync.finishColumn(col, tintRowCount);
            }
        }

        int neededTintWords = Math.max(16, tintRowCount * biomeStride);
        if (tintTableBuf == null || (long) neededTintWords * 4L > tintTableBuf.size()) {
            int capWords = Math.max(512 * biomeStride, Integer.highestOneBit(Math.max(1, neededTintWords - 1)) << 1);
            if (tintTableBuf != null) {
                waitComputeIdle();
                tintTableBuf.close();
            }
            tintTableBuf = VulkanVisibility.NativeBuffer.create(device, (long) capWords * 4L, GpuBuffer.USAGE_COPY_DST, false);
            needsFullTintUpload = true;
        }
        if (needsFullTintUpload && tintRowCount > 0) {
            tintFullUploadPending = true;
            needsFullTintUpload = false;
            dirtyTintCellCount = 0;
        }
    }

    private boolean syncOneState(MaterialTable materials, TerrainRebaker rebaker, IdPalette palette, int id) {
        int base = id * ID_TABLE_WORDS;
        if (!rebaker.readGpuState(palette, id, stateScratch)
                || (stateScratch.rawFlags & TerrainRebaker.ID_FLAG_MISSING) != 0) {
            cpuIdTable[base] = FLAG_UNSUPPORTED;
            pendingStates.set(id);
            return false;
        }
        int rf = stateScratch.rawFlags;
        if ((rf & TerrainRebaker.ID_FLAG_SKIP) != 0) {
            cpuIdTable[base] = FLAG_SKIP;
            pendingStates.clear(id);
            return true;
        }

        boolean solid = (rf & TerrainRebaker.ID_FLAG_SOLID) != 0;
        boolean proxy = (rf & TerrainRebaker.ID_FLAG_PROXY) != 0;
        boolean fluid = (rf & TerrainRebaker.ID_FLAG_FLUID) != 0;
        boolean solidTinted = (rf & TerrainRebaker.ID_FLAG_SOLID_TINTED) != 0;
        boolean fluidTinted = (rf & TerrainRebaker.ID_FLAG_FLUID_TINTED) != 0;

        boolean unsupported = (solid && !proxy && (stateScratch.solidMultiTint || stateScratch.solidKey == null))
                || (fluid && (stateScratch.fluidMultiTint || stateScratch.fluidKey == null || stateScratch.fluidType > 4095));

        if (!unsupported && solid && !proxy && !stateScratch.solidKey.isEmpty() && !MaterialResolver.prepare(stateScratch.solidKey)) {
            cpuIdTable[base] = FLAG_UNSUPPORTED;
            pendingStates.set(id);
            return false;
        }
        if (!unsupported && fluid && !stateScratch.fluidKey.isEmpty() && !MaterialResolver.prepare(stateScratch.fluidKey)) {
            cpuIdTable[base] = FLAG_UNSUPPORTED;
            pendingStates.set(id);
            return false;
        }

        int sMat01 = 0, sMat23 = 0, sMat45 = 0;
        int fMat01 = 0, fMat23 = 0, fMat45 = 0;
        int sEmptyMask = 0, fEmptyMask = 0;
        int sLayer = stateScratch.layerOcc & 3;
        int fLayer = stateScratch.fluidLayerOcc & 3;
        int sFaceLayers = sLayer * 0x555;
        int fFaceLayers = fLayer * 0x555;
        int sDiscardFree = sLayer == 0 ? 0x3f : 0;
        int fDiscardFree = fLayer == 0 ? 0x3f : 0;
        boolean sMicroDecor = false;
        int[] matsTmp = syncMatsScratch;

        if (!unsupported && solid && !proxy && !stateScratch.solidKey.isEmpty()) {
            int resolved = resolveSixFaceMaterials(materials, stateScratch.solidKey, sLayer, matsTmp);
            if (resolved < 0) {
                unsupported = true;
            } else {
                sFaceLayers = resolved;
                sMat01 = matsTmp[0] | (matsTmp[1] << 16);
                sMat23 = matsTmp[2] | (matsTmp[3] << 16);
                sMat45 = matsTmp[4] | (matsTmp[5] << 16);
                sEmptyMask = MaterialTable.emptyFaceMask(stateScratch.solidKey);
                sDiscardFree = discardFreeMask(materials, sFaceLayers, matsTmp);
                if (sDiscardFree == 0) {
                    int stateId = MaterialResolver.registryStateId(stateScratch.solidKey);
                    var bs = stateId > 0 ? net.minecraft.world.level.block.Block.stateById(stateId) : null;
                    sMicroDecor = isMicroDecorState(bs, (stateScratch.layerOcc >>> 8) & 63);
                }
            }
        }
        if (!unsupported && fluid && !stateScratch.fluidKey.isEmpty()) {
            int resolved = resolveSixFaceMaterials(materials, stateScratch.fluidKey, fLayer, matsTmp);
            if (resolved < 0) {
                unsupported = true;
            } else {
                fFaceLayers = resolved;
                fMat01 = matsTmp[0] | (matsTmp[1] << 16);
                fMat23 = matsTmp[2] | (matsTmp[3] << 16);
                fMat45 = matsTmp[4] | (matsTmp[5] << 16);
                fEmptyMask = MaterialTable.emptyFaceMask(stateScratch.fluidKey);
                fDiscardFree = discardFreeMask(materials, fFaceLayers, matsTmp);
            }
        }

        int sTintRow = 0;
        if (!unsupported && solid && !proxy && solidTinted) {
            sTintRow = allocateTintRow(id, false);
            if (sTintRow < 0) unsupported = true;
        }
        int fTintRow = 0;
        if (!unsupported && fluid && fluidTinted) {
            fTintRow = allocateTintRow(id, true);
            if (fTintRow < 0) unsupported = true;
        }

        if (unsupported) {
            cpuIdTable[base] = FLAG_UNSUPPORTED;
            cpuIdTable[base + 1] = packSolidMeta1(sLayer, stateScratch.layerOcc >>> 8, stateScratch.cover, stateScratch.light, 0);
            pendingStates.clear(id);
            return true;
        }

        pendingStates.clear(id);
        cpuIdTable[base] = packIdFlags(rf, sEmptyMask, fEmptyMask, stateScratch.fluidType, false);
        cpuIdTable[base + 1] = packSolidMeta1(sLayer, stateScratch.layerOcc >>> 8, stateScratch.cover, stateScratch.light, sTintRow);
        cpuIdTable[base + 2] = stateScratch.tint;
        cpuIdTable[base + 3] = stateScratch.color;
        cpuIdTable[base + 4] = sMat01;
        cpuIdTable[base + 5] = sMat23;
        cpuIdTable[base + 6] = sMat45;
        cpuIdTable[base + 7] = packFluidMeta1(fLayer, stateScratch.fluidLayerOcc >>> 8, stateScratch.fluidLight, fTintRow);
        cpuIdTable[base + 8] = stateScratch.fluidTint;
        cpuIdTable[base + 9] = stateScratch.fluidColor;
        cpuIdTable[base + 10] = fMat01;
        cpuIdTable[base + 11] = fMat23;
        cpuIdTable[base + 12] = fMat45;
        cpuIdTable[base + 13] = (sFaceLayers & 0xfff) | ((fFaceLayers & 0xfff) << 12);
        cpuIdTable[base + 14] = (sDiscardFree & 0x3f) | ((fDiscardFree & 0x3f) << 6) | (sMicroDecor ? (1 << 12) : 0);
        cpuIdTable[base + 15] = 0;
        return true;
    }

    static boolean isMicroDecorState(net.minecraft.world.level.block.state.BlockState state, int occlusion) {
        if (state == null || occlusion != 0 || state.getLightEmission() != 0) return false;
        var block = state.getBlock();
        if (block instanceof net.minecraft.world.level.block.SnowLayerBlock
                || block instanceof net.minecraft.world.level.block.CropBlock
                || block instanceof net.minecraft.world.level.block.SaplingBlock) {
            return false;
        }
        if (state.canBeReplaced() && !state.isSolid()) return true;
        return block instanceof net.minecraft.world.level.block.VegetationBlock
                || block instanceof net.minecraft.world.level.block.KelpBlock
                || block instanceof net.minecraft.world.level.block.KelpPlantBlock
                || block instanceof net.minecraft.world.level.block.VineBlock
                || block instanceof net.minecraft.world.level.block.MultifaceBlock
                || block instanceof net.minecraft.world.level.block.HangingRootsBlock;
    }

    private static int discardFreeMask(MaterialTable materials, int faceLayers, int[] mats) {
        int mask = 0;
        for (int f = 0; f < 6; f++) {
            if (((faceLayers >>> (f * 2)) & 3) != 2 && materials.isDiscardFreeSolid(mats[f])) {
                mask |= 1 << f;
            }
        }
        return mask;
    }

    private int resolveSixFaceMaterials(MaterialTable materials, String key, int bakeLayer, int[] outMats) {
        int packed = 0;
        for (int f = 0; f < 6; f++) {
            int m = materials.resolve(key, f);
            int l = materials.layer(m);
            if ((l == 2) != (bakeLayer == 2)) return -1;
            outMats[f] = m;
            packed |= (l & 3) << (f * 2);
        }
        return packed;
    }

    private int allocateTintRow(int stateId, boolean fluid) {
        int sc = (stateId << 1) | (fluid ? 1 : 0);
        int existing = tintRowByStateChan[sc];
        if (existing >= 0) return existing;
        int row = tintRowCount;
        if (row >= 4096) return -1;
        tintRowCount = row + 1;
        tintRowByStateChan[sc] = row;
        if (row >= tintRowStateChan.length) {
            int nextCap = tintRowStateChan.length * 2;
            tintRowStateChan = Arrays.copyOf(tintRowStateChan, nextCap);
            cpuTintTable = Arrays.copyOf(cpuTintTable, nextCap * biomeStride);
        }
        tintRowStateChan[row] = sc;
        return row;
    }

    static int biomeCol(int biomeId) {
        return biomeId < 0 ? 0 : biomeId + 1;
    }

    static int packJobFlags(boolean sky, boolean boundaryCover, boolean fluidSeams,
                            boolean emptyFaceCulling, boolean opaqueFaceGroups,
                            boolean mergeIgnoreTint, boolean mergeIgnoreLight) {
        return (sky ? 1 : 0)
                | (boundaryCover ? 2 : 0)
                | (fluidSeams ? 4 : 0)
                | (emptyFaceCulling ? 8 : 0)
                | (opaqueFaceGroups ? 16 : 0)
                | (mergeIgnoreTint ? 32 : 0)
                | (mergeIgnoreLight ? 64 : 0);
    }

    public static int packCoarseJobFlags(int level, boolean hasSolid, boolean hasFluid, boolean hasDrops, boolean singleBiome) {
        return packCoarseJobFlags(level, false, hasSolid, hasFluid, hasDrops, singleBiome);
    }

    public static int packCoarseJobFlags(int level, boolean sky, boolean hasSolid, boolean hasFluid, boolean hasDrops, boolean singleBiome) {
        return packCoarseJobFlags(level, sky, hasSolid, hasFluid, hasDrops, singleBiome,
                TileMesher.fluidSeamsEnabled(), TileMesher.emptyFaceCullingEnabled(),
                OpaqueFaceGroups.ENABLED, VoxelTile.MERGE_IGNORE_TINT, VoxelTile.MERGE_IGNORE_LIGHT)
                | (AO_PATCH_ENABLED && level == 1 ? COARSE_FLAG_AO_PATCH : 0);
    }

    static int packCoarseJobFlags(int level, boolean hasSolid, boolean hasFluid, boolean hasDrops,
                                  boolean singleBiome, boolean fluidSeams, boolean emptyFaceCulling,
                                  boolean opaqueFaceGroups, boolean mergeIgnoreTint, boolean mergeIgnoreLight) {
        return packCoarseJobFlags(level, false, hasSolid, hasFluid, hasDrops, singleBiome,
                fluidSeams, emptyFaceCulling, opaqueFaceGroups, mergeIgnoreTint, mergeIgnoreLight);
    }

    static int packCoarseJobFlags(int level, boolean sky, boolean hasSolid, boolean hasFluid, boolean hasDrops,
                                  boolean singleBiome, boolean fluidSeams, boolean emptyFaceCulling,
                                  boolean opaqueFaceGroups, boolean mergeIgnoreTint, boolean mergeIgnoreLight) {
        return (sky ? COARSE_FLAG_SKY : 0)
                | (fluidSeams ? 4 : 0)
                | (emptyFaceCulling ? 8 : 0)
                | (opaqueFaceGroups ? 16 : 0)
                | (mergeIgnoreTint ? 32 : 0)
                | (mergeIgnoreLight ? 64 : 0)
                | (hasSolid ? COARSE_FLAG_HAS_SOLID : 0)
                | (hasFluid ? COARSE_FLAG_HAS_FLUID : 0)
                | (hasDrops ? COARSE_FLAG_HAS_DROPS : 0)
                | (singleBiome ? COARSE_FLAG_SINGLE_BIOME : 0)
                | ((level & 15) << 16);
    }

    public static void packCoarseAroundFace(IdNode node, int face, int[] dst, int dstOffset) {
        if (node == null) {
            Arrays.fill(dst, dstOffset, dstOffset + 256, IdNode.UNKNOWN);
            return;
        }
        node.copyFaceLinear(face, dst, dstOffset);
    }

    public static void packCoarseDrops(byte[] drops, int[] dst, int dstOffset) {
        for (int w = 0, i = 0; w < 1024; w++, i += 4) {
            dst[dstOffset + w] = (drops[i] & 0xff)
                    | ((drops[i + 1] & 0xff) << 8)
                    | ((drops[i + 2] & 0xff) << 16)
                    | ((drops[i + 3] & 0xff) << 24);
        }
    }

    static int packIdFlags(int rawFlags, int emptySolidMask, int emptyFluidMask, int fluidType, boolean unsupported) {
        if (unsupported) return FLAG_UNSUPPORTED;
        if ((rawFlags & TerrainRebaker.ID_FLAG_SKIP) != 0) return FLAG_SKIP;
        int f = 0;
        if ((rawFlags & TerrainRebaker.ID_FLAG_SOLID) != 0) f |= FLAG_SOLID;
        if ((rawFlags & TerrainRebaker.ID_FLAG_FULL_OPAQUE) != 0) f |= FLAG_FULL_OPAQUE;
        if ((rawFlags & TerrainRebaker.ID_FLAG_FLUID) != 0) f |= FLAG_FLUID;
        if ((rawFlags & TerrainRebaker.ID_FLAG_SOLID_TINTED) != 0) f |= FLAG_SOLID_TINTED;
        if ((rawFlags & TerrainRebaker.ID_FLAG_FLUID_TINTED) != 0) f |= FLAG_FLUID_TINTED;
        if ((rawFlags & TerrainRebaker.ID_FLAG_PROXY) != 0) f |= FLAG_PROXY;
        return f | ((emptySolidMask & 63) << 8) | ((emptyFluidMask & 63) << 14) | ((fluidType & 0xfff) << 20);
    }

    static int packSolidMeta1(int layer, int occ, int cover, int lightByte, int tintRow) {
        return (layer & 3)
                | ((occ & 63) << 2)
                | ((cover & 63) << 8)
                | ((lightByte & 15) << 14)
                | (((lightByte >>> 4) & 1) << 18)
                | ((tintRow & 0xfff) << 20);
    }

    static int packFluidMeta1(int layer, int occ, int lightByte, int tintRow) {
        return (layer & 3)
                | ((occ & 63) << 2)
                | ((lightByte & 15) << 14)
                | (((lightByte >>> 4) & 1) << 18)
                | ((tintRow & 0xfff) << 20);
    }

    private static boolean matchesGpuSummary(
            QuadMesh cpu, int expectedQuads, int expectedOpaque, int expectedTrans,
            int[] gpuFaces, float minX, float minY, float minZ, float maxX, float maxY, float maxZ,
            int[] outCpuOpaque, int[] outCpuTrans, int[] outCpuFaces) {
        int cpuTrans = 0;
        Arrays.fill(outCpuFaces, 0);
        for (int q = 0; q < cpu.quadCount(); q++) {
            if (cpu.layer(q) == 2) cpuTrans++;
            else {
                int f = cpu.face(q);
                if (f < 6) outCpuFaces[f]++;
            }
        }
        int cpuOpaque = cpu.quadCount() - cpuTrans;
        outCpuOpaque[0] = cpuOpaque;
        outCpuTrans[0] = cpuTrans;
        var cb = cpu.bounds();
        return cpu.quadCount() == expectedQuads
                && cpuOpaque == expectedOpaque
                && cpuTrans == expectedTrans
                && Arrays.equals(gpuFaces, outCpuFaces)
                && cb.minX() == minX && cb.minY() == minY && cb.minZ() == minZ
                && cb.maxX() == maxX && cb.maxY() == maxY && cb.maxZ() == maxZ;
    }

    private static int[] extractGpuFaces(ResultHeader hdr) {
        return new int[]{
                (hdr.of0 & 32767) + (hdr.rf0 & 32767) + (hdr.df0 & 32767) + (hdr.dkf0 & 32767),
                ((hdr.of0 >>> 15) & 32767) + ((hdr.rf0 >>> 15) & 32767) + ((hdr.df0 >>> 15) & 32767) + ((hdr.dkf0 >>> 15) & 32767),
                (hdr.of1 & 32767) + (hdr.rf1 & 32767) + (hdr.df1 & 32767) + (hdr.dkf1 & 32767),
                ((hdr.of1 >>> 15) & 32767) + ((hdr.rf1 >>> 15) & 32767) + ((hdr.df1 >>> 15) & 32767) + ((hdr.dkf1 >>> 15) & 32767),
                (hdr.of2 & 32767) + (hdr.rf2 & 32767) + (hdr.df2 & 32767) + (hdr.dkf2 & 32767),
                ((hdr.of2 >>> 15) & 32767) + ((hdr.rf2 >>> 15) & 32767) + ((hdr.df2 >>> 15) & 32767) + ((hdr.dkf2 >>> 15) & 32767)
        };
    }

    private void scheduleEquivalenceCheck(Work job, ResultHeader hdr) {
        int[] w34Copy = Arrays.copyOf(job.window34(), WINDOW34_INTS);
        int[][] rawNoise = job.octantNoise();
        int[][] noiseCopy = rawNoise == null ? null : new int[8][];
        if (noiseCopy != null) {
            for (int i = 0; i < 8; i++) {
                if (rawNoise[i] != null) noiseCopy[i] = rawNoise[i].clone();
            }
        }
        int expectedQuads = hdr.opaqueCount + hdr.rectCount + hdr.decorCount + hdr.darkCount + hdr.transCount;
        int expectedOpaque = hdr.opaqueCount + hdr.rectCount + hdr.decorCount + hdr.darkCount;
        int expectedTrans = hdr.transCount;
        int[] gpuFaces = extractGpuFaces(hdr);
        float minX = hdr.minX, minY = hdr.minY, minZ = hdr.minZ;
        float maxX = hdr.maxX, maxY = hdr.maxY, maxZ = hdr.maxZ;
        LodNodeKey owner = job.owner();
        TerrainRebaker rebaker = job.rebaker();
        IdPalette palette = job.palette();
        boolean sky = job.sky();

        ForkJoinPool.commonPool().execute(() -> {
            CHECKED.increment();
            QuadMesh cpu = rebaker.meshGroup32Ids(owner, w34Copy, palette, noiseCopy, sky, () -> false);
            if (cpu == null) return;
            int[] cpuOpaque = {0}, cpuTrans = {0}, cpuFaces = new int[6];
            if (!matchesGpuSummary(cpu, expectedQuads, expectedOpaque, expectedTrans, gpuFaces,
                    minX, minY, minZ, maxX, maxY, maxZ, cpuOpaque, cpuTrans, cpuFaces)) {
                CHECK_MISMATCHED.increment();
                var cb = cpu.bounds();
                FarField.LOGGER.warn(
                        "FarField gpuIdMesh equivalence mismatch at {}: GPU(total={}, opaque={}, trans={}, faces={}, bounds=[{},{},{}..{},{},{}]) vs CPU(total={}, opaque={}, trans={}, faces={}, bounds=[{},{},{}..{},{},{}])",
                        owner, expectedQuads, expectedOpaque, expectedTrans, Arrays.toString(gpuFaces), minX, minY, minZ, maxX, maxY, maxZ,
                        cpu.quadCount(), cpuOpaque[0], cpuTrans[0], Arrays.toString(cpuFaces), cb.minX(), cb.minY(), cb.minZ(), cb.maxX(), cb.maxY(), cb.maxZ());
            }
        });
    }

    private void scheduleCoarseEquivalenceCheck(CoarseWork job, ResultHeader hdr) {
        int expectedQuads = hdr.opaqueCount + hdr.rectCount + hdr.decorCount + hdr.darkCount + hdr.transCount;
        int expectedOpaque = hdr.opaqueCount + hdr.rectCount + hdr.decorCount + hdr.darkCount;
        int expectedTrans = hdr.transCount;
        int[] gpuFaces = extractGpuFaces(hdr);
        float minX = hdr.minX, minY = hdr.minY, minZ = hdr.minZ;
        float maxX = hdr.maxX, maxY = hdr.maxY, maxZ = hdr.maxZ;
        LodNodeKey owner = job.owner();
        float expectedError = hdr.exposed ? 1.733f * ((1 << owner.level()) - 1) : 0f;
        Supplier<TerrainRebaker.CoarseMeshResult> checkSupplier = job.cpuCheckSupplier();

        ForkJoinPool.commonPool().execute(() -> {
            COARSE_CHECKED.increment();
            TerrainRebaker.CoarseMeshResult built = checkSupplier.get();
            if (built == null || built.mesh() == null) return;
            QuadMesh cpu = built.mesh();
            int[] cpuOpaque = {0}, cpuTrans = {0}, cpuFaces = new int[6];
            boolean ok = matchesGpuSummary(cpu, expectedQuads, expectedOpaque, expectedTrans, gpuFaces,
                    minX, minY, minZ, maxX, maxY, maxZ, cpuOpaque, cpuTrans, cpuFaces)
                    && Float.compare(expectedError, built.lodError()) == 0;
            if (!ok) {
                COARSE_CHECK_MISMATCHED.increment();
                var cb = cpu.bounds();
                FarField.LOGGER.warn(
                        "FarField gpuIdCoarseMesh equivalence mismatch at {}: GPU(total={}, opaque={}, trans={}, err={}, faces={}, bounds=[{},{},{}..{},{},{}]) vs CPU(total={}, opaque={}, trans={}, err={}, faces={}, bounds=[{},{},{}..{},{},{}])",
                        owner, expectedQuads, expectedOpaque, expectedTrans, expectedError, Arrays.toString(gpuFaces), minX, minY, minZ, maxX, maxY, maxZ,
                        cpu.quadCount(), cpuOpaque[0], cpuTrans[0], built.lodError(), Arrays.toString(cpuFaces), cb.minX(), cb.minY(), cb.minZ(), cb.maxX(), cb.maxY(), cb.maxZ());
            }
        });
    }

    private static void fallbackWork(Work work, int reasonIdx) {
        if (reasonIdx >= 0 && reasonIdx < FALLBACK_REASONS.length) {
            FALLBACK_REASONS[reasonIdx].increment();
        }
        CPU_FALLBACK.increment();
        releaseBiomes512(work.biomeQuarts512());
        int[] w34 = work.window34();
        work.onFallbackCpu(w34, work.octantNoise(), () -> releaseWindow34(w34));
    }

    private static void fallbackCoarseWork(CoarseWork work, int reasonIdx) {
        if (reasonIdx >= 0 && reasonIdx < COARSE_FALLBACK_REASONS.length) {
            COARSE_FALLBACK_REASONS[reasonIdx].increment();
        }
        COARSE_CPU_FALLBACK.increment();
        releaseCoarseInput(work.inputWords());
        work.onFallbackCpu(work.coarseInputs());
    }

    private void waitPackingRing(Slot[] ring) {
        for (var slot : ring) {
            if (slot == null) continue;
            Future<?> future = slot.packFuture;
            if (future != null) {
                try {
                    future.get();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException ignored) {
                }
                slot.packFuture = null;
            }
            slot.packDone = false;
            slot.packError = null;
            slot.packRebaker = null;
            slot.packPalette = null;
        }
    }

    private void abandonAll() {
        waitPackingRing(slots);
        waitPackingRing(coarseSlots);
        try {
            waitComputeIdle();
        } catch (RuntimeException error) {
            FarField.LOGGER.warn("FarField GPU ID mesher idle wait failed during abandon", error);
        }
        long now = System.nanoTime();
        for (var slot : slots) {
            if (slot.fence != null) {
                slot.fence.release();
                slot.fence = null;
            }
            var batch = slot.batch;
            slot.batch = null;
            slot.state = SlotState.FREE;
            slot.idleSinceNanos = now;
            if (batch != null) {
                for (var work : batch) {
                    WORK_IN_FLIGHT.decrementAndGet();
                    fallbackWork((Work) work, -1);
                }
            }
        }
        for (var slot : coarseSlots) {
            if (slot.fence != null) {
                slot.fence.release();
                slot.fence = null;
            }
            var batch = slot.batch;
            slot.batch = null;
            slot.state = SlotState.FREE;
            slot.idleSinceNanos = now;
            if (batch != null) {
                for (var work : batch) {
                    COARSE_WORK_IN_FLIGHT.decrementAndGet();
                    fallbackCoarseWork((CoarseWork) work, -1);
                }
            }
        }
        drainFailed();
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        active = false;
        asyncQueueActive = false;
        abandonAll();
        if (packExecutor != null) packExecutor.shutdownNow();
        destroySlotRing(slots);
        destroySlotRing(coarseSlots);
        if (computeCommandPool != 0L) {
            vkDestroyCommandPool(device.vkDevice(), computeCommandPool, null);
            computeCommandPool = 0L;
        }
        if (idTableBuf != null) { idTableBuf.close(); idTableBuf = null; }
        if (tintTableBuf != null) { tintTableBuf.close(); tintTableBuf = null; }
        pendingStates.clear();
        tintSync.reset();
        lastPendingResourcesVersion = -1;
        lastPendingPublishedProjections = -1L;
        pendingPauseFrames = 0;
        encoder.queueForDestroy(pipeline::destroy);
        encoder.queueForDestroy(coarsePipeline::destroy);
    }
}
