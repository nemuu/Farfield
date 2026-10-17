package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.function.*;

/** Select only a bounded batch, evaluating camera demand once per candidate. */
public final class LoadCandidates {
    private record Ranked(LodNodeKey key,int tier,double priority,int x,int y,int z,int sequence) {}
    private static final Comparator<Ranked> ORDER=Comparator.comparingInt(Ranked::tier)
            .thenComparingDouble(Ranked::priority).thenComparingInt(Ranked::x).thenComparingInt(Ranked::y)
            .thenComparingInt(Ranked::z).thenComparing(Comparator.comparingInt((Ranked r)->r.key().level()).reversed())
            .thenComparingInt(Ranked::sequence);
    private LoadCandidates() {}
    public static List<LodNodeKey> select(Collection<LodNodeKey> keys,int limit,int maxLevel,
                                         ToIntFunction<LodNodeKey> tier,ToDoubleFunction<LodNodeKey> priority){
        if(limit<=0)return List.of();
        var best=new PriorityQueue<Ranked>(Math.min(limit,Math.max(1,keys.size())),ORDER.reversed());int sequence=0;
        for(var key:keys){
            int shift=key.level()<maxLevel?1:0;
            var ranked=new Ranked(key,tier.applyAsInt(key),priority.applyAsDouble(key),key.x()>>shift,key.y()>>shift,key.z()>>shift,sequence++);
            if(best.size()<limit)best.add(ranked);
            else if(ORDER.compare(ranked,best.peek())<0){best.remove();best.add(ranked);}
        }
        var sorted=new ArrayList<>(best);sorted.sort(ORDER);return sorted.stream().map(Ranked::key).toList();
    }
}
