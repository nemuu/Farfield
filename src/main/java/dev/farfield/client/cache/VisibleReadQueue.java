package dev.farfield.client.cache;

import java.util.*;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/** Bounded metadata lane. Re-evaluates a small rotating frontier against the latest immutable view. */
public final class VisibleReadQueue extends AbstractQueue<Runnable> {
    private record Entry(Runnable task,DoubleSupplier priority,long since) {}
    private final ArrayDeque<Entry> jobs=new ArrayDeque<>();
    private final int capacity,scanLimit;
    private final LongSupplier clock;
    private long offered,executed;
    public VisibleReadQueue(int capacity,int scanLimit){this(capacity,scanLimit,System::nanoTime);}
    VisibleReadQueue(int capacity,int scanLimit,LongSupplier clock){
        if(capacity<1||scanLimit<1)throw new IllegalArgumentException("Positive read bounds required");
        this.capacity=capacity;this.scanLimit=scanLimit;this.clock=clock;
    }
    public synchronized boolean offer(Runnable task,DoubleSupplier priority){
        if(jobs.size()>=capacity)return false;
        jobs.addLast(new Entry(Objects.requireNonNull(task),Objects.requireNonNull(priority),clock.getAsLong()));offered++;return true;
    }
    @Override public boolean offer(Runnable task){return offer(task,()->0);}
    @Override public synchronized Runnable poll(){
        if(jobs.isEmpty())return null;
        // One aged head always advances; short turns otherwise favor current screen demand.
        if(clock.getAsLong()-jobs.getFirst().since>=1_000_000_000L){executed++;return jobs.removeFirst().task;}
        Entry best=null;double rank=Double.POSITIVE_INFINITY;int limit=Math.min(scanLimit,jobs.size());
        for(int i=0;i<limit;i++){
            var next=jobs.removeFirst();double score=next.priority.getAsDouble();
            if(best==null||Double.compare(score,rank)<0){if(best!=null)jobs.addLast(best);best=next;rank=score;}
            else jobs.addLast(next);
        }
        executed++;return best.task;
    }
    @Override public synchronized Runnable peek(){return jobs.isEmpty()?null:jobs.getFirst().task;}
    @Override public synchronized int size(){return jobs.size();}
    @Override public synchronized Iterator<Runnable> iterator(){return jobs.stream().map(Entry::task).toList().iterator();}
    public synchronized Map<String,Long> stats(){return Map.of("visibleReadsQueued",(long)jobs.size(),"visibleReadsOffered",offered,"visibleReadsExecuted",executed);}
}
