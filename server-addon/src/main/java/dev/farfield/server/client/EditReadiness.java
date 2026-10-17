package dev.farfield.server.client;

import java.util.Map;
import java.util.Set;
import java.util.function.LongPredicate;

/** A blocked/native-priority edit must not repeatedly interrupt another column's height recovery. */
final class EditReadiness {
    private long checkedTick=Long.MIN_VALUE;
    private boolean ready;
    void invalidate(){checkedTick=Long.MIN_VALUE;}
    boolean any(long tick,Set<Long> edits,Map<Long,Long> retry,LongPredicate eligible){
        if(checkedTick==tick)return ready;
        checkedTick=tick;ready=false;
        for(Long key:edits){
            if(retry.getOrDefault(key,0L)>tick)continue;
            if(eligible.test(key)){ready=true;break;}
            // Match admission's native-priority backoff, without dropping the deferred edit.
            retry.put(key,tick+100);
        }
        return ready;
    }
    boolean lastReady(){return ready;}
}
