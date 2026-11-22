package dev.farfield.lod.selection;

import dev.farfield.client.render.PersistentKeySet;
import dev.farfield.lod.hierarchy.LodNodeKey;
import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.*;

/** Bounded recent GPU use. This is a residency hint, never a proof of coverage or invisibility. */
public final class RecentDraws {
    // Most recently observed last; primitive packed keys and timestamps (no boxed Long or LodNodeKey traversal).
    private static final long ABSENT=Long.MIN_VALUE;
    private final Long2LongLinkedOpenHashMap timesPacked;
    private Object2LongLinkedOpenHashMap<LodNodeKey> timesOverflow;
    private final int maxLevel,limit;
    private final long keepMillis;
    private final LongOpenHashSet changedPacked=new LongOpenHashSet(256);
    private ObjectOpenHashSet<LodNodeKey> changedOverflow;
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
    private void changedPacked(long packed){if(!changedPacked.add(packed))changedPacked.remove(packed);}
    private void changedOverflow(LodNodeKey key){
        if(changedOverflow==null)changedOverflow=new ObjectOpenHashSet<>(4);
        if(!changedOverflow.add(key))changedOverflow.remove(key);
    }
    private boolean hasChanges(){return !changedPacked.isEmpty()||(changedOverflow!=null&&!changedOverflow.isEmpty());}
    /** False means a consumer skipped a snapshot and must reconcile membership itself. */
    static boolean changes(Set<LodNodeKey> before,Set<LodNodeKey> after,java.util.function.Consumer<LodNodeKey> action){
        if(after instanceof Snapshot next&&before instanceof Snapshot old&&next.lifetime==old.lifetime&&next.previous==old.version&&next.changed!=null){
            next.changed.forEach(action);return true;
        }
        return false;
    }
    public RecentDraws(int maxLevel,int limit,long keepMillis){
        if(maxLevel<0||limit<1||keepMillis<1)throw new IllegalArgumentException();
        this.maxLevel=maxLevel;this.limit=limit;this.keepMillis=keepMillis;
        // Sized for the bound once; growing the linked table rehashed tens of thousands of keys mid-frame.
        timesPacked=new Long2LongLinkedOpenHashMap(limit+1,.75f);timesPacked.defaultReturnValue(ABSENT);
    }
    private int totalSize(){return timesPacked.size()+(timesOverflow==null?0:timesOverflow.size());}
    private long putOverflow(LodNodeKey key,long now){
        if(timesOverflow==null){
            timesOverflow=new Object2LongLinkedOpenHashMap<>(16,.75f);
            timesOverflow.defaultReturnValue(ABSENT);
        }
        return timesOverflow.putAndMoveToLast(key,now);
    }
    public void observe(Collection<LodNodeKey> keys,long now){
        for(var key:keys){
            LodNodeKey fallback=null;
            long pk=key.packed();
            int level=key.level();
            if(level>maxLevel)throw new IllegalArgumentException("Level exceeds history tree");
            while(true){
                long previous;
                if(pk!=LodNodeKey.UNPACKED){
                    previous=timesPacked.putAndMoveToLast(pk,now);
                    if(previous==ABSENT){changedPacked(pk);snapshotSet.addPacked(pk);}
                }else{
                    if(fallback==null)fallback=key;
                    previous=putOverflow(fallback,now);
                    if(previous==ABSENT){changedOverflow(fallback);snapshotSet.add(fallback);}
                }
                if(totalSize()>limit)pollEldest();
                // Siblings share ancestors. This timestamp already refreshed the
                // rest of this path; it need not repeat up to seven map writes.
                if(previous==now||level==maxLevel)break;
                level++;
                if(pk!=LodNodeKey.UNPACKED){
                    long parentPk=LodNodeKey.parentPacked(pk);
                    if(parentPk!=LodNodeKey.UNPACKED){pk=parentPk;continue;}
                    fallback=LodNodeKey.unpack(pk).parent();
                    pk=LodNodeKey.UNPACKED;
                }else{
                    fallback=fallback.parent();
                    pk=fallback.packed();
                    if(pk!=LodNodeKey.UNPACKED)fallback=null;
                }
            }
        }
    }
    public Set<LodNodeKey> snapshot(long now){
        return snapshot(now,keepMillis);
    }
    public Set<LodNodeKey> snapshot(long now,long retentionMillis){
        return finishSnapshot(now,retentionMillis,true);
    }
    public Set<LodNodeKey> snapshotNoDelta(long now,long retentionMillis){
        return finishSnapshot(now,retentionMillis,false);
    }
    private Set<LodNodeKey> finishSnapshot(long now,long retentionMillis,boolean buildDelta){
        long keep=Math.max(1L,retentionMillis);
        while(!timesPacked.isEmpty()&&now-timesPacked.get(timesPacked.firstLongKey())>=keep)
            pollPacked();
        if(timesOverflow!=null){
            while(!timesOverflow.isEmpty()&&now-timesOverflow.getLong(timesOverflow.firstKey())>=keep)
                pollOverflow();
        }
        if(hasChanges()){
            // O(1) structural-sharing epoch bump avoids copying up to 65K entries per 250ms sample.
            var keys=snapshotSet.snapshot();
            Set<LodNodeKey> delta=null;
            if(buildDelta){
                int deltaCount=changedPacked.size()+(changedOverflow==null?0:changedOverflow.size());
                var deltaSet=new ObjectOpenHashSet<LodNodeKey>(Math.max(4,deltaCount));
                var it=changedPacked.iterator();
                while(it.hasNext())deltaSet.add(LodNodeKey.unpack(it.nextLong()));
                if(changedOverflow!=null)deltaSet.addAll(changedOverflow);
                delta=Collections.unmodifiableSet(deltaSet);
            }
            int prevChanged=changedPacked.size();
            long prevVersion=buildDelta?version:-2L;
            snapshot=new Snapshot(lifetime,++version,prevVersion,keys,delta);
            changedPacked.clear();
            if(prevChanged>2048)changedPacked.trim(256);
            if(changedOverflow!=null){
                if(changedOverflow.size()>256){changedOverflow.clear();changedOverflow.trim(16);}
                else changedOverflow.clear();
            }
        }
        return snapshot;
    }
    private void pollEldest(){
        if(timesOverflow==null||timesOverflow.isEmpty()){pollPacked();return;}
        if(timesPacked.isEmpty()){pollOverflow();return;}
        if(timesPacked.get(timesPacked.firstLongKey())<=timesOverflow.getLong(timesOverflow.firstKey()))pollPacked();
        else pollOverflow();
    }
    private void pollPacked(){long eldest=timesPacked.firstLongKey();timesPacked.removeFirstLong();snapshotSet.removePacked(eldest);changedPacked(eldest);}
    private void pollOverflow(){LodNodeKey eldest=timesOverflow.firstKey();timesOverflow.removeFirstLong();snapshotSet.remove(eldest);changedOverflow(eldest);}
    public void clear(){
        timesPacked.clear();
        if(timesOverflow!=null)timesOverflow.clear();
        changedPacked.clear();changedPacked.trim(256);
        if(changedOverflow!=null)changedOverflow.clear();
        snapshotSet=new PersistentKeySet.Mutable();lifetime=new Object();version=0;
        snapshot=new Snapshot(lifetime,0,-1,Set.of(),Set.of());
    }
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
