package dev.farfield.client;

import dev.farfield.diagnostics.PerformanceMetrics;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Dependency-ready CPU work only. Callers keep ownership when admission fails. */
public final class BoundedCpuExecutor implements AutoCloseable {
    public enum Kind { TERRAIN, PROJECTION, MESH, ENCODE }
    private record Job(Kind kind,int priority,long enqueued,long order,Runnable task) {}
    private static final long DEFAULT_RETIRE_IDLE_NANOS=10_000_000_000L;
    private static final Kind[] KINDS=Kind.values();
    private final ArrayDeque<Job>[][] buckets=createBuckets();
    private final int[] active=new int[KINDS.length],waiting=new int[KINDS.length];
    private final int[] limits,capacities;
    private final int maxWorkers,minDedicated;
    private final long retireIdleNanos;
    private final Set<Thread> liveWorkers=new HashSet<>();
    /** Low OS priority lets the render and server threads preempt background builds (opt-out via farfield.normalWorkerPriority). */
    private static final int WORKER_PRIORITY = Boolean.getBoolean("farfield.lowWorkerPriority")
            ? Thread.MIN_PRIORITY
            : (Boolean.getBoolean("farfield.normalWorkerPriority") ? Thread.NORM_PRIORITY - 1 : Thread.MIN_PRIORITY + 1);
    private final ReentrantLock lock=new ReentrantLock();
    private final Condition workAvailable=lock.newCondition();
    private int activeLimit,dedicatedTarget,dedicatedWorkers,activeDedicated,sleepingDedicated,activeBorrowed,totalQueued;
    private boolean closed,borrowedWakeEnabled;
    private volatile boolean borrowableHint;
    private long sequence,nextWorkerId;
    private final long agingNanos;

    @SuppressWarnings("unchecked")
    private static ArrayDeque<Job>[][] createBuckets(){
        var out=new ArrayDeque[KINDS.length][4];
        for(int k=0;k<KINDS.length;k++)for(int p=0;p<4;p++)out[k][p]=new ArrayDeque<>(16);
        return out;
    }

