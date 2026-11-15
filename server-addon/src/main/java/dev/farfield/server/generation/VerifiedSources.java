package dev.farfield.server.generation;

import dev.farfield.server.protocol.VersionedColumn;
import java.util.*;

/** Small validation receipts outlive compressed-byte eviction. Online and sweep working sets are isolated. */
public final class VerifiedSources<K> {
    public record Stamp(long revision,String hash){}
    private final int onlineLimit,sweepLimit;
    private final LinkedHashMap<K,Stamp> online=new LinkedHashMap<>(16,.75f,true),sweep=new LinkedHashMap<>(16,.75f,true);
    public VerifiedSources(int onlineLimit,int sweepLimit){if(onlineLimit<1||sweepLimit<1)throw new IllegalArgumentException();this.onlineLimit=onlineLimit;this.sweepLimit=sweepLimit;}
    public Stamp get(K key){var value=online.get(key);if(value!=null)return value;value=sweep.remove(key);if(value!=null){online.put(key,value);trim(online,onlineLimit);}return value;}
    public void put(K key,VersionedColumn value,boolean requested){
        var stamp=new Stamp(value.revision(),value.data().hash());
        if(requested||online.containsKey(key)){sweep.remove(key);online.put(key,stamp);trim(online,onlineLimit);}
        else{sweep.put(key,stamp);trim(sweep,sweepLimit);}
    }
    /** Membership without promoting a sweep receipt. */
    public boolean contains(K key){return online.containsKey(key)||sweep.containsKey(key);}
    public boolean current(K key,Stamp value){return online.get(key)==value||sweep.get(key)==value;}
    public void remove(K key){online.remove(key);sweep.remove(key);}
    public void clear(){online.clear();sweep.clear();}
    public int size(){return online.size()+sweep.size();}
    private static <K>void trim(LinkedHashMap<K,Stamp> values,int limit){while(values.size()>limit)values.pollFirstEntry();}
}
