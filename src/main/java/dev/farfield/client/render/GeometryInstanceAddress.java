package dev.farfield.client.render;

/** A complete one-page part can use a physical address in the existing word address attribute. */
final class GeometryInstanceAddress {
    static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("farfield.directGeometryPages"));
    private GeometryInstanceAddress() {}

    static int encode(int virtualOffset, int bytes, int physicalPage, int slabBytes) {
        int inPage = virtualOffset & (GeometryPageTable.PAGE_BYTES - 1);
        if (!ENABLED || bytes > GeometryPageTable.PAGE_BYTES - inPage) return virtualOffset / 4;
        int pagesPerSlab = slabBytes / GeometryPageTable.PAGE_BYTES;
        int slab = physicalPage / pagesPerSlab;
        int words = ((physicalPage % pagesPerSlab) * GeometryPageTable.PAGE_BYTES + inPage) / 4;
        // Slabs are at most Integer.MAX_VALUE bytes, so word addresses need only 29 bits.
        return 0x80000000 | (slab << 29) | words;
    }
}
