package dev.farfield.client.monitor;

import dev.farfield.monitor.Pregeneration;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** UI-owned demand sampler. It has no executor, timer, or completion callback retaining a screen. */
final class PregenPoller implements AutoCloseable {
    private final Supplier<CompletableFuture<Pregeneration.Snapshot>> request;
    private final Runnable release;
    private CompletableFuture<Pregeneration.Snapshot> pending;
    private Pregeneration.Snapshot snapshot=Pregeneration.Snapshot.EMPTY;
    private final PregenRates rates=new PregenRates();
    private long next,deadline;
    private boolean closed,unavailable;
    PregenPoller(Supplier<CompletableFuture<Pregeneration.Snapshot>> request,Runnable release){this.request=request;this.release=release;}
    boolean update(long now,boolean visible){
        if(closed)return false;
        if(!visible){if(pending!=null){pending.cancel(false);pending=null;}rates.clear();return false;}
        boolean changed=false;
        if(pending!=null&&(pending.isDone()||now>=deadline)){
            try{
                if(!pending.isDone())throw new IllegalStateException("Progress timed out");
                snapshot=pending.join();rates.sample(snapshot,now);unavailable=false;
            }catch(RuntimeException failure){snapshot=Pregeneration.Snapshot.EMPTY;rates.clear();unavailable=true;next=now+5_000_000_000L;}
            finally{pending.cancel(false);pending=null;}
            changed=true;
        }
        if(pending==null&&now>=next){
            next=now+1_000_000_000L;deadline=now+5_000_000_000L;
            try{pending=request.get();}
            catch(RuntimeException failure){snapshot=Pregeneration.Snapshot.EMPTY;rates.clear();unavailable=true;next=deadline;changed=true;}
        }
        return changed;
    }
    Pregeneration.Snapshot snapshot(){return snapshot;}
    boolean unavailable(){return unavailable;}
    PregenRates.Value rates(){return rates.value();}
    @Override public void close(){if(closed)return;closed=true;if(pending!=null)pending.cancel(false);pending=null;snapshot=Pregeneration.Snapshot.EMPTY;rates.clear();release.run();}
}
