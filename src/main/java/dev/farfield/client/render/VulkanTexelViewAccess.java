package dev.farfield.client.render;

/** Implemented only by buffers whose physical destruction can also retire their views. */
public interface VulkanTexelViewAccess {
    TexelBufferViews farfield$texelViews();

    default long farfield$deviceAddress() {
        return 0L;
    }

    default void farfield$deviceAddress(long address) {}
}
