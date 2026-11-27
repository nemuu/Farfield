package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.Comparator;

/** Coarse coverage spans the requested distance; finer metadata stays in bounded distance shells. */
public record StreamingWindow(int centerChunkX, int centerSectionY, int centerChunkZ, int nearChunks,
                              int distanceChunks, int minY, int height, int maxLevel) {
    public static final int MAX_KNOWN_NODES = 262144;
    public static final int MAX_DISK_KNOWN_NODES = Math.clamp(
            Integer.getInteger("farfield.maxDiskKnownNodes", 1_048_576), MAX_KNOWN_NODES, 1_572_864);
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
        return includes(key.level(), key.x(), key.y(), key.z());
    }
    public boolean includes(int level, int x, int y, int z) {
        if (level > maxLevel) return false;
        double radius = (distanceChunks + 16) * 16.0;
        return LodNodeKey.distanceSquaredToFinite(level, x, y, z, x(), y(), z()) <= radius * radius;
    }
    public boolean includesPacked(long packed) {
        return includes(LodNodeKey.unpackLevel(packed), LodNodeKey.unpackX(packed),
                LodNodeKey.unpackY(packed), LodNodeKey.unpackZ(packed));
    }
    public boolean includesWithMargin(int level, int x, int y, int z, double extraBlocks) {
        if (level > maxLevel) return false;
        double radius = (distanceChunks + 16) * 16.0 + Math.max(0.0, extraBlocks);
        return LodNodeKey.distanceSquaredToFinite(level, x, y, z, x(), y(), z()) <= radius * radius;
    }
    public boolean includesWithMargin(LodNodeKey key, double extraBlocks) {
        return includesWithMargin(key.level(), key.x(), key.y(), key.z(), extraBlocks);
    }
    public boolean includesPackedWithMargin(long packed, double extraBlocks) {
        return includesWithMargin(LodNodeKey.unpackLevel(packed), LodNodeKey.unpackX(packed),
                LodNodeKey.unpackY(packed), LodNodeKey.unpackZ(packed), extraBlocks);
    }
    public Comparator<LodNodeKey> priority() {
        // Both bounded catalogues compare hundreds of thousands of keys at a window change.
        // A single comparator avoids the nested dispatch of the five-part combinator chain.
        double bx=x(),by=y(),bz=z();
        return (a,b)->{
            int order=Integer.compare(b.level(),a.level());
            if(order==0)order=Double.compare(a.distanceSquaredTo(bx,by,bz),b.distanceSquaredTo(bx,by,bz));
            if(order==0)order=Integer.compare(a.x(),b.x());
            if(order==0)order=Integer.compare(a.y(),b.y());
            return order==0?Integer.compare(a.z(),b.z()):order;
        };
    }
}
