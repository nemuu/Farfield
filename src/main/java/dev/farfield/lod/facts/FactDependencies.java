package dev.farfield.lod.facts;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.function.Consumer;

/** Centers whose [-8,24) observation overlaps an edited block or native light section. */
public final class FactDependencies {
    private FactDependencies() {}
    public static void block(int x,int y,int z,Consumer<LodNodeKey> accept){
        int cx=x>>4,cy=y>>4,cz=z>>4;
        int dx=(x&15)<8?-1:1,dy=(y&15)<8?-1:1,dz=(z&15)<8?-1:1;
        for(int ix=0;ix<2;ix++)for(int iy=0;iy<2;iy++)for(int iz=0;iz<2;iz++)
            accept.accept(new LodNodeKey(0,cx+ix*dx,cy+iy*dy,cz+iz*dz));
    }
    public static void section(int x,int y,int z,Consumer<LodNodeKey> accept){
        for(int dx=-1;dx<=1;dx++)for(int dy=-1;dy<=1;dy++)for(int dz=-1;dz<=1;dz++)
            accept.accept(new LodNodeKey(0,x+dx,y+dy,z+dz));
    }
    /** Union of section halos: each observing center is emitted once even for overlapping sources. */
    public static void sectionRange(int minX,int minY,int minZ,int maxX,int maxY,int maxZ,Consumer<LodNodeKey> accept){
        if(minX>maxX||minY>maxY||minZ>maxZ)return;
        long endX=Math.min(Integer.MAX_VALUE,(long)maxX+1),endY=Math.min(Integer.MAX_VALUE,(long)maxY+1),endZ=Math.min(Integer.MAX_VALUE,(long)maxZ+1);
        for(long x=Math.max(Integer.MIN_VALUE,(long)minX-1);x<=endX;x++)
            for(long y=Math.max(Integer.MIN_VALUE,(long)minY-1);y<=endY;y++)
                for(long z=Math.max(Integer.MIN_VALUE,(long)minZ-1);z<=endZ;z++)
                    accept.accept(new LodNodeKey(0,(int)x,(int)y,(int)z));
    }
}
