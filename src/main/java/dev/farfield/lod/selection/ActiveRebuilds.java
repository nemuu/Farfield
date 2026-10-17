package dev.farfield.lod.selection;

import java.util.concurrent.ConcurrentHashMap;

/** Only admitted source revisions are tracked; later source commits revoke stale CPU work. */
public final class ActiveRebuilds<K> {
    private final ConcurrentHashMap<K,Long> versions=new ConcurrentHashMap<>();
    public void admit(K key,long revision){versions.put(key,revision);}
    public boolean current(K key,long revision){return Long.valueOf(revision).equals(versions.get(key));}
    public void invalidate(Iterable<K> keys){for(var key:keys)versions.remove(key);}
    public void complete(K key,long revision){versions.remove(key,revision);}
    public int size(){return versions.size();}
}
