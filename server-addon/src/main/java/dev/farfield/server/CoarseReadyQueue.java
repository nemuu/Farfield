package dev.farfield.server;

import java.util.LinkedHashMap;
import java.util.function.Predicate;

/** Completed-source reminders (two by default); encoded payloads remain in the bounded source cache. */
final class CoarseReadyQueue {
    static final int CAPACITY=2;
    private final int capacity;
    private final LinkedHashMap<CoarseOrder.Key,Integer> ready=new LinkedHashMap<>();
    CoarseReadyQueue(){this(CAPACITY);}
    CoarseReadyQueue(int capacity){if(capacity<1)throw new IllegalArgumentException("Positive capacity required");this.capacity=capacity;}
    void offer(CoarseOrder.Key key,int bytes){
        if(bytes<=0)throw new IllegalArgumentException("Missing source size");
        if(!ready.containsKey(key)&&ready.size()==capacity)throw new IllegalStateException("Coarse source admission overflow");
        ready.put(key,bytes);
    }
    CoarseOrder.Key poll(Predicate<CoarseOrder.Key> eligible){
        for(var it=ready.keySet().iterator();it.hasNext();){var key=it.next();if(eligible.test(key)){it.remove();return key;}}
        return null;
    }
    boolean canStart(int pending){return pending+ready.size()<capacity;}
    int waitingBytes(){return ready.isEmpty()?0:ready.firstEntry().getValue();}
    void removeIf(Predicate<CoarseOrder.Key> remove){ready.keySet().removeIf(remove);}
    void clear(){ready.clear();}
}
