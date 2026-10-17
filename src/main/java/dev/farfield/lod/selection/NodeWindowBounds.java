package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;

/** Conservative origin bounds. Removal may leave them too large, never too small. */
public final class NodeWindowBounds {
    private double minX,minY,minZ,maxX,maxY,maxZ;
    private int maxLevel=-1;
    public void clear(){maxLevel=-1;}
    public void add(LodNodeKey key){
        double x=key.originChunkX()*16.0,y=key.originBlockY(),z=key.originChunkZ()*16.0;
        if(maxLevel<0){minX=maxX=x;minY=maxY=y;minZ=maxZ=z;}
        else{minX=Math.min(minX,x);minY=Math.min(minY,y);minZ=Math.min(minZ,z);
            maxX=Math.max(maxX,x);maxY=Math.max(maxY,y);maxZ=Math.max(maxZ,z);}
        maxLevel=Math.max(maxLevel,key.level());
    }
    /** Every origin inside the sphere implies every node intersects it; false requires normal filtering. */
    public boolean allIncluded(StreamingWindow window){
        if(maxLevel<0)return true;
        if(maxLevel>window.maxLevel())return false;
        double x=Math.max(Math.abs(minX-window.x()),Math.abs(maxX-window.x()));
        double y=Math.max(Math.abs(minY-window.y()),Math.abs(maxY-window.y()));
        double z=Math.max(Math.abs(minZ-window.z()),Math.abs(maxZ-window.z()));
        double radius=(window.distanceChunks()+16)*16.0;
        return x*x+z*z+y*y<=radius*radius;
    }
}
