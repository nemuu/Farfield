package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.function.*;

/** Select only a bounded batch, evaluating camera demand once per candidate. */
public final class LoadCandidates {
    private record Ranked(LodNodeKey key,int tier,double priority,int x,int y,int z,int level,int sequence) {}
    private static int compareRanked(Ranked a,Ranked b){
        int c=Integer.compare(a.tier,b.tier);if(c!=0)return c;
        c=Double.compare(a.priority,b.priority);if(c!=0)return c;
        c=Integer.compare(a.x,b.x);if(c!=0)return c;
        c=Integer.compare(a.y,b.y);if(c!=0)return c;
        c=Integer.compare(a.z,b.z);if(c!=0)return c;
        c=Integer.compare(b.level,a.level);if(c!=0)return c;
        return Integer.compare(a.sequence,b.sequence);
    }
    private LoadCandidates() {}
    public static List<LodNodeKey> select(Collection<LodNodeKey> keys,int limit,int maxLevel,
                                         ToIntFunction<LodNodeKey> tier,ToDoubleFunction<LodNodeKey> priority){
        if(limit<=0||keys.isEmpty())return List.of();
        int n=keys.size();
        if(n<=limit){
            var sorted=new ArrayList<Ranked>(n);int sequence=0;
            for(var key:keys){
                int level=key.level(),shift=level<maxLevel?1:0;
                sorted.add(new Ranked(key,tier.applyAsInt(key),priority.applyAsDouble(key),key.x()>>shift,key.y()>>shift,key.z()>>shift,level,sequence++));
            }
            sorted.sort(LoadCandidates::compareRanked);
            var out=new ArrayList<LodNodeKey>(n);
            for(int i=0;i<n;i++)out.add(sorted.get(i).key);
            return out;
        }
        var best=new PriorityQueue<Ranked>(limit,(a,b)->compareRanked(b,a));int sequence=0;
        for(var key:keys){
            int level=key.level(),shift=level<maxLevel?1:0;
            var ranked=new Ranked(key,tier.applyAsInt(key),priority.applyAsDouble(key),key.x()>>shift,key.y()>>shift,key.z()>>shift,level,sequence++);
            if(best.size()<limit)best.add(ranked);
            else if(compareRanked(ranked,best.peek())<0){best.poll();best.add(ranked);}
        }
        int kept=best.size();
        var sorted=new ArrayList<Ranked>(best);sorted.sort(LoadCandidates::compareRanked);
        var out=new ArrayList<LodNodeKey>(kept);
        for(int i=0;i<kept;i++)out.add(sorted.get(i).key);
        return out;
    }
}
