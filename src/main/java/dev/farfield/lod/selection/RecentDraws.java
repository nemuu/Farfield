package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;

/** Bounded recent GPU use. This is a residency hint, never a proof of coverage or invisibility. */
public final class RecentDraws {
    private final LinkedHashMap<LodNodeKey,Long> times=new LinkedHashMap<>(256,.75f,true);
    private final int maxLevel,limit;
    private final long keepMillis;
    private Set<LodNodeKey> snapshot=Set.of();
    private boolean dirty;
    public RecentDraws(int maxLevel,int limit,long keepMillis){
        if(maxLevel<0||limit<1||keepMillis<1)throw new IllegalArgumentException();
        this.maxLevel=maxLevel;this.limit=limit;this.keepMillis=keepMillis;
    }
    public void observe(Collection<LodNodeKey> keys,long now){
        for(var key:keys)for(var current=key;;current=current.parent()){
            if(current.level()>maxLevel)throw new IllegalArgumentException("Level exceeds history tree");
            Long previous=times.put(current,now);dirty|=previous==null;
            if(times.size()>limit){times.pollFirstEntry();dirty=true;}
            // Siblings share ancestors. This timestamp already refreshed the
            // rest of this path; it need not repeat up to seven map writes.
            if(previous!=null&&previous==now)break;
            if(current.level()==maxLevel)break;
        }
    }
    public Set<LodNodeKey> snapshot(long now){
        while(!times.isEmpty()&&now-times.firstEntry().getValue()>=keepMillis){times.pollFirstEntry();dirty=true;}
        if(dirty){snapshot=Set.copyOf(times.keySet());dirty=false;}return snapshot;
    }
    public void clear(){times.clear();snapshot=Set.of();dirty=false;}
    public static double priority(ScreenSpaceView view,LodNodeKey key,Set<LodNodeKey> recent){
        return priority(view,key,0,recent);
    }
    public static double priority(ScreenSpaceView view,LodNodeKey key,int errorCode,Set<LodNodeKey> recent){
        return retain(view.priority(key,errorCode),recent.contains(key));
    }
    public static double retain(double score,boolean recent){
        if(!recent)return score;
        return score>=1e12?score-1e12+1e10:score*.8;
    }
}
