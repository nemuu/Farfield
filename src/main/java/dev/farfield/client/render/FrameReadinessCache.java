package dev.farfield.client.render;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Revision-scoped raw Sodium readiness pages, shared by vertical nodes and camera frames. */
final class FrameReadinessCache {
    private static final int MAX_PAGES=4096;
    @FunctionalInterface
    interface Source { int[] read(int chunkX, int chunkZ, int minSectionY); }

    private record Page(int chunkX, int chunkZ, int firstSectionY) {}
    private final int worldMinSectionY, worldMaxSectionY;
    private final Source source;
    private final Map<Page, int[]> pages = new LinkedHashMap<>(512,0.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<Page,int[]> eldest) {
            return size()>MAX_PAGES;
        }
    };

    FrameReadinessCache(int worldMinSectionY, int worldMaxSectionY, Source source) {
        this.worldMinSectionY = worldMinSectionY;
        this.worldMaxSectionY = worldMaxSectionY;
        this.source = source;
    }

    void clear() {pages.clear();}

    void invalidateColumns(Set<Long> columns) {
        pages.keySet().removeIf(page->columns.contains(((long)page.chunkX()<<32)
                |Integer.toUnsignedLong(page.chunkZ())));
    }

    /** Matches the original four-word window, including a halo below a tile and tall dimensions. */
    int[] masks(int chunkX, int chunkZ, int firstSectionY) {
        int[] result = new int[4];
        masksInto(chunkX, chunkZ, firstSectionY, result, 0);
        return result;
    }

    void masksInto(int chunkX, int chunkZ, int firstSectionY, int[] result, int destination) {
        for (int i = 0; i < 4; i++) {
            int sectionY = firstSectionY + i * 32;
            int shift = Math.floorMod(sectionY - worldMinSectionY, 32);
            int aligned = sectionY - shift;
            result[destination + i] = word(chunkX, chunkZ, aligned) >>> shift;
            if (shift != 0) result[destination + i] |= word(chunkX, chunkZ, aligned + 32) << (32 - shift);
        }
    }

    private int word(int chunkX, int chunkZ, int alignedSectionY) {
        if (alignedSectionY + 31 < worldMinSectionY || alignedSectionY > worldMaxSectionY) return 0;
        int offset = alignedSectionY - worldMinSectionY;
        int pageStart = worldMinSectionY + Math.floorDiv(offset, 128) * 128;
        int[] page = pages.computeIfAbsent(new Page(chunkX, chunkZ, pageStart),
                key -> source.read(key.chunkX(), key.chunkZ(), key.firstSectionY()));
        return page[Math.floorMod(offset, 128) >>> 5];
    }
}
