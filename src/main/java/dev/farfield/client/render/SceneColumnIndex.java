package dev.farfield.client.render;

import dev.farfield.lod.MeshGroups;
import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.HashMap;
import java.util.Map;
import java.util.function.IntConsumer;

/** Horizontal reverse index shared by readiness invalidation, near-window queries and union statistics. */
final class SceneColumnIndex {
    private static final int COORD_MIN = -(1 << 27), COORD_MAX = (1 << 27) - 1;

    private record CellKey(int level,int x,int z) {
        @Override public int hashCode() {
            int h=Integer.rotateLeft(x*0x9e3779b9,13)^(z*0x85ebca6b)^(level*0xc2b2ae35);
            return h^(h>>>16);
        }
    }

    private static final class Cell {
        final Object2IntOpenHashMap<LodNodeKey> slots = new Object2IntOpenHashMap<>(4);
        { slots.defaultReturnValue(-1); }
        int references;
        long area;
    }

    private final Long2ObjectOpenHashMap<Cell> cells = new Long2ObjectOpenHashMap<>(16384);
    private Map<CellKey, Cell> overflowCells;
    private long covered;

    private static boolean canPack(int level, int x, int z) {
        return level >= 0 && level <= 15 && x >= COORD_MIN && x <= COORD_MAX && z >= COORD_MIN && z <= COORD_MAX;
    }

    private static long packCell(int level, int x, int z) {
        return ((long) level << 56) | ((x & 0x0FFFFFFFL) << 28) | (z & 0x0FFFFFFFL);
    }

    private Cell getCell(int level, int x, int z) {
        if (canPack(level, x, z)) return cells.get(packCell(level, x, z));
        return overflowCells == null ? null : overflowCells.get(new CellKey(level, x, z));
    }

    private Cell getOrCreateCell(int level, int x, int z) {
        if (canPack(level, x, z)) {
            long pk = packCell(level, x, z);
            Cell cell = cells.get(pk);
            if (cell == null) {
                cell = new Cell();
                cells.put(pk, cell);
            }
            return cell;
        }
        if (overflowCells == null) overflowCells = new HashMap<>(4);
        return overflowCells.computeIfAbsent(new CellKey(level, x, z), unused -> new Cell());
    }

    private void removeCell(int level, int x, int z) {
        if (canPack(level, x, z)) cells.remove(packCell(level, x, z));
        else if (overflowCells != null) overflowCells.remove(new CellKey(level, x, z));
    }

    private static void emitAll(Cell cell, IntConsumer action) {
        var it = cell.slots.values().iterator();
        while (it.hasNext()) action.accept(it.nextInt());
    }

    void put(LodNodeKey key,int slot) {
        int level = key.level(), x = key.x(), z = key.z();
        Cell cell = getOrCreateCell(level, x, z);
        if (cell.slots.put(key, slot) != -1) return;
        refresh(level, x, z, 1);
    }

    void remove(LodNodeKey key) {
        int level = key.level(), x = key.x(), z = key.z();
        Cell cell = getCell(level, x, z);
        if (cell == null || cell.slots.removeInt(key) == -1) return;
        refresh(level, x, z, -1);
    }

    private void refresh(int level, int x, int z, int delta) {
        for(;;) {
            Cell cell = getOrCreateCell(level, x, z);
            long before = cell.area;
            cell.references += delta;
            long area = 0;
            if (!cell.slots.isEmpty()) area = 1L << (level * 2);
            else if (level > 0) for (int i = 0; i < 4; i++) {
                Cell child = getCell(level - 1, x * 2 + (i & 1), z * 2 + (i >>> 1));
                if (child != null) area += child.area;
            }
            cell.area = area;
            if (cell.references == 0) removeCell(level, x, z);
            if (level == GpuHierarchy.ROOT_LEVEL) { covered += area - before; return; }
            level++; x = Math.floorDiv(x, 2); z = Math.floorDiv(z, 2);
        }
    }

    void column(long packed,IntConsumer action) {
        int x=(int)(packed>>32),z=(int)packed;
        for(int level=0;level<=GpuHierarchy.ROOT_LEVEL;level++) {
            int span=1<<level;
            int cx = Math.floorDiv(x, span), cz = Math.floorDiv(z, span);
            Cell cell = getCell(level, cx, cz);
            if (cell != null) emitAll(cell, action);
            if (level == 0 && MeshGroups.ENABLED && ((cx | cz) & 1) != 0) {
                Cell ownerCell = getCell(0, cx & ~1, cz & ~1);
                if (ownerCell != null) {
                    var it = ownerCell.slots.object2IntEntrySet().fastIterator();
                    while (it.hasNext()) {
                        var entry = it.next();
                        if (MeshGroups.isOwner(entry.getKey())) action.accept(entry.getIntValue());
                    }
                }
            }
        }
    }

    void window(int minX,int minZ,int maxX,int maxZ,IntConsumer action) {
        for(int level=0;level<=GpuHierarchy.ROOT_LEVEL;level++) {
            int span=1<<level;
            for(int z=Math.floorDiv(minZ,span),endZ=Math.floorDiv(maxZ,span);z<=endZ;z++)
                for(int x=Math.floorDiv(minX,span),endX=Math.floorDiv(maxX,span);x<=endX;x++) {
                    Cell cell = getCell(level, x, z);
                    if (cell != null) emitAll(cell, action);
                }
        }
    }

    int coveredColumns() { return (int)Math.min(Integer.MAX_VALUE,covered); }

    void clear() {
        cells.clear();
        if (overflowCells != null) overflowCells.clear();
        covered=0;
    }
}
