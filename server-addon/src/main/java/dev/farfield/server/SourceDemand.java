package dev.farfield.server;

/** Bounded projection demand. This changes source resolution, never the server's allowed world area. */
public record SourceDemand(int visibleRadius,float focalPixels,float aspect,int viewportHeight,int lodPixels,float yaw,boolean preview) {
    public SourceDemand {
        if(visibleRadius<8||visibleRadius>2048||!Float.isFinite(focalPixels)||focalPixels<16||focalPixels>32768
                ||!Float.isFinite(aspect)||aspect<.25f||aspect>8||viewportHeight<1||viewportHeight>16384||lodPixels<8||lodPixels>512||!Float.isFinite(yaw)||Math.abs(yaw)>360)
            throw new IllegalArgumentException("Invalid source demand");
    }
    public Projection project(double quality){return new Projection(this,quality);}
    public double factor(CoarseOrder.Key key,int x,int z,double distance,double quality){return project(quality).factor(key,x,z,distance);}
    /** Per-order constants: no repeated camera trigonometry for each quadtree visit. */
    public static final class Projection {
        private final int visible;private final double fx,fz,halfAngle,factor;
        private Projection(SourceDemand demand,double quality){
            visible=demand.visibleRadius;double angle=Math.toRadians(demand.yaw);fx=-Math.sin(angle);fz=Math.cos(angle);
            halfAngle=Math.atan(demand.viewportHeight*.5*demand.aspect/demand.focalPixels)+Math.toRadians(5);
            factor=Math.clamp(demand.focalPixels/demand.lodPixels*quality,8,256);
        }
        public double factor(CoarseOrder.Key key,int x,int z,double distance){
            return factor(key.minX()+key.span()*.5-x,key.minZ()+key.span()*.5-z,key.span(),distance);
        }
        /** Whether the node's footprint reaches into the horizontal view cone around the player at chunk (x, z). */
        public boolean facing(CoarseOrder.Key key,int x,int z){
            double dx=key.minX()+key.span()*.5-x,dz=key.minZ()+key.span()*.5-z,length=Math.hypot(dx,dz);
            if(length<=key.span()*.7072)return true;
            double dot=(fx*dx+fz*dz)/length,half=halfAngle+Math.atan2(key.span()*.7072,length);
            return dot>=Math.cos(Math.min(Math.PI,half));
        }
        public double columnFactor(int columnX,int columnZ,int x,int z,double distance){
            return factor(columnX+.5-x,columnZ+.5-z,1,distance);
        }
        private double factor(double dx,double dz,int span,double distance){
            if(distance>visible)return 4;
            double length=Math.hypot(dx,dz);
            double dot=length==0?1:(fx*dx+fz*dz)/length;
            double half=halfAngle+Math.atan2(span*.7072,length);
            return dot>=Math.cos(Math.min(Math.PI,half))?factor:8;
        }
    }
}
