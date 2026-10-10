package dev.farfield.lod.selection;

/** Logical immutable snapshot bytes. Client callers never block; only the serial I/O worker waits. */
public final class SnapshotBudget {
    private final long limit;
    private long used;
    public SnapshotBudget(long limit){if(limit<=0)throw new IllegalArgumentException("Invalid snapshot limit");this.limit=limit;}
    public synchronized boolean tryAcquire(long bytes){
        if(bytes<0||bytes>limit)throw new IllegalArgumentException("Snapshot exceeds bounded batch size");
        if(bytes>limit-used)return false;used+=bytes;return true;
    }
    public synchronized void acquire(long bytes)throws InterruptedException{
        while(!tryAcquire(bytes))wait();
    }
    public synchronized void release(long bytes){if(bytes<0||bytes>used)throw new IllegalStateException("Invalid snapshot release");used-=bytes;notifyAll();}
    public synchronized long used(){return used;}
    public long limit(){return limit;}
}
