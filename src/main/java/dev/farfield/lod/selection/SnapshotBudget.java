package dev.farfield.lod.selection;

/** Logical owned bytes. Optional parent enforces one aggregate cap across CPU services. */
public final class SnapshotBudget {
    private final long limit;
    private final SnapshotBudget parent;
    private final Object lock;
    private long used,peak;
    public SnapshotBudget(long limit){this(limit,null);}
    public SnapshotBudget(long limit,SnapshotBudget parent){if(limit<=0||parent!=null&&limit>parent.limit)throw new IllegalArgumentException("Invalid snapshot limit");this.limit=limit;this.parent=parent;this.lock=parent==null?new Object():parent.lock;}
    public boolean tryAcquire(long bytes){synchronized(lock){
        if(bytes<0||bytes>limit)throw new IllegalArgumentException("Snapshot exceeds bounded batch size");
        if(bytes>limit-used||parent!=null&&!parent.tryAcquire(bytes))return false;used+=bytes;peak=Math.max(peak,used);return true;
    }}
    public void acquire(long bytes)throws InterruptedException{synchronized(lock){
        if(parent!=null)throw new IllegalStateException("Shared service budgets require nonblocking admission");
        while(!tryAcquire(bytes))lock.wait();
    }}
    public void release(long bytes){synchronized(lock){if(bytes<0||bytes>used)throw new IllegalStateException("Invalid snapshot release");used-=bytes;if(parent!=null)parent.release(bytes);lock.notifyAll();}}
    boolean transferTo(SnapshotBudget target,long release,long acquire){synchronized(lock){
        if(lock!=target.lock||release<0||release>used||acquire<0||acquire>target.limit)return false;
        release(release);if(target.tryAcquire(acquire))return true;
        if(!tryAcquire(release))throw new IllegalStateException("Atomic budget rollback failed");return false;
    }}
    public long used(){synchronized(lock){return used;}}
    public long peak(){synchronized(lock){return peak;}}
    public long limit(){return limit;}
}
