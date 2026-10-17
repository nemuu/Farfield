package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.HashMap;
import java.util.Map;
import java.util.function.IntConsumer;

/** Horizontal reverse index shared by readiness invalidation, near-window queries and union statistics. */
final class SceneColumnIndex {
    private record CellKey(int level,int x,int z) {
        CellKey parent() { return new CellKey(level+1,Math.floorDiv(x,2),Math.floorDiv(z,2)); }
        @Override public int hashCode() {
            int h=Integer.rotateLeft(x*0x9e3779b9,13)^(z*0x85ebca6b)^(level*0xc2b2ae35);
            return h^(h>>>16);
        }
    }
    private static final class Cell {
        final Map<LodNodeKey,Integer> slots=new HashMap<>();
        int references;
        long area;
    }
    private final Map<CellKey,Cell> cells=new HashMap<>();
    private long covered;

    void put(LodNodeKey key,int slot) {
        CellKey footprint=new CellKey(key.level(),key.x(),key.z());
        Cell cell=cells.computeIfAbsent(footprint,unused->new Cell());
        if(cell.slots.put(key,slot)!=null)return;
        refresh(footprint,1);
    }
    void remove(LodNodeKey key) {
        CellKey footprint=new CellKey(key.level(),key.x(),key.z());Cell cell=cells.get(footprint);
        if(cell==null||cell.slots.remove(key)==null)return;
        refresh(footprint,-1);
    }
    private void refresh(CellKey key,int delta) {
        for(;;) {
            Cell cell=cells.computeIfAbsent(key,unused->new Cell());long before=cell.area;
            cell.references+=delta;
            long area=0;
            if(!cell.slots.isEmpty())area=1L<<(key.level*2);
            else if(key.level>0)for(int i=0;i<4;i++) {
                Cell child=cells.get(new CellKey(key.level-1,key.x*2+(i&1),key.z*2+(i>>>1)));
                if(child!=null)area+=child.area;
            }
            cell.area=area;
            if(cell.references==0)cells.remove(key);
            if(key.level==GpuHierarchy.ROOT_LEVEL){covered+=area-before;return;}
            key=key.parent();
        }
    }
    void column(long packed,IntConsumer action) {
        int x=(int)(packed>>32),z=(int)packed;
        for(int level=0;level<=GpuHierarchy.ROOT_LEVEL;level++) {
            int span=1<<level;Cell cell=cells.get(new CellKey(level,Math.floorDiv(x,span),Math.floorDiv(z,span)));
            if(cell!=null)cell.slots.values().forEach(action::accept);
        }
    }
    void window(int minX,int minZ,int maxX,int maxZ,IntConsumer action) {
        for(int level=0;level<=GpuHierarchy.ROOT_LEVEL;level++) {
            int span=1<<level;
            for(int z=Math.floorDiv(minZ,span),endZ=Math.floorDiv(maxZ,span);z<=endZ;z++)
                for(int x=Math.floorDiv(minX,span),endX=Math.floorDiv(maxX,span);x<=endX;x++) {
                    Cell cell=cells.get(new CellKey(level,x,z));
                    if(cell!=null)cell.slots.values().forEach(action::accept);
                }
        }
    }
    int coveredColumns() { return (int)Math.min(Integer.MAX_VALUE,covered); }
    void clear() { cells.clear();covered=0; }
}
