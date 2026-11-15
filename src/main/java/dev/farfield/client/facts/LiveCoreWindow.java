package dev.farfield.client.facts;

import dev.farfield.lod.facts.CoreSectionSource;
import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.LinkedHashMap;

/**
 * Recently committed native cores, keyed by section and tagged with their stored revision. Cores are immutable,
 * so readers share them without copies. Byte-bounded with least-recently-used eviction; an evicted core is
 * simply read from storage again. Owned by the serial I/O owner.
 */
public final class LiveCoreWindow {
    /** {@code core} is null for a presence entry (farfield.idSource: content is in the ID store); {@code air} is then the core's known-air proof. */
    public record Entry(long revision,CoreSectionSource core,long bytes,boolean air) {}
    private final LinkedHashMap<LodNodeKey,Entry> entries=new LinkedHashMap<>(1024,.75f,true);
    private final long limit;
    private long bytes,evictions;
    public LiveCoreWindow(long limit){
        if(limit<1)throw new IllegalArgumentException("Positive window budget required");
        this.limit=limit;
    }
    public void put(LodNodeKey key,long revision,CoreSectionSource core){
        if(revision<1)throw new IllegalArgumentException("Committed cores have a positive revision");
        long size=Math.max(1,core.estimatedBytes());
        var previous=entries.remove(key);if(previous!=null)bytes-=previous.bytes();
        if(size>limit)return;
        entries.put(key,new Entry(revision,core,size,false));bytes+=size;
        var it=entries.entrySet().iterator();
        while(bytes>limit&&it.hasNext()){var oldest=it.next();bytes-=oldest.getValue().bytes();it.remove();evictions++;}
    }
    /** A presence entry: revision and known-air proof only, no core (a few dozen bytes instead of the core's). */
    public void putPresence(LodNodeKey key,long revision,boolean air){
        if(revision<1)throw new IllegalArgumentException("Committed cores have a positive revision");
        var previous=entries.remove(key);if(previous!=null)bytes-=previous.bytes();
        entries.put(key,new Entry(revision,null,PRESENCE_BYTES,air));bytes+=PRESENCE_BYTES;
        var it=entries.entrySet().iterator();
        while(bytes>limit&&it.hasNext()){var oldest=it.next();bytes-=oldest.getValue().bytes();it.remove();evictions++;}
    }
    private static final long PRESENCE_BYTES=48;
    public Entry get(LodNodeKey key){return entries.get(key);}
    /** Presence check that does not refresh recency. */
    public boolean contains(LodNodeKey key){return entries.containsKey(key);}
    public void remove(LodNodeKey key){var old=entries.remove(key);if(old!=null)bytes-=old.bytes();}
    public void clear(){entries.clear();bytes=0;}
    public long bytes(){return bytes;}
    public int size(){return entries.size();}
    public long evictions(){return evictions;}
    public long limit(){return limit;}
}
