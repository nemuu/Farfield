package dev.farfield.server;

import dev.farfield.server.protocol.CoarseColumn;
import java.util.*;

/** Bounded quadtree demand for saved terrain; display coverage and fine demand have separate cuts. */
public final class CoarseOrder {
    public static final int MAX_NODES=32_768;
    public record Key(int level,int x,int z){
        public Key{if(level<1||level>CoarseColumn.MAX_LEVEL||Math.abs((long)x<<level)>1_875_128||Math.abs((long)z<<level)>1_875_128)throw new IllegalArgumentException("Invalid coarse key");}
        public int span(){return 1<<level;}
        public long minX(){return (long)x<<level;}public long minZ(){return (long)z<<level;}
        public Key parent(){return new Key(level+1,x>>1,z>>1);}
        public boolean contains(int cx,int cz){return cx>=minX()&&cx<minX()+span()&&cz>=minZ()&&cz<minZ()+span();}
        public boolean outside(int cx,int cz,int radius){return minX()>cx+(long)radius||minX()+span()<=cx-(long)radius||minZ()>cz+(long)radius||minZ()+span()<=cz-(long)radius;}
    }
    private CoarseOrder(){}
    /** One aligned owner per level; independent of the size of the demand set. */
    static List<Key> containing(int x,int z){
        if(Math.abs((long)x)>1_875_000||Math.abs((long)z)>1_875_000)return List.of();
        var result=new ArrayList<Key>(CoarseColumn.MAX_LEVEL);
        for(int level=1;level<=CoarseColumn.MAX_LEVEL;level++)result.add(new Key(level,x>>level,z>>level));
        return result;
    }
    /** Eight admissions: four coverage, two details, one partial subtree and one edit. */
    static int lane(long admissions){return switch((int)(admissions&7)){case 1->2;case 3,7->1;case 5->3;default->0;};}
    /** Advance the cursor even for negative results; early unknown terrain cannot starve the tail. */
    static Key next(LinkedHashSet<Key> queue,java.util.function.Predicate<Key> eligible){
        for(var key:queue)if(eligible.test(key)){queue.remove(key);queue.add(key);return key;}return null;
    }
    public static List<Key> around(int x,int z,int radius,int nativeRadius){
        return around(x,z,radius,nativeRadius,Float.NaN);
    }
    public static List<Key> around(int x,int z,int radius,int nativeRadius,float yaw){
        return around(x,z,radius,nativeRadius,yaw,null);
    }
    public static List<Key> around(int x,int z,int radius,int nativeRadius,float yaw,SourceDemand demand){
        return around(x,z,radius,nativeRadius,yaw,demand,false);
    }
    /** Omnidirectional display floor. Fine demand carries camera priority independently. */
    public static List<Key> coverage(int x,int z,int radius,int nativeRadius,float yaw){
        return around(x,z,radius,nativeRadius,Float.NaN,null,true);
    }
    /** Small startup floor, kept as a fallback while the normal cut refines it. */
    public static List<Key> bootstrap(int x,int z,int radius,int nativeRadius,float yaw){
        return around(x,z,radius,nativeRadius,yaw,null,true,4);
    }
    /** Ordinary/partial demand must still explore saved children of an incomplete root. */
    static boolean bootstrapOnly(Key key,Set<Key> bootstrap,Set<Key> detail,Set<Key> coverage,Set<Key> partial){
        return bootstrap.contains(key)&&!detail.contains(key)&&!coverage.contains(key)&&!partial.contains(key);
    }
    private static List<Key> around(int x,int z,int radius,int nativeRadius,float yaw,SourceDemand demand,boolean coverage){
        return around(x,z,radius,nativeRadius,yaw,demand,coverage,coverage?2:1);
    }
    private static List<Key> around(int x,int z,int radius,int nativeRadius,float yaw,SourceDemand demand,boolean coverage,int minimumLevel){
        if(radius<2||radius>2048||nativeRadius<0||nativeRadius>2048)throw new IllegalArgumentException("Invalid demand bounds");
        Set<Key> result=null;
        for(double quality=1;;quality*=.5){
            var projection=demand==null?null:demand.project(quality);
            var candidate=new HashSet<Key>();int level=CoarseColumn.MAX_LEVEL,span=1<<level;
        for(int rz=Math.floorDiv(Math.max(-1_875_000,z-radius),span);rz<=Math.floorDiv(Math.min(1_875_000,z+radius),span);rz++)
            for(int rx=Math.floorDiv(Math.max(-1_875_000,x-radius),span);rx<=Math.floorDiv(Math.min(1_875_000,x+radius),span);rx++)
                visit(new Key(level,rx,rz),x,z,radius,nativeRadius,candidate,projection,coverage,minimumLevel);
            if(candidate.size()<=MAX_NODES){result=candidate;break;}
        }
        double angle=Math.toRadians(yaw),fx=-Math.sin(angle),fz=Math.cos(angle);
        var ordered=new ArrayList<Ranked>(result.size());
        for(var key:result)ordered.add(new Ranked(key,priority(key,x,z,fx,fz)));
        ordered.sort(Comparator.comparingLong((Ranked r)->CoarseSupplyPlan.nearest(r.key(),x,z)).thenComparingDouble(Ranked::priority)
                .thenComparing(Comparator.comparingInt((Ranked r)->r.key.level()).reversed()).thenComparingInt(r->r.key.x()).thenComparingInt(r->r.key.z()));
        return ordered.stream().map(Ranked::key).toList();
    }
    private record Ranked(Key key,double priority){}
    private static double priority(Key key,int x,int z,double fx,double fz){
        double distance=distance(key,x,z);if(!Double.isFinite(fx))return distance;
        double dx=key.minX()+key.span()*.5-x,dz=key.minZ()+key.span()*.5-z,length=Math.hypot(dx,dz);
        double facing=length==0?1:Math.max(0,(fx*dx+fz*dz)/length);
        return distance/(.25+.75*facing*facing);
    }
    private static void visit(Key key,int x,int z,int radius,int near,Set<Key> into,SourceDemand.Projection demand,boolean coverage,int minimumLevel){
        if(into.size()>MAX_NODES)return;
        if(key.outside(x,z,radius))return;
        if(key.minX()>1_875_000||key.minX()+key.span()<=-1_875_000||key.minZ()>1_875_000||key.minZ()+key.span()<=-1_875_000)return;
        if(key.minX()>=x-(long)near&&key.minX()+key.span()-1<=x+(long)near
                &&key.minZ()>=z-(long)near&&key.minZ()+key.span()-1<=z+(long)near)return;
        double distance=distance(key,x,z),factor=coverage?2:demand==null?16:demand.factor(key,x,z,distance);
        if(key.level>minimumLevel&&distance<factor*key.span()){
            for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++)visit(new Key(key.level-1,key.x*2+dx,key.z*2+dz),x,z,radius,near,into,demand,coverage,minimumLevel);
        }else{
            into.add(key);
        }
    }
    private static double distance(Key k,int x,int z){return Math.max(Math.max(0,Math.max(k.minX()-x,x-(k.minX()+k.span()-1))),Math.max(0,Math.max(k.minZ()-z,z-(k.minZ()+k.span()-1))));}
}
