package dev.farfield.server;

import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.function.LongPredicate;

/** Short-lived hints share ordinary transfer quotas and cannot expand the authorized source area. */
final class DetailSourceRequests {
    static final int LIMIT=64;
    private final LinkedHashMap<Long,Long> keys=new LinkedHashMap<>();
    private long last=-100;
    private long requested,accepted,rejected,throttled,duplicates,deferred,expired,blockedRotated;
    void receive(long[] requested,long tick,LongPredicate allowed){
        receive(requested,tick,allowed,key->true);
    }
    void receive(long[] requested,long tick,LongPredicate allowed,LongPredicate eligible){
        if(requested.length>LIMIT)throw new IllegalArgumentException("Too many detail sources");
        this.requested+=requested.length;
        if(tick-last<10){throttled+=requested.length;return;}last=tick;
        expire(tick);keys.keySet().removeIf(key->!allowed.test(key));
        if(requested.length==0){keys.clear();return;}
        var packet=new HashSet<Long>();
        for(long key:requested){
            if(!packet.add(key)){duplicates++;continue;}
            if(!allowed.test(key)){rejected++;continue;}
            if(keys.containsKey(key)){keys.put(key,tick+100);duplicates++;continue;}
            // Keep older runnable hints. Retry/dirty/in-flight hints must not
            // occupy every slot until periodic expiry: that can phase-lock
            // some of the client's rotating packets out of admission forever.
            // Dropping a hint never cancels a pending read or transfer; the
            // client keeps its missing-source ledger and retries unfinished work.
            if(keys.size()==LIMIT){
                for(var it=keys.keySet().iterator();it.hasNext();)if(!eligible.test(it.next())){
                    it.remove();blockedRotated++;break;
                }
                if(keys.size()==LIMIT){deferred++;continue;}
            }
            keys.put(key,tick+100);accepted++;
        }
    }
    Long next(long tick,LongPredicate eligible){
        expire(tick);
        for(long key:keys.keySet())if(eligible.test(key))return key;return null;
    }
    private void expire(long tick){int before=keys.size();keys.values().removeIf(until->tick>=until);expired+=before-keys.size();}
    int size(){return keys.size();}
    void completed(long key){keys.remove(key);}
    java.util.Map<String,Long> status(){return java.util.Map.of("requested",requested,"accepted",accepted,"outside",rejected,"rateLimited",throttled,
            "duplicates",duplicates,"capacityDeferred",deferred,"expired",expired,"blockedRotated",blockedRotated);}
}
