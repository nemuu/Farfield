package dev.farfield.lod.selection;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;

/** Quiet-period merging with a fixed deadline; saturation admits work rather than dropping it. */
public final class RefreshWindow<K> {
    private record Deadline(long first,long due) {}
    private final Map<K,Deadline> pending=new HashMap<>();
    private final int capacity;
    private final long quiet,maxWait;
    private long requests,merged;
    public RefreshWindow(int capacity,long quiet,long maxWait){
        if(capacity<1||quiet<0||maxWait<quiet)throw new IllegalArgumentException("Invalid refresh window");
        this.capacity=capacity;this.quiet=quiet;this.maxWait=maxWait;
    }
    public long changed(K key,long tick){
        requests++;var old=pending.get(key);
        if(old==null&&pending.size()>=capacity)return tick;
        long first=old==null?tick:old.first;
        if(old!=null)merged++;
        long due=Math.min(first+maxWait,tick+quiet);pending.put(key,new Deadline(first,due));return due;
    }
    public boolean ready(K key,long tick){var entry=pending.get(key);return entry==null||tick>=entry.due;}
    public void remove(K key){pending.remove(key);}
    public void removeIf(Predicate<K> filter){pending.keySet().removeIf(filter);}
    public Object[] keysArray(){return pending.keySet().toArray();}
    public void clear(){pending.clear();requests=merged=0;}
    public int size(){return pending.size();}public long requests(){return requests;}public long merged(){return merged;}
}
