package dev.farfield.diagnostics;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Opt-in (-Dfarfield.timeline=true) first-occurrence times of pipeline events per node. Read-only:
 * marking never changes scheduling. Without a filter only L0 nodes are recorded. -Dfarfield.timeline.keys=file
 * limits recording to the L0 nodes on its "x,y,z[,...]" lines and all of their ancestors.
 */
public final class TargetTimeline {
    public enum Event { FACT_INDEXED, REBUILD_QUEUED, REBUILD_ADMITTED, FACTS_READ, ASSEMBLED, BAKE_STARTED, BAKED, COMMITTED,
        DISK_KNOWN, PRELOAD_STREAMING, GPU_REQUESTED, LOAD_REQUESTED, CPU_RESIDENT, PLANNED, GPU_READY }
    private static final Event[] EVENTS=Event.values();
    private static final int MAX_KEYS=1<<17;
    private static final long ORIGIN=System.nanoTime();
    private static volatile boolean enabled=Boolean.getBoolean("farfield.timeline");
    private static volatile Set<LodNodeKey> filter=loadFilter(System.getProperty("farfield.timeline.keys"));
    private static final ConcurrentHashMap<LodNodeKey,AtomicLongArray> FIRST=new ConcurrentHashMap<>();
    private TargetTimeline() {}

    public static boolean enabled(){return enabled;}
    public static void mark(LodNodeKey key,Event event){
        if(!enabled||key==null)return;
        var filterKeys=filter;if(filterKeys==null?key.level()!=0:!filterKeys.contains(key))return;
        var times=FIRST.get(key);
        if(times==null){if(FIRST.size()>=MAX_KEYS)return;times=FIRST.computeIfAbsent(key,ignored->new AtomicLongArray(EVENTS.length));}
        // Stored relative to class load plus one, so zero always means "not seen".
        times.compareAndSet(event.ordinal(),0,System.nanoTime()-ORIGIN+1);
    }
    public static void markAll(Collection<LodNodeKey> keys,Event event){if(enabled)for(var key:keys)mark(key,event);}

    /** JSON with absolute anchors so callers can align times with other traces. */
    public static void write(Path file)throws IOException{
        if(!enabled)return;
        long nowNanos=System.nanoTime()-ORIGIN+1,nowEpochMillis=System.currentTimeMillis();
        var out=new StringBuilder(64+FIRST.size()*96);
        out.append("{\"nowNanos\":").append(nowNanos).append(",\"nowEpochMillis\":").append(nowEpochMillis).append(",\"events\":[");
        for(int i=0;i<EVENTS.length;i++){if(i>0)out.append(',');out.append('"').append(EVENTS[i].name()).append('"');}
        out.append("],\"keys\":[");boolean first=true;
        for(var entry:FIRST.entrySet()){
            if(!first)out.append(',');first=false;var key=entry.getKey();var times=entry.getValue();
            out.append('[').append(key.level()).append(',').append(key.x()).append(',').append(key.y()).append(',').append(key.z());
            for(int i=0;i<EVENTS.length;i++)out.append(',').append(times.get(i));
            out.append(']');
        }
        out.append("]}");
        Files.writeString(file,out,StandardCharsets.UTF_8);
    }
    static void configureForTest(boolean on,Set<LodNodeKey> keys){enabled=on;filter=keys;FIRST.clear();}
    static long firstNanos(LodNodeKey key,Event event){var times=FIRST.get(key);return times==null?0:times.get(event.ordinal());}

    private static Set<LodNodeKey> loadFilter(String source){
        if(source==null||source.isBlank())return null;
        try{
            var keys=new HashSet<LodNodeKey>();
            for(String line:Files.readAllLines(Path.of(source))){
                var parts=line.split(",");if(parts.length<3)continue;
                var key=new LodNodeKey(0,Integer.parseInt(parts[0].trim()),Integer.parseInt(parts[1].trim()),Integer.parseInt(parts[2].trim()));
                for(;;key=key.parent()){keys.add(key);if(key.level()==dev.farfield.lod.hierarchy.HierarchyStorage.DEFAULT_MAX_LEVEL)break;}
            }
            return Set.copyOf(keys);
        }catch(IOException|RuntimeException invalid){
            throw new IllegalArgumentException("Invalid farfield.timeline.keys file: "+source,invalid);
        }
    }
}
