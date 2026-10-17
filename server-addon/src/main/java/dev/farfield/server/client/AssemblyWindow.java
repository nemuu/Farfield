package dev.farfield.server.client;

import dev.farfield.api.remote.RemoteFactsBatch;
import dev.farfield.lod.selection.SnapshotLease;
import java.util.ArrayDeque;

/** Client-owner, bounded speculative cursor. Only contiguous durable acknowledgements advance progress. */
final class AssemblyWindow implements AutoCloseable {
    static final int CAPACITY=2;
    static final class Batch {
        final RemoteFactsBatch facts;final int end;final SnapshotLease lease;
        boolean offered,done;long retryAt;
        Batch(RemoteFactsBatch facts,int end,SnapshotLease lease){this.facts=facts;this.end=end;this.lease=lease;}
        void release(){offered=false;lease.close();}
    }
    private final ArrayDeque<Batch> batches=new ArrayDeque<>();
    private int confirmed;private boolean closed;
    AssemblyWindow(int cursor){if(cursor<0)throw new IllegalArgumentException();confirmed=cursor;}
    int confirmed(){return confirmed;}
    int prepared(){return batches.isEmpty()?confirmed:batches.getLast().end;}
    boolean room(){return !closed&&batches.size()<CAPACITY;}
    boolean empty(){return batches.isEmpty();}
    Iterable<Batch> batches(){return batches;}
    RemoteFactsBatch head(){return batches.isEmpty()?null:batches.getFirst().facts;}
    Batch add(RemoteFactsBatch facts,int end,SnapshotLease lease){
        if(!room()||end-prepared()!=facts.sections().size())throw new IllegalStateException("Invalid assembly window cursor");
        var batch=new Batch(facts,end,lease);batches.addLast(batch);return batch;
    }
    void confirmed(Batch batch){
        batch.offered=false;if(closed){batch.release();return;}
        if(!batches.contains(batch)||batch.done)throw new IllegalStateException("Unexpected assembly acknowledgement");
        batch.done=true;
        while(!batches.isEmpty()&&batches.getFirst().done){var first=batches.removeFirst();confirmed=first.end;first.release();}
    }
    @Override public void close(){
        closed=true;
        // Offered batches remain owned until their asynchronous completion (including stale sessions).
        for(var batch:batches)if(!batch.offered)batch.release();
        batches.clear();
    }
}
