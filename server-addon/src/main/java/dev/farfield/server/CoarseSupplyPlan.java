package dev.farfield.server;
import java.util.*;
/** Finite near-to-far coarse source demand. Every requested tile retains its normal source precision. */
public final class CoarseSupplyPlan {
 private CoarseSupplyPlan(){}
 public static long nearest(CoarseOrder.Key k,int x,int z){long a=k.minX(),b=k.minZ(),w=k.span();return Math.max(Math.max(0,Math.max(a-x,x-(a+w-1))),Math.max(0,Math.max(b-z,z-(b+w-1))));}
 public static boolean eligible(CoarseOrder.Key k,int x,int z,int nativeRadius,int radius){long near=nearest(k,x,z),far=Math.max(Math.max(Math.abs(k.minX()-x),Math.abs(k.minX()+k.span()-1-x)),Math.max(Math.abs(k.minZ()-z),Math.abs(k.minZ()+k.span()-1-z)));return radius>0&&near<=radius&&near>nativeRadius-k.span()&&far>nativeRadius+1;}
 public static List<CoarseOrder.Key> around(int x,int z,int radius,int nativeRadius,float yaw){
  if(radius<=0)return List.of();radius=Math.min(radius,2048);int level=2,span=1<<level;var result=new ArrayList<CoarseOrder.Key>();
  // Enumerate bounded nearby tiles, then rank; never enumerate the full requested 2048 square.
  int reach=Math.min(radius,96);double a=Math.toRadians(yaw),fx=-Math.sin(a),fz=Math.cos(a);
  for(int tz=Math.floorDiv(z-reach,span);tz<=Math.floorDiv(z+reach,span);tz++)for(int tx=Math.floorDiv(x-reach,span);tx<=Math.floorDiv(x+reach,span);tx++){
   if(Math.abs((long)tx*span)>1_875_000||Math.abs((long)tz*span)>1_875_000)continue;
   var key=new CoarseOrder.Key(level,tx,tz);if(eligible(key,x,z,nativeRadius,radius))result.add(key);
  }
  result.sort(Comparator.comparingDouble((CoarseOrder.Key k)->{double dx=k.minX()+span*.5-x,dz=k.minZ()+span*.5-z,len=Math.hypot(dx,dz),f=len==0?1:Math.max(0,(dx*fx+dz*fz)/len);return nearest(k,x,z)/(.1+.9*f*f);}).thenComparingInt(CoarseOrder.Key::x).thenComparingInt(CoarseOrder.Key::z));
  return List.copyOf(result.subList(0,Math.min(512,result.size())));
 }
}
