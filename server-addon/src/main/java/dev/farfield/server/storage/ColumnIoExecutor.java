package dev.farfield.server.storage;

import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** All file operations and write continuations share one serial owner. Reads get a turn between slices. */
public final class ColumnIoExecutor extends ThreadPoolExecutor {
    private final ColumnWriteback writes;
    private final BooleanSupplier retired;
    public ColumnIoExecutor(String name,int capacity,ColumnWriteback writes,BooleanSupplier retired){
        super(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(capacity),r->{var t=new Thread(r,name);t.setDaemon(true);return t;});
        this.writes=writes;this.retired=retired;
    }
    @Override protected void afterExecute(Runnable task,Throwable error){
        try{if(retired.getAsBoolean())writes.cancelAll();else writes.step();}
        finally{
            if(writes.pending()&&getQueue().isEmpty()&&!isShutdown()){
                try{execute(()->{});}catch(RejectedExecutionException busy){/* A newly queued reader will pump the next slice. */}
            }
        }
    }
}
