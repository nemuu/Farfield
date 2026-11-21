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
import dev.farfield.lod.ids.IdPalette;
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
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Zero-readback async compute mesher (id_mesh.comp) for 32^3 L0 groups.
 * Produces DIRECT_8B (format 82) + boundary RECT (format 1) + translucent RECT (format 1)
 * directly in device-local VRAM and installs via GPU-to-GPU copyFromBuffer into PagedGeometryStore.
 */
public final class VulkanIdMesher implements AutoCloseable {
    public static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("farfield.gpuIdMesh"));
    public static final int CHECK_EVERY = Integer.getInteger("farfield.gpuIdMeshCheck", 0);
    public static final int IN_FLIGHT_LIMIT = Math.max(16, Integer.getInteger("farfield.gpuIdMeshInFlight", 64));

    static final int BATCH = 16;
    static final int SLOTS = 4;
    static final long COALESCE_NANOS = 1_500_000L;
    public static final int WINDOW34_INTS = 39_304;
    public static final int BIOME_QUARTS_INTS = 512;
    static final int JOB_INPUT_WORDS = 39_824;
    static final int JOB_OUT_WORDS = 65_536;
    static final int R1_WORD_OFFSET = 49_152;
    static final int R2_WORD_OFFSET = 61_440;
    private static final int HEADER_INTS = 16;
    private static final int HEADER_BYTES = HEADER_INTS * 4;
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

    /** Zero-readback GPU job submitted by TerrainCache on mesh workers and drained on the render thread. */
    public interface Work {
        LodNodeKey owner();
        int[] window34();
        int[][] octantNoise();
        int[] biomeQuarts512();
        int[] uniqueBiomes();
        int uniqueBiomeCount();
        boolean sky();
        long sourceStamp();
        long derivedVer();
        TerrainRebaker rebaker();
        IdPalette palette();
        boolean isStale();
        void onGpuComplete(RenderTile gpuTile, boolean emptyBuilt);
        void onFallbackCpu(int[] window34, int[][] octantNoise, Runnable releaseBuffers);
    }

    static final class ResultHeader {
        int opaqueCount, opaqueTintCount, of0, of1, of2;
        int rectCount, rf0, rf1, rf2;
        int transCount;
        int minX, minY, minZ, maxX, maxY, maxZ;
        int tMinX, tMinY, tMinZ, tMaxX, tMaxY, tMaxZ;
        int cutoutQuads, texturedQuads;

        void unpack(int[] h, int base) {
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
            int packedCounts = h[base + 15];
            cutoutQuads = packedCounts & 0xffff;
            texturedQuads = packedCounts >>> 16;
        }
    }

    private enum SlotState { FREE, COMPUTING, COPYING }

    private static final class SharedFence {
        private final GpuFence fence;
        private int refs;
        private boolean signaled;

        SharedFence(GpuFence fence, int refs) {
            this.fence = fence;
            this.refs = refs;
        }

        boolean isReady() {
            if (!signaled && fence.awaitCompletion(0)) {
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
        List<Work> batch;
        SharedFence fence;
        VkCommandBuffer computeCmd;
        long computeFence;
    }

    private static final ConcurrentLinkedQueue<Work> WORK = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<int[]> WINDOW_POOL = new ConcurrentLinkedQueue<>();
    private static final ConcurrentLinkedQueue<int[]> BIOME_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger WINDOW_POOL_COUNT = new AtomicInteger();
    private static final AtomicInteger BIOME_POOL_COUNT = new AtomicInteger();
    private static final AtomicInteger WORK_IN_FLIGHT = new AtomicInteger();
    private static final AtomicInteger CHECK_SEQUENCE = new AtomicInteger();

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
    private static final LongAdder CHECKED = new LongAdder();
    private static final LongAdder CHECK_MISMATCHED = new LongAdder();
    private static final LongAdder[] FALLBACK_REASONS = new LongAdder[16];
    static {
        for (int i = 0; i < FALLBACK_REASONS.length; i++) FALLBACK_REASONS[i] = new LongAdder();
    }
    private static volatile boolean active;
    private static volatile boolean asyncQueueActive;
    private static volatile String failure = "";

    public static boolean accepting() {
        return ENABLED && active && failure.isEmpty() && WORK_IN_FLIGHT.get() < IN_FLIGHT_LIMIT;
    }

    public static void submit(Work work) {
        WORK_IN_FLIGHT.incrementAndGet();
        SUBMITTED.increment();
        WORK.add(work);
        if (!active || !failure.isEmpty()) drainFailed();
    }

    private static void drainFailed() {
        for (Work work; (work = WORK.poll()) != null; ) {
            WORK_IN_FLIGHT.decrementAndGet();
            fallbackWork(work, 0);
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

    private static void releaseWindow34(int[] window34) {
        if (window34 != null && WINDOW_POOL_COUNT.get() < IN_FLIGHT_LIMIT + 16) {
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
        if (CHECK_EVERY > 0) {
            map.put("checked", CHECKED.sum());
            map.put("checkMismatched", CHECK_MISMATCHED.sum());
        }
        var reasons = new LinkedHashMap<String, Long>();
        String[] names = {"other", "oobState", "unsupportedState", "opaqueOverflow",
                "rectOverflow", "transOverflow", "tintOverflow", "vramBudget"};
        for (int i = 0; i < names.length; i++) {
            long count = FALLBACK_REASONS[i].sum();
            if (count > 0) reasons.put(names[i], count);
        }
        map.put("fallbackReasons", reasons);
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
    private final Slot[] slots = new Slot[SLOTS];
    private final int[] hostHeaders = new int[BATCH * HEADER_INTS];
    private final ResultHeader headerScratch = new ResultHeader();
    private final TerrainRebaker.GpuStateOut stateScratch = new TerrainRebaker.GpuStateOut();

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
    private BitSet[] materializedRowCols = new BitSet[256];
    private final BitSet pendingStates = new BitSet();
    private boolean needsFullTintUpload;
    private int idDirtyMin;
    private int idDirtyMax;
    private boolean tintFullUploadPending;
    private int[] dirtyTintCells = new int[256];
    private int dirtyTintCellCount;
    private long coalesceSinceNanos;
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
        this.pipeline = new VulkanVisibility.ComputePipeline(
                device,
                "id_mesh.comp",
                new int[]{
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                },
                16);
        try {
            if (asyncQueue) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    var pLong = stack.mallocLong(1);
                    var poolInfo = VkCommandPoolCreateInfo.calloc(stack)
                            .sType$Default()
                            .queueFamilyIndex(computeFamily)
                            .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT);
                    VulkanVisibility.check(vkCreateCommandPool(device.vkDevice(), poolInfo, null, pLong), "create id_mesh compute pool");
                    computeCommandPool = pLong.get(0);

                    var allocInfo = VkCommandBufferAllocateInfo.calloc(stack)
                            .sType$Default()
                            .commandPool(computeCommandPool)
                            .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                            .commandBufferCount(SLOTS);
                    var cmds = stack.mallocPointer(SLOTS);
                    VulkanVisibility.check(vkAllocateCommandBuffers(device.vkDevice(), allocInfo, cmds), "allocate id_mesh compute cmds");
                    var fenceInfo = VkFenceCreateInfo.calloc(stack).sType$Default();
                    for (int i = 0; i < SLOTS; i++) {
                        slots[i] = new Slot();
                        slots[i].computeCmd = new VkCommandBuffer(cmds.get(i), device.vkDevice());
                        VulkanVisibility.check(vkCreateFence(device.vkDevice(), fenceInfo, null, pLong), "create id_mesh compute fence");
                        slots[i].computeFence = pLong.get(0);
                    }
                }
            } else {
                for (int i = 0; i < SLOTS; i++) {
                    slots[i] = new Slot();
                }
            }
            for (int i = 0; i < SLOTS; i++) {
                var slot = slots[i];
                slot.inputStaging = VulkanVisibility.NativeBuffer.create(
                        device, (long) BATCH * JOB_INPUT_WORDS * 4L, GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, true);
                slot.inputWindows = VulkanVisibility.NativeBuffer.create(
                        device, (long) BATCH * JOB_INPUT_WORDS * 4L, GpuBuffer.USAGE_COPY_DST, false);
                slot.outputGeometries = VulkanVisibility.NativeBuffer.createConcurrent(
                        device, (long) BATCH * JOB_OUT_WORDS * 4L, GpuBuffer.USAGE_COPY_SRC, false, graphicsFamily, computeFamily);
                slot.outputHeaders = VulkanVisibility.NativeBuffer.create(
                        device, (long) BATCH * HEADER_BYTES, GpuBuffer.USAGE_MAP_READ, true);
            }
            idTableBuf = VulkanVisibility.NativeBuffer.create(device, 64L * ID_TABLE_WORDS * 4L, GpuBuffer.USAGE_COPY_DST, false);
            idTableCap = 64;
            tintTableBuf = VulkanVisibility.NativeBuffer.create(device, 256L * biomeStride * 4L, GpuBuffer.USAGE_COPY_DST, false);
        } catch (RuntimeException | Error error) {
            for (var slot : slots) {
                if (slot != null) {
                    if (slot.inputStaging != null) slot.inputStaging.close();
                    if (slot.inputWindows != null) slot.inputWindows.close();
                    if (slot.outputGeometries != null) slot.outputGeometries.close();
                    if (slot.outputHeaders != null) slot.outputHeaders.close();
                    if (slot.computeFence != 0L) {
                        vkDestroyFence(device.vkDevice(), slot.computeFence, null);
                        slot.computeFence = 0L;
                    }
                    slot.computeCmd = null;
                }
            }
            if (computeCommandPool != 0L) {
                vkDestroyCommandPool(device.vkDevice(), computeCommandPool, null);
                computeCommandPool = 0L;
            }
            if (idTableBuf != null) idTableBuf.close();
            if (tintTableBuf != null) tintTableBuf.close();
            pipeline.destroy();
            throw error;
        }
        asyncQueueActive = asyncQueue;
        FarField.LOGGER.info("FarField GPU ID mesher initialized: asyncComputeQueue={} (computeFamily={}, graphicsFamily={})",
                asyncQueue, computeFamily, graphicsFamily);
    }

    private void waitComputeIdle() {
        if (!asyncQueue) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var fences = stack.mallocLong(SLOTS);
            int count = 0;
            for (var slot : slots) {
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
        if (closed) return;
        try {
            for (var slot : slots) {
                if (slot.state == SlotState.COPYING && slot.fence != null && slot.fence.isReady()) {
                    slot.fence.release();
                    slot.fence = null;
                    slot.state = SlotState.FREE;
                }
            }
            for (var slot : slots) {
                if (slot.state != SlotState.COMPUTING) continue;
                if (asyncQueue) {
                    if (vkGetFenceStatus(device.vkDevice(), slot.computeFence) != VK_SUCCESS) continue;
                } else {
                    if (slot.fence == null || !slot.fence.isReady()) continue;
                    slot.fence.release();
                    slot.fence = null;
                }
                var batch = slot.batch;
                slot.batch = null;
                boolean anyCopy = false;
                if (batch != null && !batch.isEmpty()) {
                    try (var mapped = slot.outputHeaders.map(0, (long) batch.size() * HEADER_BYTES, true, false)) {
                        mapped.data().order(ByteOrder.nativeOrder()).asIntBuffer().get(hostHeaders, 0, batch.size() * HEADER_INTS);
                    }
                    final VkCommandBuffer[] copyCmd = {null};
                    Supplier<VkCommandBuffer> copyCmdSupplier = () -> {
                        if (copyCmd[0] == null) {
                            copyCmd[0] = encoder.allocateAndBeginTransientCommandBuffer();
                        }
                        return copyCmd[0];
                    };
                    try {
                        for (int j = 0; j < batch.size(); j++) {
                            Work job = batch.get(j);
                            WORK_IN_FLIGHT.decrementAndGet();
                            if (job.isStale()) {
                                STALE.increment();
                                releaseBuffers(job.window34(), job.biomeQuarts512());
                                job.onGpuComplete(null, false);
                                continue;
                            }
                            int hBase = j * HEADER_INTS;
                            int statusWord = hostHeaders[hBase];
                            int status = statusWord & 255;
                            if (status == STATUS_EMPTY) {
                                EMPTY.increment();
                                releaseBuffers(job.window34(), job.biomeQuarts512());
                                job.onGpuComplete(null, true);
                                continue;
                            }
                            if (status == STATUS_OK) {
                                headerScratch.unpack(hostHeaders, hBase);
                                long copyStart = System.nanoTime();
                                long[] copiedOut = {0L};
                                RenderTile tile = renderer.installGpuResident(
                                        copyCmdSupplier,
                                        slot.outputGeometries,
                                        (long) j * JOB_OUT_WORDS * 4L,
                                        headerScratch,
                                        job,
                                        copiedOut);
                                if (tile != null) {
                                    COPY_BYTES.add(copiedOut[0]);
                                    COPY_NANOS.add(System.nanoTime() - copyStart);
                                    COMPLETED.increment();
                                    anyCopy = true;
                                    if (CHECK_EVERY > 0 && CHECK_SEQUENCE.incrementAndGet() % CHECK_EVERY == 0) {
                                        scheduleEquivalenceCheck(job, headerScratch);
                                    }
                                    releaseBuffers(job.window34(), job.biomeQuarts512());
                                    job.onGpuComplete(tile, false);
                                    continue;
                                }
                                FALLBACK_REASONS[REASON_VRAM_BUDGET].increment();
                                fallbackWork(job, -1);
                                continue;
                            }
                            int reason = (statusWord >>> 8) & 255;
                            FALLBACK_REASONS[reason < FALLBACK_REASONS.length ? reason : 0].increment();
                            fallbackWork(job, -1);
                        }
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
                            VulkanVisibility.check(vkEndCommandBuffer(copyCmd[0]), "finish id_mesh geometry copy");
                            encoder.execute(copyCmd[0]);
                        }
                    } catch (RuntimeException | Error error) {
                        if (copyCmd[0] != null) {
                            vkEndCommandBuffer(copyCmd[0]);
                        }
                        throw error;
                    }
                }
                if (anyCopy) {
                    slot.fence = null;
                    slot.state = SlotState.COPYING;
                } else {
                    slot.state = SlotState.FREE;
                }
            }
        } catch (RuntimeException | Error error) {
            failure = error.toString();
            FarField.LOGGER.warn("FarField GPU ID mesher failed; remaining work uses CPU meshing", error);
            active = false;
            abandonAll();
        }
    }

    void submitPending(LodRenderer renderer) {
        if (closed || !failure.isEmpty()) return;
        try {
            if (WORK.isEmpty()) {
                coalesceSinceNanos = 0L;
                return;
            }
            Slot freeSlot = null;
            for (var slot : slots) {
                if (slot.state == SlotState.FREE) {
                    freeSlot = slot;
                    break;
                }
            }
            if (freeSlot == null) return;

            if (WORK.size() < BATCH) {
                long now = System.nanoTime();
                if (coalesceSinceNanos == 0L) {
                    coalesceSinceNanos = now;
                    return;
                }
                if (now - coalesceSinceNanos < COALESCE_NANOS) {
                    return;
                }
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
            if (batch.isEmpty()) return;

            dispatchBatch(renderer, freeSlot, batch, targetRebaker, targetPalette);
        } catch (RuntimeException | Error error) {
            failure = error.toString();
            FarField.LOGGER.warn("FarField GPU ID mesher dispatch failed; remaining work uses CPU meshing", error);
            active = false;
            abandonAll();
        }
    }

    void endFrame() {
        if (closed) return;
        int needFence = 0;
        for (var slot : slots) {
            if (slot.fence == null && (slot.state == SlotState.COPYING || (!asyncQueue && slot.state == SlotState.COMPUTING))) {
                needFence++;
            }
        }
        if (needFence == 0) return;
        var shared = new SharedFence(RenderSystem.getDevice().createCommandEncoder().createFence(), needFence);
        for (var slot : slots) {
            if (slot.fence == null && (slot.state == SlotState.COPYING || (!asyncQueue && slot.state == SlotState.COMPUTING))) {
                slot.fence = shared;
            }
        }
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

    private void dispatchBatch(LodRenderer renderer, Slot slot, List<Work> batch, TerrainRebaker rebaker, IdPalette palette) {
        long syncStart = System.nanoTime();
        syncTables(renderer.materialTable(), rebaker, palette, batch);
        TABLE_SYNC_NANOS.add(System.nanoTime() - syncStart);

        long dispatchStart = System.nanoTime();
        int jobFlags = packJobFlags(
                true,
                TileMesher.usesGridBoundaryCover(),
                TileMesher.fluidSeamsEnabled(),
                TileMesher.emptyFaceCullingEnabled(),
                OpaqueFaceGroups.ENABLED,
                VoxelTile.MERGE_IGNORE_TINT,
                VoxelTile.MERGE_IGNORE_LIGHT);

        try (var mapped = slot.inputStaging.map(0, (long) batch.size() * JOB_INPUT_WORDS * 4L, false, true)) {
            var ints = mapped.data().order(ByteOrder.nativeOrder()).asIntBuffer();
            for (int j = 0; j < batch.size(); j++) {
                Work job = batch.get(j);
                int base = j * JOB_INPUT_WORDS;
                ints.position(base);
                ints.put(job.window34(), 0, WINDOW34_INTS);
                int[] biomes = job.biomeQuarts512();
                for (int i = 0; i < BIOME_QUARTS_INTS; i++) {
                    ints.put(biomeCol(biomes[i]));
                }
                ints.put(job.sky() ? (jobFlags | 1) : (jobFlags & ~1));
                for (int p = 0; p < 7; p++) ints.put(0);
            }
        }

        VkCommandBuffer command;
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
            command = encoder.allocateAndBeginTransientCommandBuffer();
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
                    .size((long) batch.size() * JOB_INPUT_WORDS * 4L);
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
            vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.pipeline);
            var writes = VkWriteDescriptorSet.calloc(5, stack);
            VulkanVisibility.bufferDescriptor(writes.get(0), 0, slot.inputWindows, 0, slot.inputWindows.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            VulkanVisibility.bufferDescriptor(writes.get(1), 1, idTableBuf, 0, idTableBuf.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            VulkanVisibility.bufferDescriptor(writes.get(2), 2, tintTableBuf, 0, tintTableBuf.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            VulkanVisibility.bufferDescriptor(writes.get(3), 3, slot.outputGeometries, 0, slot.outputGeometries.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            VulkanVisibility.bufferDescriptor(writes.get(4), 4, slot.outputHeaders, 0, slot.outputHeaders.size(), VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, stack);
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(command, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline.layout, 0, writes);

            ByteBuffer push = stack.malloc(16).order(ByteOrder.nativeOrder());
            push.putInt(batch.size())
                    .putInt(syncedStates)
                    .putInt(biomeStride)
                    .putInt(tintRowCount * biomeStride)
                    .flip();
            vkCmdPushConstants(command, pipeline.layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            vkCmdDispatch(command, batch.size(), 1, 1);
            VulkanVisibility.barrier(
                    command,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_HOST_BIT,
                    VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_HOST_READ_BIT,
                    stack);
        }
        VulkanVisibility.check(vkEndCommandBuffer(command), "finish id_mesh dispatch");
        if (asyncQueue) {
            try (MemoryStack submitStack = MemoryStack.stackPush()) {
                var submit = VkSubmitInfo.calloc(submitStack)
                        .sType$Default()
                        .pCommandBuffers(submitStack.pointers(command));
                VulkanVisibility.check(vkQueueSubmit(computeQueue.vkQueue(), submit, slot.computeFence), "submit id_mesh compute");
            }
        } else {
            encoder.execute(command);
        }
        slot.batch = batch;
        slot.fence = null;
        slot.state = SlotState.COMPUTING;
        DISPATCHES.increment();
        DISPATCH_NANOS.add(System.nanoTime() - dispatchStart);
    }

    private boolean anySlotComputing() {
        for (var slot : slots) {
            if (slot.state == SlotState.COMPUTING) return true;
        }
        return false;
    }

    private void syncTables(MaterialTable materials, TerrainRebaker rebaker, IdPalette palette, List<Work> batch) {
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
            for (int i = 0; i < materializedRowCols.length; i++) {
                if (materializedRowCols[i] != null) materializedRowCols[i].clear();
            }
            pendingStates.clear();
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
        int maxBiomeCol = 0;
        for (int j = 0; j < batch.size(); j++) {
            Work job = batch.get(j);
            int[] u = job.uniqueBiomes();
            int n = job.uniqueBiomeCount();
            for (int i = 0; i < n; i++) {
                int col = biomeCol(u[i]);
                if (col > maxBiomeCol) maxBiomeCol = col;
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
        if (canPatchExisting && !pendingStates.isEmpty()) {
            for (int id = pendingStates.nextSetBit(0); id >= 0 && id < syncedStates; id = pendingStates.nextSetBit(id + 1)) {
                if (syncOneState(materials, rebaker, palette, id)) {
                    idDirtyMin = Math.min(idDirtyMin, id);
                    idDirtyMax = Math.max(idDirtyMax, id);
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
            int nextCap = Math.max(64, Math.max(idTableCap, Integer.highestOneBit(Math.max(1, totalStates - 1)) << 1));
            if (idTableBuf != null) {
                waitComputeIdle();
                idTableBuf.close();
            }
            idTableBuf = VulkanVisibility.NativeBuffer.create(device, (long) nextCap * ID_TABLE_WORDS * 4L, GpuBuffer.USAGE_COPY_DST, false);
            idTableCap = nextCap;
            idDirtyMin = 0;
            idDirtyMax = syncedStates - 1;
        }

        for (int row = 0; row < tintRowCount; row++) {
            int sc = tintRowStateChan[row];
            int id = sc >>> 1;
            boolean fluid = (sc & 1) != 0;
            BitSet cols = materializedRowCols[row];
            if (cols == null) {
                cols = new BitSet();
                materializedRowCols[row] = cols;
            }
            for (int j = 0; j < batch.size(); j++) {
                Work job = batch.get(j);
                int[] u = job.uniqueBiomes();
                int n = job.uniqueBiomeCount();
                for (int i = 0; i < n; i++) {
                    int biomeId = u[i];
                    int col = biomeCol(biomeId);
                    if (!cols.get(col)) {
                        cols.set(col);
                        int resolvedTint = rebaker.resolveGpuTint(palette, id, biomeId, fluid);
                        int cellIdx = row * biomeStride + col;
                        cpuTintTable[cellIdx] = resolvedTint;
                        if (dirtyTintCellCount == dirtyTintCells.length) {
                            dirtyTintCells = Arrays.copyOf(dirtyTintCells, dirtyTintCells.length * 2);
                        }
                        dirtyTintCells[dirtyTintCellCount++] = cellIdx;
                    }
                }
            }
        }

        int neededTintWords = Math.max(16, tintRowCount * biomeStride);
        if (tintTableBuf == null || (long) neededTintWords * 4L > tintTableBuf.size()) {
            int capWords = Math.max(256 * biomeStride, Integer.highestOneBit(Math.max(1, neededTintWords - 1)) << 1);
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
        int[] matsTmp = new int[6];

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
        cpuIdTable[base + 14] = 0;
        cpuIdTable[base + 15] = 0;
        return true;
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
            materializedRowCols = Arrays.copyOf(materializedRowCols, nextCap);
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

    private void scheduleEquivalenceCheck(Work job, ResultHeader hdr) {
        int[] w34Copy = Arrays.copyOf(job.window34(), WINDOW34_INTS);
        int[][] rawNoise = job.octantNoise();
        int[][] noiseCopy = rawNoise == null ? null : new int[8][];
        if (noiseCopy != null) {
            for (int i = 0; i < 8; i++) {
                if (rawNoise[i] != null) noiseCopy[i] = rawNoise[i].clone();
            }
        }
        int expectedQuads = hdr.opaqueCount + hdr.rectCount + hdr.transCount;
        int expectedOpaque = hdr.opaqueCount + hdr.rectCount;
        int expectedTrans = hdr.transCount;
        int[] gpuFaces = {
                (hdr.of0 & 32767) + (hdr.rf0 & 32767),
                ((hdr.of0 >>> 15) & 32767) + ((hdr.rf0 >>> 15) & 32767),
                (hdr.of1 & 32767) + (hdr.rf1 & 32767),
                ((hdr.of1 >>> 15) & 32767) + ((hdr.rf1 >>> 15) & 32767),
                (hdr.of2 & 32767) + (hdr.rf2 & 32767),
                ((hdr.of2 >>> 15) & 32767) + ((hdr.rf2 >>> 15) & 32767)
        };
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
            int cpuTrans = 0;
            int[] cpuFaces = new int[6];
            for (int q = 0; q < cpu.quadCount(); q++) {
                if (cpu.layer(q) == 2) cpuTrans++;
                else {
                    int f = cpu.face(q);
                    if (f < 6) cpuFaces[f]++;
                }
            }
            int cpuOpaque = cpu.quadCount() - cpuTrans;
            var cb = cpu.bounds();
            boolean mismatch = cpu.quadCount() != expectedQuads
                    || cpuOpaque != expectedOpaque
                    || cpuTrans != expectedTrans
                    || !Arrays.equals(gpuFaces, cpuFaces)
                    || cb.minX() != minX || cb.minY() != minY || cb.minZ() != minZ
                    || cb.maxX() != maxX || cb.maxY() != maxY || cb.maxZ() != maxZ;
            if (mismatch) {
                CHECK_MISMATCHED.increment();
                FarField.LOGGER.warn(
                        "FarField gpuIdMesh equivalence mismatch at {}: GPU(total={}, opaque={}, trans={}, faces={}, bounds=[{},{},{}..{},{},{}]) vs CPU(total={}, opaque={}, trans={}, faces={}, bounds=[{},{},{}..{},{},{}])",
                        owner, expectedQuads, expectedOpaque, expectedTrans, Arrays.toString(gpuFaces), minX, minY, minZ, maxX, maxY, maxZ,
                        cpu.quadCount(), cpuOpaque, cpuTrans, Arrays.toString(cpuFaces), cb.minX(), cb.minY(), cb.minZ(), cb.maxX(), cb.maxY(), cb.maxZ());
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

    private void abandonAll() {
        waitComputeIdle();
        for (var slot : slots) {
            if (slot.fence != null) {
                slot.fence.release();
                slot.fence = null;
            }
            var batch = slot.batch;
            slot.batch = null;
            slot.state = SlotState.FREE;
            if (batch != null) {
                for (var work : batch) {
                    WORK_IN_FLIGHT.decrementAndGet();
                    fallbackWork(work, -1);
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
        for (var slot : slots) {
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
        if (computeCommandPool != 0L) {
            vkDestroyCommandPool(device.vkDevice(), computeCommandPool, null);
            computeCommandPool = 0L;
        }
        if (idTableBuf != null) { idTableBuf.close(); idTableBuf = null; }
        if (tintTableBuf != null) { tintTableBuf.close(); tintTableBuf = null; }
        encoder.queueForDestroy(pipeline::destroy);
    }
}
