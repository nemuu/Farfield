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

    void update(Set<LodNodeKey> ready,Map<LodNodeKey,Long> costs,Map<LodNodeKey,Integer> codes,
                Set<LodNodeKey> costChanges,Set<LodNodeKey> codeChanges){
        var next=SceneSet.copyOf(ready);
        next.changesFrom(observed,(key,present)->{
            if(present){index.add(key);Long value=costs.get(key);charged.put(key,value);
                if(value==null)unknown++;else bytes+=value;
            }else{
                removeEligible(key);Long value=charged.remove(key);
                if(value==null)unknown--;else bytes-=value;index.remove(key);
            }
        });
        // Reconcile changed costs even when GPU membership did not change.
        for(var key:costChanges)if(next.contains(key)){
            Long before=charged.get(key),after=costs.get(key);
            if(!Objects.equals(before,after)){
                removeEligible(key);if(before==null)unknown--;else bytes-=before;
                charged.put(key,after);if(after==null)unknown++;else bytes+=after;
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
    private void removeEligible(LodNodeKey key){
        if(eligible.contains(key)){eligible=eligible.without(key);eligibleBytes-=charged.get(key);}
    }
    private void refreshEligible(LodNodeKey key){
        boolean allowed=key.level()<GpuHierarchy.ROOT_LEVEL&&charged.get(key)!=null;
        for(var parent=key;allowed&&parent.level()<GpuHierarchy.ROOT_LEVEL;){parent=parent.parent();allowed=!empty.contains(parent);}
        if(allowed&&!eligible.contains(key)){eligible=eligible.with(key);eligibleBytes+=charged.get(key);}
        else if(!allowed)removeEligible(key);
    }
    long bytes(){return bytes;}
    boolean needsSpace(dev.farfield.lod.selection.RefinementPlanner.Plan plan,long budget){
        long pending=plan.bytes();for(var key:plan.targets()){Long cost=charged.get(key);if(cost!=null)pending-=cost;}
        return bytes>budget-Math.max(0,pending);
    }
    /** Null delegates pressure and unknown-cost cases to the exact coverage-aware planner. */
    GeometryCachePlan.Retention retain(Set<LodNodeKey> active,long budget){
        if(unknown!=0||bytes>budget)return null;
        var targets=eligible;long cachedBytes=eligibleBytes,residentBytes=eligibleBytes;int cached=eligible.size(),residents=eligible.size();
        for(var key:active){
            if(eligible.contains(key)){cached--;cachedBytes-=charged.get(key);}
            else{targets=targets.with(key);Long cost=charged.get(key);if(cost!=null){residents++;residentBytes+=cost;}}
        }
        return new GeometryCachePlan.Retention(targets,cached,cachedBytes,residents,residentBytes);
    }
    void clear(){observed=eligible=SceneSet.empty();charged.clear();empty.clear();index=new HierarchySelector.Index(Set.of(),GpuHierarchy.ROOT_LEVEL);bytes=eligibleBytes=0;unknown=0;}
}
