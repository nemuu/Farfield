package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.ScreenSpaceView;
import java.util.*;

/** Worker-owned GPU use order. Entries live exactly as long as current GPU ownership. */
final class GeometryUseHistory {
    private record Cold(LodNodeKey key,long used,double priority) {}
    private final Map<LodNodeKey,Long> used=new HashMap<>();
    private SceneSet<LodNodeKey> observed=SceneSet.empty();
    private long sequence;

    void observe(Set<LodNodeKey> ready,Set<LodNodeKey> drawn){
        long now=++sequence;
        var next=SceneSet.copyOf(ready);
        next.changesFrom(observed,(key,present)->{if(present)used.put(key,now);else used.remove(key);});
        observed=next;
        for(var key:drawn)if(ready.contains(key))used.put(key,now);
    }
    List<LodNodeKey> coldOrder(Set<LodNodeKey> ready,Set<LodNodeKey> active,ScreenSpaceView view){
        return coldOrder(ready,active,view,key->true,ready.size());
    }
    List<LodNodeKey> coldOrder(Set<LodNodeKey> ready,Set<LodNodeKey> active,ScreenSpaceView view,
                               java.util.function.Predicate<LodNodeKey> reclaimable,int limit){
        if(limit<=0||ready.isEmpty())return List.of();
        // The screen projection is expensive. Sorting used to repeat it and
        // hash-map lookups for every comparison in a large same-age cohort.
        var order=Comparator.comparingLong(Cold::used)
                .thenComparing(Comparator.comparingDouble(Cold::priority).reversed())
                .thenComparingInt(k->k.key().level()).thenComparingInt(k->k.key().x())
                .thenComparingInt(k->k.key().y()).thenComparingInt(k->k.key().z());
        var oldest=new PriorityQueue<Cold>(Math.max(1,Math.min(limit,ready.size())),order.reversed());
        for(var key:ready)if(!active.contains(key)&&reclaimable.test(key)){
            long age=used.getOrDefault(key,0L);
            if(oldest.size()==limit&&age>oldest.peek().used())continue;
            var candidate=new Cold(key,age,view.priority(key));
            if(oldest.size()<limit)oldest.add(candidate);
            else if(order.compare(candidate,oldest.peek())<0){oldest.remove();oldest.add(candidate);}
        }
        var keys=new ArrayList<>(oldest);keys.sort(order);
        var result=new ArrayList<LodNodeKey>(keys.size());for(var key:keys)result.add(key.key());
        return List.copyOf(result);
    }
    void clear(){used.clear();observed=SceneSet.empty();sequence=0;}
}
