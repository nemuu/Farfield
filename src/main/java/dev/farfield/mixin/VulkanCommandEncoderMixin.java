package dev.farfield.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanQueue;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.backend.vulkan.VulkanTransientMemory;
import dev.farfield.client.render.FarFieldTransientSegment;
import dev.farfield.client.render.VulkanCommandEncoderAccess;
import dev.farfield.client.render.VulkanRenderPassAccess;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = VulkanCommandEncoder.class, remap = false)
public abstract class VulkanCommandEncoderMixin implements VulkanCommandEncoderAccess {
    @Shadow @Final private VulkanDevice device;
    @Shadow @Final private VulkanTransientMemory transientMemory;
    @Shadow private VulkanQueue.Submission submissionBuilder;
    @Shadow private VulkanRenderPass currentRenderPass;

    @Shadow private VkCommandBuffer commandBuffer() { throw new AssertionError(); }
    @Shadow private void endCommandBuffer() { throw new AssertionError(); }
    @Shadow public abstract void waitSemaphore(long semaphore, long value, long stage);
    @Shadow public abstract void signalSemaphore(long semaphore, long value, long stage);

    @Invoker("commandBuffer")
    @Override
    public abstract VkCommandBuffer farfield$commandBuffer();

    @Accessor("currentSubmitIndex")
    @Override
    public abstract long farfield$currentSubmitIndex();

    @Accessor("completedSubmitIndex")
    @Override
    public abstract long farfield$completedSubmitIndex();

    @Override
    public VkCommandBuffer farfield$splitMidFrameSubmit(long waitSem, long waitVal, long waitStage,
                                                        long signalSem, long signalVal, long signalStage) {
        VulkanRenderPass savedPass = currentRenderPass;
        currentRenderPass = null;
        try {
            if (signalSem != 0L) {
                signalSemaphore(signalSem, signalVal, signalStage);
            } else {
                endCommandBuffer();
            }
            ((FarFieldTransientSegment) transientMemory).farfield$sealSegment();
            submissionBuilder.close();
            submissionBuilder = device.graphicsQueue().beginSubmit();
            transientMemory.beginSubmit();
            if (waitSem != 0L) {
                waitSemaphore(waitSem, waitVal, waitStage);
            }
            VkCommandBuffer nextCmd = commandBuffer();
            if (savedPass instanceof VulkanRenderPassAccess rpAccess) {
                rpAccess.farfield$setCommandBuffer(nextCmd);
            }
            return nextCmd;
        } finally {
            currentRenderPass = savedPass;
        }
    }
}
