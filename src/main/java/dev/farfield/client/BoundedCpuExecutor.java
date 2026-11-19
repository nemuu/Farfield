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
    private final ArrayList<Job> queued=new ArrayList<>();
    private final int[] active=new int[Kind.values().length],waiting=new int[Kind.values().length];
    private final int[] limits,capacities;
    private final int maxWorkers,minDedicated;
    private final long retireIdleNanos;
    private final Set<Thread> liveWorkers=new HashSet<>();
    /** Lowest OS priority lets the render and server threads preempt background builds (farfield.lowWorkerPriority, default off). */
    private static final int WORKER_PRIORITY=Boolean.getBoolean("farfield.lowWorkerPriority")?Thread.MIN_PRIORITY:Thread.NORM_PRIORITY-1;
    private final ReentrantLock lock=new ReentrantLock();
    private final Condition workAvailable=lock.newCondition();
    private int activeLimit,dedicatedTarget,dedicatedWorkers,activeDedicated,sleepingDedicated;
    private boolean closed,borrowedWakeEnabled;
    private volatile boolean borrowableHint;
    private long sequence,nextWorkerId;
    private final long agingNanos;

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
    private int totalActiveLocked(){int total=0;for(int count:active)total+=count;return total;}
    private boolean hasEligibleLocked(){
        if(queued.isEmpty()||Boolean.getBoolean("farfield.holdBuilds")||totalActiveLocked()>=activeLimit)return false;
        for(int i=0;i<queued.size();i++)if(active[queued.get(i).kind.ordinal()]<limits[queued.get(i).kind.ordinal()])return true;
        return false;
    }
    private boolean hasBorrowableLocked(){
        if(closed||queued.isEmpty()||Boolean.getBoolean("farfield.holdBuilds")||totalActiveLocked()>=activeLimit)return false;
        for(int i=0;i<queued.size();i++){
            var job=queued.get(i);
            if(isBorrowable(job.kind)&&active[job.kind.ordinal()]<limits[job.kind.ordinal()])return true;
        }
        return false;
    }
    private void refreshBorrowableHintLocked(){borrowableHint=hasBorrowableLocked();}
    private int selectJobLocked(boolean borrowedOnly){
        int selected=-1;long best=Long.MAX_VALUE,oldest=Long.MAX_VALUE,now=System.nanoTime();
        if(totalActiveLocked()>=activeLimit||Boolean.getBoolean("farfield.holdBuilds"))return -1;
        for(int i=0;i<queued.size();i++){
            Job job=queued.get(i);
            if(borrowedOnly&&!isBorrowable(job.kind))continue;
            if(active[job.kind.ordinal()]>=limits[job.kind.ordinal()])continue;
            long rank=job.priority-(now-job.enqueued)/agingNanos;
            if(rank<best||rank==best&&job.order<oldest){best=rank;oldest=job.order;selected=i;}
        }
        return selected;
    }
    private boolean dispatchOneWaiterLocked(){
        if(!hasEligibleLocked())return false;
        if(activeDedicated<dedicatedTarget){
            if(sleepingDedicated>0){workAvailable.signal();return false;}
            if(dedicatedWorkers<dedicatedTarget){spawnDedicatedWorkerLocked();return false;}
        }
        // Once the target dedicated concurrency is occupied, prefer idle Sodium borrowers over waking excess dedicated threads.
        if(borrowedWakeEnabled&&hasBorrowableLocked())return true;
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
        boolean wakeBorrower=false;
        lock.lock();
        try {
            if(closed||capacities[k]-waiting[k]<=minRemainingCapacity)return false;
            queued.add(new Job(kind,priority,System.nanoTime(),sequence++,task));waiting[k]++;
            refreshBorrowableHintLocked();
            if(active[k]<limits[k]&&totalActiveLocked()<activeLimit&&!Boolean.getBoolean("farfield.holdBuilds")){
                wakeBorrower=dispatchOneWaiterLocked();
            }else if(queued.size()==1&&Boolean.getBoolean("farfield.holdBuilds")){
                if(sleepingDedicated>0)workAvailable.signal();
                else if(dedicatedWorkers<dedicatedTarget)spawnDedicatedWorkerLocked();
            }
        }finally{lock.unlock();}
        if(wakeBorrower)SodiumBorrowBridge.wakeAnyBorrower();
        return true;
    }
    private Job take()throws InterruptedException {
        boolean wakeBorrower=false;
        lock.lock();
        try {
            for(;;) {
                int selected=selectJobLocked(false);
                if(selected>=0){
                    Job job=queued.remove(selected);waiting[job.kind.ordinal()]--;active[job.kind.ordinal()]++;
                    activeDedicated++;
                    refreshBorrowableHintLocked();
                    wakeBorrower=dispatchOneWaiterLocked();
                    return job;
                }
                if(closed&&queued.isEmpty()){retireCurrentWorkerLocked();refreshBorrowableHintLocked();return null;}
                boolean hold=Boolean.getBoolean("farfield.holdBuilds");
                if(!queued.isEmpty()&&hold){
                    sleepingDedicated++;
                    try{workAvailable.awaitNanos(50_000_000L);}finally{sleepingDedicated--;}
                    continue;
                }
                if(dedicatedWorkers>dedicatedTarget){
                    sleepingDedicated++;
                    long remaining;
                    try{remaining=workAvailable.awaitNanos(Math.min(retireIdleNanos,1_000_000_000L));}finally{sleepingDedicated--;}
                    if(remaining<=0&&dedicatedWorkers>dedicatedTarget&&!hasEligibleLocked()){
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
            if(wakeBorrower)SodiumBorrowBridge.wakeAnyBorrower();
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
                    boolean wakeBorrower=false;
                    lock.lock();
                    try{
                        activeDedicated--;
                        active[job.kind.ordinal()]--;
                        refreshBorrowableHintLocked();
                        if(closed&&queued.isEmpty())workAvailable.signalAll();
                        else wakeBorrower=dispatchOneWaiterLocked();
                    }finally{lock.unlock();}
                    if(wakeBorrower)SodiumBorrowBridge.wakeAnyBorrower();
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
        boolean wakeMoreBorrowers=false;
        lock.lock();
        try{
            if(closed)return false;
            int selected=selectJobLocked(true);
            if(selected<0)return false;
            job=queued.remove(selected);waiting[job.kind.ordinal()]--;active[job.kind.ordinal()]++;
            refreshBorrowableHintLocked();
            wakeMoreBorrowers=dispatchOneWaiterLocked();
        }finally{lock.unlock();}
        if(wakeMoreBorrowers)SodiumBorrowBridge.wakeAnyBorrower();
        PerformanceMetrics.end(PerformanceMetrics.Stage.CPU_QUEUE_WAIT,job.enqueued);
        try{job.task.run();}
        catch(Throwable error){Thread.currentThread().getUncaughtExceptionHandler().uncaughtException(Thread.currentThread(),error);}
        finally{
            boolean wakeNext=false;
            lock.lock();
            try{
                active[job.kind.ordinal()]--;
                refreshBorrowableHintLocked();
                if(closed&&queued.isEmpty())workAvailable.signalAll();
                else wakeNext=dispatchOneWaiterLocked();
            }finally{lock.unlock();}
            if(wakeNext)SodiumBorrowBridge.wakeAnyBorrower();
        }
        return true;
    }
    /** Lock-free check safe after pushing a waiter node (must never block or touch AQS). */
    public boolean hasBorrowableWork(){return borrowableHint;}
    public void setBorrowedCapacity(int borrowed){
        boolean wakeBorrower=false;
        lock.lock();
        try{
            borrowedWakeEnabled=borrowed>0;
            refreshBorrowableHintLocked();
            int nextTarget=Math.clamp(maxWorkers-Math.max(0,borrowed),minDedicated,maxWorkers);
            if(nextTarget==dedicatedTarget)return;
            dedicatedTarget=nextTarget;
            if(nextTarget>dedicatedWorkers&&hasEligibleLocked()){
                wakeBorrower=dispatchOneWaiterLocked();
            }else if(nextTarget<dedicatedWorkers){
                workAvailable.signalAll();
            }
        }finally{lock.unlock();}
        if(wakeBorrower)SodiumBorrowBridge.wakeAnyBorrower();
    }
    public int dedicatedWorkers(){lock.lock();try{return dedicatedWorkers;}finally{lock.unlock();}}
    public int dedicatedTarget(){lock.lock();try{return dedicatedTarget;}finally{lock.unlock();}}
    public int active(Kind kind){lock.lock();try{return active[kind.ordinal()];}finally{lock.unlock();}}
    /** Existing tasks finish; age-based selection still gives every admitted class progress. */
    public void setActiveLimit(int limit){
        boolean wakeBorrower=false;
        lock.lock();
        try{
            int previous=activeLimit;
            activeLimit=Math.clamp(limit,1,maxWorkers);
            refreshBorrowableHintLocked();
            if(activeLimit>previous&&hasEligibleLocked()){
                if(activeLimit-previous==1)wakeBorrower=dispatchOneWaiterLocked();
                else{
                    if(sleepingDedicated>0)workAvailable.signalAll();
                    while(dedicatedWorkers<dedicatedTarget&&totalActiveLocked()+sleepingDedicated<activeLimit&&hasEligibleLocked()){
                        spawnDedicatedWorkerLocked();
                    }
                    wakeBorrower=borrowedWakeEnabled&&hasBorrowableLocked()&&dedicatedWorkers>=dedicatedTarget;
                }
            }
        }finally{lock.unlock();}
        if(wakeBorrower)SodiumBorrowBridge.wakeAnyBorrower();
    }
    public int activeLimit(){lock.lock();try{return activeLimit;}finally{lock.unlock();}}
    /** Read existing scheduler counters; queued work is deliberately excluded. */
    public int activeTasks(){lock.lock();try{return totalActiveLocked();}finally{lock.unlock();}}
    public int queued(Kind kind){lock.lock();try{return waiting[kind.ordinal()];}finally{lock.unlock();}}
    public int remaining(Kind kind){lock.lock();try{return closed?0:capacities[kind.ordinal()]-waiting[kind.ordinal()];}finally{lock.unlock();}}
    public boolean idle(){lock.lock();try{return queued.isEmpty()&&totalActiveLocked()==0;}finally{lock.unlock();}}
    public long oldestQueuedNanos(){lock.lock();try{long oldest=0,now=System.nanoTime();for(var job:queued)oldest=Math.max(oldest,now-job.enqueued);return oldest;}finally{lock.unlock();}}
    @Override public void close(){lock.lock();try{closed=true;borrowableHint=false;workAvailable.signalAll();}finally{lock.unlock();}}
    public boolean awaitTermination(long timeout,TimeUnit unit)throws InterruptedException {
        long deadline=System.nanoTime()+unit.toNanos(timeout);
        for(;;){
            List<Thread> snapshot;
            lock.lock();
            try{
                if(liveWorkers.isEmpty())return true;
                snapshot=new ArrayList<>(liveWorkers);
            }finally{lock.unlock();}
            for(Thread thread:snapshot){
                long remaining=deadline-System.nanoTime();
                if(remaining<=0)return activeLiveWorkers()==0;
                thread.join(Math.max(1,TimeUnit.NANOSECONDS.toMillis(remaining)));
                if(thread.isAlive())return false;
            }
        }
    }
    private int activeLiveWorkers(){lock.lock();try{return liveWorkers.size();}finally{lock.unlock();}}
}
