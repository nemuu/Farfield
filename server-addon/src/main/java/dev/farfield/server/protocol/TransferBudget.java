package dev.farfield.server.protocol;

/** Byte and slot ownership survives cancellation until the last I/O holder releases its lease. */
public final class TransferBudget {
    /**
     * SLOTS is the default native window; a fast-supply server may advertise up to MAX_SLOTS. A slot is held from the
     * server's cache read until the client has written its own copy (~0.3 s per column), so 16 slots capped the stream
     * near 50 columns per second, below the generation rate.
     */
    public static final int SLOTS=4,MAX_SLOTS=64,PLAYER_BYTES=8*1024*1024,GLOBAL_BYTES=64*1024*1024;
    public static final class Pool {
        private final long limit;private long used,peak;
        public Pool(long limit){if(limit<1)throw new IllegalArgumentException();this.limit=limit;}
        public synchronized long used(){return used;}
        public synchronized long peak(){return peak;}
    }
    private final Pool pool;private final int slots;private final long limit;
    private int count,peakCount;private long bytes,peakBytes;
    public TransferBudget(Pool pool,int slots,long limit){if(slots<1||limit<1)throw new IllegalArgumentException();this.pool=pool;this.slots=slots;this.limit=limit;}
    public Lease acquire(long size){synchronized(pool){
        if(size<1||size>limit||count>=slots||size>limit-bytes||size>pool.limit-pool.used)return null;
        count++;bytes+=size;pool.used+=size;peakCount=Math.max(peakCount,count);peakBytes=Math.max(peakBytes,bytes);pool.peak=Math.max(pool.peak,pool.used);
        return new Lease(size);
    }}
    public int count(){synchronized(pool){return count;}}
    public long bytes(){synchronized(pool){return bytes;}}
    public int peakCount(){synchronized(pool){return peakCount;}}
    public long peakBytes(){synchronized(pool){return peakBytes;}}
    public final class Lease implements AutoCloseable {
        private final long size;private int references=1;
        private Lease(long size){this.size=size;}
        public Lease retain(){synchronized(pool){if(references==0)throw new IllegalStateException("Released transfer");references++;return this;}}
        public void close(){synchronized(pool){
            if(references==0)throw new IllegalStateException("Transfer released twice");
            if(--references==0){count--;bytes-=size;pool.used-=size;}
        }}
    }
}
