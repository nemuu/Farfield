package dev.farfield.client.cache;

import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Bounded, process-unique guards for session-local remote assembly reuse. Not proof of stored facts. */
public final class RemoteColumnEpochs {
    private static final AtomicLong NEXT=new AtomicLong();
    private final LinkedHashMap<Long,Long> epochs=new LinkedHashMap<>(16,.75f,true);
    private final int limit;
    public RemoteColumnEpochs(){this(32768);}
    RemoteColumnEpochs(int limit){if(limit<1)throw new IllegalArgumentException("Positive limit required");this.limit=limit;}
    private static long key(int x,int z){return (x&0xffffffffL)|((long)z<<32);}
    public synchronized long current(int x,int z){
        long key=key(x,z);var epoch=epochs.get(key);if(epoch!=null)return epoch;
        long next=NEXT.incrementAndGet();epochs.put(key,next);
        if(epochs.size()>limit)epochs.pollFirstEntry();
        return next;
    }
    public synchronized void invalidate(int x,int z){epochs.remove(key(x,z));}
}
