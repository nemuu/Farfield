package dev.farfield.server.storage;

import dev.farfield.server.protocol.VersionedColumn;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Serial I/O owner. A completion means the atomic file replacement is visible (durable only with farfield.server.cacheFsync). */
public final class ColumnWriteback {
    private static final int MAX_PENDING=16;
    private static final long MAX_BYTES=64L*1024*1024;
    private record Pending(ColumnFiles store,ColumnFiles.Write write,long bytes,BooleanSupplier current,CompletableFuture<Void> future){}
    private final ArrayDeque<Pending> writes=new ArrayDeque<>();
    private final LinkedHashSet<ColumnFiles> maintenance=new LinkedHashSet<>();
    private final Consumer<Exception> failure;
    private long bytes;
    public ColumnWriteback(Consumer<Exception> failure){this.failure=failure;}
    public CompletableFuture<Void> enqueue(ColumnFiles store,String dimension,int x,int z,VersionedColumn column,BooleanSupplier current){
        long charge=column.data().wireBytes()+256L;
        if(writes.size()>=MAX_PENDING||bytes+charge>MAX_BYTES)
            return CompletableFuture.failedFuture(new RejectedExecutionException("Column writeback budget"));
        var future=new CompletableFuture<Void>();
        writes.addLast(new Pending(store,store.beginWrite(dimension,x,z,column),charge,current,future));bytes+=charge;return future;
    }
    public void watch(ColumnFiles store){if(store.maintenanceNeeded())maintenance.add(store);}
    public void unwatch(ColumnFiles store){maintenance.remove(store);}
    public boolean pending(){return !writes.isEmpty()||!maintenance.isEmpty();}
    public void step(){
        Pending head=writes.peekFirst();
        if(head!=null){
            Exception error=null;
            try{
                if(!head.current.getAsBoolean())throw new CancellationException("Column request retired");
                if(!head.write.step())return;
            }catch(Exception e){error=e;}
            writes.removeFirst();bytes-=head.bytes;watch(head.store);
            if(error==null)head.future.complete(null);else head.future.completeExceptionally(error);
            return;
        }
        if(maintenance.isEmpty())return;
        var iterator=maintenance.iterator();var store=iterator.next();iterator.remove();
        try{store.prune();watch(store);}catch(Exception error){failure.accept(error);}
    }
    public void cancelAll(){
        var cancelled=new ArrayDeque<>(writes);writes.clear();maintenance.clear();bytes=0;
        for(var pending:cancelled)pending.future.cancel(false);
    }
}
