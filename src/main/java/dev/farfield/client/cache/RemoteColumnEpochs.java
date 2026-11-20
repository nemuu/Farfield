package dev.farfield.client.cache;

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Bounded, process-unique guards for session-local remote assembly reuse. Not proof of stored facts. */
public final class RemoteColumnEpochs {
    private static final AtomicLong NEXT=new AtomicLong();
    private final Long2LongLinkedOpenHashMap epochs=new Long2LongLinkedOpenHashMap(64,.75f);
    private final int limit;
    public RemoteColumnEpochs(){this(32768);}
    RemoteColumnEpochs(int limit){
        if(limit<1)throw new IllegalArgumentException("Positive limit required");
        this.limit=limit;
        epochs.defaultReturnValue(0L);
    }
    private static long key(int x,int z){return (x&0xffffffffL)|((long)z<<32);}
    public synchronized long current(int x,int z){
        long key=key(x,z);
        long epoch=epochs.getAndMoveToLast(key);
        if(epoch!=0L)return epoch;
        long next=NEXT.incrementAndGet();
        epochs.putAndMoveToLast(key,next);
        if(epochs.size()>limit)epochs.removeFirstLong();
        return next;
    }
    public synchronized void invalidate(int x,int z){epochs.remove(key(x,z));}
}
