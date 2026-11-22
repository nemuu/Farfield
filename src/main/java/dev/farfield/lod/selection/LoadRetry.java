package dev.farfield.lod.selection;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.util.*;
import java.util.function.Predicate;

/** Transient failures are distinct from absent derived records. Owned by the client/session. */
public final class LoadRetry {
    private record Failure(int attempts,long at){}
    private final Map<LodNodeKey,Failure> failures=new HashMap<>();
    public void failed(LodNodeKey key,long tick){
        var previous=failures.get(key);int attempts=previous==null?1:Math.min(6,previous.attempts()+1);
        failures.put(key,new Failure(attempts,tick+Math.min(1200,100L<<(attempts-1))));
    }
    public void failedAfter(LodNodeKey key,long tick,long delayTicks){
        long delay=Math.max(1L,delayTicks);
        var previous=failures.get(key);
        int attempts=previous==null?0:previous.attempts();
        failures.put(key,new Failure(attempts,tick+delay));
    }
    public List<LodNodeKey> due(long tick){
        var ready=new ArrayList<LodNodeKey>();
        failures.replaceAll((key,value)->{
            if(value.at()>tick)return value;ready.add(key);return new Failure(value.attempts(),Long.MAX_VALUE);
        });return ready;
    }
    public void forget(LodNodeKey key){if(failures.isEmpty())return;failures.remove(key);}
    public void retain(Predicate<LodNodeKey> wanted){failures.keySet().removeIf(k->!wanted.test(k));}
    public int size(){return failures.size();}
    public void clear(){failures.clear();}
}
