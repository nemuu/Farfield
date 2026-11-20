package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.*;
import java.util.*;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;

/** Worker-only retention of already uploaded, current-source geometry after foreground admission. */
final class GeometryCachePlan {
    record Retention(Set<LodNodeKey> targets, int cachedNodes, long cachedBytes, int residentNodes, long residentBytes) {}
    private record Group(LodNodeKey key,double rank) {}

    static Retention retain(RefinementPlanner.Plan demand,long budget,Set<LodNodeKey> ready,
                            Map<LodNodeKey,Long> costs,Map<LodNodeKey,Integer> codes,
                            SubtreeCoverage coverage,ScreenSpaceView view,Set<LodNodeKey> recent) {
        var active=demand.targets();
        long activeBytes=0;
        for(var key:ready)if(active.contains(key))activeBytes+=costs.getOrDefault(key,0L);
        if(ready.isEmpty()||activeBytes>budget)return finish(active,Set.of(),0,ready,costs);
        var spare=allFit(demand,budget,ready,costs,codes,coverage);
        if(spare!=null)return spare;
        // Charge current GPU copies only. Pending uploads do not pre-evict an
        // already converged view; allocation pressure chooses victims when needed.
        var parents=new HashSet<LodNodeKey>();
        for(var key:ready)if(!active.contains(key)&&costs.containsKey(key)) {
            for(var parent=key;parent.level()<GpuHierarchy.ROOT_LEVEL;) {
                parent=parent.parent();
                if(!parents.add(parent))break;
            }
        }
        var groups=new ArrayList<Group>();
        for(var key:parents)if(coverage.descendantsCover(key)&&!emptyAncestor(key,codes))
            groups.add(new Group(key,RecentDraws.priority(view,key,recent)));
        groups.sort(Comparator.comparingDouble(Group::rank)
                .thenComparing(Comparator.comparingInt((Group g)->g.key().level()).reversed())
                .thenComparingInt(g->g.key().x()).thenComparingInt(g->g.key().y()).thenComparingInt(g->g.key().z()));
        var cached=new ObjectOpenHashSet<LodNodeKey>();long bytes=0;
        var keptCoverage=new SubtreeCoverage(GpuHierarchy.ROOT_LEVEL,0,coverage.ownerOnlyL0());
        for(var key:active)if(ready.contains(key)&&costs.containsKey(key))keptCoverage.set(key,true);
        var additions=new ArrayList<LodNodeKey>();
        for(var group:groups) {
            var parent=group.key();additions.clear();
            long credit=cached.contains(parent)?costs.get(parent):0;
            long remaining=budget-activeBytes-bytes+credit;
            long added=0;boolean complete=true;
            if(coverage.ownerOnlyL0()&&parent.level()==1){
                long cost=collect(new LodNodeKey(0,parent.x()<<1,parent.y()<<1,parent.z()<<1),ready,costs,coverage,keptCoverage,additions,remaining);
                if(cost<0)complete=false;else added+=cost;
            }else{
                for(var child:parent.children()) {
                    long cost=collect(child,ready,costs,coverage,keptCoverage,additions,remaining-added);
                    if(cost<0){complete=false;break;}added+=cost;
                }
            }
            if(!complete)continue;
            // An optional intermediate copy can go only after its entire
            // resident replacement cut has been admitted in this transaction.
            if(cached.remove(parent)){bytes-=credit;keptCoverage.set(parent,false);}
            for(var key:additions){cached.add(key);keptCoverage.set(key,true);}bytes+=added;
        }
        return finish(active,cached,bytes,ready,costs);
    }
    /** No eviction ranking or second coverage tree is needed when all existing copies fit. */
    private static Retention allFit(RefinementPlanner.Plan demand,long budget,Set<LodNodeKey> ready,
                                    Map<LodNodeKey,Long> costs,Map<LodNodeKey,Integer> codes,SubtreeCoverage coverage){
        var active=demand.targets();long spare=budget;
        for(var key:ready){
            Long cost=costs.get(key);if(cost==null||cost>spare)return null;spare-=cost;
        }
        boolean hasEmpty=codes.containsValue(ContentLod.EMPTY_CODE);
        var cached=new ObjectOpenHashSet<LodNodeKey>();long bytes=0;
        for(var key:ready)if(!active.contains(key)&&key.level()<GpuHierarchy.ROOT_LEVEL){
            var parent=key.parent();
            if(hasEmpty&&emptyAncestor(parent,codes))continue;
            // Retain backups and partial cuts while physical copies fit. Neither
            // offscreen time nor a future allocation invalidates their lifetime.
            cached.add(key);bytes+=costs.get(key);
        }
        return finish(active,cached,bytes,ready,costs);
    }
    private static Retention finish(Set<LodNodeKey> active,Set<LodNodeKey> cached,long bytes,Set<LodNodeKey> ready,Map<LodNodeKey,Long> costs){
        Set<LodNodeKey> targets=active;
        if(!cached.isEmpty()){
            var all=new ObjectOpenHashSet<LodNodeKey>(active.size()+cached.size());all.addAll(active);all.addAll(cached);
            targets=Collections.unmodifiableSet(all);
        }
        // This set has one owner and is never mutated after publication. Keep
        // only its count for diagnostics, not a duplicate set of cached keys.
        int nodes=0;long resident=0;
        for(var key:ready)if(targets.contains(key)&&costs.containsKey(key)){nodes++;resident+=costs.get(key);}
        return new Retention(targets,cached.size(),bytes,nodes,resident);
    }
    private static boolean emptyAncestor(LodNodeKey key,Map<LodNodeKey,Integer> codes){
        for(;;){
            if(codes.getOrDefault(key,0)==ContentLod.EMPTY_CODE)return true;
            if(key.level()==GpuHierarchy.ROOT_LEVEL)return false;
            key=key.parent();
        }
    }
    /** Find a real resident cut, including paths whose intermediate meshes were compacted away. */
    private static long collect(LodNodeKey key,Set<LodNodeKey> ready,Map<LodNodeKey,Long> costs,
                                SubtreeCoverage coverage,SubtreeCoverage keptCoverage,
                                List<LodNodeKey> additions,long remaining){
        if(keptCoverage.covers(key))return 0;
        if(ready.contains(key)&&costs.containsKey(key)) {
            long bytes=costs.get(key);if(bytes>remaining)return -1;
            additions.add(key);return bytes;
        }
        if(!coverage.descendantsCover(key))return -1;
        if(coverage.ownerOnlyL0()&&key.level()==1){
            return collect(new LodNodeKey(0,key.x()<<1,key.y()<<1,key.z()<<1),ready,costs,coverage,keptCoverage,additions,remaining);
        }
        long total=0;
        for(var child:key.children()){
            long cost=collect(child,ready,costs,coverage,keptCoverage,additions,remaining-total);
            if(cost<0)return -1;total+=cost;
        }
        return total;
    }
}
