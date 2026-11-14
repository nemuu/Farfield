package dev.farfield.diagnostics;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Opt-in (-Dfarfield.displayTrace=true): where a section's newest data spends its time on the way to the screen.
 * One in eight L0 sections (by key hash) is traced. OFFER, the section's data handed to the client pipeline, starts
 * a trace (again on newer data); every later stage keeps its latest time; GPU_READY closes the trace and records the
 * gap between each pair of consecutive recorded stages, plus the whole OFFER to GPU_READY span. Marking never changes
 * scheduling, and with the switch off every call returns at once.
 */
public final class DisplayTrace {
    public enum Stage {
        /** Data accepted into the capture buffer (local copy or remote core). */ OFFER,
        /** Core encoded off-thread, waiting for the owner. */ ENCODED,
        /** Owner starts committing the core batch. */ COMMIT_START,
        /** Core durable in source storage. */ COMMITTED,
        /** Live scheduler decided the view (complete, partial or after its timeout) and queued it. */ DECIDED,
        /** Live view handed to an assembly worker. */ DISPATCHED,
        /** Storage-path rebuild handed to an assembly worker after its source read. */ STORAGE_READ,
        /** Bake started on a worker. */ BAKE_START,
        /** Bake finished on the worker. */ BAKED,
        /** Bake result reached the client thread. */ CLIENT_BAKED,
        /** Mesh finished on a mesh worker. */ MESHED,
        /** Mesh installed as a resident on the client thread. */ RESIDENT,
        /** Geometry admitted to the GPU scene. */ GPU_READY }
    public static final boolean ENABLED=Boolean.getBoolean("farfield.displayTrace");
    private static final Stage[] STAGES=Stage.values();
    private static final int MAX_OPEN=1<<16,SAMPLES=4096;
    private static final ConcurrentHashMap<LodNodeKey,AtomicLongArray> OPEN=new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String,Gap> GAPS=new ConcurrentHashMap<>();
    private DisplayTrace() {}

    private static boolean traced(LodNodeKey key){return key.level()==0&&(key.hashCode()&7)==0;}
    public static void offer(LodNodeKey key){
        if(SectionTimeline.ENABLED)SectionTimeline.mark(key,Stage.OFFER);
        if(!ENABLED||key==null||!traced(key))return;
        if(OPEN.size()>=MAX_OPEN&&!OPEN.containsKey(key))return;
        var times=new AtomicLongArray(STAGES.length+1);times.set(Stage.OFFER.ordinal(),System.nanoTime());OPEN.put(key,times);
    }
    public static void mark(LodNodeKey key,Stage stage){
        if(SectionTimeline.ENABLED)SectionTimeline.mark(key,stage);
        if(!ENABLED||key==null||!traced(key))return;
        var times=OPEN.get(key);if(times!=null)times.set(stage.ordinal(),System.nanoTime());
    }
    /** As mark(); also tags the trace as on screen and LOD-drawn at this decision (the last decision wins). */
    public static void mark(LodNodeKey key,Stage stage,boolean visible){
        if(SectionTimeline.ENABLED)SectionTimeline.mark(key,stage);
        if(!ENABLED||key==null||!traced(key))return;
        var times=OPEN.get(key);if(times==null)return;
        times.set(stage.ordinal(),System.nanoTime());times.set(STAGES.length,visible?1:2);
    }
    public static void markAll(Collection<LodNodeKey> keys,Stage stage){if(ENABLED||SectionTimeline.ENABLED)for(var key:keys)mark(key,stage);}
    /** Closes the trace: each recorded stage is measured from the latest earlier recorded stage. */
    public static void gpuReady(LodNodeKey key){
        if(SectionTimeline.ENABLED)SectionTimeline.mark(key,Stage.GPU_READY);
        if(!ENABLED||key==null||!traced(key))return;
        var times=OPEN.remove(key);if(times==null)return;
        times.set(Stage.GPU_READY.ordinal(),System.nanoTime());
        long tag=times.get(STAGES.length);String group=tag==1?"visible ":tag==2?"hidden ":"undecided ";
        int previous=Stage.OFFER.ordinal();long previousTime=times.get(previous);
        for(int i=previous+1;i<STAGES.length;i++){
            long at=times.get(i);if(at==0)continue;
            // A stage recorded before its predecessor belongs to an older pass of the same section: skip it.
            if(at<previousTime)continue;
            gap(group+STAGES[previous].name()+">"+STAGES[i].name()).add(at-previousTime);
            previous=i;previousTime=at;
        }
        gap(group+"OFFER>GPU_READY(total)").add(times.get(Stage.GPU_READY.ordinal())-times.get(Stage.OFFER.ordinal()));
    }
    private static Gap gap(String name){return GAPS.computeIfAbsent(name,ignored->new Gap());}
    /** Per gap: count, mean, p50, p90 and p99 in milliseconds over the latest samples. */
    public static Map<String,Object> summary(){
        var result=new TreeMap<String,Object>();
        if(!ENABLED)return result;
        for(var entry:GAPS.entrySet()){
            var stats=entry.getValue().stats();
            for(var stat:stats.entrySet())result.put(entry.getKey()+"."+stat.getKey(),stat.getValue());
        }
        result.put("open",(long)OPEN.size());
        return result;
    }
    private static final class Gap {
        private final long[] ring=new long[SAMPLES];private int next;private long count,sumNanos;
        synchronized void add(long nanos){ring[next]=nanos;next=(next+1)%SAMPLES;count++;sumNanos+=nanos;}
        synchronized Map<String,Object> stats(){
            int n=(int)Math.min(count,SAMPLES);var values=Arrays.copyOf(ring,n);Arrays.sort(values);
            var out=new LinkedHashMap<String,Object>();
            out.put("count",count);out.put("meanMs",count==0?0.0:sumNanos/1e6/count);
            out.put("p50Ms",n==0?0.0:values[n/2]/1e6);out.put("p90Ms",n==0?0.0:values[Math.min(n-1,n*9/10)]/1e6);
            out.put("p99Ms",n==0?0.0:values[Math.min(n-1,n*99/100)]/1e6);
            return out;
        }
    }
}
