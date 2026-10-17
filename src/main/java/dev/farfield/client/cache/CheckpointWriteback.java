package dev.farfield.client.cache;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.*;

/** Metadata-only continuation. Admission history survives eviction of disposable geometry pages. */
public final class CheckpointWriteback {
    @FunctionalInterface public interface Valid {boolean test(WorkingSetCheckpoint.Entry entry)throws IOException;}
    private static final class Write {
        final Path directory;final WorkingSetCheckpoint.Data data;final Valid valid,geometry;final BooleanSupplier current;
        final Runnable release;final Consumer<WorkingSetCheckpoint.Data> saved;
        final List<WorkingSetCheckpoint.Entry> accepted=new ArrayList<>();int cursor;
        Write(Path directory,WorkingSetCheckpoint.Data data,Valid valid,Valid geometry,BooleanSupplier current,Runnable release,Consumer<WorkingSetCheckpoint.Data> saved){
            this.directory=directory;this.data=data;this.valid=valid;this.geometry=geometry;this.current=current;this.release=release;this.saved=saved;
        }
    }
    private final ArrayDeque<Write> writes=new ArrayDeque<>();
    private final Consumer<Exception> failure;
    private volatile long completed,skipped,slices,bytes;
    public CheckpointWriteback(Consumer<Exception> failure){this.failure=failure;}
    public void enqueue(Path directory,WorkingSetCheckpoint.Data data,Valid valid,Valid geometry,BooleanSupplier current,Runnable release,Consumer<WorkingSetCheckpoint.Data> saved){
        if(writes.size()>=2){skipped++;release.run();return;}
        writes.addLast(new Write(directory,data,valid,geometry,current,release,saved));bytes+=data.retainedBytes();
    }
    public boolean pending(){return !writes.isEmpty();}
    public void step(){
        var write=writes.peekFirst();if(write==null)return;boolean done=true;
        try{
            if(!write.current.getAsBoolean()){skipped++;return;}
            int end=Math.min(write.cursor+64,write.data.entries().size());slices++;
            while(write.cursor<end){var entry=write.data.entries().get(write.cursor++);
                // Current source/derived stamps are mandatory. Previously admitted
                // nodes can rebuild a missing packed page without losing their sparse cut.
                if(write.valid.test(entry)&&(entry.admitted()||write.geometry.test(entry)))write.accepted.add(entry);}
            if(write.cursor<write.data.entries().size()){done=false;return;}
            // Preserve the previous useful checkpoint if this pass has no valid entries yet.
            if(write.accepted.isEmpty()){skipped++;return;}
            var ready=new WorkingSetCheckpoint.Data(write.data.window(),write.accepted,write.data.materials());
            WorkingSetCheckpoint.write(write.directory,ready);write.saved.accept(ready);completed++;
        }catch(IOException|RuntimeException error){failure.accept(error);}
        finally{if(done){writes.removeFirst();bytes-=write.data.retainedBytes();write.release.run();}}
    }
    public Map<String,Long> stats(){return Map.of("workingSetCheckpoints",completed,"workingSetCheckpointSkipped",skipped,
            "workingSetCheckpointSlices",slices,"workingSetCheckpointBytes",bytes);}
}
