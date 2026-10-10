package dev.farfield.client;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Shared, bounded CPU work. Saturation never executes a job on the submitting/render thread. */
public final class TerrainWorkExecutor {
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final ThreadPoolExecutor POOL = new ThreadPoolExecutor(2,2,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), task -> {
                var thread = new Thread(task,"FarField terrain CPU " + IDS.incrementAndGet());
                thread.setDaemon(true);thread.setPriority(Thread.NORM_PRIORITY-1);return thread;
            },new ThreadPoolExecutor.AbortPolicy());
    private static final int PROJECTION_WORKERS=Math.clamp(Runtime.getRuntime().availableProcessors()/2,2,8);
    private static final ThreadPoolExecutor PROJECTION_POOL = new ThreadPoolExecutor(
            PROJECTION_WORKERS,PROJECTION_WORKERS,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(32),task->{
                var thread=new Thread(task,"FarField model projection " + IDS.incrementAndGet());
                thread.setDaemon(true);thread.setPriority(Thread.NORM_PRIORITY-1);return thread;
            },new ThreadPoolExecutor.AbortPolicy());
    private TerrainWorkExecutor() {}
    public static boolean tryExecute(Runnable task) {
        try { POOL.execute(task);return true; }
        catch (RejectedExecutionException full) { return false; }
    }
    public static boolean tryExecuteProjection(Runnable task) {
        try {PROJECTION_POOL.execute(task);return true;}
        catch(RejectedExecutionException full){return false;}
    }
    public static int projectionActive(){return PROJECTION_POOL.getActiveCount();}
    public static int projectionQueued(){return PROJECTION_POOL.getQueue().size();}
    public static int queued() { return POOL.getQueue().size(); }
    public static int active() { return POOL.getActiveCount(); }
    public static int remainingCapacity() { return POOL.getQueue().remainingCapacity(); }
    public static void shutdown() { POOL.shutdown();PROJECTION_POOL.shutdown(); }
    public static boolean awaitTermination(long timeout,TimeUnit unit)throws InterruptedException {
        long deadline=System.nanoTime()+unit.toNanos(timeout);
        if(!POOL.awaitTermination(timeout,unit))return false;
        return PROJECTION_POOL.awaitTermination(Math.max(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
    }
}
