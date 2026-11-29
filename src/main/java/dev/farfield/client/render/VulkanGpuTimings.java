package dev.farfield.client.render;

import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanQueryPool;
import dev.farfield.FarField;
import dev.farfield.mixin.VulkanQueryPoolAccessor;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import static org.lwjgl.vulkan.VK12.*;

/** Optional, fence-read Vulkan timestamps. No query fetch or CPU wait occurs on a live frame. */
final class VulkanGpuTimings implements AutoCloseable {
    enum Stage {
        INITIAL_HIZ("initialHiZ"), INITIAL_TRAVERSAL("initialTraversal"), PRE_DEPTH("preDepth"),
        FINAL_HIZ("finalHiZ"), FINAL_TRAVERSAL("finalTraversal"),
        SSAO_NATIVE_COPY("ssaoNativeCopy"), SSAO_SAMPLE("ssaoSample"), SSAO_FILTER("ssaoFilter"),
        OPAQUE("opaque"), OPAQUE_SOLID("opaqueSolid"), OPAQUE_DISCARD("opaqueDiscard"), SSAO_COMPOSITE("ssaoComposite"),
        CLASSIC_TRANSLUCENCY("classicTranslucency"), OIT_DEPTH_BOUNDS("oitDepthBounds"),
        OIT_TRANSMITTANCE("oitTransmittance"), OIT_ACCUMULATION("oitAccumulation"),
        TRANSLUCENT_SORT("translucentSort"), ORDERED_GATHER("orderedGather"),
        SHADOW_COMMANDS("shadowCommands"), SHADOW_DRAW("shadowDraw"),
        WORLD_FRAME_SPAN("worldThroughFrameEnd"), POST_FRAME_SPAN("postTranslucentThroughFrameEnd"),
        LATE_HIZ("lateHiZ"), LATE_TRAVERSAL("lateTraversal"), OPAQUE_LATE("opaqueLate"),
        NATIVE_SOFT_RASTER("nativeSoftRaster"), NATIVE_SOFT_SPILL("nativeSoftSpill"), NATIVE_SOFT_MERGE("nativeSoftMerge"),
        PACK_VIS_RASTER("packVisRaster"), PACK_SOFT_RASTER("packSoftRaster"),
        PACK_SOFT_DEPTH_COMMIT("packSoftDepthCommit"), PACK_VIS_RESOLVE("packVisResolve");

        final String label;
        Stage(String label) { this.label = label; }
        int start() { return ordinal() * 2; }
        int end() { return start() + 1; }
    }

    private static final int SAMPLE_CAPACITY = 4096;
    private static final int QUERY_COUNT = Stage.values().length * 2;
    private final VulkanDevice device;
    private final GpuQueryPool[] pools;
    private final double nanosPerTick;
    private final long[][] samples = new long[Stage.values().length][SAMPLE_CAPACITY];
    private final int[] counts = new int[Stage.values().length];
    private final int[] writes = new int[Stage.values().length];
    private int generation = 1;
    private String failure = "";

    static VulkanGpuTimings create(VulkanDevice device, int slots) {
        if ("false".equalsIgnoreCase(System.getProperty("farfield.gpuTimestamps"))) return null;
        try { return new VulkanGpuTimings(device, slots); }
        catch (RuntimeException | LinkageError error) {
            FarField.LOGGER.warn("FarField GPU timestamp probe unavailable; continuing without timings", error);
            return null;
        }
    }

