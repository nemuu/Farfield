package dev.farfield.client;

import dev.farfield.diagnostics.PerformanceMetrics;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Dependency-ready CPU work only. Callers keep ownership when admission fails. */
public final class BoundedCpuExecutor implements AutoCloseable {
    public enum Kind { TERRAIN, PROJECTION, MESH, ENCODE }
    private record Job(Kind kind,int priority,long enqueued,long order,Runnable task) {}
    private final ArrayList<Job> queued=new ArrayList<>();
    private final int[] active=new int[Kind.values().length],waiting=new int[Kind.values().length];
    private final int[] limits,capacities;
    private final Thread[] workers;
    /** Lowest OS priority lets the render and server threads preempt background builds (farfield.lowWorkerPriority, default off). */
    private static final int WORKER_PRIORITY=Boolean.getBoolean("farfield.lowWorkerPriority")?Thread.MIN_PRIORITY:Thread.NORM_PRIORITY-1;
    private int activeLimit;
    private boolean closed;
    private long sequence;
    private final long agingNanos;

    public BoundedCpuExecutor(int threads,int[] limits,int[] capacities,long agingNanos) {
        if(threads<1||limits.length!=active.length||capacities.length!=active.length||agingNanos<1)
            throw new IllegalArgumentException("Invalid CPU service limits");
        this.limits=limits.clone();this.capacities=capacities.clone();this.agingNanos=agingNanos;
        for(int i=0;i<limits.length;i++)if(limits[i]<1||capacities[i]<1)throw new IllegalArgumentException("Empty CPU service");
        workers=new Thread[threads];
        activeLimit=threads;
        for(int i=0;i<threads;i++) {
            workers[i]=new Thread(this::work,"FarField build CPU "+i);
            workers[i].setDaemon(true);workers[i].setPriority(WORKER_PRIORITY);workers[i].start();
        }
    }
    public synchronized boolean tryExecute(Kind kind,int priority,Runnable task) {
        Objects.requireNonNull(kind);Objects.requireNonNull(task);
        if(priority<0||priority>3)throw new IllegalArgumentException("Invalid build priority");
        int k=kind.ordinal();if(closed||waiting[k]>=capacities[k])return false;
        queued.add(new Job(kind,priority,System.nanoTime(),sequence++,task));waiting[k]++;notifyAll();return true;
    }
    private synchronized Job take()throws InterruptedException {
        for(;;) {
            int selected=-1;long best=Long.MAX_VALUE,oldest=Long.MAX_VALUE,now=System.nanoTime();
            int running=0;for(int count:active)running+=count;
            for(int i=0;running<activeLimit&&!Boolean.getBoolean("farfield.holdBuilds")&&i<queued.size();i++) {
                Job job=queued.get(i);if(active[job.kind.ordinal()]>=limits[job.kind.ordinal()])continue;
                long rank=job.priority-(now-job.enqueued)/agingNanos;
                if(rank<best||rank==best&&job.order<oldest){best=rank;oldest=job.order;selected=i;}
            }
            if(selected>=0){Job job=queued.remove(selected);waiting[job.kind.ordinal()]--;active[job.kind.ordinal()]++;return job;}
            if(closed&&queued.isEmpty())return null;
            // farfield.holdBuilds (diagnostic, read live): start no new builds, to separate background CPU contention
            // from render-thread cost in one run. Running jobs finish; queued ones wait.
            if(selected<0&&!queued.isEmpty()&&Boolean.getBoolean("farfield.holdBuilds")){wait(50);continue;}
            wait();
        }
    }
    private void work() {
        try {
            Job job;
            while((job=take())!=null) {
                PerformanceMetrics.end(PerformanceMetrics.Stage.CPU_QUEUE_WAIT,job.enqueued);
                try{job.task.run();}
                catch(Throwable error){Thread.currentThread().getUncaughtExceptionHandler().uncaughtException(Thread.currentThread(),error);}
                finally{synchronized(this){active[job.kind.ordinal()]--;notifyAll();}}
                job=null; // Do not retain the previous task's snapshots while take() waits.
            }
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
    }
    public synchronized int active(Kind kind){return active[kind.ordinal()];}
    /** Existing tasks finish; age-based selection still gives every admitted class progress. */
    public synchronized void setActiveLimit(int limit){activeLimit=Math.clamp(limit,1,workers.length);notifyAll();}
    public synchronized int activeLimit(){return activeLimit;}
    /** Read existing scheduler counters; queued work is deliberately excluded. */
    public synchronized int activeTasks(){int total=0;for(int count:active)total+=count;return total;}
    public synchronized int queued(Kind kind){return waiting[kind.ordinal()];}
    public synchronized int remaining(Kind kind){return closed?0:capacities[kind.ordinal()]-waiting[kind.ordinal()];}
    public synchronized boolean idle(){return queued.isEmpty()&&Arrays.stream(active).allMatch(count->count==0);}
    public synchronized long oldestQueuedNanos(){long oldest=0,now=System.nanoTime();for(var job:queued)oldest=Math.max(oldest,now-job.enqueued);return oldest;}
    @Override public synchronized void close(){closed=true;notifyAll();}
    public boolean awaitTermination(long timeout,TimeUnit unit)throws InterruptedException {
        long deadline=System.nanoTime()+unit.toNanos(timeout);
        for(Thread thread:workers){long remaining=deadline-System.nanoTime();if(remaining<=0)return Arrays.stream(workers).noneMatch(Thread::isAlive);thread.join(Math.max(1,TimeUnit.NANOSECONDS.toMillis(remaining)));if(thread.isAlive())return false;}
        return true;
    }
}
