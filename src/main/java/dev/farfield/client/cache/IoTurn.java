package dev.farfield.client.cache;

import java.util.Queue;
import java.util.function.Consumer;

/** Cooperative owner turns. Producers retain their existing admission/memory bounds. */
public final class IoTurn {
    private IoTurn() {}
    public static int drain(Queue<Runnable> queue,int limit,long nanos,Consumer<Throwable> failure) {
        if(limit<1||nanos<1)throw new IllegalArgumentException("Positive I/O turn bounds required");
        long start=System.nanoTime();int ran=0;
        while(ran<limit&&(ran==0||System.nanoTime()-start<nanos)){
            var job=queue.poll();if(job==null)break;
            try{job.run();}catch(Throwable error){failure.accept(error);}ran++;
        }
        return ran;
    }
}
