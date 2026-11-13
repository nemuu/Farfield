package dev.farfield.lod.selection;

import java.util.concurrent.ConcurrentHashMap;

/** Only admitted source revisions are tracked; later source commits revoke stale CPU work. */
public final class ActiveRebuilds<K> {
    private final ConcurrentHashMap<K,Long> versions=new ConcurrentHashMap<>();
    public void admit(K key,long revision){versions.put(key,revision);}
    private final java.util.concurrent.atomic.AtomicLong preemptions=new java.util.concurrent.atomic.AtomicLong();
    /** The I/O owner validates the incoming stamp. Same revisions coalesce; a freshly read revision supersedes old work. */
    public boolean tryAdmit(K key,long revision){
        for(;;){
            Long previous=versions.putIfAbsent(key,revision);
            if(previous==null)return true;
            if(previous.longValue()==revision)return false;
            if(versions.replace(key,previous,revision)){preemptions.incrementAndGet();return true;}
        }
    }
    public long preemptions(){return preemptions.get();}
    /** No rebuild of this key is admitted at all. */
    public boolean idle(K key){return !versions.containsKey(key);}
    public boolean current(K key,long revision){return Long.valueOf(revision).equals(versions.get(key));}
    public void invalidate(Iterable<K> keys){for(var key:keys)versions.remove(key);}
    public void complete(K key,long revision){versions.remove(key,revision);}
    public int size(){return versions.size();}
}
