package dev.farfield.client.facts;

import dev.farfield.lod.hierarchy.LodNodeKey;
import dev.farfield.lod.selection.SnapshotBudget;
import java.util.*;

/** Byte-bounded source ownership, separate from model/mesh admission. Methods serialize metadata only. */
public final class NativeCaptureBuffer {
    public enum Offer { ACCEPTED, UNCHANGED, FULL }
    public record Ticket(LodNodeKey key,long revision,long acceptedAt) {}
    public record Stats(long accepted,long reused,long persisted,int pending,int active,long bytes,long limit,long failures,long superseded) {}
    private static final long DIRECT_QUIET_NANOS=Math.clamp(Long.getLong("farfield.nativeDirectQuietMicros",10_000L),0L,100_000L)*1000L;
    private final SnapshotBudget budget;
    private final java.util.function.LongSupplier clock;
    private final boolean direct;
    private final LinkedHashMap<LodNodeKey,Entry> entries=new LinkedHashMap<>();
    private final LinkedHashSet<LodNodeKey> dirty=new LinkedHashSet<>();
    private final LinkedHashSet<LodNodeKey> clean=new LinkedHashSet<>();
    private long version,accepted,reused,persisted,failures,superseded;
    private int active;
    private boolean retiring;
    private final class Owned {
        final NativeSectionSnapshot core;int references=1;
        Owned(NativeSectionSnapshot core){this.core=core;}
        void release(){if(--references==0)budget.release(core.estimatedBytes());}
    }
    private static final class Entry {
        Owned owned;long revision,saved,retryAt,changedAt,firstDirty;boolean flight,valid=true;
        Entry(Owned owned){this.owned=owned;}
    }
    public NativeCaptureBuffer(SnapshotBudget budget){this(budget,System::nanoTime,false);}
    NativeCaptureBuffer(SnapshotBudget budget,java.util.function.LongSupplier clock){this(budget,clock,false);}
    public static NativeCaptureBuffer direct(SnapshotBudget budget){return new NativeCaptureBuffer(budget,System::nanoTime,true);}
    NativeCaptureBuffer(SnapshotBudget budget,java.util.function.LongSupplier clock,boolean direct){this.budget=Objects.requireNonNull(budget);this.clock=clock;this.direct=direct;}
    public synchronized Offer offer(NativeSectionSnapshot core){
        if(retiring)throw new IllegalStateException("Retired native intake");
        var old=entries.get(core.key());
        if(old!=null&&old.valid&&old.owned.core.same(core)){reused++;return Offer.UNCHANGED;}
        long bytes=core.estimatedBytes();if(bytes>budget.limit())return Offer.FULL;
        if(!budget.tryAcquire(bytes)){
            // Never walk the full pending buffer on the client thread under backpressure.
            // Only persisted candidates are visited; rotate blocked neighbors for fair reclamation.
            var rotate=new ArrayList<LodNodeKey>();var it=clean.iterator();int checked=0;
            while(it.hasNext()&&checked++<128){
                var key=it.next();var e=entries.get(key);it.remove();
                if(e.flight||key.equals(core.key())||neededByDirty(key)){rotate.add(key);continue;}
                entries.remove(key);e.owned.release();
                if(budget.tryAcquire(bytes)){bytes=0;break;}
            }
            clean.addAll(rotate);
            if(bytes!=0)return Offer.FULL;
        }
        clean.remove(core.key());
        var next=new Entry(new Owned(core));entries.put(core.key(),next);
        if(old!=null){next.flight=old.flight;next.firstDirty=old.firstDirty;old.owned.release();}
        accepted++;long now=clock.getAsLong();
        if(direct){
            if(!dirty.contains(core.key()))next.firstDirty=now;
            next.changedAt=now;next.revision=++version;dirty.add(core.key());return Offer.ACCEPTED;
        }
        // Each target owns one latest demand. A neighbor update cannot overwrite an in-flight result unnoticed.
        for(int y=-1;y<=1;y++)for(int z=-1;z<=1;z++)for(int x=-1;x<=1;x++){
            var key=new LodNodeKey(0,core.key().x()+x,core.key().y()+y,core.key().z()+z);var e=entries.get(key);
            if(e!=null&&e.valid){if(!dirty.contains(key))e.firstDirty=now;e.changedAt=now;e.revision=++version;dirty.add(key);clean.remove(key);}
        }
        return Offer.ACCEPTED;
    }
    public synchronized Batch claim(int count){
        if(count<1||count>(direct?1024:8))throw new IllegalArgumentException("Invalid native batch");
        var tickets=new ArrayList<Ticket>();var held=new LinkedHashMap<LodNodeKey,Owned>();long now=clock.getAsLong(),claimedBytes=0;
        for(var key:dirty){
            if(tickets.size()==count)break;var e=entries.get(key);
            if(e.flight||now<e.retryAt||!retiring&&now-e.changedAt<(direct?DIRECT_QUIET_NANOS:50_000_000L)&&now-e.firstDirty<(direct?50_000_000L:500_000_000L))continue;
            if(direct&&!tickets.isEmpty()&&claimedBytes+e.owned.core.estimatedBytes()>4L*1024*1024)break;
            e.flight=true;active++;tickets.add(new Ticket(key,e.revision,e.changedAt));
            if(direct){e.owned.references++;held.put(key,e.owned);claimedBytes+=e.owned.core.estimatedBytes();continue;}
            for(int y=-1;y<=1;y++)for(int z=-1;z<=1;z++)for(int x=-1;x<=1;x++){
                var neighbor=new LodNodeKey(0,key.x()+x,key.y()+y,key.z()+z);var source=entries.get(neighbor);
                if(source!=null&&source.valid&&!held.containsKey(neighbor)){source.owned.references++;held.put(neighbor,source.owned);}
            }
        }
        return tickets.isEmpty()?null:new Batch(tickets,held);
    }
    public synchronized boolean current(Ticket ticket){var e=entries.get(ticket.key());return e!=null&&e.valid&&e.revision==ticket.revision();}
    /** New remote/imported facts supersede retained vanilla observations outside the live native range. */
    public synchronized void invalidate(Collection<LodNodeKey> changed){
        long now=clock.getAsLong();
        for(var key:changed){var e=entries.get(key);if(e!=null){e.valid=false;e.revision=++version;dirty.remove(key);clean.remove(key);if(!e.flight){entries.remove(key);e.owned.release();}}}
        if(direct)return;
        for(var key:changed)for(int y=-1;y<=1;y++)for(int z=-1;z<=1;z++)for(int x=-1;x<=1;x++){
            var target=new LodNodeKey(0,key.x()+x,key.y()+y,key.z()+z);var e=entries.get(target);
            if(e!=null&&e.valid){if(!dirty.contains(target))e.firstDirty=now;e.changedAt=now;e.revision=++version;dirty.add(target);clean.remove(target);}
        }
    }
    public synchronized boolean pending(LodNodeKey key){return dirty.contains(key);}
    public synchronized Stats stats(){return new Stats(accepted,reused,persisted,dirty.size(),active,budget.used(),budget.limit(),failures,superseded);}
    public synchronized void retire(){retiring=true;trimClean();}
    /** I/O owner only after all claimed work settled. Keep neighbors needed by pending targets. */
    public synchronized List<NativeSectionSnapshot> checkpoint(){
        if(active!=0)throw new IllegalStateException("Native work still active");
        return entries.values().stream().map(e->e.owned.core).toList();
    }
    public synchronized void checkpointed(){
        if(active!=0)throw new IllegalStateException("Native work still active");
        entries.values().forEach(e->e.owned.release());entries.clear();dirty.clear();clean.clear();
    }
    public synchronized void trimClean(){
        var it=clean.iterator();while(it.hasNext()){var key=it.next();var e=entries.get(key);if(!e.flight&&!neededByDirty(key)){it.remove();entries.remove(key);e.owned.release();}}
    }
    private boolean neededByDirty(LodNodeKey key){
        if(direct)return false;
        for(int y=-1;y<=1;y++)for(int z=-1;z<=1;z++)for(int x=-1;x<=1;x++)if(dirty.contains(new LodNodeKey(0,key.x()+x,key.y()+y,key.z()+z)))return true;return false;
    }
    public final class Batch implements AutoCloseable {
        private final List<Ticket> tickets;
        private final Map<LodNodeKey,Owned> held;
        private boolean finished;
        private Batch(List<Ticket> tickets,Map<LodNodeKey,Owned> held){this.tickets=List.copyOf(tickets);this.held=held;}
        public List<Ticket> tickets(){return tickets;}
        // Held input is already byte-charged until the last reader releases it. Reserve expanded page output/scratch separately.
        public long workingBytes(){
            if(direct){long bytes=256*1024;for(var source:held.values())bytes+=source.core.estimatedBytes()*3;return bytes;}
            long bytes=tickets.size()*3L*1024*1024+65536;
            // Source strings can remain referenced by new fact palettes after their core owner retires.
            for(var source:held.values())bytes+=source.core.estimatedBytes();return bytes;}
        /** Called on a CPU worker, using only immutable held inputs. */
        public List<dev.farfield.lod.facts.WorldSectionFacts> assemble(){
            var cores=new HashMap<LodNodeKey,NativeSectionSnapshot>();held.forEach((k,v)->cores.put(k,v.core));
            var pages=new FactsAssembler.PageBatch();var result=new ArrayList<dev.farfield.lod.facts.WorldSectionFacts>();
            for(var ticket:tickets){var facts=cores.get(ticket.key()).neighborhood(cores,pages).assemble();facts.contentHash();result.add(facts);}
            return result;
        }
        /** The steady-state native path performs no halo assembly or Minecraft access. */
        public List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> encodeCores()throws java.io.IOException {return encodeCores(false);}
        /** As {@link #encodeCores()}, skipping Zstd/raw payload encoding when {@code lite} is set (ID store holds content). */
        public List<dev.farfield.lod.facts.CoreSourceCodec.Encoded> encodeCores(boolean lite)throws java.io.IOException {
            if(!direct)throw new IllegalStateException("Expected direct core intake");
            var result=new ArrayList<dev.farfield.lod.facts.CoreSourceCodec.Encoded>(tickets.size());
            boolean idOnly=lite&&dev.farfield.lod.facts.WorldFactsStorage.idOnlyStorage()&&dev.farfield.lod.ids.IdSource.ENABLED;
            for(var ticket:tickets){
                var core=held.get(ticket.key()).core;
                result.add(idOnly?dev.farfield.lod.facts.CoreSourceCodec.encodeIdOnly(core)
                        :(lite?dev.farfield.lod.facts.CoreSourceCodec.encodeLite(core):dev.farfield.lod.facts.CoreSourceCodec.encode(core)));
            }
            return result;
        }
        /** Acknowledges only revisions that actually reached storage. A stale completion never loses new work. */
        public void finish(Set<LodNodeKey> saved,boolean failed){synchronized(NativeCaptureBuffer.this){
            if(finished)return;finished=true;
            for(var ticket:tickets){var e=entries.get(ticket.key());active--;e.flight=false;
                if(!e.valid){entries.remove(ticket.key());e.owned.release();continue;}
                if(saved.contains(ticket.key())){e.saved=ticket.revision();persisted++;}
                if(e.saved==e.revision){dirty.remove(ticket.key());clean.add(ticket.key());}
                else if(!failed&&ticket.revision()!=e.revision)superseded++;
                if(failed){e.retryAt=clock.getAsLong()+1_000_000_000L;failures++;}
            }
            held.values().forEach(Owned::release);held.clear();if(retiring)trimClean();
        }}
        @Override public void close(){finish(Set.of(),false);}
    }
}
