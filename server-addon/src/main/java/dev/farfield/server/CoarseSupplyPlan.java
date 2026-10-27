package dev.farfield.server;
import java.util.*;
/** Bounded pages of consecutive coverage rings; delivered tiles advance the frontier. */
public final class CoarseSupplyPlan {
 private static final int PAGE_SIZE=512;
 private CoarseSupplyPlan(){}
 public static long nearest(CoarseOrder.Key k,int x,int z){long a=k.minX(),b=k.minZ(),w=k.span();return Math.max(Math.max(0,Math.max(a-x,x-(a+w-1))),Math.max(0,Math.max(b-z,z-(b+w-1))));}
 public static boolean eligible(CoarseOrder.Key k,int x,int z,int nativeRadius,int radius){long near=nearest(k,x,z),far=Math.max(Math.max(Math.abs(k.minX()-x),Math.abs(k.minX()+k.span()-1-x)),Math.max(Math.abs(k.minZ()-z),Math.abs(k.minZ()+k.span()-1-z)));return radius>0&&near<=radius&&near>nativeRadius-k.span()&&far>nativeRadius+1;}
 public static List<CoarseOrder.Key> around(int x,int z,int radius,int nativeRadius,float yaw){return around(x,z,radius,nativeRadius,yaw,Set.of(),0);}
 public static List<CoarseOrder.Key> around(int x,int z,int radius,int nativeRadius,float yaw,Set<CoarseOrder.Key> delivered,int minimumDistance){
  if(radius<=0)return List.of();radius=Math.min(radius,2048);var result=new ArrayList<CoarseOrder.Key>();int lower=0;
  for(int upper:new int[]{64,128,256,2048}){
   int end=Math.min(radius,upper);
   if(end>=Math.max(lower,minimumDistance))appendBand(result,x,z,Math.max(lower,minimumDistance),end,nativeRadius,upper==64?2:3,delivered);
   if(result.size()>=PAGE_SIZE||end==radius)break;lower=upper+1;
  }
  return ordered(result,x,z,yaw);
 }
 /** Fill the gap between vanilla visibility and the raw fast-column ring without waiting for L0 tessellation. */
 public static List<CoarseOrder.Key> withNear(int x,int z,int radius,int nativeRadius,int rawRadius,float yaw,Set<CoarseOrder.Key> delivered,int minimumDistance){
  var result=new ArrayList<>(around(x,z,radius,rawRadius,yaw,delivered,minimumDistance));
  int end=Math.min(radius,rawRadius);
  if(end>nativeRadius&&end>=minimumDistance)appendBand(result,x,z,minimumDistance,end,nativeRadius,1,delivered);
  return ordered(result,x,z,yaw);
 }
 private static void appendBand(List<CoarseOrder.Key> into,int x,int z,int lower,int upper,int nativeRadius,int level,Set<CoarseOrder.Key> delivered){
  int span=1<<level,cx=Math.floorDiv(x,span),cz=Math.floorDiv(z,span),count=0,stop=Integer.MAX_VALUE;
  // Finish each aligned ring before trimming the page, including its adjacent
  // ring: off-centre cameras give neighbouring tile rings overlapping distances.
  for(int ring=Math.max(0,lower/span-1);ring<=upper/span+1&&ring<=stop;ring++){
   int before=into.size();
   for(int offset=-ring;offset<=ring;offset++){
    append(into,cx+offset,cz-ring,level,x,z,lower,upper,nativeRadius,delivered);
    if(ring==0)continue;
    append(into,cx+offset,cz+ring,level,x,z,lower,upper,nativeRadius,delivered);
    if(Math.abs(offset)<ring){
     append(into,cx-ring,cz+offset,level,x,z,lower,upper,nativeRadius,delivered);
     append(into,cx+ring,cz+offset,level,x,z,lower,upper,nativeRadius,delivered);
    }
   }
   count+=into.size()-before;
   if(count>=PAGE_SIZE&&stop==Integer.MAX_VALUE)stop=ring+1;
  }
 }
 private static void append(List<CoarseOrder.Key> into,int tx,int tz,int level,int x,int z,int lower,int upper,int nativeRadius,Set<CoarseOrder.Key> delivered){
  int span=1<<level;if(Math.abs((long)tx*span)>1_875_000||Math.abs((long)tz*span)>1_875_000)return;
  var key=new CoarseOrder.Key(level,tx,tz);
  if(nearest(key,x,z)>=lower&&eligible(key,x,z,nativeRadius,upper)&&!delivered.contains(key))into.add(key);
 }
 private static List<CoarseOrder.Key> ordered(List<CoarseOrder.Key> keys,int x,int z,float yaw){
  double angle=Math.toRadians(Float.isFinite(yaw)?yaw:0),fx=-Math.sin(angle),fz=Math.cos(angle);
  keys.sort(Comparator.comparingLong((CoarseOrder.Key k)->nearest(k,x,z))
    .thenComparingDouble(k->{double dx=k.minX()+k.span()*.5-x,dz=k.minZ()+k.span()*.5-z;return -(dx*fx+dz*fz)/Math.max(1,Math.hypot(dx,dz));})
    .thenComparingInt(CoarseOrder.Key::level).thenComparingInt(CoarseOrder.Key::x).thenComparingInt(CoarseOrder.Key::z));
  return List.copyOf(keys.subList(0,Math.min(PAGE_SIZE,keys.size())));
 }
}
