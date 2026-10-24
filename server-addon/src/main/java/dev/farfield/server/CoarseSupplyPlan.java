package dev.farfield.server;
import java.util.*;
/** Finite near-to-far coarse source demand. Every requested tile retains its normal source precision. */
public final class CoarseSupplyPlan {
 private CoarseSupplyPlan(){}
 public static long nearest(CoarseOrder.Key k,int x,int z){long a=k.minX(),b=k.minZ(),w=k.span();return Math.max(Math.max(0,Math.max(a-x,x-(a+w-1))),Math.max(0,Math.max(b-z,z-(b+w-1))));}
 public static boolean eligible(CoarseOrder.Key k,int x,int z,int nativeRadius,int radius){long near=nearest(k,x,z),far=Math.max(Math.max(Math.abs(k.minX()-x),Math.abs(k.minX()+k.span()-1-x)),Math.max(Math.abs(k.minZ()-z),Math.abs(k.minZ()+k.span()-1-z)));return radius>0&&near<=radius&&near>nativeRadius-k.span()&&far>nativeRadius+1;}
 public static List<CoarseOrder.Key> around(int x,int z,int radius,int nativeRadius,float yaw){return around(x,z,radius,nativeRadius,yaw,Set.of(),0);}
 public static List<CoarseOrder.Key> around(int x,int z,int radius,int nativeRadius,float yaw,Set<CoarseOrder.Key> delivered,int phase){
  if(radius<=0)return List.of();radius=Math.min(radius,2048);var bands=new ArrayList<List<CoarseOrder.Key>>();double a=Math.toRadians(yaw),fx=-Math.sin(a),fz=Math.cos(a);int lower=0;
  for(int upper:new int[]{64,128,256,2048}){
   int end=Math.min(radius,upper),level=upper==64?2:3,span=1<<level;if(end<=lower)break;var candidates=new ArrayList<CoarseOrder.Key>();int stride=Math.max(1,(2*end/span+127)/128),offsetX=Math.floorMod(phase,stride),offsetZ=Math.floorMod(Math.floorDiv(phase,stride),stride);
   for(int tz=Math.floorDiv(z-end,span)+offsetZ;tz<=Math.floorDiv(z+end,span);tz+=stride)for(int tx=Math.floorDiv(x-end,span)+offsetX;tx<=Math.floorDiv(x+end,span);tx+=stride){
    if(Math.abs((long)tx*span)>1_875_000||Math.abs((long)tz*span)>1_875_000)continue;var k=new CoarseOrder.Key(level,tx,tz);long near=nearest(k,x,z);
    if(near<lower||!eligible(k,x,z,nativeRadius,end)||delivered.contains(k))continue;candidates.add(k);
   }
   candidates.sort(Comparator.comparingDouble((CoarseOrder.Key k)->{double dx=k.minX()+k.span()*.5-x,dz=k.minZ()+k.span()*.5-z,len=Math.hypot(dx,dz),f=len==0?1:Math.max(0,(dx*fx+dz*fz)/len);return nearest(k,x,z)/(.1+.9*f*f);}).thenComparingInt(CoarseOrder.Key::x).thenComparingInt(CoarseOrder.Key::z));
   bands.add(candidates.subList(0,Math.min(128,candidates.size())));lower=upper+1;if(end==radius)break;
  }
  var result=new ArrayList<CoarseOrder.Key>();for(int i=0;i<128;i++)for(var band:bands)if(i<band.size())result.add(band.get(i));return List.copyOf(result);
 }
 /** Fill the gap between vanilla visibility and the raw fast-column ring without waiting for L0 tessellation. */
 public static List<CoarseOrder.Key> withNear(int x,int z,int radius,int nativeRadius,int rawRadius,float yaw,Set<CoarseOrder.Key> delivered,int phase){
  var far=around(x,z,radius,rawRadius,yaw,delivered,phase);
  int end=Math.min(radius,rawRadius);if(end<=nativeRadius||end<=0)return far;
  int span=2;double a=Math.toRadians(yaw),fx=-Math.sin(a),fz=Math.cos(a);var near=new ArrayList<CoarseOrder.Key>();
  for(int tz=Math.floorDiv(z-end,span);tz<=Math.floorDiv(z+end,span);tz++)for(int tx=Math.floorDiv(x-end,span);tx<=Math.floorDiv(x+end,span);tx++){
   if(Math.abs((long)tx*span)>1_875_000||Math.abs((long)tz*span)>1_875_000)continue;
   var key=new CoarseOrder.Key(1,tx,tz);
   if(eligible(key,x,z,nativeRadius,end)&&!delivered.contains(key))near.add(key);
  }
  near.sort(Comparator.comparingDouble((CoarseOrder.Key k)->{double dx=k.minX()+1-x,dz=k.minZ()+1-z,len=Math.hypot(dx,dz),f=len==0?1:Math.max(0,(dx*fx+dz*fz)/len);return nearest(k,x,z)/(.1+.9*f*f);}).thenComparingInt(CoarseOrder.Key::x).thenComparingInt(CoarseOrder.Key::z));
  int count=Math.min(64,near.size()),farCount=Math.min(512-count,far.size());var result=new ArrayList<CoarseOrder.Key>(count+farCount);
  for(int i=0;i<Math.max(count,farCount);i++){if(i<count)result.add(near.get(i));if(i<farCount)result.add(far.get(i));}
  return List.copyOf(result);
 }
}
