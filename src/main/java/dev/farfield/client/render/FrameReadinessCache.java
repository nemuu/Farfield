package dev.farfield.client.render;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.Set;

/** Revision-scoped raw Sodium readiness pages, shared by vertical nodes and camera frames. */
final class FrameReadinessCache {
    // Must exceed the near ring: at render distance 32 it spans over 4096 columns, and a smaller LRU missed on
    // every cyclic sweep of a camera-chunk crossing.
    private static final int MAX_PAGES=32768;
    @FunctionalInterface
    interface Source { int[] read(int chunkX, int chunkZ, int minSectionY); }

    private final int worldMinSectionY, worldMaxSectionY, columnPages;
    private final Source source;
    // Packed primitive keys: record keys clustered into treeified bins on the chunk grid.
    private final Long2ObjectLinkedOpenHashMap<int[]> pages = new Long2ObjectLinkedOpenHashMap<>(MAX_PAGES+1);

    FrameReadinessCache(int worldMinSectionY, int worldMaxSectionY, Source source) {
        this.worldMinSectionY = worldMinSectionY;
        this.worldMaxSectionY = worldMaxSectionY;
        this.columnPages = Math.floorDiv(worldMaxSectionY - worldMinSectionY, 128) + 2;
        this.source = source;
    }

    private long lastKey;
    private int[] lastPage;
    private final long[] l1Keys = new long[8192];
    private final int[][] l1Pages = new int[8192][];

    private static int l1Slot(long key) {
        return (int) ((key * 0x9E3779B97F4A7C15L) >>> 51);
    }

    void clear() {
        pages.clear();
        lastPage = null;
        java.util.Arrays.fill(l1Pages, null);
    }

    void invalidateColumns(Set<Long> columns) {
        for (long column : columns) {
            invalidateColumn(column);
        }
        lastPage = null;
    }

    void invalidateColumns(long[] columns) {
        for (int i = 0; i < columns.length; i++) {
            invalidateColumn(columns[i]);
        }
        lastPage = null;
    }

    private void invalidateColumn(long column) {
        int cx = (int) (column >> 32), cz = (int) column;
        for (int page = 0; page < columnPages; page++) {
            long k = key(cx, cz, page);
            pages.remove(k);
            int slot = l1Slot(k);
            if (l1Pages[slot] != null && l1Keys[slot] == k) l1Pages[slot] = null;
        }
    }

    /** Chunk coordinates keep 28 bits, past the world border; page 0 is the one starting below the world. */
    private static long key(int chunkX, int chunkZ, int page) {
        return (long)(chunkX & 0xFFFFFFF) << 36 | (long)(chunkZ & 0xFFFFFFF) << 8 | page;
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
        int index = Math.floorDiv(offset, 128);
        long key = key(chunkX, chunkZ, index + 1);
        // A column's four words (eight halves) almost always share one page.
        if (key == lastKey && lastPage != null) return lastPage[Math.floorMod(offset, 128) >>> 5];
        int slot = l1Slot(key);
        int[] page = l1Pages[slot];
        if (page != null && l1Keys[slot] == key) {
            lastKey = key; lastPage = page;
            return page[Math.floorMod(offset, 128) >>> 5];
        }
        page = pages.size() < MAX_PAGES ? pages.get(key) : pages.getAndMoveToLast(key);
        if (page == null) {
            page = source.read(chunkX, chunkZ, worldMinSectionY + index * 128);
            pages.putAndMoveToLast(key, page);
            if (pages.size() > MAX_PAGES) {
                long evicted = pages.firstLongKey();
                pages.removeFirst();
                int evSlot = l1Slot(evicted);
                if (l1Pages[evSlot] != null && l1Keys[evSlot] == evicted) l1Pages[evSlot] = null;
            }
        }
        l1Keys[slot] = key; l1Pages[slot] = page;
        lastKey = key; lastPage = page;
        return page[Math.floorMod(offset, 128) >>> 5];
    }
}