    private VulkanGpuTimings(VulkanDevice device, int slots) {
        this.device = device;
        nanosPerTick = device.getDeviceInfo().timestampPeriod();
        if (!(nanosPerTick > 0)) throw new IllegalStateException("Device has no timestamp period");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var count = stack.ints(0);
            vkGetPhysicalDeviceQueueFamilyProperties(device.vkDevice().getPhysicalDevice(), count, null);
            var families = VkQueueFamilyProperties.calloc(count.get(0), stack);
            vkGetPhysicalDeviceQueueFamilyProperties(device.vkDevice().getPhysicalDevice(), count, families);
            if (families.get(device.graphicsQueue().queueFamilyIndex()).timestampValidBits() == 0)
                throw new IllegalStateException("Graphics queue does not support timestamps");
        }
        pools = new GpuQueryPool[slots];
        try {
            for (int i = 0; i < slots; i++) pools[i] = device.createTimestampQueryPool(QUERY_COUNT);
        } catch (RuntimeException | LinkageError error) {
            close();
            throw error;
        }
    }

    Ticket beginFrame(int slot) {
        GpuQueryPool pool = pools[slot];
        long handle = ((VulkanQueryPoolAccessor) (Object) (VulkanQueryPool) pool).farfield$vkQueryPool();
        return new Ticket(pool, handle, generation);
    }

    final class Ticket {
        private final GpuQueryPool pool;
        private final long handle;
        private final int generation;
        private long used;

        private Ticket(GpuQueryPool pool, long handle, int generation) {
            this.pool = pool; this.handle = handle; this.generation = generation;
        }

        boolean hasQueries() { return used != 0; }
        void beginSpan(VkCommandBuffer command,Stage stage) {
            if(!failure.isEmpty())return;
            vkResetQueryPool(device.vkDevice(),handle,stage.start(),1);
            vkCmdWriteTimestamp(command,VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,handle,stage.start());
        }
        void endSpan(VkCommandBuffer command,Stage stage) {
            if(!failure.isEmpty())return;
            vkResetQueryPool(device.vkDevice(),handle,stage.end(),1);
            vkCmdWriteTimestamp(command,VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,handle,stage.end());
            used|=1L<<stage.ordinal();
        }

        void beginCompute(VkCommandBuffer command, Stage stage) {
            if (!failure.isEmpty()) return;
            vkResetQueryPool(device.vkDevice(), handle, stage.start(), 1);
            vkCmdWriteTimestamp(command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, handle, stage.start());
        }

        void endCompute(VkCommandBuffer command, Stage stage) {
            if (!failure.isEmpty()) return;
            vkResetQueryPool(device.vkDevice(), handle, stage.end(), 1);
            vkCmdWriteTimestamp(command, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, handle, stage.end());
            used |= 1L << stage.ordinal();
        }

        void beginTransfer(VkCommandBuffer command, Stage stage) {
            if (!failure.isEmpty()) return;
            vkResetQueryPool(device.vkDevice(), handle, stage.start(), 1);
            vkCmdWriteTimestamp(command, VK_PIPELINE_STAGE_TRANSFER_BIT, handle, stage.start());
        }

        void endTransfer(VkCommandBuffer command, Stage stage) {
            if (!failure.isEmpty()) return;
            vkResetQueryPool(device.vkDevice(), handle, stage.end(), 1);
            vkCmdWriteTimestamp(command, VK_PIPELINE_STAGE_TRANSFER_BIT, handle, stage.end());
            used |= 1L << stage.ordinal();
        }

        void beginGraphics(RenderPass pass, Stage stage) {
            if (failure.isEmpty()) pass.writeTimestamp(pool, stage.start());
        }

        void endGraphics(RenderPass pass, Stage stage) {
            if (failure.isEmpty()) {
                pass.writeTimestamp(pool, stage.end());
                used |= 1L << stage.ordinal();
            }
        }
    }

    void complete(Ticket ticket) {
        if (ticket == null || ticket.generation != generation || ticket.used == 0 || !failure.isEmpty()) return;
        try {
            long used = ticket.used;
            int firstStage = Long.numberOfTrailingZeros(used);
            int lastStage = 63 - Long.numberOfLeadingZeros(used);
            int firstQuery = firstStage * 2;
            int queryCount = (lastStage - firstStage + 1) * 2;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var values = stack.callocLong(queryCount * 2);
                int result = vkGetQueryPoolResults(device.vkDevice(), ticket.handle, firstQuery, queryCount,
                        values, 16L, VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WITH_AVAILABILITY_BIT);
                if (result < 0) {
                    throw new IllegalStateException("Cannot fetch query results: " + result);
                }
                while (used != 0L) {
                    int index = Long.numberOfTrailingZeros(used);
                    used &= used - 1L;
                    int off = (index - firstStage) * 4;
                    if (values.get(off + 1) == 0L || values.get(off + 3) == 0L) continue;
                    long ticks = values.get(off + 2) - values.get(off);
                    if (ticks < 0L) continue;
                    long nanos = Math.round(ticks * nanosPerTick);
                    samples[index][writes[index]++ % SAMPLE_CAPACITY] = nanos;
                    counts[index] = Math.min(SAMPLE_CAPACITY, counts[index] + 1);
                }
            }
        } catch (RuntimeException | LinkageError error) {
            failure = error.toString();
            FarField.LOGGER.warn("FarField GPU timestamp readback disabled; terrain rendering remains active", error);
        }
    }

    void reset() {
        generation++;
        Arrays.fill(counts, 0);
        Arrays.fill(writes, 0);
    }

    Map<String, Object> snapshot() {
        var stages = new LinkedHashMap<String, Object>();
        for (Stage stage : Stage.values()) {
            int index = stage.ordinal(), count = counts[index];
            if (count == 0) continue;
            long[] sorted = Arrays.copyOf(samples[index], count);
            Arrays.sort(sorted);
            stages.put(stage.label, Map.of("samples", count,
                    "p50Ms", percentile(sorted, .50), "p95Ms", percentile(sorted, .95),
                    "meanMs", Arrays.stream(sorted).average().orElse(0) / 1e6));
        }
        return Map.of("enabled", failure.isEmpty(), "failure", failure,
                "timestampPeriodNs", nanosPerTick, "stages", stages);
    }

    String compactSummary() {
        if (!failure.isEmpty()) return "failed=" + failure;
        var sb = new StringBuilder(256);
        for (Stage stage : Stage.values()) {
            int index = stage.ordinal(), count = counts[index];
            if (count == 0) continue;
            long[] sorted = Arrays.copyOf(samples[index], count);
            Arrays.sort(sorted);
            double meanMs = Arrays.stream(sorted).average().orElse(0) / 1e6;
            double p95Ms = percentile(sorted, .95);
            if (!sb.isEmpty()) sb.append(", ");
            sb.append(stage.label).append('=')
              .append(String.format(java.util.Locale.ROOT, "%.3f", meanMs))
              .append(" (p95=").append(String.format(java.util.Locale.ROOT, "%.3f", p95Ms))
              .append(", n=").append(count).append(')');
        }
        return sb.isEmpty() ? "no-samples" : sb.toString();
    }

    private static double percentile(long[] values, double fraction) {
        return values[Math.max(0, (int) Math.ceil(values.length * fraction) - 1)] / 1e6;
    }

    @Override public void close() {
        for (GpuQueryPool pool : pools) if (pool != null) pool.close();
    }
}
