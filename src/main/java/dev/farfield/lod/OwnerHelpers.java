package dev.farfield.lod;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Lets a serial owner spread pure per-item work (record decompression and parsing, coarsening a parent's children)
 * over a few helper threads while it works through the same items itself. Items are claimed by index, so the owner
 * never waits for a helper that has not started: it does every item no helper has claimed, then waits only for the
 * ones already in progress. All storage reads and every effect on owner state stay with the caller, in its own order.
 *
 * farfield.parallelDecode (default on) enables it; farfield.decodeHelpers sets the helper count (default a quarter of
 * the processors, 1 to 8).
 */
public final class OwnerHelpers {
    private OwnerHelpers() {}
    public static final boolean ENABLED=dev.farfield.client.ExecutionDefaults.enabled("farfield.parallelDecode");
    static final int HELPERS=Math.clamp(Integer.getInteger("farfield.decodeHelpers",Math.max(1,Runtime.getRuntime().availableProcessors()/4)),1,8);
    private static final ThreadPoolExecutor POOL;
    static{
        if(ENABLED){
            POOL=new ThreadPoolExecutor(HELPERS,HELPERS,30,TimeUnit.SECONDS,new LinkedBlockingQueue<>(),runnable->{
                var thread=new Thread(runnable,"FarField decode helper");thread.setDaemon(true);return thread;
            });
            POOL.allowCoreThreadTimeOut(true);
        }else POOL=null;
    }

    @FunctionalInterface public interface Task<T> { T run(int index)throws Exception; }
    /** One item's value, or what it threw (including errors), for the owner to handle in item order. */
    public record Outcome<T>(T value,Throwable failure) {}

    /** Runs task for indices 0..count-1 on the calling thread and up to HELPERS helpers; results are in index order. */
    public static <T> List<Outcome<T>> map(int count,Task<T> task){
        if(count<0)throw new IllegalArgumentException("Negative item count");
        @SuppressWarnings("unchecked") Outcome<T>[] results=new Outcome[count];
        if(count==0)return List.of();
        var next=new AtomicInteger();var remaining=new AtomicInteger(count);var owner=Thread.currentThread();
        Runnable work=()->{
            for(int index;(index=next.getAndIncrement())<count;){
                results[index]=run(task,index);
                if(remaining.decrementAndGet()==0)LockSupport.unpark(owner);
            }
        };
        int helpers=POOL==null?0:Math.min(HELPERS,count-1);
        for(int i=0;i<helpers;i++){
            try{POOL.execute(work);}catch(RejectedExecutionException rejected){break;}
        }
        work.run();
        // Every item is claimed; wait only for the ones helpers are still running.
        while(remaining.get()>0)LockSupport.parkNanos(OwnerHelpers.class,1_000_000L);
        return Arrays.asList(results);
    }
    private static <T> Outcome<T> run(Task<T> task,int index){
        try{return new Outcome<>(task.run(index),null);}
        catch(Throwable failure){return new Outcome<>(null,failure);}
    }
}
