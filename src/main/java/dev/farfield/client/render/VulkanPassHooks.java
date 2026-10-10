package dev.farfield.client.render;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Consumer;

/** Render-thread bridge: compute is inserted only after the engine has ended dynamic rendering. */
public final class VulkanPassHooks {
    private static final Map<RenderPass, RenderPassDescriptor> DESCRIPTORS = new IdentityHashMap<>();
    private static final Map<RenderPass, Consumer<RenderPassDescriptor>> AFTER_CLOSE = new IdentityHashMap<>();
    private VulkanPassHooks() {}

    public static void created(RenderPass pass, RenderPassDescriptor descriptor) { DESCRIPTORS.put(pass, descriptor); }
    public static GpuTextureView depth(RenderPass pass) {
        RenderPassDescriptor descriptor=DESCRIPTORS.get(pass);
        return descriptor==null||descriptor.depthAttachment()==null?null:descriptor.depthAttachment().textureView();
    }
    public static boolean afterClose(RenderPass pass, Consumer<RenderPassDescriptor> action) {
        if (!DESCRIPTORS.containsKey(pass) || DESCRIPTORS.get(pass).depthAttachment() == null) return false;
        AFTER_CLOSE.put(pass, action);
        return true;
    }
    public static void closed(RenderPass pass) {
        RenderPassDescriptor descriptor = DESCRIPTORS.remove(pass);
        var action = AFTER_CLOSE.remove(pass);
        if (action != null && descriptor != null) action.accept(descriptor);
    }


    /** Retain exact original attachments and viewport, loading their existing contents. */
    public static RenderPassDescriptor continuation(RenderPassDescriptor original) {
        var builder = RenderPassDescriptor.builder(() -> "FarField GPU-culled opaque terrain");
        for (var attachment : original.colorAttachments()) {
            if (attachment == null) builder.withUnusedColorAttachment();
            else builder.withColorAttachment(attachment.textureView());
        }
        if (original.depthAttachment() != null) builder.withDepthAttachment(original.depthAttachment().textureView());
        return builder.withRenderArea(original.renderArea()).build();
    }
}
