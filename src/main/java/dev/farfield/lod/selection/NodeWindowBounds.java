package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;

/** Conservative origin bounds. Removal may leave them too large, never too small. */
public final class NodeWindowBounds {
    // A coarse brick can contain the window even when its origin is far away.
    // Keep separate spans so one such origin does not force a full catalogue scan.
    private final double[][] bounds=new double[LodNodeKey.MAX_LEVEL+1][6];
    private int levels;
    public void clear(){levels=0;}
    public void add(LodNodeKey key){
        add(key.level(),key.x(),key.y(),key.z());
    }
    public void add(int level,int nodeX,int nodeY,int nodeZ){
        double span=16L<<level,x=nodeX*span,y=nodeY*span,z=nodeZ*span;
        int bit=1<<level;var b=bounds[level];
        if((levels&bit)==0){b[0]=b[3]=x;b[1]=b[4]=y;b[2]=b[5]=z;levels|=bit;}
        else{b[0]=Math.min(b[0],x);b[1]=Math.min(b[1],y);b[2]=Math.min(b[2],z);
            b[3]=Math.max(b[3],x);b[4]=Math.max(b[4],y);b[5]=Math.max(b[5],z);}
    }
    public void merge(NodeWindowBounds other){
        for(int bits=other.levels;bits!=0;bits&=bits-1){
            int level=Integer.numberOfTrailingZeros(bits);var b=bounds[level];var o=other.bounds[level];
            if((levels&1<<level)==0){System.arraycopy(o,0,b,0,6);levels|=1<<level;continue;}
            for(int i=0;i<3;i++){b[i]=Math.min(b[i],o[i]);b[i+3]=Math.max(b[i+3],o[i+3]);}
        }
    }
    /** Worst interval distances by level conservatively bound every node's distance. */
    public boolean allIncluded(StreamingWindow window){
        double radius=(window.distanceChunks()+16)*16.0;
        for(int bits=levels;bits!=0;bits&=bits-1){
            int level=Integer.numberOfTrailingZeros(bits);if(level>window.maxLevel())return false;
            var b=bounds[level];double span=16L<<level;
            double x=Math.max(0,Math.max(window.x()-b[0]-span,b[3]-window.x()));
            double y=Math.max(0,Math.max(window.y()-b[1]-span,b[4]-window.y()));
            double z=Math.max(0,Math.max(window.z()-b[2]-span,b[5]-window.z()));
            if(x*x+z*z+y*y>radius*radius)return false;
        }
        return true;
    }
}
