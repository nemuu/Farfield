package dev.farfield.lod.selection;

import dev.farfield.client.render.PersistentKeySet;
import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.*;

/** Bounded recent GPU use. This is a residency hint, never a proof of coverage or invisibility. */
public final class RecentDraws {
    // Most recently observed last; primitive timestamps (no boxed Long per observation).
    private static final long ABSENT=Long.MIN_VALUE;
    private final it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap<LodNodeKey> times;
    private final int maxLevel,limit;
    private final long keepMillis;
    private final ObjectLinkedOpenHashSet<LodNodeKey> changed=new ObjectLinkedOpenHashSet<>();
    private PersistentKeySet.Mutable snapshotSet=new PersistentKeySet.Mutable();
    private Object lifetime=new Object();
    private long version;
    private Snapshot snapshot=new Snapshot(lifetime,0,-1,Set.of(),Set.of());
    /** One bounded membership delta; no chain retaining older snapshots. */
    private static final class Snapshot extends AbstractSet<LodNodeKey> {
        final Object lifetime;final long version,previous;final Set<LodNodeKey> keys,changed;
        Snapshot(Object lifetime,long version,long previous,Set<LodNodeKey> keys,Set<LodNodeKey> changed){
            this.lifetime=lifetime;this.version=version;this.previous=previous;this.keys=keys;this.changed=changed;
        }
        @Override public int size(){return keys.size();}
        @Override public boolean contains(Object key){return keys.contains(key);}
        @Override public Iterator<LodNodeKey> iterator(){return keys.iterator();}
    }
    private void changed(LodNodeKey key){if(!changed.add(key))changed.remove(key);}
    /** False means a consumer skipped a snapshot and must reconcile membership itself. */
    static boolean changes(Set<LodNodeKey> before,Set<LodNodeKey> after,java.util.function.Consumer<LodNodeKey> action){
        if(after instanceof Snapshot next&&before instanceof Snapshot old&&next.lifetime==old.lifetime&&next.previous==old.version){
            next.changed.forEach(action);return true;
        }
        return false;
    }
    public RecentDraws(int maxLevel,int limit,long keepMillis){
        if(maxLevel<0||limit<1||keepMillis<1)throw new IllegalArgumentException();
        this.maxLevel=maxLevel;this.limit=limit;this.keepMillis=keepMillis;
        // Sized for the bound once; growing the linked table rehashed tens of thousands of keys mid-frame.
        times=new it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap<>(limit+1,.75f);times.defaultReturnValue(ABSENT);
    }
    public void observe(Collection<LodNodeKey> keys,long now){
        for(var key:keys)for(var current=key;;current=current.parent()){
            if(current.level()>maxLevel)throw new IllegalArgumentException("Level exceeds history tree");
            long previous=times.putAndMoveToLast(current,now);
            if(previous==ABSENT){changed(current);snapshotSet.add(current);}
            if(times.size()>limit)changed(pollFirst());
            // Siblings share ancestors. This timestamp already refreshed the
            // rest of this path; it need not repeat up to seven map writes.
            if(previous==now)break;
            if(current.level()==maxLevel)break;
        }
    }
    public Set<LodNodeKey> snapshot(long now){
        return snapshot(now,keepMillis);
    }
    public Set<LodNodeKey> snapshot(long now,long retentionMillis){
        long keep=Math.max(1L,retentionMillis);
        while(!times.isEmpty()&&now-times.getLong(times.firstKey())>=keep)
            changed(pollFirst());
        if(!changed.isEmpty()){
            // O(1) structural-sharing epoch bump avoids copying up to 65K entries per 250ms sample.
            var keys=snapshotSet.snapshot();
            int prevChanged=changed.size();
            var delta=Collections.unmodifiableSet(new ObjectOpenHashSet<>(changed));
            snapshot=new Snapshot(lifetime,++version,version-1,keys,delta);
            changed.clear();
            if(prevChanged>2048)changed.trim(256);
        }
        return snapshot;
    }
    private LodNodeKey pollFirst(){LodNodeKey eldest=times.firstKey();times.removeFirstLong();snapshotSet.remove(eldest);return eldest;}
    public void clear(){times.clear();changed.clear();changed.trim(256);snapshotSet=new PersistentKeySet.Mutable();lifetime=new Object();version=0;snapshot=new Snapshot(lifetime,0,-1,Set.of(),Set.of());}
    public static double priority(ScreenSpaceView view,LodNodeKey key,Set<LodNodeKey> recent){
        return priority(view,key,0,recent);
    }
    public static double priority(ScreenSpaceView view,LodNodeKey key,int errorCode,Set<LodNodeKey> recent){
        return retain(view.priority(key,errorCode),recent.contains(key));
    }
    public static double retain(double score,boolean recent){
        if(!recent)return score;
        return score>=1e12?score-1e12+1e10:score*.8;
    }
}
