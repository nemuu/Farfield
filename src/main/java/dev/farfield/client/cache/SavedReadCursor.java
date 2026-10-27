package dev.farfield.client.cache;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.function.Predicate;

/** Bounded startup demand hints. Taking a key never asserts source, mesh or GPU readiness. */
public final class SavedReadCursor {
    private final int capacity;
    private final ArrayDeque<LodNodeKey> pending=new ArrayDeque<>();
    private final Set<LodNodeKey> queued=new HashSet<>();
    private int total;private long offered,retried,turns;
    public SavedReadCursor(int capacity){if(capacity<1)throw new IllegalArgumentException();this.capacity=capacity;}
    public void reset(Collection<LodNodeKey> keys){
        var unique=new LinkedHashSet<>(keys);if(unique.size()>capacity)throw new IllegalArgumentException("Saved read hints exceed capacity");
        clear();pending.addAll(unique);queued.addAll(unique);total=unique.size();
    }
    public List<LodNodeKey> take(int limit,int scanLimit,Predicate<LodNodeKey> done,Predicate<LodNodeKey> eligible){
        if(limit<0||scanLimit<0)throw new IllegalArgumentException();
        var result=new ArrayList<LodNodeKey>();int scan=Math.min(scanLimit,pending.size());
        while(scan-->0&&result.size()<limit){
            var key=pending.removeFirst();queued.remove(key);
            if(done.test(key))continue;
            if(eligible.test(key)){result.add(key);offered++;}
            else{pending.addLast(key);queued.add(key);}
        }
        return result;
    }
    /** Seven current-view turns and one unrestricted turn; view changes require no whole-set sort. */
    public List<LodNodeKey> take(int limit,int scanLimit,Predicate<LodNodeKey> done,Predicate<LodNodeKey> eligible,Predicate<LodNodeKey> preferred){
        if(limit==0||pending.isEmpty())return take(limit,scanLimit,done,eligible);
        boolean background=(turns++&7)==7;
        return take(limit,scanLimit,done,key->eligible.test(key)&&(background||preferred.test(key)));
    }
    /** A scanned candidate that did not acquire a load slot still needs its own later turn. */
    public void retry(Collection<LodNodeKey> keys){for(var key:keys)if(!queued.contains(key)&&queued.size()<capacity){pending.addLast(key);queued.add(key);retried++;}}
    public boolean isEmpty(){return pending.isEmpty();}
    public int remaining(){return pending.size();}
    public int total(){return total;}
    public long offered(){return offered;}
    public long retried(){return retried;}
    public void clear(){pending.clear();queued.clear();total=0;offered=retried=turns=0;}
}
