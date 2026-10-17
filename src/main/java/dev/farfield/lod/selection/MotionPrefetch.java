package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;

/** Bounded neighboring-node hints; never changes the selected detail or coverage target. */
public final class MotionPrefetch {
    public record Prediction(double x,double y,double z,int dx,int dz,boolean valid) {}
    private double x,y,z;
    private long time;
    public Prediction update(double nx,double ny,double nz,long now){
        double dx=nx-x,dy=ny-y,dz=nz-z,seconds=(now-time)*1e-9;long before=time;
        x=nx;y=ny;z=nz;time=now;
        if(before==0||seconds<=0||seconds>2||dx*dx+dy*dy+dz*dz>128*128||dx*dx+dz*dz<0.01)return new Prediction(nx,ny,nz,0,0,false);
        double scale=Math.min(0.5/seconds,64/Math.max(1,Math.sqrt(dx*dx+dz*dz)));
        return new Prediction(nx+dx*scale,ny,nz+dz*scale,Math.abs(dx)<0.05?0:dx>0?1:-1,Math.abs(dz)<0.05?0:dz>0?1:-1,true);
    }
    public void reset(){time=0;}
    public static Set<LodNodeKey> candidates(Set<LodNodeKey> desired,Set<LodNodeKey> known,StreamingWindow window,Prediction prediction,int limit){
        if(!prediction.valid||limit<=0)return Set.of();
        Comparator<LodNodeKey> order=Comparator.comparingDouble((LodNodeKey k)->k.distanceSquaredTo(prediction.x,prediction.y,prediction.z))
                .thenComparingInt(LodNodeKey::level).thenComparingInt(LodNodeKey::x).thenComparingInt(LodNodeKey::y).thenComparingInt(LodNodeKey::z);
        var best=new TreeSet<LodNodeKey>(order);
        for(var node:desired)for(int axis=0;axis<3;axis++){
            int dx=axis==1?0:prediction.dx,dz=axis==0?0:prediction.dz;if(dx==0&&dz==0)continue;
            try{var next=new LodNodeKey(node.level(),Math.addExact(node.x(),dx),node.y(),Math.addExact(node.z(),dz));
                if(!desired.contains(next)&&known.contains(next)&&window.includes(next)){best.add(next);if(best.size()>limit)best.pollLast();}
            }catch(IllegalArgumentException|ArithmeticException outside){/* Coordinate edge has no neighbor. */}
        }
        return Set.copyOf(best);
    }
}
