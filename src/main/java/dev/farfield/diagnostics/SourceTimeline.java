package dev.farfield.diagnostics;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;

/** Bounded I/O-owner trace. A stale source stamp must never inherit a newer edit's start time. */
public final class SourceTimeline {
    public enum Stage { INPUT_READY, BAKE_STARTED, BAKED, CPU_READY, GPU_READY, SELECTED }
    private record Entry(long stamp,Receipt receipt) {}
    /** Shared by every mesh and submitted slot for this source stamp; no payload ownership. */
    public static final class Receipt {
        private final long accepted;
        private boolean selected;
        private final long[] stages=new long[Stage.values().length];
        public synchronized void mark(Stage stage){if(stages[stage.ordinal()]==0)stages[stage.ordinal()]=System.nanoTime();}
        synchronized Map<String,Long> snapshot(){var result=new LinkedHashMap<String,Long>();result.put("accepted",accepted);for(var stage:Stage.values())result.put(stage.name(),stages[stage.ordinal()]);return result;}
        private Receipt(long accepted){this.accepted=accepted;}
        public long acceptedNanos(){return accepted;}
        public synchronized long select(long frameStarted){
            if(selected||frameStarted<accepted)return -1;selected=true;stages[Stage.SELECTED.ordinal()]=Math.max(frameStarted,System.nanoTime());return frameStarted-accepted;
        }
    }
    private final LinkedHashMap<LodNodeKey,Entry> entries=new LinkedHashMap<>();
    private final int capacity;
    public SourceTimeline(int capacity){if(capacity<1)throw new IllegalArgumentException();this.capacity=capacity;}
    public synchronized void accepted(LodNodeKey key,long stamp,long time){
        entries.remove(key);entries.put(key,new Entry(stamp,new Receipt(time)));
        while(entries.size()>capacity)entries.remove(entries.keySet().iterator().next());
    }
    public synchronized Receipt receipt(LodNodeKey key,long stamp){var e=entries.get(key);return e==null||e.stamp!=stamp?null:e.receipt;}
    public void mark(LodNodeKey key,long stamp,Stage stage){var r=receipt(key,stamp);if(r!=null)r.mark(stage);}
    /** Only the current revision of each requested key; receipts retained by old meshes cannot contaminate it. */
    public synchronized List<Map<String,Object>> snapshot(Collection<LodNodeKey> keys){var result=new ArrayList<Map<String,Object>>();for(var key:keys){var e=entries.get(key);if(e!=null)result.add(Map.of("key",List.of(key.level(),key.x(),key.y(),key.z()),"stamp",e.stamp,"stages",e.receipt.snapshot()));}return List.copyOf(result);}
    public long start(LodNodeKey key,long stamp){var r=receipt(key,stamp);return r==null?0:r.accepted;}
    public synchronized int size(){return entries.size();}
}
