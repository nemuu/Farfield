package dev.farfield.client.render;

/** Pure encoding limits shared by allocation, draw commands and benchmark reporting. */
enum GeometryMode {
    // RenderPearl 26.3 does not expose maxTexelBufferElements. Vulkan and GL
    // guarantee at least 65536, so portable RGBA32_UINT pages are at most 1 MiB.
    COMPACT("compact", 32, 65536 * 16),
    EXPANDED("expanded", 192, 4 * 1024 * 1024);

    final String property;
    final int bytesPerQuad;
    final int pageBytes;

    GeometryMode(String property, int bytesPerQuad, int pageBytes) {
        this.property = property;
        this.bytesPerQuad = bytesPerQuad;
        this.pageBytes = pageBytes;
    }

    static GeometryMode parse(String value) {
        for (GeometryMode mode : values()) if (mode.property.equals(value)) return mode;
        throw new IllegalArgumentException("farfield.geometry must be compact or expanded, got: " + value);
    }

    long bytesForQuads(int quads) {
        if (quads < 0) throw new IllegalArgumentException("Negative quad count");
        return (long) quads * bytesPerQuad;
    }

    int quadsPerPart() { return pageBytes / bytesPerQuad; }

    int firstVertex(int offsetBytes) {
        if (offsetBytes < 0 || (offsetBytes & 31) != 0) throw new IllegalArgumentException("Unaligned geometry offset");
        return this == COMPACT ? Math.multiplyExact(offsetBytes / 32, 6) : offsetBytes / 32;
    }

    int firstVertex(int offsetBytes, boolean rectangle) {
        if (this == EXPANDED || !rectangle) return firstVertex(offsetBytes);
        if (offsetBytes < 0 || (offsetBytes & 15) != 0) throw new IllegalArgumentException("Unaligned rectangle offset");
        return Math.multiplyExact(offsetBytes / 16, 6);
    }
    int firstVertex(int offsetBytes, boolean rectangle, boolean detailAttributes) {
        if (this != COMPACT || !detailAttributes) return firstVertex(offsetBytes, rectangle);
        if (offsetBytes < 0 || (offsetBytes & 63) != 0) throw new IllegalArgumentException("Unaligned detail offset");
        return Math.multiplyExact(offsetBytes / 64, 6);
    }

    static long budgetBytes(String value) {
        int requested;
        try { requested = Integer.parseInt(value); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("farfield.gpuBudgetMiB must be an integer", invalid); }
        return (long) Math.clamp(requested, 8, dev.farfield.client.FarFieldConfig.MAX_GPU_MEMORY_MIB) * 1024 * 1024;
    }
}
