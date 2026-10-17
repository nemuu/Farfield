package dev.farfield.client;

import dev.farfield.client.monitor.MonitorSnapshot;
import dev.farfield.lod.selection.HeapBudgetPolicy;
import java.lang.management.*;
import java.util.*;

/** Core admission state, sampled at most once a second. No monitor session or background timer. */
final class JvmMemoryPressure {
    private final HeapBudgetPolicy policy=new HeapBudgetPolicy();
    private final long heapMax=Runtime.getRuntime().maxMemory();
    private final List<com.sun.management.GarbageCollectorMXBean> collectors=new ArrayList<>();
    private final Set<String> heapPools=new HashSet<>();
    private long nextSample,requested=-1,afterGc=-1,gcEnd=-1;
    private boolean integrated=true;
    private HeapBudgetPolicy.Decision decision;
    private MonitorSnapshot.Memory snapshot=MonitorSnapshot.Memory.UNKNOWN;
    JvmMemoryPressure(long requested){
        for(var pool:ManagementFactory.getMemoryPoolMXBeans())if(pool.getType()==MemoryType.HEAP)heapPools.add(pool.getName());
        for(var gc:ManagementFactory.getGarbageCollectorMXBeans())if(gc instanceof com.sun.management.GarbageCollectorMXBean supported)collectors.add(supported);
        update(System.nanoTime(),requested,true,0,0);
    }
    void update(long now,long requested,boolean integrated,long resident,long metadata){
        if(now<nextSample&&this.requested==requested&&this.integrated==integrated)return;
        nextSample=now+HeapBudgetPolicy.SECOND;this.requested=requested;this.integrated=integrated;
        long used=Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory();
        for(var collector:collectors){
            try{
                var gc=collector.getLastGcInfo();if(gc==null||gc.getEndTime()<=gcEnd)continue;
                long bytes=0;boolean complete=true;var pools=gc.getMemoryUsageAfterGc();
                for(String name:heapPools){var usage=pools.get(name);if(usage==null){complete=false;break;}bytes+=usage.getUsed();}
                if(complete){afterGc=bytes;gcEnd=gc.getEndTime();}
            }catch(UnsupportedOperationException unavailable){/* Static headroom remains active without GC telemetry. */}
        }
        var work=TerrainWorkExecutor.memoryBudget();
        decision=policy.update(now,requested,heapMax,used,afterGc,gcEnd,integrated,resident,work.used(),work.limit());
        TerrainWorkExecutor.setPressure(!decision.optionalAllowed());
        snapshot=new MonitorSnapshot.Memory(used,heapMax,afterGc,requested,decision.residentLimit(),decision.baseLimit(),
                work.used(),work.limit(),metadata,decision.reason());
    }
    long residentLimit(){return decision.residentLimit();}
    boolean optionalAllowed(){return decision.optionalAllowed();}
    MonitorSnapshot.Memory snapshot(){return snapshot;}
    void reset(){policy.reset();nextSample=0;TerrainWorkExecutor.setPressure(false);}
}
