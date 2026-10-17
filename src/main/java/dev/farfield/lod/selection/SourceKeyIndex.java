package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;

/** Bounded nearest-source hints. New facts never sort the entire source catalogue on the client. */
public final class SourceKeyIndex {
    private final Set<LodNodeKey> keys=new HashSet<>();
    private final LodNodeKey[] worstFirst;
    private int size;
    private StreamingWindow window;
    private Comparator<LodNodeKey> priority;
    private final NodeWindowBounds bounds=new NodeWindowBounds();
    public SourceKeyIndex(int capacity){
        if(capacity<1||capacity>StreamingWindow.MAX_KNOWN_NODES)throw new IllegalArgumentException("Invalid source hint capacity");
        worstFirst=new LodNodeKey[capacity];
    }
    public int size(){return size;}
    public boolean isEmpty(){return size==0;}
    public boolean contains(LodNodeKey key){return keys.contains(key);}
    public void clear(){Arrays.fill(worstFirst,0,size,null);keys.clear();bounds.clear();size=0;window=null;priority=null;}
    /** Window changes retain the old hints and heapify in linear time, without a full sort or extra tree. */
    public void window(StreamingWindow next){
        Objects.requireNonNull(next);if(next.equals(window))return;
        window=next;priority=next.priority();
        if(!bounds.allIncluded(next)){
            bounds.clear();int retained=0;
            for(int i=0;i<size;i++){
                var key=worstFirst[i];if(next.includes(key)){worstFirst[retained++]=key;bounds.add(key);}else keys.remove(key);
            }
            Arrays.fill(worstFirst,retained,size,null);size=retained;
        }
        for(int i=(size>>>1)-1;i>=0;i--)down(i);
    }
    public void addAll(Collection<LodNodeKey> incoming){for(var key:incoming)add(key);}
    public boolean add(LodNodeKey key){
        if(window==null||!window.includes(key)||keys.contains(key))return false;
        if(size==worstFirst.length){
            if(priority.compare(key,worstFirst[0])>=0)return false;
            keys.remove(worstFirst[0]);keys.add(key);bounds.add(key);worstFirst[0]=key;down(0);return true;
        }
        keys.add(key);bounds.add(key);int child=size++;
        while(child>0){int parent=(child-1)>>>1;if(priority.compare(worstFirst[parent],key)>=0)break;
            worstFirst[child]=worstFirst[parent];child=parent;}
        worstFirst[child]=key;return true;
    }
    private void down(int parent){
        var key=worstFirst[parent];int half=size>>>1;
        while(parent<half){int child=parent*2+1;
            if(child+1<size&&priority.compare(worstFirst[child+1],worstFirst[child])>0)child++;
            if(priority.compare(key,worstFirst[child])>=0)break;
            worstFirst[parent]=worstFirst[child];parent=child;
        }
        worstFirst[parent]=key;
    }
}
