package dev.farfield.client.cache;

import dev.farfield.lod.hierarchy.LodNodeKey;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.function.Consumer;

/** Serial I/O owner; encoded payloads retain their existing byte leases until completion. */
public final class GeometryWriteback {
    /**
     * farfield.writebackPending (default 4096). Every queued write already holds its encoded bytes under the caller's
     * geometry-cache lease, which bounds memory; at 128 a warm reload discarded thousands of small zero-face pages.
     */
    public static final int MAX_PENDING=Math.clamp(Integer.getInteger("farfield.writebackPending",4096),1,65536);
    @FunctionalInterface public interface Current { boolean valid()throws IOException; }
    private record Write(GeometryPageStore store,LodNodeKey key,long source,long derived,
                         GeometryPageStore.Encoded encoded,Current current,Runnable release,Runnable saved) {}
    private final ArrayDeque<Write> pending=new ArrayDeque<>();
    private final Consumer<Exception> failure;
    private volatile int count;
    private volatile long completed,deferred,discarded,errors;
    public GeometryWriteback(Consumer<Exception> failure){this.failure=failure;}

    /** Takes ownership, including when the bounded queue rejects this optional cache write. */
    public void enqueue(GeometryPageStore store,LodNodeKey key,long source,long derived,
                        GeometryPageStore.Encoded encoded,Current current,Runnable release){
        enqueue(store,key,source,derived,encoded,current,release,()->{});
    }
    public void enqueue(GeometryPageStore store,LodNodeKey key,long source,long derived,
                        GeometryPageStore.Encoded encoded,Current current,Runnable release,Runnable saved){
        if(pending.size()>=MAX_PENDING){discarded++;release.run();return;}
        pending.addLast(new Write(store,key,source,derived,encoded,current,release,saved));count=pending.size();
    }
    /** At most one page scan per call. Ordinary reads can run between continuation steps. */
    public void step(){
        var write=pending.peekFirst();if(write==null)return;
        boolean done=true;
        try{
            if(!write.current.valid()){discarded++;return;}
            switch(write.store.saveStep(write.key,write.source,write.derived,write.encoded)){
                case SAVED -> {completed++;write.saved.run();}
                case RETRY -> {deferred++;done=false;}
                case SKIPPED -> discarded++;
            }
        }catch(IOException|RuntimeException error){errors++;failure.accept(error);}
        finally{if(done){pending.removeFirst();count=pending.size();write.release.run();}}
    }
    public boolean hasCapacity(){return count<MAX_PENDING;}
    public boolean pending(){return count!=0;}
    public Map<String,Long> stats(){return Map.of("geometryWritebackPending",(long)count,"geometryWritebackCompleted",completed,
            "geometryWritebackContinuations",deferred,"geometryWritebackDiscarded",discarded,"geometryWritebackErrors",errors);}
}
