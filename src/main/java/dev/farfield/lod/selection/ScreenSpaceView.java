package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/** Immutable camera demand shared by loading and residency. No Minecraft or GPU ownership. */
public final class ScreenSpaceView {
    private static final ThreadLocal<double[]> PROJECTED_CORNERS=ThreadLocal.withInitial(()->new double[16]);
    private final double x,y,z;
    private final Matrix4f clip;
    private final Matrix4f projection;
    private final float pixels, scale;
    private final int width,height;

    public ScreenSpaceView(double x,double y,double z,Matrix4fc rotation,Matrix4fc projection,int height,float pixels) {
        this(x,y,z,rotation,projection,Math.max(1,Math.round(height*Math.abs(projection.m11()/projection.m00()))),height,pixels);
    }
    public ScreenSpaceView(double x,double y,double z,Matrix4fc rotation,Matrix4fc projection,int width,int height,float pixels) {
        this.x=x;this.y=y;this.z=z;this.width=Math.max(1,width);this.height=Math.max(1,height);
        clip=new Matrix4f(projection).mul(rotation);
        this.projection=new Matrix4f(projection);
        this.pixels=Math.max(1,pixels);scale=Math.abs(projection.m11())*height*.5f;
    }
    public boolean similar(ScreenSpaceView other) {
        return other!=null && Math.abs(x-other.x)<2 && Math.abs(y-other.y)<2 && Math.abs(z-other.z)<2
                && pixels==other.pixels && width==other.width && height==other.height && Math.abs(scale-other.scale)<Math.max(1,scale*.01)
                && clip.equals(other.clip,.01f);
    }
    /** A completed admission plan remains usable through rotation at the same
     * location and projection. Actual drawing still culls with this frame's camera. */
    public boolean compatiblePlan(ScreenSpaceView other){
        return other!=null&&Math.abs(x-other.x)<2&&Math.abs(y-other.y)<2&&Math.abs(z-other.z)<2
                &&pixels==other.pixels&&width==other.width&&height==other.height
                &&projection.equals(other.projection,.01f);
    }
    /** Exact projection reused by a worker while this immutable view and the node's error code stay current. */
    public record Demand(boolean visible,boolean refine,double projectedDemand,double band,double outside,double sourcePriority){
        public double streamingPriority(long bytes){
            double work=visible?Math.min(1e6,(1+Math.max(0,bytes)/65536.0)/Math.max(.01,projectedDemand-1)):outside;
            return band+(visible?0:.5)+.5*work/(1+work);
        }
    }
    public Demand classify(LodNodeKey key,int errorCode){
        boolean visible=visible(key);double demand=errorCode==ContentLod.EMPTY_CODE?0:visible?demand(key,errorCode):0;
        boolean refine=key.level()>0&&errorCode!=ContentLod.EMPTY_CODE&&visible
                &&(ContentLod.FORCED_LEVEL>=0?key.level()>ContentLod.FORCED_LEVEL:demand>1);
        return new Demand(visible,refine,demand,distanceBand(key),outsidePriority(key),sourcePriority(key));
    }
    public boolean visible(LodNodeKey key) {
        return visible(key.level(),key.x(),key.y(),key.z());
    }
    public boolean visible(int level,int kx,int ky,int kz) {
        double span=16.0*(1L<<level),cx=kx*span+span*.5-x;
        double cy=ky*span+span*.5-y,cz=kz*span+span*.5-z,r=span*.5+1;
        double w=clip.m03()*cx+clip.m13()*cy+clip.m23()*cz+clip.m33();
        double rw=r*(Math.abs(clip.m03())+Math.abs(clip.m13())+Math.abs(clip.m23()));
        if(w+rw<=0)return false;
        // Conservative homogeneous side planes, valid for reverse-Z and ordinary depth.
        for(int axis=0;axis<2;axis++) {
            double a=axis==0?clip.m00():clip.m01(),b=axis==0?clip.m10():clip.m11();
            double c=axis==0?clip.m20():clip.m21(),d=axis==0?clip.m30():clip.m31();
            for(int sign=-1;sign<=1;sign+=2) {
                double center=w+sign*(a*cx+b*cy+c*cz+d);
                double radius=r*(Math.abs(clip.m03()+sign*a)+Math.abs(clip.m13()+sign*b)+Math.abs(clip.m23()+sign*c));
                if(center+radius<0)return false;
            }
        }
        return true;
    }
    public double priority(LodNodeKey key) {
        return priority(key,0);
    }
    public double priority(LodNodeKey key,int errorCode) {
        if(!visible(key))return outsidePriority(key);
        return Math.min(1e6,1/Math.max(1e-12,demand(key,errorCode)));
    }
    /** Lower ranks prioritize larger projected nodes per estimated byte of work. */
    public double workPriority(LodNodeKey key,int errorCode,long bytes) {
        if(!visible(key))return outsidePriority(key);
        // Fixed overhead prevents empty/unknown work from monopolizing the queue.
        double cost=1+Math.max(0,bytes)/65536.0;
        return Math.min(1e6,cost/Math.max(.01,demand(key,errorCode)-1));
    }
    /** Near coverage bands guide work only; screen-space quality and visibility stay unchanged. */
    public double streamingPriority(LodNodeKey key,int errorCode,long bytes){
        double work=workPriority(key,errorCode,bytes);
        return distanceBand(key)+(visible(key)?0:.5)+.5*work/(1+work);
    }
    /** Cheap source ordering: avoid projection-area work while expanding a bounded request frontier. */
    public double sourcePriority(LodNodeKey key){
        double distance=key.distanceSquaredTo(x,y,z);
        return distanceBand(key)+distance/(1+distance);
    }
    private double distanceBand(LodNodeKey key){
        double minX=key.originChunkX()*16.0,minZ=key.originChunkZ()*16.0,span=key.spanBlocks();
        double dx=Math.max(0,Math.max(minX-x,x-(minX+span))),dz=Math.max(0,Math.max(minZ-z,z-(minZ+span)));
        return Math.floor(Math.hypot(dx,dz)/128.0);
    }
    private double outsidePriority(LodNodeKey key){
        double span=key.spanBlocks();return 1e12+key.distanceSquaredTo(x,y,z)/(span*span);
    }
    public float focalPixels(){return scale;}
    public float aspect(){return (float)width/height;}
    public int viewportHeight(){return height;}
    public double demand(LodNodeKey key,int errorCode){
        // Reduction-loss metadata remains readable, but only verified emptiness
        // affects selection. CPU loading, admission and GPU traversal all compare
        // projected node area with the squared pixel threshold.
        return errorCode==ContentLod.EMPTY_CODE?0:projectedAreaPixels(key)/((double)pixels*pixels);
    }
    public boolean refine(LodNodeKey key) {
        return refine(key,0);
    }
    public boolean refine(LodNodeKey key,int errorCode) {
        if(key.level()==0||errorCode==ContentLod.EMPTY_CODE||!visible(key))return false;
        if(ContentLod.FORCED_LEVEL>=0)return key.level()>ContentLod.FORCED_LEVEL;
        return demand(key,errorCode)>1;
    }
    /** Half the projected area of all six expanded box faces, in render-target pixels squared. */
    public double projectedAreaPixels(LodNodeKey key){
        // Match traversal's expanded-box surface area, including oblique side faces.
        // A distance/length estimate can otherwise veto a real GPU refinement at the edge of the view.
        double minX=key.originChunkX()*16.0-x-1,minY=key.originSectionY()*16.0-y-1,minZ=key.originChunkZ()*16.0-z-1;
        double span=key.spanBlocks()+2;double[] points=PROJECTED_CORNERS.get();
        for(int i=0;i<8;i++) {
            double px=minX+((i&1)!=0?span:0),py=minY+((i&2)!=0?span:0),pz=minZ+((i&4)!=0?span:0);
            double w=clip.m03()*px+clip.m13()*py+clip.m23()*pz+clip.m33();
            if(w<=.0001)return Double.POSITIVE_INFINITY;
            points[i*2]=(clip.m00()*px+clip.m10()*py+clip.m20()*pz+clip.m30())/w*.5+.5;
            points[i*2+1]=(clip.m01()*px+clip.m11()*py+clip.m21()*pz+clip.m31())/w*.5+.5;
        }
        double area=(face(points,0,1,3,2)+face(points,4,5,7,6)+face(points,0,1,5,4)
                +face(points,2,3,7,6)+face(points,0,2,6,4)+face(points,1,3,7,5))*.5;
        return area*width*height;
    }
    private static double face(double[] p,int a,int b,int c,int d){return triangle(p,a,b,c)+triangle(p,a,c,d);}
    private static double triangle(double[] p,int a,int b,int c){
        return Math.abs((p[b*2]-p[a*2])*(p[c*2+1]-p[a*2+1])-(p[b*2+1]-p[a*2+1])*(p[c*2]-p[a*2]))*.5;
    }
}
