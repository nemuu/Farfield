package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.BitSet;
import java.util.Collections;
import java.util.Map;

/** Bounded scheduling hints from committed centers. Missing hints never assert missing or empty source. */
public final class SourceSurfaceHints {
    private final int capacity;
    private final Long2ObjectLinkedOpenHashMap<BitSet> columns=new Long2ObjectLinkedOpenHashMap<>();
    private Map<Long,Integer> published=Map.of();
    private boolean dirty;
    public SourceSurfaceHints(int capacity){if(capacity<1)throw new IllegalArgumentException();this.capacity=capacity;}
    private static long column(LodNodeKey key){return (long)key.x()<<32|key.z()&0xffffffffL;}
    public boolean update(LodNodeKey key,boolean occupied){
        if(key.level()!=0||key.y()< -128||key.y()>=256)throw new IllegalArgumentException("Invalid native source layer");
        long column=column(key);var bits=columns.getAndMoveToLast(column);int before=bits==null?-1:bits.length();
        if(bits==null){if(!occupied)return false;bits=new BitSet();columns.put(column,bits);}
        bits.set(key.y()+128,occupied);int after=bits.length();if(bits.isEmpty())columns.remove(column);
        boolean changed=before!=after;
        while(columns.size()>capacity){columns.removeFirst();changed=true;}
        dirty|=changed;return changed;
    }
    public Map<Long,Integer> snapshot(){
        if(!dirty)return published;
        // Packed X/Z longs have severely clustered Long.hashCode values near the
        // origin. Map.copyOf uses linear probing without a long-key mixer, making
        // both snapshot construction and reads quadratic for ordinary square views.
        var copy=new Long2IntOpenHashMap(columns.size());
        for(var iterator=columns.long2ObjectEntrySet().fastIterator();iterator.hasNext();){
            var entry=iterator.next();copy.put(entry.getLongKey(),entry.getValue().length()-129);
        }
        // The JDK wrapper also protects Map.Entry.setValue, not just the map's mutators.
        published=Collections.unmodifiableMap(copy);dirty=false;return published;
    }
    public static boolean preferred(Map<Long,Integer> hints,LodNodeKey key,int cameraY){
        if(key.level()!=0)return false;
        var top=hints.get(column(key));return top!=null&&cameraY>=top-1&&key.y()>=top-1&&key.y()<=top;
    }
}
