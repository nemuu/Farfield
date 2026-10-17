package dev.farfield.client.cache;

import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;

/** Bounded remote admission; the existing terrain I/O owner runs one entry between ordinary jobs. */
public final class RemoteCommitQueue {
    /** Called only by the serial owner. A refusal is an ordering barrier. */
    public interface Group extends Runnable { boolean merge(Runnable next); }
    private final ArrayBlockingQueue<Runnable> pending=new ArrayBlockingQueue<>(4);

    public boolean offer(Runnable job,Runnable wakeOwner){
        if(!pending.offer(Objects.requireNonNull(job)))return false;
        // Even if the ordinary queue is full, its already accepted jobs will drain this lane.
        // Waking after publication also covers the owner becoming idle during admission.
        wakeOwner.run();
        return true;
    }
    public void step(){
        var job=pending.poll();if(job==null)return;
        if(job instanceof Group group)for(int i=1;i<4;i++){
            var next=pending.peek();if(next==null||!group.merge(next))break;
            if(pending.poll()!=next)throw new IllegalStateException("Remote queue has multiple consumers");
        }
        job.run();
    }
    public boolean pending(){return !pending.isEmpty();}
    public int size(){return pending.size();}
}