    public BoundedCpuExecutor(int threads,int[] limits,int[] capacities,long agingNanos) {
        this(threads,limits,capacities,agingNanos,DEFAULT_RETIRE_IDLE_NANOS);
    }
    BoundedCpuExecutor(int threads,int[] limits,int[] capacities,long agingNanos,long retireIdleNanos) {
        if(threads<1||limits.length!=active.length||capacities.length!=active.length||agingNanos<1||retireIdleNanos<1)
            throw new IllegalArgumentException("Invalid CPU service limits");
        this.limits=limits.clone();this.capacities=capacities.clone();this.agingNanos=agingNanos;
        this.retireIdleNanos=retireIdleNanos;
        for(int i=0;i<limits.length;i++)if(limits[i]<1||capacities[i]<1)throw new IllegalArgumentException("Empty CPU service");
        this.maxWorkers=threads;
        this.minDedicated=Math.min(threads,2);
        this.activeLimit=threads;
        this.dedicatedTarget=threads;
        for(int i=0;i<threads;i++)spawnDedicatedWorkerLocked();
    }
    private void spawnDedicatedWorkerLocked(){
        var thread=new Thread(this::work,"FarField build CPU "+(nextWorkerId++));
        thread.setDaemon(true);thread.setPriority(WORKER_PRIORITY);
        liveWorkers.add(thread);dedicatedWorkers++;
        thread.start();
    }
    private boolean retireCurrentWorkerLocked(){
        if(!liveWorkers.remove(Thread.currentThread()))return false;
        dedicatedWorkers--;
        if(liveWorkers.isEmpty())workAvailable.signalAll();
        return true;
    }
    private static boolean isBorrowable(Kind kind){return kind!=Kind.ENCODE;}
    private static boolean holdBuilds(){return Boolean.getBoolean("farfield.holdBuilds");}
    private int totalActiveLocked(){int total=0;for(int count:active)total+=count;return total;}
    private boolean hasEligibleLocked(boolean hold){
        if(totalQueued==0||hold||totalActiveLocked()>=activeLimit)return false;
        for(int k=0;k<KINDS.length;k++)if(waiting[k]>0&&active[k]<limits[k])return true;
        return false;
    }
    private boolean hasBorrowableLocked(boolean hold){
        if(closed||totalQueued==0||hold||totalActiveLocked()>=activeLimit)return false;
        for(int k=0;k<KINDS.length;k++)if(waiting[k]>0&&active[k]<limits[k]&&isBorrowable(KINDS[k]))return true;
        return false;
    }
    private void refreshBorrowableHintLocked(boolean hold){borrowableHint=hasBorrowableLocked(hold);}
    private Job pollJobLocked(boolean borrowedOnly,boolean hold){
        if(totalQueued==0||totalActiveLocked()>=activeLimit||hold)return null;
        ArrayDeque<Job> bestBucket=null;long best=Long.MAX_VALUE,oldest=Long.MAX_VALUE,now=System.nanoTime();
        for(int k=0;k<KINDS.length;k++){
            if(waiting[k]==0||active[k]>=limits[k])continue;
            if(borrowedOnly&&!isBorrowable(KINDS[k]))continue;
            ArrayDeque<Job>[] pBuckets=buckets[k];
            for(int p=0;p<4;p++){
                Job job=pBuckets[p].peekFirst();
                if(job==null)continue;
                long rank=job.priority-(now-job.enqueued)/agingNanos;
                if(rank<best||rank==best&&job.order<oldest){best=rank;oldest=job.order;bestBucket=pBuckets[p];}
            }
        }
        if(bestBucket==null)return null;
        totalQueued--;
        return bestBucket.pollFirst();
    }
    private boolean dispatchOneWaiterLocked(boolean hold){
        if(!hasEligibleLocked(hold))return false;
        if(activeDedicated<dedicatedTarget){
            if(sleepingDedicated>0){workAvailable.signal();return false;}
            if(dedicatedWorkers<dedicatedTarget){spawnDedicatedWorkerLocked();return false;}
        }
        // Once the target dedicated concurrency is occupied, prefer idle Sodium borrowers over waking excess dedicated threads.
        if(borrowedWakeEnabled&&hasBorrowableLocked(hold))return true;
        if(sleepingDedicated>0){workAvailable.signal();return false;}
        return false;
    }
    public boolean tryExecute(Kind kind,int priority,Runnable task) {
        return tryExecuteWithHeadroom(kind,priority,0,task);
    }
    /** Enqueues only when at least {@code minRemainingCapacity} queue slots remain free after admission. */
    public boolean tryExecuteWithHeadroom(Kind kind,int priority,int minRemainingCapacity,Runnable task) {
        Objects.requireNonNull(kind);Objects.requireNonNull(task);
        if(priority<0||priority>3)throw new IllegalArgumentException("Invalid build priority");
        if(minRemainingCapacity<0)throw new IllegalArgumentException("Invalid headroom");
        int k=kind.ordinal();
        boolean wakeBorrower=false,holdRaw=holdBuilds();
        lock.lock();
        try {
            if(closed||capacities[k]-waiting[k]<=minRemainingCapacity)return false;
            boolean hold=holdRaw;
            buckets[k][priority].addLast(new Job(kind,priority,System.nanoTime(),sequence++,task));
            waiting[k]++;totalQueued++;
            refreshBorrowableHintLocked(hold);
            if(active[k]<limits[k]&&totalActiveLocked()<activeLimit&&!hold){
                wakeBorrower=dispatchOneWaiterLocked(hold);
            }else if(totalQueued==1&&hold){
                if(sleepingDedicated>0)workAvailable.signal();
                else if(dedicatedWorkers<dedicatedTarget)spawnDedicatedWorkerLocked();
            }
        }finally{lock.unlock();}
        if(wakeBorrower)wakeBorrowerOrFallback();
        return true;
    }
    private Job take()throws InterruptedException {
        boolean wakeBorrower=false;
        lock.lock();
        try {
            for(;;) {
                boolean hold=!closed&&holdBuilds();
                Job job=pollJobLocked(false,hold);
                if(job!=null){
                    waiting[job.kind.ordinal()]--;active[job.kind.ordinal()]++;
                    activeDedicated++;
                    refreshBorrowableHintLocked(hold);
                    wakeBorrower=dispatchOneWaiterLocked(hold);
                    return job;
                }
                if(closed&&totalQueued==0){retireCurrentWorkerLocked();refreshBorrowableHintLocked(false);return null;}
                if(totalQueued>0&&hold){
                    sleepingDedicated++;
                    try{workAvailable.awaitNanos(50_000_000L);}finally{sleepingDedicated--;}
                    continue;
                }
                if(dedicatedWorkers>dedicatedTarget){
                    sleepingDedicated++;
                    long remaining;
                    try{remaining=workAvailable.awaitNanos(Math.min(retireIdleNanos,1_000_000_000L));}finally{sleepingDedicated--;}
                    if(remaining<=0&&dedicatedWorkers>dedicatedTarget&&!hasEligibleLocked(hold)){
                        retireCurrentWorkerLocked();
                        return null;
                    }
                    continue;
                }
                sleepingDedicated++;
                try{workAvailable.await();}finally{sleepingDedicated--;}
            }
        }finally{
            lock.unlock();
            if(wakeBorrower)wakeBorrowerOrFallback();
        }
    }
    private void work() {
        try {
            Job job;
            while((job=take())!=null) {
                PerformanceMetrics.end(PerformanceMetrics.Stage.CPU_QUEUE_WAIT,job.enqueued);
                try{job.task.run();}
                catch(Throwable error){Thread.currentThread().getUncaughtExceptionHandler().uncaughtException(Thread.currentThread(),error);}
                finally{
                    boolean wakeBorrower=false,holdRaw=holdBuilds();
                    lock.lock();
                    try{
                        boolean hold=!closed&&holdRaw;
                        activeDedicated--;
                        active[job.kind.ordinal()]--;
                        refreshBorrowableHintLocked(hold);
                        if(closed&&totalQueued==0)workAvailable.signalAll();
                        else wakeBorrower=dispatchOneWaiterLocked(hold);
                    }finally{lock.unlock();}
                    if(wakeBorrower)wakeBorrowerOrFallback();
                }
                job=null; // Do not retain the previous task's snapshots while take() waits.
            }
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
        finally{
            lock.lock();
            try{retireCurrentWorkerLocked();}finally{lock.unlock();}
        }
    }
    /** Runs at most one borrowable short task on a calling Sodium worker thread. */
    public boolean tryRunOneBorrowedJob() {
        Job job=null;
        boolean wakeMoreBorrowers=false,holdRaw=holdBuilds();
        lock.lock();
        try{
            if(closed)return false;
            boolean hold=holdRaw;
            job=pollJobLocked(true,hold);
            if(job==null)return false;
            waiting[job.kind.ordinal()]--;active[job.kind.ordinal()]++;activeBorrowed++;
            refreshBorrowableHintLocked(hold);
            wakeMoreBorrowers=dispatchOneWaiterLocked(hold);
        }finally{lock.unlock();}
        if(wakeMoreBorrowers)wakeBorrowerOrFallback();
        PerformanceMetrics.end(PerformanceMetrics.Stage.CPU_QUEUE_WAIT,job.enqueued);
        try{job.task.run();}
        catch(Throwable error){Thread.currentThread().getUncaughtExceptionHandler().uncaughtException(Thread.currentThread(),error);}
        finally{
            boolean wakeNext=false,holdRawAfter=holdBuilds();
            lock.lock();
            try{
                boolean holdAfter=!closed&&holdRawAfter;
                active[job.kind.ordinal()]--;activeBorrowed--;
                refreshBorrowableHintLocked(holdAfter);
                if(closed&&(totalQueued==0||activeBorrowed==0))workAvailable.signalAll();
                if(!closed)wakeNext=dispatchOneWaiterLocked(holdAfter);
            }finally{lock.unlock();}
            if(wakeNext)wakeBorrowerOrFallback();
        }
        return true;
    }
    private void wakeBorrowerOrFallback(){
        if(SodiumBorrowBridge.wakeAnyBorrower())return;
        lock.lock();
        try{
            boolean hold=!closed&&holdBuilds();
            if(!closed&&sleepingDedicated>0&&hasEligibleLocked(hold))workAvailable.signal();
        }finally{lock.unlock();}
    }
    /** Lock-free check safe after pushing a waiter node (must never block or touch AQS). */
    public boolean hasBorrowableWork(){return borrowableHint;}
    public void setBorrowedCapacity(int borrowed){
        boolean wakeBorrower=false,holdRaw=holdBuilds();
        lock.lock();
        try{
            boolean hold=!closed&&holdRaw;
            borrowedWakeEnabled=borrowed>0;
            refreshBorrowableHintLocked(hold);
            int nextTarget=Math.clamp(maxWorkers-Math.max(0,borrowed),minDedicated,maxWorkers);
            if(nextTarget==dedicatedTarget)return;
            dedicatedTarget=nextTarget;
            if(nextTarget>dedicatedWorkers&&hasEligibleLocked(hold)){
                wakeBorrower=dispatchOneWaiterLocked(hold);
            }else if(nextTarget<dedicatedWorkers){
                workAvailable.signalAll();
            }
        }finally{lock.unlock();}
        if(wakeBorrower)wakeBorrowerOrFallback();
    }
    public int dedicatedWorkers(){lock.lock();try{return dedicatedWorkers;}finally{lock.unlock();}}
    public int dedicatedTarget(){lock.lock();try{return dedicatedTarget;}finally{lock.unlock();}}
    public int active(Kind kind){lock.lock();try{return active[kind.ordinal()];}finally{lock.unlock();}}
    /** Existing tasks finish; age-based selection still gives every admitted class progress. */
    public void setActiveLimit(int limit){
        boolean wakeBorrower=false,holdRaw=holdBuilds();
        lock.lock();
        try{
            boolean hold=!closed&&holdRaw;
            int previous=activeLimit;
            activeLimit=Math.clamp(limit,1,maxWorkers);
            refreshBorrowableHintLocked(hold);
            if(activeLimit>previous&&hasEligibleLocked(hold)){
                if(activeLimit-previous==1)wakeBorrower=dispatchOneWaiterLocked(hold);
                else{
                    if(sleepingDedicated>0)workAvailable.signalAll();
                    while(dedicatedWorkers<dedicatedTarget&&totalActiveLocked()+sleepingDedicated<activeLimit&&hasEligibleLocked(hold)){
                        spawnDedicatedWorkerLocked();
                    }
                    wakeBorrower=borrowedWakeEnabled&&hasBorrowableLocked(hold)&&dedicatedWorkers>=dedicatedTarget;
                }
            }
        }finally{lock.unlock();}
        if(wakeBorrower)wakeBorrowerOrFallback();
    }
    public int activeLimit(){lock.lock();try{return activeLimit;}finally{lock.unlock();}}
    /** Read existing scheduler counters; queued work is deliberately excluded. */
    public int activeTasks(){lock.lock();try{return totalActiveLocked();}finally{lock.unlock();}}
    public int queued(Kind kind){lock.lock();try{return waiting[kind.ordinal()];}finally{lock.unlock();}}
    public int remaining(Kind kind){lock.lock();try{return closed?0:capacities[kind.ordinal()]-waiting[kind.ordinal()];}finally{lock.unlock();}}
    public boolean idle(){lock.lock();try{return totalQueued==0&&totalActiveLocked()==0;}finally{lock.unlock();}}
    public long oldestQueuedNanos(){
        lock.lock();
        try{
            if(totalQueued==0)return 0L;
            long oldest=0L,now=System.nanoTime();
            for(int k=0;k<KINDS.length;k++){
                if(waiting[k]==0)continue;
                for(int p=0;p<4;p++){Job head=buckets[k][p].peekFirst();if(head!=null)oldest=Math.max(oldest,now-head.enqueued);}
            }
            return oldest;
        }finally{lock.unlock();}
    }
    @Override public void close(){lock.lock();try{closed=true;borrowableHint=false;workAvailable.signalAll();}finally{lock.unlock();}}
    public boolean awaitTermination(long timeout,TimeUnit unit)throws InterruptedException {
        long deadline=System.nanoTime()+unit.toNanos(timeout);
        for(;;){
            List<Thread> snapshot;
            lock.lock();
            try{
                while(liveWorkers.isEmpty()&&activeBorrowed>0){
                    long remaining=deadline-System.nanoTime();
                    if(remaining<=0)return false;
                    workAvailable.awaitNanos(remaining);
                }
                if(liveWorkers.isEmpty())return true;
                snapshot=new ArrayList<>(liveWorkers);
            }finally{lock.unlock();}
            for(Thread thread:snapshot){
                long remaining=deadline-System.nanoTime();
                if(remaining<=0)return activeWorkersAndBorrowed()==0;
                thread.join(Math.max(1,TimeUnit.NANOSECONDS.toMillis(remaining)));
                if(thread.isAlive())return false;
            }
        }
    }
    private int activeWorkersAndBorrowed(){lock.lock();try{return liveWorkers.size()+activeBorrowed;}finally{lock.unlock();}}
}
