package dev.farfield.server.client;

import java.util.List;

/** Six first-coverage turns, one continuation and one lighting turn per eight admissions. */
final class ColumnAdmission {
    enum Lane { FRONTIER, CONTINUATION, LIGHTING }
    private static final List<Lane> FIRST=List.of(Lane.FRONTIER,Lane.CONTINUATION,Lane.LIGHTING);
    private static final List<Lane> CONTINUED=List.of(Lane.CONTINUATION,Lane.LIGHTING,Lane.FRONTIER);
    private static final List<Lane> LIGHT=List.of(Lane.LIGHTING,Lane.CONTINUATION,Lane.FRONTIER);
    private ColumnAdmission() {}
    private record Ranked(long key,double score){}
    static List<Lane> order(long admitted){
        if((admitted&3)!=3)return FIRST;
        return (admitted&7)==3?CONTINUED:LIGHT;
    }
    /** Bounded lookahead; every eighth lane admission preserves insertion order for aging. */
    static List<Long> candidates(java.util.LinkedHashSet<Long> queue,long admitted,java.util.function.LongToDoubleFunction score){
        return candidates(queue,admitted,score,List.of());
    }
    static List<Long> candidates(java.util.LinkedHashSet<Long> queue,long admitted,java.util.function.LongToDoubleFunction score,java.util.Collection<Long> preferred){
        var result=new java.util.ArrayList<Long>(Math.min(256,queue.size()));
        for(long key:queue){result.add(key);if(result.size()==256)break;}
        if((admitted&7)!=7){
            var preferredRanks=new java.util.HashMap<Long,Integer>();int examined=0;
            for(long key:preferred){
                if(examined++>=256)break;
                if(queue.contains(key)){preferredRanks.put(key,preferredRanks.size());if(!result.contains(key))result.add(key);}
            }
            var ranked=new java.util.ArrayList<Ranked>(result.size());for(long key:result)ranked.add(new Ranked(key,score.applyAsDouble(key)));
            ranked.sort(java.util.Comparator.comparingInt((Ranked r)->preferredRanks.getOrDefault(r.key,Integer.MAX_VALUE)).thenComparingDouble(Ranked::score));result.clear();for(var candidate:ranked)result.add(candidate.key);
        }
        return result;
    }
    static void rotate(java.util.LinkedHashSet<Long> queue,long key){if(queue.remove(key))queue.add(key);}
}
