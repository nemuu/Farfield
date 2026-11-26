package dev.farfield.client.render;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import com.mojang.blaze3d.systems.RenderSystem;

/** Render-thread bridge: compute is inserted only after the engine has ended dynamic rendering. */
public final class VulkanPassHooks {
    private static final Map<RenderPass, RenderPassDescriptor> DESCRIPTORS = new IdentityHashMap<>();
    private static final Map<RenderPass, Consumer<RenderPassDescriptor>> AFTER_CLOSE = new IdentityHashMap<>();
    private VulkanPassHooks() {}

    public static void created(RenderPass pass, RenderPassDescriptor descriptor) { DESCRIPTORS.put(pass, descriptor); }
    public static RenderPassDescriptor descriptor(RenderPass pass) { return DESCRIPTORS.get(pass); }
    public static GpuTextureView depth(RenderPass pass) {
        RenderPassDescriptor descriptor=DESCRIPTORS.get(pass);
        return descriptor==null||descriptor.depthAttachment()==null?null:descriptor.depthAttachment().textureView();
    }
    public static boolean afterClose(RenderPass pass, Consumer<RenderPassDescriptor> action) {
        if (!DESCRIPTORS.containsKey(pass) || DESCRIPTORS.get(pass).depthAttachment() == null) return false;
        AFTER_CLOSE.merge(pass,action,Consumer::andThen);
        return true;
    }
    public static void closed(RenderPass pass) {
        RenderPassDescriptor descriptor = DESCRIPTORS.remove(pass);
        var action = AFTER_CLOSE.remove(pass);
        if (action != null && descriptor != null) action.accept(descriptor);
    }
    static void clear() {
        DESCRIPTORS.clear();
        AFTER_CLOSE.clear();
    }

    /** End the solid phase before native alpha, then hand alpha a fresh LOAD pass. */
    public static void beforeClassic(RenderPass solid,Consumer<RenderPass> draw) {
        beforeClassic(solid,descriptor->RenderSystem.getDevice().createCommandEncoder().createRenderPass(descriptor),
                RenderSystem::bindDefaultUniforms,draw);
    }
    static void beforeClassic(RenderPass solid,Function<RenderPassDescriptor,RenderPass> open,
                              Consumer<RenderPass> restore,Consumer<RenderPass> draw) {
        RenderPassDescriptor descriptor=AFTER_CLOSE.containsKey(solid)?DESCRIPTORS.get(solid):null;
        if(descriptor==null){draw.accept(solid);return;}
        // FrontendRenderPass.close is idempotent. The caller's original try-with-
        // resources keeps owning solid, and every remaining draw uses resumed.
        solid.close();
        try(RenderPass resumed=open.apply(continuation(descriptor,"FarField native classic transparency"))) {
            restore.accept(resumed);draw.accept(resumed);
        }
    }


    /** Retain exact original attachments and viewport, loading their existing contents. */
    public static RenderPassDescriptor continuation(RenderPassDescriptor original) {
        return continuation(original,"FarField GPU-culled opaque terrain");
    }
    public static RenderPassDescriptor continuation(RenderPassDescriptor original,String label) {
        var builder = RenderPassDescriptor.builder(() -> label);
        for (var attachment : original.colorAttachments()) {
            if (attachment == null) builder.withUnusedColorAttachment();
            else builder.withColorAttachment(attachment.textureView());
        }
        if (original.depthAttachment() != null) builder.withDepthAttachment(original.depthAttachment().textureView());
        return builder.withRenderArea(original.renderArea()).build();
    }

    /** Retain color attachments and viewport without binding depth so depth can be sampled in a fullscreen pass. */
    public static RenderPassDescriptor colorOnly(RenderPassDescriptor original, String label) {
        var builder = RenderPassDescriptor.builder(() -> label);
        for (var attachment : original.colorAttachments()) {
            if (attachment == null) builder.withUnusedColorAttachment();
            else builder.withColorAttachment(attachment.textureView());
        }
        return builder.withRenderArea(original.renderArea()).build();
    }
}
