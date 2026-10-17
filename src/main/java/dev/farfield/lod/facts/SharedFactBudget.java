package dev.farfield.lod.facts;

import dev.farfield.lod.selection.SnapshotBudget;
import dev.farfield.lod.selection.SnapshotLease;
import java.util.*;

/** Payload ownership shared by in-flight neighborhood consumers; page arrays are never mutated or reused. */
public final class SharedFactBudget {
    private final SnapshotBudget budget;
    private final IdentityHashMap<FactPage,Integer> references=new IdentityHashMap<>();
    private long leases;
    public SharedFactBudget(SnapshotBudget aggregate,long limit){budget=new SnapshotBudget(limit,aggregate);}
    public synchronized Lease acquire(WorldSectionFacts facts,SnapshotLease previous){
        if(!facts.paged())return null;
        Set<FactPage> unique=Collections.newSetFromMap(new IdentityHashMap<>());unique.addAll(List.of(facts.pages()));
        long payload=0,added=0;for(var page:unique){payload+=page.estimatedBytes();if(!references.containsKey(page))added+=page.estimatedBytes();}
        if(!previous.transferTo(budget,added,facts.estimatedBytes()-payload))return null;
        for(var page:unique)references.merge(page,1,Integer::sum);leases++;return new Lease(unique);
    }
    public synchronized Map<String,Long> stats(){return Map.of("sharedFactPages",(long)references.size(),"sharedFactBytes",budget.used(),"sharedFactPeakBytes",budget.peak(),"sharedFactLeases",leases);}
    public final class Lease implements AutoCloseable {
        private Set<FactPage> pages;
        private Lease(Set<FactPage> pages){this.pages=pages;}
        @Override public void close(){synchronized(SharedFactBudget.this){if(pages==null)return;
            for(var page:pages){int count=references.get(page);if(count==1){references.remove(page);budget.release(page.estimatedBytes());}else references.put(page,count-1);}
            pages=null;leases--;
        }}
    }
}
