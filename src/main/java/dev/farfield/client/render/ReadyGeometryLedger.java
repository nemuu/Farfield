package dev.farfield.client.render;

import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.*;
import java.util.*;

/** Worker-owned exact accounting. Ordinary plans touch changed nodes and the active cut only. */
final class ReadyGeometryLedger {
    private SceneSet<LodNodeKey> observed=SceneSet.empty(),eligible=SceneSet.empty();
    private final Map<LodNodeKey,Long> charged=new HashMap<>();
    private final Set<LodNodeKey> empty=new HashSet<>();
    private HierarchySelector.Index index=new HierarchySelector.Index(Set.of(),GpuHierarchy.ROOT_LEVEL);
    private long bytes,eligibleBytes;
    private int unknown;
    private Set<LodNodeKey> active=Set.of();
    private SceneSet<LodNodeKey> retained=SceneSet.empty();
    private long activeReadyBytes,activeEligibleBytes;
    private int activeReadyNodes,activeEligibleNodes;

    void update(Set<LodNodeKey> ready,Map<LodNodeKey,Long> costs,Map<LodNodeKey,Integer> codes,
                Set<LodNodeKey> costChanges,Set<LodNodeKey> codeChanges){
        var next=SceneSet.copyOf(ready);
        next.changesFrom(observed,(key,present)->{
            if(present){index.add(key);charge(key,costs.get(key),true);}
            else{removeEligible(key);charge(key,null,false);index.remove(key);}
        });
        // Reconcile changed costs even when GPU membership did not change.
        for(var key:costChanges)if(next.contains(key)){
            Long before=charged.get(key),after=costs.get(key);
            if(!Objects.equals(before,after)){
                removeEligible(key);charge(key,after,true);
            }
        }
        for(var key:codeChanges){
            boolean was=empty.contains(key),now=codes.getOrDefault(key,0)==ContentLod.EMPTY_CODE;
            if(was!=now){if(now)empty.add(key);else empty.remove(key);index.forEachAvailableUnder(key,this::refreshEligible);}
        }
        next.changesFrom(observed,(key,present)->{if(present)refreshEligible(key);});
        for(var key:costChanges)if(next.contains(key))refreshEligible(key);
        observed=next;
    }
    private void charge(LodNodeKey key,Long value,boolean present){
        boolean had=charged.containsKey(key),selected=active.contains(key);Long before=charged.get(key);
        if(had){if(before==null)unknown--;else{bytes-=before;if(selected){activeReadyBytes-=before;activeReadyNodes--;}}}
        if(present){charged.put(key,value);if(value==null)unknown++;else{bytes+=value;if(selected){activeReadyBytes+=value;activeReadyNodes++;}}}
        else charged.remove(key);
    }
    private void removeEligible(LodNodeKey key){
        if(eligible.contains(key)){
            eligible=eligible.without(key);long cost=charged.get(key);eligibleBytes-=cost;
            if(active.contains(key)){activeEligibleBytes-=cost;activeEligibleNodes--;}
            else retained=retained.without(key);
        }
    }
    private void refreshEligible(LodNodeKey key){
        boolean allowed=key.level()<GpuHierarchy.ROOT_LEVEL&&charged.get(key)!=null;
        for(var parent=key;allowed&&parent.level()<GpuHierarchy.ROOT_LEVEL;){parent=parent.parent();allowed=!empty.contains(parent);}
        if(allowed&&!eligible.contains(key)){
            eligible=eligible.with(key);long cost=charged.get(key);eligibleBytes+=cost;retained=retained.with(key);
            if(active.contains(key)){activeEligibleBytes+=cost;activeEligibleNodes++;}
        }
        else if(!allowed)removeEligible(key);
    }
    private void active(Set<LodNodeKey> next){
        if(next==active)return;
        java.util.function.BiConsumer<LodNodeKey,Boolean> change=(key,present)->{
            int direction=present?1:-1;Long cost=charged.get(key);
            if(cost!=null){activeReadyBytes+=direction*cost;activeReadyNodes+=direction;}
            if(eligible.contains(key)){activeEligibleBytes+=direction*cost;activeEligibleNodes+=direction;}
            if(present)retained=retained.with(key);else if(!eligible.contains(key))retained=retained.without(key);
        };
        if(next instanceof IncrementalSet<LodNodeKey> snapshot)snapshot.changesFrom(active,change);
        else if(next instanceof SceneSet<LodNodeKey> snapshot)snapshot.changesFrom(SceneSet.copyOf(active),change);
        else{
            for(var key:active)if(!next.contains(key))change.accept(key,false);
            for(var key:next)if(!active.contains(key))change.accept(key,true);
        }
        active=next;
    }
    long bytes(){return bytes;}
    boolean needsSpace(dev.farfield.lod.selection.RefinementPlanner.Plan plan,long budget){
        active(plan.targets());long pending=plan.bytes()-activeReadyBytes;
        return bytes>budget-Math.max(0,pending);
    }
    /** Null delegates pressure and unknown-cost cases to the exact coverage-aware planner. */
    GeometryCachePlan.Retention retain(Set<LodNodeKey> active,long budget){
        active(active);
        if(unknown!=0||bytes>budget)return null;
        return new GeometryCachePlan.Retention(retained,eligible.size()-activeEligibleNodes,eligibleBytes-activeEligibleBytes,
                eligible.size()+activeReadyNodes-activeEligibleNodes,eligibleBytes+activeReadyBytes-activeEligibleBytes);
    }
    void clear(){observed=eligible=retained=SceneSet.empty();active=Set.of();charged.clear();empty.clear();index=new HierarchySelector.Index(Set.of(),GpuHierarchy.ROOT_LEVEL);bytes=eligibleBytes=activeReadyBytes=activeEligibleBytes=0;unknown=activeReadyNodes=activeEligibleNodes=0;}
}
