package dev.farfield.client.render;

/** Seals active transient command/allocator segments across mid-frame Vulkan queue splits. */
public interface FarFieldTransientSegment {
    void farfield$sealSegment();
}
