package dev.farfield.mixin;

import com.mojang.renderpearl.backend.util.TransientBlockAllocator;
import dev.farfield.client.render.FarFieldTransientSegment;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(value = TransientBlockAllocator.class, remap = false)
public abstract class VulkanTransientBlockAllocatorMixin implements FarFieldTransientSegment {
    @Shadow @Final private long blockSize;
    @Shadow private TransientBlockAllocator.Allocator.Block currentBlock;
    @Shadow private long currentOffset;

    @Override
    public void farfield$sealSegment() {
        currentBlock = null;
        currentOffset = blockSize;
    }
}
