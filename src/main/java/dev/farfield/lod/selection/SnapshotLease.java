package dev.farfield.lod.selection;

/** One transferable reservation across asynchronous stages; release is idempotent. */
public final class SnapshotLease implements AutoCloseable {
    private SnapshotBudget budget;
    private long bytes;
    private boolean closed;
    private SnapshotLease(SnapshotBudget budget,long bytes) { this.budget=budget;this.bytes=bytes; }
    public static SnapshotLease tryAcquire(SnapshotBudget budget,long bytes) {
        if(bytes<0||bytes>budget.limit()||!budget.tryAcquire(bytes))return null;
        return new SnapshotLease(budget,bytes);
    }
    public synchronized boolean resize(long next) {
        if(closed||next<0||next>budget.limit())return false;
        if(next>bytes&&!budget.tryAcquire(next-bytes))return false;
        if(next<bytes)budget.release(bytes-next);
        bytes=next;return true;
    }
    /** Move a whole stage reservation atomically under the same aggregate owner. Failed moves retain ownership. */
    public synchronized boolean resizeIn(SnapshotBudget target,long next){
        if(closed||next<0||next>target.limit())return false;
        if(target==budget)return resize(next);
        if(!budget.transferTo(target,bytes,next))return false;budget=target;bytes=next;return true;
    }
    public synchronized long bytes() { return bytes; }
    /** Atomically transfers payload ownership to a shared-page owner under the same aggregate cap. */
    public synchronized boolean transferTo(SnapshotBudget target,long acquired,long retained){
        if(closed||retained<0||retained>bytes)return false;
        if(!budget.transferTo(target,bytes-retained,acquired))return false;bytes=retained;return true;
    }
    @Override public synchronized void close() {
        if(closed)return;closed=true;budget.release(bytes);bytes=0;
    }
}
