package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.function.Predicate;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;

/** Payload-free cost hints. The owner invalidates these with source changes and session epochs. */
public final class ResidentCostHints {
    public record Cost(long bytes,boolean empty) {}
    private final int capacity;
    private final Object2ObjectLinkedOpenHashMap<LodNodeKey,Cost> costs;
    private final NodeWindowBounds bounds=new NodeWindowBounds();
    /** Sized for its bound once: growing a linked table rehashes every entry on the render thread (tens of ms while loading). */
    public ResidentCostHints(int capacity){
        if(capacity<1)throw new IllegalArgumentException();this.capacity=capacity;
        costs=new Object2ObjectLinkedOpenHashMap<>(Math.min(capacity,1<<20)+1);
    }
    public void put(LodNodeKey key,long bytes,boolean empty){
        if(bytes<0)throw new IllegalArgumentException();costs.putAndMoveToLast(key,new Cost(bytes,empty));bounds.add(key);
        while(costs.size()>capacity)costs.removeFirst();
    }
    public Cost get(LodNodeKey key){return costs.get(key);}
    public void invalidate(LodNodeKey key){costs.remove(key);}
    public void retain(Predicate<LodNodeKey> wanted){costs.keySet().removeIf(key->!wanted.test(key));}
    public void retain(StreamingWindow window){
        if(bounds.allIncluded(window))return;
        retain(window::includes);bounds.clear();for(var key:costs.keySet())bounds.add(key);
    }
    public void clear(){costs.clear();bounds.clear();}
    public int size(){return costs.size();}
}
