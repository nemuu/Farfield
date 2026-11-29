package dev.farfield.client.render;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import org.lwjgl.vulkan.VkCommandBuffer;

public interface VulkanCommandEncoderAccess {
    boolean SHARED_COMMAND_BUFFER = !Boolean.getBoolean("farfield.disableSharedCommandBuffer");

    VkCommandBuffer farfield$commandBuffer();
    long farfield$currentSubmitIndex();
    long farfield$completedSubmitIndex();
    VkCommandBuffer farfield$splitMidFrameSubmit(long waitSem, long waitVal, long waitStage,
                                                 long signalSem, long signalVal, long signalStage);

    static VkCommandBuffer sharedCommandBuffer(VulkanCommandEncoder encoder) {
        return SHARED_COMMAND_BUFFER && encoder instanceof VulkanCommandEncoderAccess access
                ? access.farfield$commandBuffer() : null;
    }

    static long currentSubmitIndex(VulkanCommandEncoder encoder) {
        return encoder instanceof VulkanCommandEncoderAccess access
                ? access.farfield$currentSubmitIndex() : -1L;
    }

    static long completedSubmitIndex(VulkanCommandEncoder encoder) {
        return encoder instanceof VulkanCommandEncoderAccess access
                ? access.farfield$completedSubmitIndex() : -1L;
    }

    static boolean isSubmitCompleted(VulkanCommandEncoder encoder, long submitIndex) {
        return submitIndex >= 0L
                && encoder instanceof VulkanCommandEncoderAccess access
                && access.farfield$completedSubmitIndex() >= submitIndex;
    }
}
