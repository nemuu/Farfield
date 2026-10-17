package dev.farfield.client.render;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import java.util.Set;

/** Optional device feature and one-call context; normal frontend validation remains active. */
public final class VulkanIndirectCount {
    public static final FeatureSet FEATURE = new FeatureSet("FarField indirect draw count", Set.of(),
            Set.of(new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "drawIndirectCount")));
    public record Count(long buffer, long offset) {}
    private static final ThreadLocal<Count> CURRENT = new ThreadLocal<>();
    private VulkanIndirectCount() {}
    public static Count current() { return CURRENT.get(); }
    static void draw(RenderPass pass, GpuBufferSlice commands, int maximum, VulkanGpuBuffer counts, long offset) {
        if (CURRENT.get() != null) throw new IllegalStateException("Nested indirect count draw");
        CURRENT.set(new Count(counts.vkBuffer(), offset));
        try { pass.drawIndirect(commands, maximum); }
        finally { CURRENT.remove(); }
    }
    static void drawIndexed(RenderPass pass,GpuBufferSlice commands,int maximum,VulkanGpuBuffer counts,long offset) {
        if(CURRENT.get()!=null)throw new IllegalStateException("Nested indirect count draw");
        CURRENT.set(new Count(counts.vkBuffer(),offset));
        try {pass.drawIndexedIndirect(commands,maximum);}
        finally {CURRENT.remove();}
    }
}
