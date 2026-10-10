package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Comparator;

/** Coarse coverage spans the requested distance; finer metadata stays in bounded distance shells. */
public record StreamingWindow(int centerChunkX, int centerSectionY, int centerChunkZ, int nearChunks,
                              int distanceChunks, int minY, int height, int maxLevel) {
    public static final int MAX_KNOWN_NODES = 65536;
    public static StreamingWindow of(HierarchySelector.View view,int minY,int height) {
        return new StreamingWindow(Math.floorDiv((int)Math.floor(view.x()),256)*16+8,
                Math.floorDiv((int)Math.floor(view.y()),256)*16+8,
                Math.floorDiv((int)Math.floor(view.z()),256)*16+8,Math.min(32,view.nearChunks()),view.distanceChunks(),minY,height,view.maxLevel());
    }
    public double x(){return centerChunkX*16.0;}
    public double y(){return centerSectionY*16.0;}
    public double z(){return centerChunkZ*16.0;}
    public int radiusBlocks(int level) {
        int requested=(distanceChunks+16)*16;
        if(level==maxLevel)return requested;
        return Math.min(requested,Math.max((nearChunks+4)*16,(16<<(level+1))*6)+256);
    }
    public boolean detailIncludes(LodNodeKey key) {
        if(key.level()>maxLevel)return false;
        double radius=radiusBlocks(key.level());
        return key.distanceSquaredTo(x(),y(),z())<=radius*radius;
    }
    public boolean includes(LodNodeKey key) {
        if(key.level()>maxLevel)return false;
        double radius=(distanceChunks+16)*16.0;
        return key.distanceSquaredTo(x(),y(),z())<=radius*radius;
    }
    public Comparator<LodNodeKey> priority() {
        return Comparator.comparingInt(LodNodeKey::level).reversed()
                .thenComparingDouble(key->key.distanceSquaredTo(x(),y(),z()))
                .thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z);
    }
}
